"""Check an isolated out-and-back world-stage replay against a pose-matched reference.

The point file holds named, authored interior points. Never select points by
looking at a candidate frame. All thresholds are per point, in scene gain and
8-bit display units; there is no screen-wide average or smoothing.
"""
import argparse
import csv
import json
from pathlib import Path

import numpy as np
from PIL import Image


LUMA = np.array([.2126, .7152, .0722])


def need(ok, message):
    if not ok:
        raise ValueError(message)


def plane(directory, stage, extent, channels):
    path = directory / f'{stage}.f32'
    header = tuple(np.fromfile(path, '<i4', count=3))
    need(header == (*extent, channels), f'{path}: wrong extent/channels {header}')
    payload = np.fromfile(path, '<f4', offset=12)
    need(payload.size == extent[0] * extent[1] * channels, f'{path}: truncated/extended payload')
    return payload.reshape(extent[1], extent[0], channels)[::-1]


def image(directory, stage, extent):
    with Image.open(directory / f'{stage}.png') as img:
        need(img.size == extent, f'{directory}: wrong ROI for {stage}')
        return np.array(img.convert('RGB'), dtype=float)


class Frame:
    def __init__(self, directory):
        self.name = str(directory)
        self.meta = json.loads((directory / 'camera.json').read_text(encoding='utf-8'))
        self.extent = np.asarray(self.meta['extent'], dtype=int)
        x, y, w, h = self.meta['roi']
        self.offset = np.array([x, y])
        need(w > 0 and h > 0 and w*h <= 131072 and x >= 0 and y >= 0
             and np.all(self.offset + [w, h] <= self.extent), f'{directory}: invalid ROI')
        with (directory / 'scene.tsv').open(encoding='utf-8') as data:
            keys = next(data).rstrip('\n').split('\t')
            vals = next(data).rstrip('\n').split('\t')
        self.contents = dict(zip(keys, vals, strict=True))
        need(int(self.contents['camera']) == self.meta['sequence'] and int(self.contents['generation']) != 0
             and self.contents['reused'] == 'false', f'{directory}: absent/stale light packet')
        view = np.asarray(self.meta['viewToWorld'], dtype=float).reshape(4, 4)
        clip = np.asarray(self.meta['projection'], dtype=float).reshape(4, 4).copy()
        clip[2] = clip[3] - clip[2]  # Captured raster depth is reverse Z.
        self.project = clip @ np.linalg.inv(view)
        self.unproject = view @ np.linalg.inv(clip)
        self.depth = plane(directory, '01-opaque-raster-depth', (w, h), 1)[..., 0]
        self.owner = plane(directory, '01m-receiver-displacement', (w, h), 4)
        self.gain = plane(directory, '01i-final-gain-path', (w, h), 4)
        self.opaque = image(directory, '01-opaque-raster', (w, h))
        self.lighting = image(directory, '02-rt-light', (w, h))
        self.final = image(directory, '13-world-final', (w, h))

    def project_point(self, point):
        clip = self.project @ [*point, 1]
        need(clip[3] > 0, f'{self.name}: point behind the camera')
        xy = (clip[:2]/clip[3] * [.5, -.5] + .5) * self.extent
        return np.floor(xy).astype(int) - self.offset

    def sample(self, site):
        point = np.asarray(site['world'], dtype=float)
        normal = np.asarray(site['normal'], dtype=float)
        x, y = self.project_point(point)
        def displacement(x, y):
            amplitude, code = self.owner[y, x, :2]
            need(np.isfinite(amplitude) and np.isfinite(code), f'{self.name}: invalid receiver displacement')
            if amplitude == 2. or abs(amplitude) >= 4. and (int(abs(code)) >> 8) in (6, 7):
                return np.zeros(3)  # Gap marker / encoded normal, not motion.
            return np.array([.024, 0., .011]) * amplitude
        # Displaced foliage points are defined on their native rest sheet. Follow
        # the raster displacement rather than using a fixed screen pixel.
        previous = None
        for _ in range(8 if site.get('wind', False) else 1):
            need(0 <= y < self.depth.shape[0] and 0 <= x < self.depth.shape[1],
                 f'{self.name}: {site["name"]} escaped the ROI')
            if not site.get('wind', False) or previous == (x, y):
                break
            previous = (x, y)
            x, y = self.project_point(point + displacement(x, y))
        else:
            raise ValueError(f'{self.name}: wind coordinate did not settle for {site["name"]}')
        depth = self.depth[y, x]
        need(np.isfinite(depth) and 0 <= depth <= 1, f'{self.name}: invalid depth for {site["name"]}')
        if depth == 0:
            return None
        xy = ((np.array([x, y]) + self.offset + .5) / self.extent * 2 - 1) * [1, -1]
        homogeneous = self.unproject @ [*xy, depth, 1]
        need(np.isfinite(homogeneous).all() and abs(homogeneous[3]) > 1e-12,
             f'{self.name}: unprojection failed for {site["name"]}')
        hit = homogeneous[:3] / homogeneous[3]
        if site.get('wind', False):
            hit -= displacement(x, y)
        if abs(np.dot(hit-point, normal)) > site['planeTolerance']:
            return None  # Explicitly permitted occlusion phases only, see compare.
        need(np.isfinite(self.gain[y, x]).all() and np.isfinite(self.owner[y, x]).all(),
             f'{self.name}: nonfinite evidence or receiver at {site["name"]}')
        if 'receiverAxis' in site:
            need((int(abs(self.owner[y, x, 1])) >> 8) == site['receiverAxis'],
                 f'{self.name}: matched depth on wrong receiver axis at {site["name"]}')
        if 'receiverTag' in site:
            tag = int(np.float16(abs(self.owner[y, x, 2])).view(np.uint16)) - 0x400
            need(tag == site['receiverTag'], f'{self.name}: matched depth on wrong sprite at {site["name"]}')
        return self.opaque[y, x], self.gain[y, x], self.lighting[y, x], self.final[y, x]


def phase(i, count):
    half = (count-12)//2
    if i < 4:
        return 0.
    if i < 4+half:
        return (i-3)/half
    if i < 8+half:
        return 1.
    return max(0., (half-(i-(7+half)))/half)


def compare(candidate, reference, spec, count, output):
    need(24 <= count <= 96 and count % 2 == 0, 'Expected an even 24..96-frame replay')
    sites = json.loads(spec.read_text(encoding='utf-8'))
    need(isinstance(sites, list) and 0 < len(sites) <= 128, 'Expected 1..128 authored world points')
    names = set()
    for site in sites:
        need(site['name'] not in names, f'duplicate point {site["name"]}')
        names.add(site['name'])
        need(np.isfinite(site['world']).all() and len(site['world']) == 3
             and len(site['normal']) == 3 and abs(np.linalg.norm(site['normal'])-1) < 1e-6,
             f'{site["name"]}: use a finite 3-D point and a unit plane normal')
        for key in ('planeTolerance', 'gainError', 'rgbError', 'gainJump', 'rgbJump'):
            need(np.isfinite(site[key]) and site[key] > 0, f'{site["name"]}: invalid required {key}')
        for first, last in site.get('occluded', []):
            need(0 <= first <= last < count, f'{site["name"]}: invalid occlusion interval')
    rows, errors = [], []
    previous = {site['name']: None for site in sites}
    seen = {site['name']: [] for site in sites}
    sequences = [None, None]
    poses = {}
    for i in range(count):
        c, r = (Frame(root / f'frame-{i}') for root in (candidate, reference))
        for key in ('projection', 'viewToWorld', 'extent', 'roi'):
            np.testing.assert_allclose(c.meta[key], r.meta[key], atol=1e-6, rtol=0, err_msg=f'frame {i} {key}')
        f = phase(i, count)
        pose = np.asarray(c.meta['viewToWorld'])
        if f in poses:
            np.testing.assert_allclose(pose, poses[f], atol=1e-6, rtol=0, err_msg=f'frame {i}: reverse pose')
        poses[f] = pose
        for j, frame in enumerate((c, r)):
            seq = int(frame.contents['native'])
            need(sequences[j] is None or seq > sequences[j], f'{frame.name}: native sequence did not advance')
            sequences[j] = seq
        for site in sites:
            name = site['name']
            actual, expected = c.sample(site), r.sample(site)
            occluded = any(first <= i <= last for first, last in site.get('occluded', []))
            if occluded or actual is None or expected is None:
                if not (occluded and actual is None and expected is None):
                    errors.append(f'{name} frame {i}: missing or unexpected receiver (expected occlusion={occluded})')
                rows.append((i,name,f,'occluded',None,None,None,None))
                previous[name] = None
                continue
            seen[name].append(i)
            a0, ag, at, af = actual
            e0, eg, et, ef = expected
            gain_error = float(np.max(np.abs(ag[:3]-eg[:3])))
            rgb_error = float(max(np.max(np.abs(af-ef)), np.max(np.abs(at-et))))
            gain_delta, rgb_delta = float((ag[:3]-eg[:3]) @ LUMA), float((af-ef) @ LUMA)
            old = previous[name]
            gain_jump = 0. if old is None else abs(gain_delta-old[0])
            rgb_jump = 0. if old is None else abs(rgb_delta-old[1])
            previous[name] = gain_delta, rgb_delta
            reappeared = old is None and len(seen[name]) > 1
            rows.append((i,name,f,'revealed' if reappeared else 'visible',gain_error,rgb_error,gain_jump,rgb_jump))
            if np.max(np.abs(a0-e0)) > site.get('rasterError', 3):
                errors.append(f'{name} frame {i}: untouched raster input changed')
            for key,value in zip(('gainError','rgbError','gainJump','rgbJump'),
                                 (gain_error,rgb_error,gain_jump,rgb_jump), strict=True):
                if value > site[key]:
                    errors.append(f'{name} frame {i}: {key} {value:.4f} > {site[key]}')
    need(not np.allclose(poses[0.], poses[1.], atol=1e-6, rtol=0), 'Camera never moved')
    for name, indices in seen.items():
        need(any(i < 4 for i in indices) and any(i >= count-4 for i in indices)
             and any(0 < phase(i,count) < 1 for i in indices), f'{name}: absent static/moving round-trip coverage')
    with output.open('w', newline='', encoding='utf-8') as out:
        writer = csv.writer(out)
        writer.writerow(('frame','point','phase','receiver','gain_error','rgb_error','gain_jump','rgb_jump'))
        writer.writerows(rows)
    for error in errors[:30]:
        print(error)
    print(f'LIGHTING_REPLAY frames={count} points={len(sites)} failures={len(errors)} report={output}')
    return not errors


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for arg in ('candidate','reference','points','output'):
        parser.add_argument(arg,type=Path)
    parser.add_argument('--frames',type=int,default=60)
    args = parser.parse_args()
    raise SystemExit(0 if compare(args.candidate,args.reference,args.points,args.frames,args.output) else 1)
