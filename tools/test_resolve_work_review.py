"""Run directly with python -B tools/test_resolve_work_review.py."""

import csv
import io
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path

import resolve_work_review as review


def game_row(sequence=21, mask=15, grid="4x3", display="8x6", slots=None):
    values = [0] * 64
    for slot, value in {
        0: 12, 1: 4, 2: 1, 3: 1, 4: 3, 5: 2, 6: 2, 7: 3,
        8: 1, 11: 1, 13: 1, 15: 1,
        16: 24, 17: 1, 18: 3, 19: 9, 20: 4, 21: 1, 22: 9, 23: 5,
        24: 1, 25: 2, 26: 4, 27: 5, 28: 3, 29: 2, 30: 1, 31: 24,
        32: 23, 33: 7, 34: 2, 35: 12, 36: 2 if mask & 2 else 0, 37: 1 if mask & 2 else 0,
        38: 4, 39: 1 if mask & 4 else 0, 43: 2 if mask & 1 else 0, 47: 1 if mask & 1 else 3,
        48: 1, 49: 2, 50: 1, 51: 1, 52: 2, 54: 1, 55: 1, 58: 1, 60: 1, 61: 32,
    }.items():
        values[slot] = value
    for slot, value in (slots or {}).items():
        values[slot] = value
    return (f"[Render thread/INFO]: RESOLVE_WORK_V1 mask={mask} camera=100 sequence={sequence} generation=4 "
            f"revision=7 attributes=9 display={display} grid={grid} counts={','.join(map(str, values))}\n")


def native_row(sequence=21, **overrides):
    return dict.fromkeys(review.NATIVE_FIELDS, 0) | dict(
        sequence=sequence, base_cells=12, capacity=2, optional_quota=1, sites_per_job=4,
        candidates=6, admitted=2, cutoff=15, cutoff_candidates=3, cutoff_admitted=1,
        base_only=4, weighted_site_upper_bound=32, coverage_admitted=2, bin16=1, bin15=3, bin2=2,
        raster_primary_skipped=2, primary_queried=3, rejected_owner=1, flux_launched=15,
        flux_projected=10, flux_guide_deposits=18, flux_same_bin_followers=3, flux_exact_checks=10,
        flux_exact_deposits=3, flux_miss_skipped=5, flux_primary_queries=7, flux_positive=4,
    ) | overrides


class ResolveWorkReviewTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.log = Path(temp.name, "latest.log")
        self.native = Path(temp.name, "budget.csv")

    def write_log(self, *rows):
        self.log.write_text("unrelated 游戏 message\n" + "".join(rows), encoding="utf-8")

    def write_native(self, *rows, footer=None, fields=review.NATIVE_FIELDS):
        with self.native.open("w", encoding="utf-8-sig", newline="") as stream:
            writer = csv.writer(stream)
            writer.writerow(fields)
            for row in rows:
                writer.writerow([row[key] for key in fields])
            if footer is not None:
                stream.write(f"# submitted={footer[0]} skipped={footer[1]} pending={footer[2]}\n")

    def cli(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = review.main(list(map(str, args)))
        return code, out.getvalue(), err.getvalue()

    def test_join_by_sequence_keeps_all_gl_and_reports_extra_native(self):
        self.write_log(game_row(23), game_row(21))
        self.write_native(native_row(21), native_row(22, base_cells=13, flux_primary_queries=8),
                          native_row(23), footer=(3, 0, 0))
        code, out, err = self.cli("--log", self.log, "--native", self.native, "--grid", "4x3",
                                  "--expected-gl-frames", 2, "--require-flux", "--require-raster-primary")
        self.assertEqual((code, err), (0, ""))
        self.assertIn("2 GL records aligned by sequence; 1 extra native records", out)
        self.assertNotIn("Sequence 22", out)
        self.assertLess(out.index("Sequence 21"), out.index("Sequence 23"))
        self.assertIn("Heavy diagnostic work counts only", out)
        self.assertIn("direct filter eligibility: 3/4 certified quads", out)
        self.assertIn("indirect filter eligibility: 2/4 certified quads", out)
        self.assertIn("reflection filter eligibility: 2/4 certified quads", out)
        self.assertIn("P2 actual contribution early exits: 1/3 composited pixels", out)
        self.assertIn("actual opaque shading skips=1", out)
        self.assertIn("primary queried: 7/12 grid cells", out)
        self.assertIn("proven-miss skips: 5/12 grid cells", out)
        self.assertIn("5/12 grid cells audited; skipped: 2/5 audited cells", out)

    def test_baseline_counts_background_opportunity_not_actual_skip(self):
        self.write_log(game_row(mask=8))
        code, out, err = self.cli("--log", self.log)
        self.assertEqual((code, err), (0, ""))
        self.assertIn("opaque background eligible: 1/24 opaque receivers", out)
        self.assertIn("actual opaque shading skips=0", out)

    def test_native_only_and_missing_optional_groups_are_not_zero(self):
        self.write_native(native_row(**dict.fromkeys(review.RASTER + review.FLUX, None)))
        code, out, err = self.cli("--native", self.native, "--grid", "4x3")
        self.assertEqual((code, err), (0, ""))
        self.assertIn("native-only records; GL work unavailable", out)
        self.assertEqual(out.count("unavailable (not recorded)"), 2)
        self.assertIn("capture completeness not established", out)
        for flag in ("--require-flux", "--require-raster-primary"):
            with self.subTest(flag=flag):
                self.assertIn("missing required native counter group", self.cli("--native", self.native, flag)[2])

    def test_raster_dense_only_when_explicit(self):
        self.write_native(native_row())
        code, _, err = self.cli("--native", self.native, "--dense-primary")
        self.assertEqual(code, 1)
        self.assertIn("dense raster primary counts do not cover the grid", err)
        self.write_native(native_row(primary_queried=10))
        self.assertEqual(self.cli("--native", self.native, "--dense-primary")[0], 0)

    def test_join_rejects_missing_sequence_and_wrong_grid(self):
        self.write_log(game_row(21), game_row(23))
        self.write_native(native_row(21), native_row(22))
        self.assertIn("missing native sequence 23", self.cli("--log", self.log, "--native", self.native)[2])
        self.write_native(native_row(21), native_row(23, base_cells=13, flux_primary_queries=8))
        self.assertIn("does not match grid 4x3", self.cli("--log", self.log, "--native", self.native)[2])
        self.assertIn("grid does not match", self.cli("--log", self.log, "--grid", "3x4")[2])

    def test_gl_rejects_malformed_records(self):
        row = game_row()
        cases = [
            ((row, row), "duplicate GL sequence"),
            ((row.replace("revision=7 ", ""),), "missing log fields: revision"),
            ((row.replace("revision=7", "revision=7 revision=8"),), "duplicate or empty log field"),
            ((row.rstrip().rsplit(",", 1)[0],), "expected 64 counters"),
            ((game_row(display="4x3"),), "1x does not emit"),
            ((game_row(slots={0: 13}),), "does not match grid area"),
            ((game_row(slots={1: 5}),), "signal-mask histogram"),
            ((game_row(slots={47: 3}),), "consumer resolve counts"),
            ((game_row(slots={48: 4}),), "contribution exits disagree"),
            ((game_row(slots={39: 0}),), "background skips do not cover"),
            ((game_row(slots={63: 1}),), "nonzero reserved"),
            ((game_row(slots={60: 0}),), "producer rejection accounting"),
            ((), "no RESOLVE_WORK_V1 records"),
        ]
        for rows, message in cases:
            with self.subTest(message=message):
                self.write_log(*rows)
                code, out, err = self.cli("--log", self.log)
                self.assertEqual((code, out), (1, ""))
                self.assertIn(message, err)

    def test_native_rejects_malformed_records(self):
        cases = [
            ((native_row(), native_row()), "duplicate native sequence"),
            ((native_row(bin16=4),), "priority histogram"),
            ((native_row(cutoff_admitted=2),), "priority cutoff"),
            ((native_row(weighted_site_upper_bound=33),), "weighted site counts"),
            ((native_row(coverage_admitted=0),), "coverage"),
            ((native_row(rejected_owner=4),), "raster primary counts"),
            ((native_row(flux_primary_queries=8),), "flux resolve query"),
            ((native_row(flux_positive=8),), "flux resolve query"),
            ((native_row(flux_exact_deposits=11),), "deposit counts"),
            ((native_row(flux_projected=None),), "partially missing"),
            ((native_row(sites_per_job=None),), "sites_per_job is not a valid unsigned integer"),
        ]
        for rows, message in cases:
            with self.subTest(message=message):
                self.write_native(*rows)
                code, out, err = self.cli("--native", self.native)
                self.assertEqual((code, out), (1, ""))
                self.assertIn(message, err)

    def test_native_rejects_missing_columns_and_incomplete_footer(self):
        self.write_native(native_row(), fields=review.NATIVE_FIELDS[:-1])
        self.assertIn("missing, duplicate or unexpected native CSV columns", self.cli("--native", self.native)[2])
        for footer in ((2, 0, 0), (1, 1, 0), (2, 0, 1)):
            with self.subTest(footer=footer):
                self.write_native(native_row(), footer=footer)
                self.assertIn("incomplete native trace", self.cli("--native", self.native)[2])

    def test_native_accepts_1x_no_jobs_or_eligible_cutoff(self):
        # No refinement buffer at 1x: all control/bin counters are zero.
        row = dict.fromkeys(review.NATIVE_FIELDS, 0)
        row.update(sequence=21, base_cells=12, flux_launched=1, flux_primary_queries=12)
        self.write_native(row, footer=(1, 0, 0))
        self.assertEqual(self.cli("--native", self.native, "--require-flux")[0], 0)
        # Enabled refinement with no eligible cells emits its default cutoff 1.
        row.update(capacity=1, sites_per_job=2, cutoff=1)
        self.write_native(row, footer=(1, 0, 0))
        self.assertEqual(self.cli("--native", self.native)[0], 0)

    def test_flux_needs_launch_even_when_resolve_counts_balance(self):
        row = native_row(flux_launched=0, flux_projected=0, flux_guide_deposits=0,
                         flux_same_bin_followers=0, flux_exact_checks=0, flux_exact_deposits=0,
                         flux_positive=0)
        self.write_native(row)
        code, out, err = self.cli("--native", self.native, "--require-flux")
        self.assertEqual((code, out), (1, ""))
        self.assertIn("directional flux projection or deposit counts disagree", err)

        self.write_native(row | {"flux_launched": 1})
        code, out, err = self.cli("--native", self.native, "--require-flux")
        self.assertEqual((code, err), (0, ""))
        self.assertIn("positive radiance: 0/7 queried cells", out)

    def test_no_projection_permits_analytic_light_not_deposits(self):
        row = native_row(flux_projected=0, flux_guide_deposits=0, flux_same_bin_followers=0,
                         flux_exact_checks=0, flux_exact_deposits=0)
        self.write_native(row, footer=(1, 0, 0))
        flags = ("--strict", "--native", self.native, "--require-flux")
        self.assertIn("positive radiance: 4/7", self.cli(*flags)[1])
        for key in ("flux_guide_deposits", "flux_exact_checks"):
            self.write_native(row | {key: 1}, footer=(1, 0, 0))
            self.assertIn("without a projected ray", self.cli(*flags)[2])

    def test_strict_window_allows_async_native_slots_but_not_missing_records(self):
        flags = ("--strict", "--native", self.native, "--log", self.log,
                 "--expected-gl-frames", 2, "--expected-mask", 15)
        self.write_log(game_row(21), game_row(22))
        self.write_native(native_row(22), native_row(20), native_row(21), footer=(3, 0, 0))
        self.assertEqual(self.cli(*flags)[0], 0)
        for rows, footer, message in (
            ((21, 22), None, "complete native trace footer"),
            ((21, 22), (2, 1, 0), "incomplete native trace"),
            ((21, 22), (2, 0, 1), "incomplete native trace"),
            ((19, 21, 22), (3, 0, 0), "non-contiguous native"),
            ((20, 21), (2, 0, 0), "missing native sequence 22"),
        ):
            with self.subTest(message=message, footer=footer):
                self.write_native(*(native_row(s) for s in rows), footer=footer)
                code, out, err = self.cli(*flags)
                self.assertEqual((code, out), (1, ""))
                self.assertIn(message, err)

    def test_strict_gl_masks_sequence_extent_and_count(self):
        self.write_native(native_row(21), native_row(22), native_row(23), footer=(3, 0, 0))
        flags = ("--strict", "--native", self.native, "--log", self.log,
                 "--expected-gl-frames", 2, "--expected-mask", 15)
        for rows, message in (
            ((game_row(21),), "expected 2 GL"),
            ((game_row(21), game_row(23)), "non-contiguous"),
            ((game_row(22), game_row(21)), "reordered GL"),
            ((game_row(21), game_row(22, mask=9)), "mixed GL trial masks"),
            ((game_row(21, mask=9), game_row(22, mask=9)), "expected mask 15"),
            ((game_row(21), game_row(22, grid="3x4")), "grid or display changed"),
        ):
            with self.subTest(message=message):
                self.write_log(*rows)
                self.assertIn(message, self.cli(*flags)[2])
        for incomplete in (flags[:5], flags[:7], flags[:5] + flags[7:], ("--strict", "--log", self.log)):
            with self.assertRaises(SystemExit) as exc:
                self.cli(*incomplete)
            self.assertEqual(exc.exception.code, 2)

    def test_strict_raster_all_zero_window_does_not_prove_enablement(self):
        flags = ("--strict", "--native", self.native, "--require-raster-primary")
        idle = native_row(21, **dict.fromkeys(review.RASTER, 0))
        self.write_native(idle, native_row(22), footer=(2, 0, 0))
        self.assertEqual(self.cli(*flags)[0], 0)
        self.write_log(game_row(21))
        self.assertIn("no raster primary work observed", self.cli(
            *flags, "--log", self.log, "--expected-gl-frames", 1, "--expected-mask", 15)[2])


if __name__ == "__main__":
    unittest.main()
