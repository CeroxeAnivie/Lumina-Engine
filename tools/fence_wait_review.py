"""Associate recorded GL fence waits with publications, entirely offline.

Examples:
    python tools/fence_wait_review.py --timeline timeline.csv
    jfr print --json --events luminaengine.Stage capture.jfr > stages.json
    python tools/fence_wait_review.py --jfr-json stages.json
    python tools/fence_wait_review.py --timeline timeline.csv --jfr capture.jfr
"""

import argparse
import csv
import json
import re
import subprocess
import sys
from collections import Counter, defaultdict
from dataclasses import dataclass
from io import StringIO
from pathlib import Path


STAGE = "luminaengine.Stage"
TICK = "frame.runTickInclusive"
PUBLISHED = "mc.fencePublished"
WAIT = "mc.fenceWait"
FENCES = {PUBLISHED, WAIT}
TIMELINE_FIELDS = {"id", "frame", "camera", "sequence", "stage", "start_ns", "end_ns", "units", "detail"}
DETAIL = {PUBLISHED: re.compile(r"sync=(-?[0-9]+)"),
          WAIT: re.compile(r"sync=(-?[0-9]+) timeout=(-?[0-9]+)")}


class DataError(ValueError):
    """Malformed capture data; do not infer missing fields."""


class TimelineUnavailable(DataError):
    """An otherwise usable timeline does not carry fence evidence."""


def long(value, where, field):
    if isinstance(value, str) and len(value) <= 20 and re.fullmatch(r"-?[0-9]+", value):
        value = int(value)
    if type(value) is not int or not -(2**63) <= value < 2**63:
        raise DataError(f"{where}: {field} must be a signed 64-bit integer, got {value!r}")
    return value


@dataclass(frozen=True)
class Stage:
    id: int
    frame: int
    camera: int
    sequence: int
    name: str
    start: int
    end: int
    index: int | None = None
    sync: int | None = None
    timeout: int | None = None

    @property
    def elapsed(self):
        return self.end - self.start

    @property
    def fence(self):
        return self.index, self.sync


def stage(values, where, start_field, end_field):
    def field(key):
        return long(values.get(key), where, key)

    name = values.get("stage")
    if not isinstance(name, str) or not name:
        raise DataError(f"{where}: missing stage name")
    event = Stage(field("id"), field("frame"), field("camera"), field("sequence"),
                  name, field(start_field), field(end_field))
    if event.id <= 0 or min(event.frame, event.camera, event.sequence) < 0 or event.elapsed < 0:
        raise DataError(f"{where}: invalid event identity or reversed host span")
    if name not in FENCES:
        return event
    index = field("units")
    detail = values.get("detail")
    match = DETAIL[name].fullmatch(detail) if isinstance(detail, str) else None
    if not match or index < 0:
        raise DataError(f"{where}: {name} needs actual submit index and sync/timeout detail")
    sync = long(match[1], where, "sync")
    timeout = long(match[2], where, "timeout") if name == WAIT else None
    if sync == 0:
        raise DataError(f"{where}: {name} logged a null sync object")
    return Stage(event.id, event.frame, event.camera, event.sequence, name, event.start, event.end,
                 index, sync, timeout)


def read_timeline(path):
    result = []
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream, strict=True)
        header = reader.fieldnames or []
        if len(header) != len(set(header)):
            raise DataError(f"{path}: duplicate timeline columns")
        missing = TIMELINE_FIELDS - set(header)
        if missing:
            raise TimelineUnavailable(f"{path}: timeline lacks {', '.join(sorted(missing))}")
        for values in reader:
            where = f"{path}:{reader.line_num}"
            if None in values or None in values.values():
                raise DataError(f"{where}: malformed timeline row")
            if values["stage"] in FENCES and (values["units"] in ("", "-1") or not values["detail"]):
                raise TimelineUnavailable(f"{where}: fence row lacks submit index or sync detail")
            result.append(stage(values, where, "start_ns", "end_ns"))
    if not any(event.name in FENCES for event in result):
        raise TimelineUnavailable(f"{path}: timeline has no fence publications or waits")
    return result


def read_jfr_json(stream, label):
    document = json.load(stream)
    recording = document.get("recording") if isinstance(document, dict) else None
    events = recording.get("events") if isinstance(recording, dict) else None
    if not isinstance(events, list):
        raise DataError(f"{label}: expected jfr print JSON recording.events array")
    result = []
    for index, raw in enumerate(events, 1):
        where = f"{label}: event {index}"
        if not isinstance(raw, dict) or not isinstance(raw.get("type"), str):
            raise DataError(f"{where}: malformed JFR event")
        if raw["type"] != STAGE:
            continue
        values = raw.get("values")
        if not isinstance(values, dict):
            raise DataError(f"{where}: missing {STAGE} values")
        # Custom Java long fields, not startTime/duration or a float conversion.
        result.append(stage(values, where, "startNs", "endNs"))
    return result


def load_stages(args):
    fallback_reason = None
    if args.timeline:
        try:
            return read_timeline(args.timeline), str(args.timeline), fallback_reason
        except TimelineUnavailable as error:
            if not (args.jfr_json or args.jfr):
                raise DataError(f"{error}; supply --jfr-json or --jfr from the same recording") from error
            fallback_reason = str(error)
    if args.jfr_json:
        with args.jfr_json.open(encoding="utf-8-sig") as stream:
            return read_jfr_json(stream, args.jfr_json), str(args.jfr_json), fallback_reason
    result = subprocess.run([args.jfr_tool, "print", "--json", "--events", STAGE, str(args.jfr.resolve())],
                            capture_output=True, encoding="utf-8", check=False)
    if result.returncode:
        raise DataError(f"jfr print exited {result.returncode}: {result.stderr.strip()}")
    return read_jfr_json(StringIO(result.stdout), args.jfr), str(args.jfr), fallback_reason


@dataclass(frozen=True)
class Link:
    wait: Stage
    published: Stage | None
    gap: str | None

    @property
    def frame_delta(self):
        return self.wait.frame - self.published.frame if self.published and not self.gap else None


def associate(events):
    ids = set()
    publications = defaultdict(list)
    by_index = defaultdict(set)
    waits = []
    frames = defaultdict(list)
    for event in events:
        if event.id in ids:
            raise DataError(f"duplicate Stage id {event.id}")
        ids.add(event.id)
        if event.frame:
            frames[event.frame].append(event)
        if event.name == PUBLISHED:
            publications[event.fence].append(event)
            by_index[event.index].add(event.sync)
        elif event.name == WAIT:
            waits.append(event)
    if not (waits or publications):
        raise DataError("no fence events in this capture; check StageTiming and the recording window")

    links = []
    for wait in sorted(waits, key=lambda event: (event.start, event.id)):
        matches = publications[wait.fence]
        if len(matches) > 1:
            links.append(Link(wait, None, "ambiguous-publication"))
        elif not matches:
            links.append(Link(wait, None, "sync-mismatch" if by_index[wait.index] else "publication-not-recorded"))
        else:
            pub = matches[0]
            if pub.end > wait.start or (pub.end == wait.start and pub.id >= wait.id):
                gap = "publication-not-before-wait"
            elif not (pub.frame and wait.frame):
                gap = "frame-not-recorded"
            elif pub.frame > wait.frame:
                gap = "reversed-frame-order"
            else:
                gap = None
            links.append(Link(wait, pub, gap))
    return frames, publications, links


def covered_ns(events):
    """Union of host intervals, never adding overlapping spans twice."""
    total = 0
    end = None
    for event in sorted(events, key=lambda item: item.start):
        if end is None or event.start >= end:
            total += event.elapsed
        else:
            total += max(0, event.end - end)
        end = event.end if end is None else max(end, event.end)
    return total


def distribution(values):
    data = sorted(values)
    if not data:
        return "n=0 (unavailable)"
    def rank(percent):
        return data[(len(data) * percent + 99) // 100 - 1]
    return f"n={len(data)} p50={rank(50)} ns p95={rank(95)} ns p99={rank(99)} ns max={data[-1]} ns"


def missing_ranges(frames, first, last):
    cursor = first
    for frame in frames:
        if frame > cursor:
            yield cursor, frame - 1
        cursor = frame + 1
    if cursor <= last:
        yield cursor, last


def describe(events, first=None, last=None):
    frames, publications, all_links = associate(events)
    first = first if first is not None else min(frames, default=1)
    last = last if last is not None else max(frames, default=0)
    observed = sorted(frame for frame in frames if first <= frame <= last)
    links_by_frame = defaultdict(list)
    for link in all_links:
        if first <= link.wait.frame <= last or link.wait.frame == 0:
            links_by_frame[link.wait.frame].append(link)
    gaps = Counter()
    deltas = defaultdict(list)
    per_frame = []
    yield "GL client-wait host wall time only; not GPU execution time, GPU completion time, or a speedup estimate."
    yield "Frame lag uses recorded render frame numbers; sequence is native evidence, not a join key."
    yield "Stage-only evidence does not establish absence of JFR event loss or the GL wait result."
    yield f"Observed render frames={len(observed)}; requested range={first}..{last}" if first <= last else "No render frame identity recorded."
    for lo, hi in missing_ranges(observed, first, last):
        gaps["render-frame-not-recorded"] += hi - lo + 1
        yield f"Unrecorded render frame range: {lo}..{hi}"
    for frame in ([0] if links_by_frame[0] else []) + observed:
        links = links_by_frame[frame]
        spans = frames[frame]
        final = [e for e in spans if e.name == TICK]
        if len(final) > 1:
            raise DataError(f"duplicate frame marker for render frame {frame}")
        identities = sorted({(e.camera, e.sequence) for e in spans if e.sequence})
        identity = (f"camera={final[0].camera} sequence={final[0].sequence}" if final else
                    "observed camera/sequence=" + (",".join(f"{c}/{s}" for c, s in identities) or "unavailable"))
        summary = f"Frame {frame or 'unavailable'}: {identity}; publications={sum(e.name == PUBLISHED for e in spans)}"
        if not links:
            gaps["no-wait-observed"] += 1
            yield summary + "; wait not observed (not treated as zero)"
            continue
        covered = covered_ns([link.wait for link in links])
        if frame:
            per_frame.append(covered)
        yield summary + f"; waits={len(links)}; observed wait={covered} ns"
        for link in links:
            wait, pub = link.wait, link.published
            text = (f"  wait id={wait.id} camera={wait.camera} sequence={wait.sequence} index={wait.index} "
                    f"sync={wait.sync} timeout={wait.timeout} host={wait.start}..{wait.end} ns elapsed={wait.elapsed} ns")
            if pub:
                text += (f"; published id={pub.id} frame={pub.frame} camera={pub.camera} sequence={pub.sequence} "
                         f"host={pub.start}..{pub.end} ns")
            if link.gap:
                gaps[link.gap] += 1
                text += f"; gap={link.gap}"
            else:
                deltas[link.frame_delta].append(wait.elapsed)
                text += f"; frame lag={link.frame_delta}; publication-to-wait-start={wait.start - pub.end} ns"
            yield text
    linked_publications = {link.published.id for link in all_links if link.published and not link.gap}
    unobserved = [pub for group in publications.values() for pub in group
                  if (not pub.frame or first <= pub.frame <= last) and pub.id not in linked_publications]
    if unobserved:
        gaps["publication-without-proven-wait"] = len(unobserved)
        for pub in sorted(unobserved, key=lambda event: (event.frame, event.start, event.id)):
            yield f"Publication without proven wait: id={pub.id} frame={pub.frame} index={pub.index} sync={pub.sync}"
    yield "Per-frame observed host wait (frames with waits only; nearest rank): " + distribution(per_frame)
    yield f"Frame-lag distribution (matched waits={sum(map(len, deltas.values()))}; denominator excludes gaps):"
    for delta, durations in sorted(deltas.items()):
        yield f"  lag={delta}: {distribution(durations)}"
    yield "Evidence gaps (absence may be a capture boundary or no real GL call): " + (
        ", ".join(f"{key}={count}" for key, count in sorted(gaps.items())) or "none detected")


def main(argv=None):
    description, examples = __doc__.strip().split("\n\n", 1)
    parser = argparse.ArgumentParser(description=description, epilog=examples,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--timeline", type=Path, help="existing StageTails timeline CSV")
    fallback = parser.add_mutually_exclusive_group()
    fallback.add_argument("--jfr-json", type=Path, help="existing jfr print JSON; also a fallback for timeline")
    fallback.add_argument("--jfr", type=Path, help="existing JFR; run jfr print offline as needed")
    parser.add_argument("--jfr-tool", default="jfr", help="path to the JDK jfr executable")
    parser.add_argument("--first-frame", type=int, help="first recorded render frame to report")
    parser.add_argument("--last-frame", type=int, help="last recorded render frame to report")
    args = parser.parse_args(argv)
    if not (args.timeline or args.jfr_json or args.jfr):
        parser.error("supply --timeline, --jfr-json or --jfr")
    first, last = args.first_frame, args.last_frame
    if any(frame is not None and frame < 1 for frame in (first, last)) or (
            first is not None and last is not None and first > last):
        parser.error("frame bounds must be positive and ordered")
    try:
        events, source, reason = load_stages(args)
        lines = list(describe(events, first, last))
    except (DataError, OSError, UnicodeError, csv.Error, json.JSONDecodeError) as error:
        print(f"fence wait review: {error}", file=sys.stderr)
        return 1
    if reason:
        print(f"Using JFR Stage fallback: {reason}")
    print(f"Source: {source}")
    print(*lines, sep="\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
