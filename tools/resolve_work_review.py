"""Validate existing resolve-work captures; never start a capture or measure time.

Examples:
    python tools/resolve_work_review.py --log latest.log --native budget.csv
    python tools/resolve_work_review.py --strict --native budget.csv --log latest.log --expected-gl-frames 3 --expected-mask 9 --require-flux
    python tools/resolve_work_review.py --native budget-1x.csv --grid 2560x1494
"""

import argparse
import csv
import re
import sys
from dataclasses import dataclass
from math import prod
from pathlib import Path


MARKER = "RESOLVE_WORK_V1"
TRIALS = {8: "audit baseline", 9: "signals", 10: "layers", 12: "background", 15: "combined"}
LOG_FIELDS = "mask camera sequence generation revision attributes display grid counts".split()
SLOTS = (
    "grid_fragments certified_quads invalid_identity_quads mixed_owner_quads "
    "direct_invalid_taps direct_contour_taps indirect_invalid_taps reflection_invalid_taps"
).split() + [f"certified_mask_{i}" for i in range(8)] + (
    "opaque_receivers opaque_background_eligible shared_sheet_resolves strict_resolves "
    "layer_entries raster_fallback_pixels compositor_visits shaded_layers layer_zero_open layer_nonzero_open "
    "direct_tap_reads matched_taps indirect_tap_reads reflection_tap_reads identity_votes surface_checks "
    "raster_witness_checks witness_layer_visits empty_match_loop_skips plane_texture_reads plane_cache_hits "
    "same_quad_resolves background_prefix_visits layer_background_reads_skipped"
).split() + [f"consumer_mask_{i}" for i in range(8)] + (
    "layer_contribution_early_exits fallback_visits coplanar_losers zero_alpha_skips "
    "reject_quad_or_depth reject_footprint reject_motion_or_gap reject_screen_depth reject_packet_or_axis "
    "reject_extent reject_plane_depth reject_normal reject_residual raster_rectangle_visits"
).split()
BINS = [f"bin{i}" for i in range(1, 17)]
BUDGET = (
    "sequence base_cells capacity optional_quota sites_per_job candidates admitted cutoff cutoff_candidates "
    "cutoff_admitted base_only weighted_site_upper_bound coverage_admitted optional_sun_probe_cap"
).split() + BINS
RASTER = "raster_primary_skipped primary_queried rejected_owner".split()
FLUX = (
    "flux_launched flux_projected flux_guide_deposits flux_same_bin_followers flux_exact_checks "
    "flux_exact_deposits flux_miss_skipped flux_primary_queries flux_positive"
).split()
NATIVE_FIELDS = BUDGET + RASTER + FLUX


class DataError(ValueError):
    """A capture is missing data or contradicts its producer's accounting."""


def require(condition, where, message):
    if not condition:
        raise DataError(f"{where}: {message}")


def uint(text, where, field, maximum):
    # Bound before conversion as well, including on Python versions with no integer digit limit.
    require(len(text) <= len(str(maximum)) and re.fullmatch(r"[0-9]+", text),
            where, f"{field} is not a valid unsigned integer: {text!r}")
    value = int(text)
    require(value <= maximum, where, f"{field} exceeds {maximum}")
    return value


def extent(text, where, field):
    dimensions = text.split("x")
    require(len(dimensions) == 2, where, f"{field} must be WIDTHxHEIGHT")
    result = tuple(uint(part, where, field, 2**31 - 1) for part in dimensions)
    require(all(result), where, f"{field} dimensions must be positive")
    return result


@dataclass(frozen=True)
class GlFrame:
    where: str
    keys: dict
    display: tuple
    grid: tuple
    counts: tuple


def validate_gl(frame):
    where, v = frame.where, frame.counts
    mask = frame.keys["mask"]
    require(v[0] == prod(frame.grid), where, "producer draw count does not match grid area")
    require(sum(v[1:4]) <= v[0] and sum(v[8:16]) == v[1], where,
            "producer certification counts or signal-mask histogram disagree")
    require(sum(v[1:4]) + sum(v[52:61]) == v[0] and v[61] <= 36 * v[0], where,
            "producer rejection accounting does not cover grid")
    require(all(v[4 + channel] <= 4 * (v[0] - sum(v[8 + mask] for mask in range(8) if mask & bit))
                for channel, bit in enumerate((1, 1, 2, 4))), where,
            "producer tap rejections exceed the cells without that signal's certificate")
    require(v[16] <= prod(frame.display) and v[20] <= prod(frame.display), where,
            "opaque receivers or layer entries exceed display area")
    require(v[17] <= min(v[16], v[38]) and v[38] <= 4 * v[16], where,
            "opaque background proof counts disagree")
    require(v[21] <= v[20] and v[24] + v[25] <= min(v[20], v[23]), where,
            "layer fallback or composited pixel counts disagree")
    require(v[22] <= 96 * (v[20] - v[21]) + v[21] and v[23] + v[50] + v[51] <= v[22]
            and v[49] <= 96 * v[21] and v[48] <= min(v[20] - v[21], v[24] + v[25]), where,
            "layer visits, skips, shading, or contribution exits disagree")
    require(v[18] + v[19] <= v[16] + v[23] - (v[17] if mask & 4 else 0)
            and sum(v[40:48]) == v[18], where,
            "consumer resolve counts or signal-mask histogram disagree")
    require(all(v[i] <= v[27] for i in (26, 28, 29)) and v[34] <= v[23], where,
            "tap reads or empty-match skips exceed their source counts")
    require(v[30] <= v[19] and v[37] <= v[23], where,
            "identity votes or same-quad resolves exceed their source counts")
    if not mask & 1:
        require(not any(v[40:47]), where, "partial signal masks consumed without signals trial")
    if not mask & 2:
        require(not (v[36] or v[37]), where, "plane reuse recorded without layers trial")
    if mask & 4:
        require(max(v[17], v[24]) <= v[39] <= v[24] + v[25], where,
                "layer background skips do not cover the opaque proofs or zero-open results")
    else:
        require(v[39] == 0, where, "layer background reads skipped without background trial")
    require(not any(v[len(SLOTS):]), where, "nonzero reserved RESOLVE_WORK_V1 counter")


def read_game_log(path):
    result = {}
    with path.open(encoding="utf-8-sig") as stream:
        for line_no, line in enumerate(stream, 1):
            if not re.search(rf"\b{MARKER}\b", line):
                continue
            where = f"{path}:{line_no}"
            message = re.split(rf"\b{MARKER}\b", line, maxsplit=1)[1]
            fields = {}
            for token in message.split():
                key, _, value = token.partition("=")
                require(key in LOG_FIELDS and key not in fields and value, where,
                        f"unknown, duplicate or empty log field: {token!r}")
                fields[key] = value
            missing = set(LOG_FIELDS) - fields.keys()
            require(not missing, where, f"missing log fields: {', '.join(sorted(missing))}")
            keys = {key: uint(fields[key], where, key, 2**63 - 1) for key in LOG_FIELDS[:6]}
            sequence = keys["sequence"]
            require(sequence not in result, where, f"duplicate GL sequence {sequence}")
            require(keys["mask"] in TRIALS, where, "invalid audited trial mask")
            if result:
                require(keys["mask"] == next(iter(result.values())).keys["mask"], where,
                        "mixed GL trial masks in one capture")
            display = extent(fields["display"], where, "display")
            grid = extent(fields["grid"], where, "grid")
            require(grid != display and all(g <= d for g, d in zip(grid, display)), where,
                    "GL resolve-work requires a reduced grid (1x does not emit this record)")
            values = fields["counts"].split(",")
            require(len(values) == 64, where, f"expected 64 counters, found {len(values)}")
            frame = GlFrame(where, keys, display, grid, tuple(
                uint(value, where, f"slot {i}", 256 * (2**32 - 1)) for i, value in enumerate(values)))
            validate_gl(frame)
            result[sequence] = frame
    require(result, path, f"no {MARKER} records; for 1x omit --log and use --native")
    return result


def validate_native(row, where, require_flux, require_raster_primary, dense_primary):
    base = row["base_cells"]
    bins = [row[key] for key in BINS]
    candidates, admitted, cutoff = (row[key] for key in ("candidates", "admitted", "cutoff"))
    capacity = row["capacity"]
    require(0 < base and sum(bins) == candidates <= base, where,
            "native priority histogram or candidate count disagrees with base_cells")
    require(row["optional_quota"] <= capacity and (not capacity or row["sites_per_job"] > 0),
            where, "native direct plan capacity, optional quota or sites per job disagree")
    require(admitted == min(capacity, candidates) and row["base_only"] == candidates - admitted
            and row["weighted_site_upper_bound"] == 4 * admitted * row["sites_per_job"]
            and row["coverage_admitted"] == min(admitted, sum(bins[-2:])), where,
            "native admission, coverage, base-only, or weighted site counts disagree")
    if candidates:
        # The shader walks nonempty bins from high to low until capacity is met.
        remaining = admitted
        for index in range(15, -1, -1):
            if not bins[index]:
                continue
            tied = min(remaining, bins[index])
            remaining -= tied
            if not remaining:
                break
        require((cutoff, row["cutoff_candidates"], row["cutoff_admitted"]) == (index + 1, bins[index], tied),
                where, "native priority cutoff disagrees with admission histogram")
    else:
        require(cutoff in (0, 1) and row["cutoff_candidates"] == row["cutoff_admitted"] == 0,
                where, "native cutoff reports work without candidates")

    for group, needed in ((RASTER, require_raster_primary or dense_primary), (FLUX, require_flux)):
        present = sum(row[key] is not None for key in group)
        require(present in (0, len(group)), where, f"partially missing native counter group {group[0]}")
        require(present or not needed, where, f"missing required native counter group {group[0]}")
    if row[RASTER[0]] is not None:
        skipped, queried, rejected = (row[key] for key in RASTER)
        require(rejected <= queried and skipped + queried <= base, where,
                "raster primary counts exceed queried lanes or native grid area")
        if dense_primary:
            require(skipped + queried == base, where, "dense raster primary counts do not cover the grid")
    if row[FLUX[0]] is not None:
        launched, projected, deposits, followers, exact, exact_deposits, skipped, queried, positive = (
            row[key] for key in FLUX)
        require(launched > 0 and projected <= launched and followers <= deposits and exact_deposits <= exact, where,
                "directional flux projection or deposit counts disagree")
        # Projection precedes both deposit paths. Analytic straight and planar
        # lighting can still yield positive radiance without any projected ray.
        require(projected or not (deposits or exact), where,
                "directional deposits or exact checks without a projected ray")
        require(skipped + queried == base and positive <= queried, where,
                "directional flux resolve query, miss skip or positive counts disagree with native grid")


def read_native_budget(path, *, require_flux=False, require_raster_primary=False, dense_primary=False):
    result = {}
    footer = None
    with path.open(encoding="utf-8-sig", newline="") as stream:
        rows = csv.reader(stream, strict=True)
        header = next(rows, [])
        require(len(header) == len(NATIVE_FIELDS) and set(header) == set(NATIVE_FIELDS), path,
                "missing, duplicate or unexpected native CSV columns")
        for cells in rows:
            where = f"{path}:{rows.line_num}"
            require(footer is None, where, "unexpected content after native trace footer")
            if len(cells) == 1 and cells[0].startswith("#"):
                match = re.fullmatch(r"# submitted=([0-9]+) skipped=([0-9]+) pending=([0-9]+)", cells[0])
                require(match, where, "malformed native trace footer")
                footer = tuple(uint(value, where, key, 2**32 - 1)
                               for value, key in zip(match.groups(), ("submitted", "skipped", "pending")))
                continue
            require(len(cells) == len(header), where, "malformed or truncated native CSV row")
            row = {key: (None if not text and key not in BUDGET else
                         uint(text, where, key, 2**(64 if key == "sequence" else 32) - 1))
                   for key, text in zip(header, cells)}
            sequence = row["sequence"]
            require(sequence not in result, where, f"duplicate native sequence {sequence}")
            validate_native(row, where, require_flux, require_raster_primary, dense_primary)
            result[sequence] = row
    require(result, path, "no native budget records")
    if footer is not None:
        submitted, skipped, pending = footer
        require(pending == 0 and skipped == 0 and submitted == len(result), path,
                f"incomplete native trace: {len(result)} records, submitted={submitted}, "
                f"skipped={skipped}, pending={pending}")
    return result, footer is not None


def validate_window(gl, native, footer, args):
    if args.expected_mask is not None:
        for frame in gl.values():
            require(frame.keys["mask"] == args.expected_mask, frame.where,
                    f"expected mask {args.expected_mask}, found {frame.keys['mask']}")
    if not args.strict:
        return
    require(footer, args.native, "strict review requires a complete native trace footer")
    # Native staging slots can drain out of order. Java emits on the render
    # thread, in order, for a shorter interval inside the native capture.
    require(max(native) - min(native) + 1 == len(native), args.native, "non-contiguous native sequences")
    require(len(native) <= 128, args.native, "native capture exceeds the 128-frame limit")
    require(len({row['base_cells'] for row in native.values()}) == 1, args.native, "native grid area changed")
    if gl:
        require(all(b == a + 1 for a, b in zip(gl, list(gl)[1:])), args.log,
                "non-contiguous or reordered GL sequences")
        require(len({(f.grid, f.display) for f in gl.values()}) == 1, args.log, "GL grid or display changed")
    # A regional pass may legitimately touch no cells in one frame. An entire
    # window of zeros cannot prove the requested producer actually ran.
    if args.require_raster_primary:
        require(any(native[s]['raster_primary_skipped'] or native[s]['primary_queried'] for s in gl or native),
                args.native, "no raster primary work observed in the reviewed window")


def align(gl, native, expected_grid=None):
    if expected_grid is not None:
        for frame in gl.values():
            require(frame.grid == expected_grid, frame.where, f"grid does not match {expected_grid}")
    if native is not None:
        for sequence in sorted(gl.keys() - native.keys()):
            raise DataError(f"{gl[sequence].where}: missing native sequence {sequence}")
        for sequence in gl if gl else native:
            row = native[sequence]
            grid = gl[sequence].grid if gl else expected_grid
            if grid is not None:
                require(row["base_cells"] == prod(grid), f"native sequence {sequence}",
                        f"base_cells={row['base_cells']} does not match grid {grid[0]}x{grid[1]}")
    return sorted(gl if gl else native)


def ratio(numerator, denominator, unit):
    return (f"{numerator}/{denominator} {unit} ({100 * numerator / denominator:.2f}%)" if denominator
            else f"{numerator}/0 {unit} (n/a)")


def describe_gl(frame):
    v = frame.counts
    k = frame.keys
    yield (f"  GL {TRIALS[k['mask']]} (mask={k['mask']}), camera={k['camera']}, generation={k['generation']}, "
           f"revision={k['revision']}, attributes={k['attributes']}; display={frame.display[0]}x{frame.display[1]}, "
           f"grid={frame.grid[0]}x{frame.grid[1]}")
    yield (f"    P1 geometric certificates: {ratio(v[1], v[0], 'grid cells')}; "
           f"shared sheet: {ratio(v[18], v[18] + v[19], 'classified resolves')}")
    for label, bit in (("direct", 1), ("indirect", 2), ("reflection", 4)):
        eligible = sum(v[8 + i] for i in range(8) if i & bit)
        consumed = sum(v[40 + i] for i in range(8) if i & bit)
        yield (f"      {label} filter eligibility: {ratio(eligible, v[1], 'certified quads')}; "
               f"consumer mask bit: {ratio(consumed, v[18], 'shared-sheet resolves')}")
    yield "      Mask bits count eligibility, not final valid lighting or additive texture availability."
    yield (f"    P2 actual contribution early exits: {ratio(v[48], v[24] + v[25], 'composited pixels')}; "
           f"shaded layers={v[23]}, compositor visits={v[22]}, fallback visits={v[49]}, "
           f"coplanar losers={v[50]}, zero-alpha skips={v[51]}")
    yield (f"      Layer zero-open: {ratio(v[24], v[24] + v[25], 'composited pixels')}; "
           f"empty-match tap-loop skips: {ratio(v[34], v[23], 'shaded layers')}; "
           f"plane cache hits: {ratio(v[36], v[35] + v[36], 'recorded plane loads')}")
    yield (f"    P3 opaque background eligible: {ratio(v[17], v[16], 'opaque receivers')}; "
           f"actual opaque shading skips={v[17] if k['mask'] & 4 else 0}; "
           f"layer background reads skipped: {ratio(v[39], v[24] + v[25], 'composited pixels')}")
    yield "    All GL counters (dimensions and units vary): " + ", ".join(
        f"{name}={value}" for name, value in zip(SLOTS, v))


def describe_native(row, dense_primary):
    base = row["base_cells"]
    yield f"  D3D12 native base grid: {base} cells (CSV does not record width/height)"
    if row[FLUX[0]] is None:
        yield "    Directional flux: unavailable (not recorded)"
    else:
        yield (f"    Directional flux resolve primary queried: {ratio(row['flux_primary_queries'], base, 'grid cells')}; "
               f"proven-miss skips: {ratio(row['flux_miss_skipped'], base, 'grid cells')}; "
               f"positive radiance: {ratio(row['flux_positive'], row['flux_primary_queries'], 'queried cells')}")
        yield "    Flux queries here exclude guide, emission, and exact-fallback ray work."
    if row[RASTER[0]] is None:
        yield "    Raster primary: unavailable (not recorded)"
    else:
        skipped, queried, rejected = (row[key] for key in RASTER)
        scope = "dense" if dense_primary else "possibly regional"
        yield (f"    Raster primary ({scope}): {skipped + queried}/{base} grid cells audited; "
               f"skipped: {ratio(skipped, skipped + queried, 'audited cells')}; "
               f"queried: {ratio(queried, skipped + queried, 'audited cells')}; "
               f"rejected owner: {ratio(rejected, queried, 'queried cells')}")
    yield (f"    Refinement admitted: {ratio(row['admitted'], row['candidates'], 'candidates')}; "
           f"capacity={row['capacity']}, weighted site upper bound={row['weighted_site_upper_bound']} (budget units)")
    yield "    Native counters: " + ", ".join(f"{key}={value}" for key, value in row.items()
                                              if key != "sequence" and value is not None)


def main(argv=None):
    description, examples = __doc__.strip().split("\n\n", 1)
    parser = argparse.ArgumentParser(description=description, epilog=examples,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--log", type=Path, help="game log with RESOLVE_WORK_V1 records; omit for 1x")
    parser.add_argument("--native", type=Path, help="optional D3D12 native lighting budget CSV")
    parser.add_argument("--grid", metavar="WIDTHxHEIGHT", help="assert this requested grid (CSV: area only)")
    parser.add_argument("--expected-gl-frames", type=int, help="assert exact GL record count")
    parser.add_argument("--expected-mask", type=int, choices=sorted(TRIALS), help="expected audited GL mask, including bit 8")
    parser.add_argument("--strict", action="store_true", help="require complete continuous native capture and, with --log, "
                        "an explicit GL count and mask, consecutive GL records and a native match for every GL sequence")
    parser.add_argument("--require-flux", action="store_true", help="require native flux counters on every CSV row")
    parser.add_argument("--require-raster-primary", action="store_true", help="require native raster counters on every CSV row")
    parser.add_argument("--dense-primary", action="store_true", help="assert raster counters cover the full grid on every CSV row")
    args = parser.parse_args(argv)
    if not (args.log or args.native):
        parser.error("specify --log, --native, or both")
    if not args.native and (args.require_flux or args.require_raster_primary or args.dense_primary):
        parser.error("native checks require --native")
    if args.expected_gl_frames is not None and (not args.log or args.expected_gl_frames < 1):
        parser.error("--expected-gl-frames requires --log and a positive count")
    if args.expected_mask is not None and not args.log:
        parser.error("--expected-mask requires --log")
    if args.strict and not args.native:
        parser.error("--strict requires --native")
    if args.strict and args.log and (args.expected_mask is None or args.expected_gl_frames is None
                                     or args.expected_gl_frames > 32):
        parser.error("--strict with --log requires --expected-gl-frames (1..32) and --expected-mask")
    try:
        gl = read_game_log(args.log) if args.log else {}
        if args.expected_gl_frames is not None:
            require(len(gl) == args.expected_gl_frames, args.log,
                    f"expected {args.expected_gl_frames} GL records, found {len(gl)}")
        native, footer = (read_native_budget(args.native, require_flux=args.require_flux,
                          require_raster_primary=args.require_raster_primary,
                          dense_primary=args.dense_primary) if args.native else (None, False))
        sequences = align(gl, native, extent(args.grid, "--grid", "grid") if args.grid else None)
        validate_window(gl, native, footer, args)
    except (DataError, OSError, UnicodeError, csv.Error) as error:
        print(f"resolve work review: {error}", file=sys.stderr)
        return 1
    print("Heavy diagnostic work counts only. Do not infer timings, FPS, speedup, or frame-time savings.")
    if native is not None:
        print("Native trace footer: " + ("validated" if footer else "absent; capture completeness not established"))
    if gl and native is not None:
        print(f"{len(gl)} GL records aligned by sequence; {len(native.keys() - gl.keys())} extra native records not joined.")
    elif gl:
        print(f"{len(gl)} GL records; no native CSV supplied.")
    else:
        print(f"{len(sequences)} native-only records; GL work unavailable (expected at 1x).")
    for sequence in sequences:
        print(f"Sequence {sequence}")
        if sequence in gl:
            print(*describe_gl(gl[sequence]), sep="\n")
        if native is not None:
            print(*describe_native(native[sequence], args.dense_primary), sep="\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
