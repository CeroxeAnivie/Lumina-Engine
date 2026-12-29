"""Read existing lighting timing exports; never start the game or a profiler."""

import argparse
import csv
import json
import math
import re
import statistics
import sys
from dataclasses import dataclass
from pathlib import Path


NS_PER_MS = 1_000_000
COMPOSITE = "resolve.compositeInclusive"
OPAQUE = ("resolve.inlineDraw", "resolve.witnessDraw")
LAYER = "resolve.layerDraw"
BARRIER = "resolve.layerBarrier"
DRAW_STAGES = {COMPOSITE, *OPAQUE, LAYER, BARRIER}
HEAVY_MODES = {"work", "audit", "diagnostic"}
HEAVY_LOG_MARKER = re.compile(r"\b(?:RESOLVE_WORK_V1|RESOLVE_AUDIT_ACTIVE)\b")


class DataError(ValueError):
    """The inputs do not establish a complete, aligned capture."""


def require(condition, message):
    if not condition:
        raise DataError(message)


def csv_rows(path, fields):
    with path.open(encoding="utf-8-sig", newline="") as file:
        reader = csv.DictReader(file, strict=True)
        header = reader.fieldnames or []
        require(set(fields.split()) <= set(header) and len(set(header)) == len(header),
                f"{path}: missing or duplicate columns (need {fields})")
        for row in reader:
            where = f"{path}:{reader.line_num}"
            require(None not in row and None not in row.values(), f"{where}: malformed CSV row")
            yield where, row


def integer(row, field, where, minimum=0):
    try:
        value = int(row[field])
    except ValueError as exc:
        raise DataError(f"{where}: invalid integer {field}={row[field]!r}") from exc
    require(value >= minimum, f"{where}: {field} must be >= {minimum}")
    return value


@dataclass(frozen=True)
class Identity:
    frame: int
    camera: int
    sequence: int

    @classmethod
    def read(cls, row, where, minimum):
        return cls(*(integer(row, field, where, minimum) for field in ("frame", "camera", "sequence")))


@dataclass(frozen=True)
class Frame:
    index: int
    identity: Identity
    start: int
    end: int
    pose: str

    @property
    def wall(self):
        return self.end - self.start


@dataclass(frozen=True)
class Draw:
    host_start: int
    host_end: int
    gl_start: int
    gl_end: int

    @property
    def duration(self):
        return self.gl_end - self.gl_start


@dataclass(frozen=True)
class Sample:
    frame: Frame
    composite: Draw
    opaque: Draw
    layer: Draw
    opaque_stage: str
    barrier: Draw | None

    @property
    def gl_gap(self):
        return self.gap_end.gl_start - self.opaque.gl_end

    @property
    def host_gap(self):
        return self.gap_end.host_start - self.opaque.host_end

    @property
    def gap_end(self):
        return self.barrier if self.barrier is not None else self.layer


@dataclass(frozen=True)
class Capture:
    root: Path
    scale: int | None
    ready: str | None
    session: tuple | None
    window: str
    samples: list[Sample]
    meta: dict

    @property
    def fingerprint(self):
        # A byte-for-byte copy of the same interval is not another run.
        a, b = self.samples[0].frame, self.samples[-1].frame
        return a.start, b.end, a.identity, b.identity


def read_frames(path):
    frames = {}
    cameras = set()
    windows = set()
    for where, row in csv_rows(path, "group window index frame camera sequence yaw_pitch start_ns end_ns ms missing"):
        windows.add((integer(row, "group", where), row["window"]))
        index = integer(row, "index", where)
        identity = Identity.read(row, where, 1)
        start, end = (integer(row, field, where) for field in ("start_ns", "end_ns"))
        require(not row["missing"].strip(), f"{where}: incomplete frame: {row['missing']}")
        require(index not in frames and identity.camera not in cameras,
                f"{where}: duplicate or ambiguous frame {index}/{identity}")
        require(end > start, f"{where}: invalid wall interval")
        try:
            reported = float(row["ms"])
            yaw, pitch = map(float, row["yaw_pitch"].split("/"))
        except ValueError as exc:
            raise DataError(f"{where}: invalid ms or yaw_pitch") from exc
        # StageTails prints four decimals in ms. Keep exact integer ns for stats.
        require(math.isfinite(yaw) and math.isfinite(pitch)
                and abs(reported - (end - start) / NS_PER_MS) <= 0.000050001,
                f"{where}: invalid pose or wall duration disagrees with timestamps")
        frames[index] = Frame(index, identity, start, end, row["yaw_pitch"])
        cameras.add(identity.camera)
    require(len(windows) == 1, f"{path}: need exactly one benchmark window")
    _, window = windows.pop()
    require(bool(window.strip()) and not window.startswith("runTick-return"),
            f"{path}: not a valid benchmark window")
    # The exporter orders rows by wall rank, not actual frame order.
    ordered = [frames[i] for i in sorted(frames)]
    for a, b in zip(ordered, ordered[1:]):
        require((b.index, b.identity.frame, b.identity.sequence, b.start)
                == (a.index + 1, a.identity.frame + 1, a.identity.sequence + 1, a.end)
                and b.identity.camera > a.identity.camera,
                f"{path}: discontinuity between indices {a.index} and {b.index} (frame/sequence/camera/wall)")
    return window, ordered


def read_costs(path, frames):
    by_index = {f.index: f for f in frames}
    costs = {f.index: {} for f in frames}
    for where, row in csv_rows(path, "index frame sequence stage ns"):
        i = integer(row, "index", where)
        frame, seq = (integer(row, field, where, 1) for field in ("frame", "sequence"))
        require(i in by_index and (frame, seq) == (by_index[i].identity.frame, by_index[i].identity.sequence),
                f"{where}: cost does not match frames.csv (index/frame/sequence)")
        stage = row["stage"]
        require(bool(stage.strip()) and stage not in costs[i], f"{where}: missing or duplicate stage {stage!r}")
        costs[i][stage] = integer(row, "ns", where)
    for f in frames:
        require(costs[f.index].get("wall") == f.wall, f"{path}: missing or mismatched wall at index {f.index}")
    return costs


def read_draws(path, frames):
    by_frame = {f.identity.frame: f for f in frames}
    draws = {f.index: {} for f in frames}
    ids = set()
    previous_start = -1
    for where, row in csv_rows(path, "frame camera sequence id stage start_ns end_ns gl_status gl_start gl_end"):
        identity = Identity.read(row, where, 0)
        event_id = integer(row, "id", where)
        start, end = (integer(row, field, where) for field in ("start_ns", "end_ns"))
        require(event_id not in ids and previous_start <= start <= end,
                f"{where}: duplicate event id or out-of-order/reversed host timestamps")
        ids.add(event_id)
        previous_start = start
        frame = by_frame.get(identity.frame)
        stage = row["stage"]
        if frame is None or stage not in DRAW_STAGES:
            continue  # Timeline includes warm-up, worker and non-draw events.
        require(identity == frame.identity, f"{where}: {stage} frame/camera/sequence mismatch")
        require(stage not in draws[frame.index], f"{where}: duplicate {stage} for one frame")
        require(row["gl_status"] == "complete", f"{where}: {stage} GL status {row['gl_status']!r}")
        gl_start, gl_end = (integer(row, field, where, 1) for field in ("gl_start", "gl_end"))
        require(gl_start <= gl_end and frame.start <= start <= end <= frame.end,
                f"{where}: invalid GL interval or draw outside its host frame")
        draws[frame.index][stage] = Draw(start, end, gl_start, gl_end)
    return draws


def make_sample(frame, costs, draws):
    label = f"index {frame.index}, frame {frame.identity.frame}"
    opaque = [stage for stage in OPAQUE if stage in draws or "GL/" + stage in costs]
    require(len(opaque) == 1, f"{label}: expected exactly one opaque draw (inline or witness)")
    expected = [COMPOSITE, *opaque, LAYER]
    if BARRIER in draws or "GL/" + BARRIER in costs:
        expected.append(BARRIER)
    for stage in expected:
        require(stage in draws and costs.get("GL/" + stage) == draws[stage].duration,
                f"{label}: {stage} GL duration missing or mismatched between costs and timeline")
    composite, a, b = (draws[s] for s in (COMPOSITE, *opaque, LAYER))
    require(composite.gl_start <= a.gl_start <= a.gl_end <= b.gl_start <= b.gl_end <= composite.gl_end,
            f"{label}: unexpected GL draw order or draw outside composite")
    require(composite.host_start <= a.host_start <= a.host_end <= b.host_start <= b.host_end <= composite.host_end,
            f"{label}: unexpected host draw order or draw outside composite")
    barrier = draws.get(BARRIER)
    if barrier is not None:
        require(a.gl_end <= barrier.gl_start <= barrier.gl_end <= b.gl_start
                and a.host_end <= barrier.host_start <= barrier.host_end <= b.host_start,
                f"{label}: layer barrier outside opaque-to-layer draw gap")
    return Sample(frame, composite, a, b, opaque[0], barrier)


def read_metadata(root):
    path = root / "meta.json"
    if not path.exists():
        return {}
    meta = json.loads(path.read_text(encoding="utf-8-sig"))
    require(isinstance(meta, dict), f"{path}: expected an object")
    return meta


def reject_heavy_capture(root, meta):
    reason = "heavy diagnostic capture; cannot report timings or A/B gains"
    for field in ("diagnostic", "resolveWork"):
        require(meta.get(field) is not True, f"{root / 'meta.json'}: {reason} ({field}=true)")
    mode = meta.get("mode")
    if isinstance(mode, str):
        require(mode.strip().lower() not in HEAVY_MODES, f"{root / 'meta.json'}: {reason} (mode={mode!r})")
    # Include the names used by the native trace launch script and offline examples.
    for name in ("budget.csv", "lighting-budget.csv"):
        path = root / name
        require(not path.exists(), f"{path}: {reason} (native lighting budget trace)")
    for name in ("game.log", "latest.log"):
        path = root / name
        if path.is_file():
            with path.open(encoding="utf-8-sig", errors="replace") as log:
                for number, line in enumerate(log, 1):
                    if match := HEAVY_LOG_MARKER.search(line):
                        raise DataError(f"{path}:{number}: {reason} ({match[0]})")


def read_meta(root, frames, meta):
    path = root / "meta.json"
    scale, ready = meta.get("scale"), meta.get("ready")
    require(scale is None or type(scale) is int and scale > 0, f"{path}: invalid scale")
    if ready is not None:
        require(isinstance(ready, str) and bool(ready.strip()), f"{path}: invalid capture conditions")
        advertised = re.search(r"\bscale=(\d+)\b", ready)
        require(advertised is None or int(advertised[1]) == scale, f"{path}: ready and scale disagree")
    for field in ("start", "end"):
        if field not in meta:
            continue
        require(isinstance(meta[field], str), f"{path}: invalid {field} marker")
        marker = meta[field]
        require(marker.startswith(f"CAPTURE_{field.upper()} "), f"{path}: invalid {field} marker")
        values = {key: int(value) for key, value in re.findall(r"\b(\w+)=(-?\d+)(?=\s|$)", marker)}
        expected = ({"seq": frames[0].identity.sequence - 1} if field == "start" else {
            "seq": frames[-1].identity.sequence, "n": len(frames),
            "duration": frames[-1].end - frames[0].start, "invalid": 0, "moved": 0,
        })
        for key, value in expected.items():
            require(values.get(key) == value, f"{path}: {field} {key} missing or disagrees with the valid window")
    session = meta.get("pid"), meta.get("attachAt")
    require(all(value is None or type(value) in (int, float) and math.isfinite(value) and value > 0
                for value in session), f"{path}: invalid session identity")
    return scale, ready, session if None not in session else None


def load_capture(root, *, strict=False):
    meta = read_metadata(root)
    reject_heavy_capture(root, meta)
    tails = root / "tails"
    window, frames = read_frames(tails / "frames.csv")
    scale, ready, session = read_meta(root, frames, meta)
    summary = tails / "summary.txt"
    if strict or summary.is_file():
        lines = [line for line in summary.read_text(encoding="utf-8-sig").splitlines()
                 if "JFR loss events / skipped tick gaps:" in line]
        require((not strict and not lines) or len(lines) == 1 and
                re.fullmatch(r"JFR loss events / skipped tick gaps: 0(?:;.*)?", lines[0].strip()),
                f"{summary}: missing or ambiguous JFR loss summary, JFR data loss or skipped ticks")
    costs = read_costs(root / "costs.csv", frames)
    draws = read_draws(tails / "timeline.csv", frames)
    samples = [make_sample(f, costs[f.index], draws[f.index]) for f in frames]
    require(len({s.barrier is None for s in samples}) == 1,
            f"{root}: partial layer barrier timing; cannot mix gap endpoints")
    return Capture(root, scale, ready, session, window, samples, meta)


def strict_evidence(run, input_id):
    """Check the fixed-camera export. A set of pose values does not prove a motion replay."""
    m = run.meta
    where = run.root / "meta.json"
    require(m.get("mode") == "timing" and m.get("diagnostic") is False and m.get("resolveWork", False) is False,
            f"{where}: require explicit non-diagnostic timing metadata")
    require(m.get("reviewComplete") is True, f"{where}: incomplete capture or post-run verification")
    require(m.get("input_id") == input_id, f"{where}: input_id differs from --matched-input")
    require(isinstance(m.get("trial"), str) and m["trial"].strip(), f"{where}: missing trial")
    for field in ("artifact_id", "native"):
        require(isinstance(m.get(field), str) and re.fullmatch(r"[0-9a-fA-F]{64}", m[field]),
                f"{where}: require {field} SHA-256")
    require(run.session and type(m["pid"]) is int and type(m.get("coveredUntil")) in (int, float)
            and math.isfinite(m["coveredUntil"]) and type(m.get("vtuneExit")) is int and m["vtuneExit"] == 0,
            f"{where}: missing or invalid PID, attachAt, coveredUntil or vtuneExit")
    probe = m.get("probe")
    require(isinstance(probe, dict) and all(type(probe.get(k)) is int and probe[k] > 0
            for k in ("luminaengine.Stage", "luminaengine.GlStage", "jdk.ExecutionSample")),
            f"{where}: missing JFR probe evidence")
    markers = {}
    for name in ("ready", "start", "end"):
        marker = m.get(name, "")
        require(isinstance(marker, str) and marker.startswith(f"CAPTURE_{name.upper()} "), f"{where}: missing {name}")
        fields = re.findall(r"(?:^|\s)(\w+)=(\S+)", marker)
        require(len(fields) == len(dict(fields)), f"{where}: duplicate {name} metadata")
        markers[name] = dict(fields)
    ready, start, end = (markers[k] for k in ("ready", "start", "end"))
    require(re.match(r"CAPTURE_READY [1-9]\d*x[1-9]\d* ", run.ready) and ready.get("fg") == "false"
            and ready.get("scale") == str(run.scale) and run.window == "fixed", f"{where}: invalid fixed ready conditions")
    sections = ready.get("sections", "")
    require(re.fullmatch(r"[1-9]\d*", sections) and end.get("sections") == f"{sections}:{sections}",
            f"{where}: unstable scene section count")
    for key, size in (("pos", 3), ("rot", 2)):
        values = tuple(map(float, ready.get(key, "").split(",")))
        require(len(values) == size and all(map(math.isfinite, values)) and end.get(key) == ready[key],
                f"{where}: invalid or mismatched {key}")
        if key == "rot":
            require(all(tuple(map(float, s.frame.pose.split("/"))) == values for s in run.samples),
                    f"{where}: changing camera pose in fixed window")
    first, last = int(start.get("ms", "0")), int(end.get("ms", "0"))
    require(m["attachAt"] * 1000 <= first < last <= m["coveredUntil"] * 1000,
            f"{where}: profiler does not cover the complete window")
    return m["trial"], m["artifact_id"].lower(), m["native"].lower()


def validate_experiment(pairs, args):
    arms, scenes, spans, fingerprints = [set(), set()], set(), [], set()
    per_scale = {1: [], 3: []}
    for index, (a, b) in enumerate(pairs):
        require(a.scale == b.scale and a.scale in per_scale, "--accept requires same-scale 1x and 1/3 pairs")
        for arm, run in enumerate((a, b)):
            arms[arm].add(strict_evidence(run, args.matched_input))
            scenes.add(re.sub(r"\bscale=\d+\b", "scale=*", run.ready))
            require(run.fingerprint not in fingerprints, f"{run.root}: a capture/run was reused")
            fingerprints.add(run.fingerprint)
            spans.append((run.meta["attachAt"], run.meta["coveredUntil"]))
            per_scale[run.scale].append((run.meta["attachAt"], index, arm))
    require(len(scenes) == 1, "ready conditions differ between runs or scales")
    require(all(len(arm) == 1 for arm in arms), "mixed trial or artifact within an arm")
    require(next(iter(arms[0]))[1] != next(iter(arms[1]))[1], "A and B have identical effective artifact_id")
    spans.sort()
    require(all(a[1] < b[0] for a, b in zip(spans, spans[1:])), "overlapping or reused profiler sessions")
    for scale, entries in per_scale.items():
        require(len(entries) >= 2 * args.min_pairs, f"scale {scale}: need at least {args.min_pairs} independent pairs")
        entries.sort()
        require(all(x[1] == y[1] for x, y in zip(entries[::2], entries[1::2])),
                f"scale {scale}: pairs must be chronological neighbours, not re-paired after measurement")
        require({entry[2] for entry in entries[::2]} == {0, 1}, f"scale {scale}: need both AB and BA orders")


def nearest_rank(ordered, percent):
    return ordered[(len(ordered) * percent + 99) // 100 - 1]


@dataclass(frozen=True)
class Stats:
    n: int
    p50: int
    p95: int
    p99: int
    mean: float
    maximum: int
    long: int

    @property
    def long_pct(self):
        return self.long * 100 / self.n


def stats(values, long_ms):
    ordered = sorted(values)
    return Stats(len(ordered), *(nearest_rank(ordered, p) for p in (50, 95, 99)),
                 statistics.mean(ordered), ordered[-1], sum(x >= long_ms * NS_PER_MS for x in ordered))


def correlation(values, wall, offset):
    # offset = stage frame relative to wall frame. Never align by row/rank.
    if offset < 0:
        values, wall = values[:offset], wall[-offset:]
    elif offset > 0:
        values, wall = values[offset:], wall[:-offset]
    r = None
    if len(values) >= 2 and min(values) != max(values) and min(wall) != max(wall):
        r = statistics.correlation(values, wall)
    return len(values), r


def print_stats(label, summary):
    timings = " ".join(f"{name}={getattr(summary, attr) / NS_PER_MS:.4f}" for name, attr in (
        ("P50", "p50"), ("P95", "p95"), ("P99", "p99"), ("mean", "mean"), ("max", "maximum")))
    print(f"  {label}: n={summary.n} {timings} ms; long={summary.long}/{summary.n} ({summary.long_pct:.2f}%)")


def wall_stats(capture, long_ms):
    return stats((s.frame.wall for s in capture.samples), long_ms)


def gap_groups(samples, cuts_ms):
    cuts = [0, *(cut * NS_PER_MS for cut in cuts_ms), math.inf]
    for lo, hi in zip(cuts, cuts[1:]):
        yield f"[{lo / NS_PER_MS:g}, {hi / NS_PER_MS:g})", [s for s in samples if lo <= s.gl_gap < hi]


def print_diagnostics(capture, args):
    samples = capture.samples
    print(f"\n{capture.root} | scale={capture.scale or 'unknown'} | window={capture.window} | "
          f"validated {len(samples)} frames; sequence {samples[0].frame.identity.sequence}.."
          f"{samples[-1].frame.identity.sequence}")
    print_stats("wall", wall_stats(capture, args.long_frame_ms))
    wall = [s.frame.wall for s in samples]
    print("  Pearson vs wall(t), stage from t-1 / t / t+1; NA = constant or too few observations:")
    gaps = sorted(s.gl_gap for s in samples)
    for label, values in (("GL composite", [s.composite.duration for s in samples]),
                          ("GL inter-draw gap", [s.gl_gap for s in samples])):
        results = [correlation(values, wall, k) for k in (-1, 0, 1)]
        print(f"    {label}: " + " / ".join(("NA" if r is None else f"{r:+.4f}") + f" (n={n})" for n, r in results))
    endpoint = BARRIER if samples[0].barrier is not None else f"{LAYER} ({BARRIER} not recorded)"
    print(f"  Draw gap: {endpoint} start minus opaque draw end; opaque paths: "
          f"{', '.join(sorted({s.opaque_stage for s in samples}))}")
    print(f"    Overall GL gap P50/P95 = {nearest_rank(gaps, 50) / NS_PER_MS:.4f}/"
          f"{nearest_rank(gaps, 95) / NS_PER_MS:.4f} ms")
    print("    GL gap bucket (ms)         n   gap mean/P50/P95   host gap P50   opaque/layer/composite P50   wall mean/P50/P95 (ms)")
    for bucket, group in gap_groups(samples, args.gap_cuts_ms):
        if not group:
            print(f"    {bucket:<23} {0:>4}")
            continue

        def q(value, p=50):
            return f"{nearest_rank(sorted(value(s) for s in group), p) / NS_PER_MS:.4f}"

        gap_mean = statistics.mean(s.gl_gap for s in group) / NS_PER_MS
        wall_mean = statistics.mean(s.frame.wall for s in group) / NS_PER_MS
        print(f"    {bucket:<23} {len(group):>4}   {gap_mean:.4f}/{q(lambda s: s.gl_gap)}/{q(lambda s: s.gl_gap, 95)}"
              f"     {q(lambda s: s.host_gap)}         {q(lambda s: s.opaque.duration)}/"
              f"{q(lambda s: s.layer.duration)}/{q(lambda s: s.composite.duration)}"
              f"             {wall_mean:.4f}/{q(lambda s: s.frame.wall)}/{q(lambda s: s.frame.wall, 95)}")


def conditions(capture):
    return capture.window, capture.ready, frozenset(s.frame.pose for s in capture.samples)


def pair_metrics(a, b, scale, args):
    cut_ms = (a.p95 - b.p95) / NS_PER_MS
    cut_pct = (a.p95 - b.p95) * 100 / a.p95
    p99_worse_ms = (b.p99 - a.p99) / NS_PER_MS
    long_worse_pp = b.long_pct - a.long_pct
    failures = []
    if min(a.n, b.n) < args.min_frames:
        failures.append(f"need at least {args.min_frames} frames per run")
    if scale == 1 and (cut_ms < 0 or b.p50 > a.p50 or b.mean > a.mean):
        failures.append("1x P50, P95 and mean must not regress")
    if scale != 1 and cut_pct < args.p95_pct:
        failures.append(f"P95 improvement below {args.p95_pct:g}%")
    if scale == 3 and cut_ms < args.third_p95_ms:
        failures.append(f"1/3 P95 improvement below {args.third_p95_ms:g} ms")
    if scale != 1 and (b.p50 >= a.p50 or b.mean >= a.mean):
        failures.append("P50 and mean must both improve")
    if p99_worse_ms > args.p99_regression_ms:
        failures.append(f"P99 worsened by more than {args.p99_regression_ms:g} ms")
    if long_worse_pp > args.long_rate_regression_pp + 1e-12:
        failures.append(f"long-frame rate rose by more than {args.long_rate_regression_pp:g} pp")
    return cut_ms, cut_pct, p99_worse_ms, long_worse_pp, failures


def median_ci(ordered):
    """Exact, distribution-free two-sided interval, using independent pairs as units."""
    n = len(ordered)
    tail = 0
    bounds = None
    for k in range(n // 2):
        tail += math.comb(n, k)
        if 40 * tail > 2**n:  # 2 * P(Bin(n, 0.5) <= k) > .05
            break
        bounds = ordered[k], ordered[-k - 1]
    return bounds


def print_spread(label, values):
    ordered = sorted(values)
    sd = f"{statistics.stdev(ordered):.4f}" if len(ordered) > 1 else "NA"
    ci = median_ci(ordered)
    interval = f"[{ci[0]:+.4f}, {ci[1]:+.4f}]" if ci else "NA (too few independent pairs)"
    print(f"  {label}: median={statistics.median(ordered):+.4f} sample SD={sd} "
          f"range=[{ordered[0]:+.4f}, {ordered[-1]:+.4f}] median 95% CI={interval}")


def noisy_metrics(group):
    # Conservative empirical guard, not a hypothesis test: do not retain a
    # change if its smallest observed gain is within ordinary A-run variation.
    noisy = []
    for label, attr in (("P50", "p50"), ("P95", "p95"), ("mean", "mean")):
        baselines = [getattr(a, attr) for _, a, *_ in group]
        noise = max(baselines) - min(baselines)
        gain = min(getattr(a, attr) - getattr(b, attr) for _, a, b, *_ in group)
        if gain <= noise:
            noisy.append(f"{label} min gain {gain / NS_PER_MS:.4f} ms <= A-run range {noise / NS_PER_MS:.4f} ms")
    return noisy


def report_pairs(pairs, args):
    groups = {}
    identities = [(run.root, run.fingerprint, run.session) for pair in pairs for run in pair]
    reused = set()
    for column in zip(*identities):
        seen = set()
        for identity in column:
            if identity is not None and identity in seen:
                reused.add(identity)
            seen.add(identity)
    all_pairs_matched = True
    for baseline, candidate in pairs:
        print(f"\nA/B: {baseline.root} -> {candidate.root} (scales {baseline.scale} -> {candidate.scale})")
        a, b = (wall_stats(capture, args.long_frame_ms) for capture in (baseline, candidate))
        print_stats("A", a)
        print_stats("B", b)
        cut_ms, cut_pct, p99, long, failures = pair_metrics(a, b, baseline.scale, args)
        print(f"  A-B: P50={(a.p50 - b.p50) / NS_PER_MS:+.4f} ms; P95={cut_ms:+.4f} ms ({cut_pct:+.2f}%); "
              f"mean={(a.mean - b.mean) / NS_PER_MS:+.4f} ms. B-A: P99={p99:+.4f} ms; long rate={long:+.2f} pp")
        mismatch = None
        if any(identity in reused for run in (baseline, candidate)
               for identity in (run.root, run.fingerprint, run.session)):
            mismatch = "a capture/run was reused"
        elif baseline.scale is None or baseline.scale != candidate.scale:
            mismatch = "unknown or different scales"
        elif not args.matched_input:
            mismatch = "no --matched-input confirmation"
        elif not baseline.ready or not candidate.ready or conditions(baseline) != conditions(candidate):
            mismatch = "missing or unequal ready/window/frame-pose evidence"
        if mismatch:
            print(f"  DESCRIPTIVE ONLY: {mismatch}")
            all_pairs_matched = False
            continue
        groups.setdefault(baseline.scale, []).append((conditions(baseline), a, b, cut_ms, cut_pct, p99, long, failures))
        print("  Pair thresholds: " + ("; ".join(failures) if failures else "met (not a multi-run verdict)"))
    for scale, group in sorted(groups.items()):
        print(f"\nSame scale (denominator {scale}), matched input={args.matched_input!r}, independent A/B pairs={len(group)}:")
        if len({item[0] for item in group}) != 1:
            print("  NOT ESTABLISHED: pair conditions differ between rounds; not pooling them")
            all_pairs_matched = False
            continue
        for label, values in (
            ("baseline P95 (ms)", [a.p95 / NS_PER_MS for _, a, *_ in group]),
            ("P50 A-B (ms)", [(a.p50 - b.p50) / NS_PER_MS for _, a, b, *_ in group]),
            ("P95 A-B (ms)", [item[3] for item in group]), ("P95 A-B (%)", [item[4] for item in group]),
            ("mean A-B (ms)", [(a.mean - b.mean) / NS_PER_MS for _, a, b, *_ in group]),
            ("P99 B-A (ms)", [item[5] for item in group]), ("long rate B-A (pp)", [item[6] for item in group]),
        ):
            print_spread(label, values)
        if len(group) < args.min_pairs:
            print(f"  NOT ESTABLISHED: need at least {args.min_pairs} independent matched pairs")
            all_pairs_matched = False
        elif any(item[-1] for item in group):
            print("  NOT MET: at least one matched pair missed the thresholds")
            all_pairs_matched = False
        elif scale != 1 and (noise := noisy_metrics(group)):
            print("  NOT ESTABLISHED: gains do not clear the observed baseline spread: " + "; ".join(noise))
            all_pairs_matched = False
        else:
            print("  OFFLINE TIMING THRESHOLDS MET in every matched pair (not visual/release acceptance)")
    if not {1, 3}.issubset(groups):
        print("Scale-specific results only: complete review requires both 1x non-regression and 1/3 improvement.")
    return all_pairs_matched


def nonnegative(text):
    value = float(text)
    if not math.isfinite(value) or value < 0:
        raise argparse.ArgumentTypeError("expected a finite nonnegative number")
    return value


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, epilog=(
        "A/B requires meta.json scale and matching ready/window/frame poses. --matched-input attests the same "
        "replay/settings/hardware and capture/presentation mode (including desktop/visibility), with separately run "
        "A/B pairs with the same A and B builds across rounds. Heavy diagnostic captures cannot be used for timing. "
        "Exit 1: requested A/B gate "
        "not established or not met; exit 2: invalid inputs. No files are written."))
    parser.add_argument("capture", nargs="*", type=Path, help="capture directory containing costs.csv and tails/")
    parser.add_argument("--pair", nargs=2, metavar=("BASELINE", "CANDIDATE"), type=Path, action="append", default=[])
    parser.add_argument("--accept", action="store_true", help="strict two-scale fixed-camera timing gate; without it --pair is diagnostic only")
    parser.add_argument("--matched-input", help="verified input/settings identifier shared by all --pair entries")
    parser.add_argument("--long-frame-ms", type=nonnegative, default=33.333,
                        help="wall threshold (inclusive), default: 33.333 ms")
    parser.add_argument("--p95-pct", type=nonnegative, default=10, help="minimum P95 improvement, default: 10%%")
    parser.add_argument("--third-p95-ms", type=nonnegative, default=3, help="also require this 1/3 P95 gain, default: 3 ms")
    parser.add_argument("--p99-regression-ms", type=nonnegative, help="allowed P99 increase, default: 0.5 ms (0 for --accept)")
    parser.add_argument("--long-rate-regression-pp", type=nonnegative,
                        help="allowed long-frame rate increase, default: 1 percentage point (0 for --accept)")
    parser.add_argument("--min-pairs", type=int, default=3, help="required independent pairs per scale, at least 3")
    parser.add_argument("--min-frames", type=int, default=100, help="minimum frames per A/B run, default: 100")
    parser.add_argument("--gap-cuts-ms", nargs=3, type=nonnegative, default=(0.1, 1, 2),
                        metavar=("LOW", "MID", "HIGH"), help="GL gap bucket boundaries in ms, default: 0.1 1 2")
    args = parser.parse_args(argv)
    if args.p99_regression_ms is None:
        args.p99_regression_ms = 0 if args.accept else 0.5
    if args.long_rate_regression_pp is None:
        args.long_rate_regression_pp = 0 if args.accept else 1
    if not args.capture and not args.pair:
        parser.error("supply at least one capture directory or --pair")
    if not (0 < args.long_frame_ms and 0 < args.p95_pct <= 100 and args.long_rate_regression_pp <= 100
            and args.min_pairs >= 3 and args.min_frames >= 1
            and 0 < args.gap_cuts_ms[0] < args.gap_cuts_ms[1] < args.gap_cuts_ms[2]):
        parser.error("invalid thresholds, minimum sample sizes or unordered/nonpositive gap boundaries")
    if args.matched_input is not None and not args.matched_input.strip():
        parser.error("--matched-input requires a nonblank identifier")
    cache = {}

    def get_capture(path):
        root = path.resolve()
        if root not in cache:
            cache[root] = load_capture(root, strict=args.accept)
        return cache[root]

    try:
        if args.accept:
            require(args.pair and not args.capture and args.matched_input, "--accept requires --pair and --matched-input only")
            require(args.p95_pct >= 10 and args.third_p95_ms >= 3 and args.min_frames >= 100
                    and args.long_frame_ms == 33.333 and args.p99_regression_ms == args.long_rate_regression_pp == 0,
                    "--accept cannot weaken the timing thresholds")
        for path in args.capture:
            get_capture(path)
        pairs = [(get_capture(a), get_capture(b)) for a, b in args.pair]
        if args.accept:
            validate_experiment(pairs, args)
    except (OSError, ValueError, csv.Error) as exc:
        print(f"Invalid capture: {exc}", file=sys.stderr)
        return 2
    print(f"Nearest-rank percentiles; long = wall >= {args.long_frame_ms:g} ms. "
          "GL intervals can include waits; correlation is not causation. Do not sum overlapping lanes or parent/child stages.")
    for capture in cache.values():
        print_diagnostics(capture, args)
    if pairs:
        if not args.accept:
            print("Diagnostic pairs only: not whole-experiment acceptance; use --accept for the strict timing gate.")
        passed = report_pairs(pairs, args)
        if args.accept and passed:
            print("STRICT TIMING GATE MET: 1x non-regression and 1/3 gain; visual and release checks remain separate.")
        return 0 if passed else 1
    print("\nDiagnostic only: no matched A/B pairs requested.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
