import contextlib
import csv
import io
import json
import shutil
import tempfile
import unittest
from pathlib import Path

import lighting_frame_review as review


def write_csv(path, fields, rows):
    with path.open("w", newline="", encoding="utf-8") as file:
        writer = csv.writer(file)
        writer.writerow(fields.split())
        writer.writerows(rows)


def fixture(root, run, durations_ms=(31, 32, 30, 33), scale=3, defect=None, barrier=False):
    tails = root / "tails"
    tails.mkdir(parents=True)
    frames, timeline, costs = [], [], []
    start = capture_start = run * 1_000_000_000
    opaque = review.OPAQUE[0 if scale == 1 else 1]
    for i, ms in enumerate(durations_ms):
        frame, camera, seq = i + 21, i + 11, i + 1
        if defect == "frame-gap" and i >= 1:
            frame += 1
        wall = round(ms * review.NS_PER_MS)
        missing = "gl:incomplete" if defect == "incomplete" and i == 1 else ""
        frames.append((1, "fixed", i, frame, camera, seq, "0.0/0.0", start, start + wall, ms, missing))
        costs.append((i, frame, seq + (defect == "cost-key" and i == 1), "wall",
                      wall + (defect == "wall" and i == 1)))
        spans = [(review.COMPOSITE, 1, 12), (opaque, 2, 4), (review.LAYER, 5 + i % 4, 10)]
        if (barrier or defect == "partial-barrier") and not (defect == "partial-barrier" and i == 1):
            spans.insert(2, (review.BARRIER, 4, 5))
        for stage, a, b in spans:
            event_id = len(timeline) + 1
            host_a, host_b = start + a, start + b
            if defect == "gl-overlap" and i == 1 and stage == review.LAYER:
                a = 3  # Don't disturb host order or duration cross-check.
            gpu = 10**18 + start
            status = "missing" if defect == "gl-status" and i == 1 and stage == review.LAYER else "complete"
            timeline.append((frame, camera + (defect == "camera-key" and i == 1 and stage == review.LAYER),
                             seq, event_id, stage,
                             host_a, host_b, status, gpu + a * 100_000, gpu + b * 100_000))
            if not (defect == "missing-cost" and i == 1 and stage == review.LAYER):
                costs.append((i, frame, seq, "GL/" + stage, (b - a) * 100_000))
        start += wall

    write_csv(tails / "frames.csv", "group window index frame camera sequence yaw_pitch start_ns end_ns ms missing",
              sorted(frames, key=lambda f: f[-2], reverse=True))
    write_csv(tails / "timeline.csv", "frame camera sequence id stage start_ns end_ns gl_status gl_start gl_end", timeline)
    write_csv(root / "costs.csv", "index frame sequence stage ns", reversed(costs))
    (root / "meta.json").write_text(json.dumps({
        "ready": f"CAPTURE_READY 2560x1494 scale={scale} fg=false pos=0,0,0 rot=0,0 sections=100",
        "scale": scale, "pid": run, "attachAt": run,
        "start": "CAPTURE_START seq=0",
        "end": (f"CAPTURE_END seq={len(frames)} n={len(frames)} duration={start - capture_start} "
                f"invalid={int(defect == 'invalid-meta')} moved=0"),
    }), encoding="utf-8")
    return root


class ReviewTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)

    def capture(self, run, *args, **kwargs):
        return fixture(self.root / str(run), run, *args, **kwargs)

    def cli(self, *args):
        output = io.StringIO()
        with contextlib.redirect_stdout(output), contextlib.redirect_stderr(output):
            rc = review.main([str(arg) for arg in args])
        return rc, output.getvalue()

    def test_diagnostics_follow_indices_not_wall_rank_and_preserve_large_gl_clocks(self):
        root = self.capture(1)
        capture = review.load_capture(root)
        self.assertEqual([s.frame.wall for s in capture.samples], [31e6, 32e6, 30e6, 33e6])
        self.assertEqual([s.gl_gap for s in capture.samples], [100_000, 200_000, 300_000, 400_000])
        self.assertEqual([len(group) for _, group in review.gap_groups(capture.samples, [0.1, 0.3, 0.4])], [0, 2, 1, 1])
        rc, output = self.cli(root)
        self.assertEqual(rc, 0)
        self.assertIn("P50=31.0000 P95=33.0000 P99=33.0000", output)
        self.assertIn("Diagnostic only", output)

    def test_lag_directions_are_not_swapped(self):
        stages = [1, 9, 2, 8, 4]
        wall = [7, 1, 9, 2, 8]
        n, r = review.correlation(stages, wall, -1)
        self.assertEqual(n, 4)
        self.assertAlmostEqual(r, 1)
        self.assertLess(review.correlation(stages, wall, 0)[1], 0)
        self.assertEqual(review.correlation([2, 2], [2, 3], 0), (2, None))

    def test_gap_uses_same_frame_layer_barrier_when_available(self):
        root = self.capture(1, barrier=True)
        self.assertEqual([s.gl_gap for s in review.load_capture(root).samples], [0] * 4)
        rc, output = self.cli(root)
        self.assertEqual(rc, 0)
        self.assertIn("Draw gap: resolve.layerBarrier start minus opaque draw end", output)

    def test_invalid_inputs_never_produce_a_gate(self):
        for run, (defect, message) in enumerate({
            "incomplete": "incomplete frame", "frame-gap": "discontinuity", "cost-key": "index/frame/sequence",
            "wall": "mismatched wall", "camera-key": "frame/camera/sequence mismatch", "gl-overlap": "GL draw order",
            "gl-status": "GL status", "missing-cost": "GL duration missing or mismatched", "invalid-meta": "end invalid",
            "partial-barrier": "partial layer barrier timing",
        }.items(), 1):
            with self.subTest(defect=defect):
                rc, output = self.cli(self.capture(run, defect=defect))
                self.assertEqual(rc, 2)
                self.assertIn(message, output)
                self.assertNotIn("OFFLINE TIMING THRESHOLDS MET", output)

    def test_aligned_scale_is_a_non_regression_control(self):
        a, b = self.capture(1, scale=1), self.capture(2, scale=1)
        _, output = self.cli("--matched-input", "control", "--min-frames", 4, "--pair", a, b)
        self.assertIn("met (not a multi-run verdict)", output)
        self.assertIn("Scale-specific results only", output)

    def test_single_and_cross_scale_pairs_never_pass(self):
        a, b = self.capture(1), self.capture(2, (24, 23, 25, 26))
        c = self.capture(3, (24, 23, 25, 26), scale=1)
        flags = ("--matched-input", "fixture", "--min-frames", 4)
        rc, output = self.cli(*flags, "--pair", a, b)
        self.assertEqual(rc, 1)
        self.assertIn("met (not a multi-run verdict)", output)
        self.assertIn("need at least 3 independent matched pairs", output)
        rc, output = self.cli(*flags, "--pair", a, c)
        self.assertEqual(rc, 1)
        self.assertIn("DESCRIPTIVE ONLY: unknown or different scales", output)
        rc, output = self.cli("--pair", a, b)
        self.assertEqual(rc, 1)
        self.assertIn("no --matched-input confirmation", output)

    def test_heavy_markers_reject_either_side_before_any_performance_output(self):
        clean = self.capture(1)
        flags = ("--matched-input", "fixture", "--min-frames", 4)
        markers = (
            ("meta.json", {"diagnostic": True}, "diagnostic=true"),
            ("meta.json", {"resolveWork": True}, "resolveWork=true"),
            *(("meta.json", {"mode": mode}, mode) for mode in ("work", "audit", "diagnostic")),
            ("game.log", "warmup\n[INFO] RESOLVE_WORK_V1 mask=8\n", "RESOLVE_WORK_V1"),
            ("game.log", "[INFO] RESOLVE_AUDIT_ACTIVE\n", "RESOLVE_AUDIT_ACTIVE"),
            ("latest.log", "[INFO] RESOLVE_AUDIT_ACTIVE\n", "RESOLVE_AUDIT_ACTIVE"),
            ("budget.csv", "", "native lighting budget trace"),
            ("lighting-budget.csv", "", "native lighting budget trace"),
        )
        for run, (filename, marker, expected) in enumerate(markers, 2):
            with self.subTest(filename=filename, marker=marker):
                heavy = self.capture(run, (24, 23, 25, 26))
                path = heavy / filename
                if filename == "meta.json":
                    meta = json.loads(path.read_text(encoding="utf-8"))
                    path.write_text(json.dumps(meta | marker), encoding="utf-8")
                else:
                    path.write_text(marker, encoding="utf-8")
                for args in ((heavy,), (clean, *flags, "--pair", clean, heavy),
                             (*flags, "--pair", heavy, clean)):
                    rc, output = self.cli(*args)
                    self.assertEqual(rc, 2)
                    self.assertIn("heavy diagnostic capture", output)
                    self.assertIn(expected, output)
                    self.assertNotIn("P95=", output)
                    self.assertNotIn("OFFLINE TIMING THRESHOLDS MET", output)

    def test_explicit_non_audit_metadata_and_ordinary_logs_allow_timing(self):
        root = self.capture(1)
        path = root / "meta.json"
        meta = json.loads(path.read_text(encoding="utf-8"))
        meta.update(diagnostic=False, resolveWork=False, mode="timing")
        path.write_text(json.dumps(meta), encoding="utf-8")
        (root / "game.log").write_text("[INFO] GL_ASYNC_READY\n", encoding="utf-8")
        (root / "native.csv").write_text("ordinary stage timings\n", encoding="utf-8")
        rc, output = self.cli(root)
        self.assertEqual(rc, 0)
        self.assertIn("P95=33.0000", output)

    def test_multiple_pairs_report_spread_and_detect_copied_runs(self):
        pairs = []
        flags = ("--matched-input", "fixture", "--min-frames", 4)
        for i in (1, 3, 5):
            a, b = self.capture(i), self.capture(i + 1, (24, 23, 25, 26 + i / 2))
            pairs.extend(("--pair", a, b))
        rc, output = self.cli(*flags, *pairs)
        self.assertEqual(rc, 0)
        self.assertIn("not whole-experiment acceptance", output)
        self.assertIn("OFFLINE TIMING THRESHOLDS MET", output)
        self.assertIn("sample SD=1.0000", output)
        self.assertIn("median 95% CI=NA", output)
        copied = self.root / "copied"
        shutil.copytree(pairs[1], copied)
        pairs[4] = copied
        rc, output = self.cli(*flags, *pairs)
        self.assertEqual(rc, 1)
        self.assertIn("a capture/run was reused", output)
        self.assertNotIn("OFFLINE TIMING THRESHOLDS MET", output)
        self.assertEqual(review.median_ci([1, 2, 3, 4, 5, 6]), (1, 6))

    def experiment(self, control=22, candidate=24):
        flags = ["--accept", "--matched-input", "fixed-scene"]
        for index, scale in enumerate([1] * 3 + [3] * 3):
            flags.append("--pair")
            for arm in (0, 1):
                run = index * 2 + 1 + (arm ^ (index % 2))
                wall = (22, control)[arm] if scale == 1 else (30, candidate)[arm]
                root = self.capture(run * 10, [wall] * 100, scale=scale)
                path = root / "meta.json"
                meta = json.loads(path.read_text(encoding="utf8"))
                t = run * 10
                meta.update(mode="timing", diagnostic=False, trial=("base", "signals")[arm],
                            artifact_id="ab"[arm] * 64, native="e" * 64, input_id="fixed-scene",
                             coveredUntil=t + 6, vtuneExit=0, reviewComplete=True,
                            probe={"luminaengine.Stage": 1, "luminaengine.GlStage": 1, "jdk.ExecutionSample": 1})
                meta["start"] += f" ms={t * 1000 + 1000}"
                meta["end"] += f" ms={t * 1000 + 1000 + wall * 100} sections=100:100 pos=0,0,0 rot=0,0"
                path.write_text(json.dumps(meta), encoding="utf8")
                (root / "tails/summary.txt").write_text("JFR loss events / skipped tick gaps: 0; test\n", encoding="utf8")
                flags.append(root)
        return flags

    def test_strict_timing_gate_accepts_independent_ab_ba_controls_and_gains(self):
        flags = self.experiment()
        rc, output = self.cli(*flags)
        self.assertEqual(rc, 0, output)
        self.assertIn("STRICT TIMING GATE MET", output)
        for extra in (("--p95-pct", 9), ("--third-p95-ms", 2), ("--min-frames", 1),
                      ("--long-frame-ms", 50), ("--p99-regression-ms", .1), ("--long-rate-regression-pp", .1)):
            self.assertIn("cannot weaken", self.cli(*flags, *extra)[1])
        self.assertIn("scale 3: need", self.cli(*flags[:12])[1])
        self.assertIn("scale 1: need", self.cli(*flags[:3], *flags[12:])[1])
        duplicate = flags.copy()
        duplicate[7] = duplicate[4]
        self.assertIn("reused", self.cli(*duplicate)[1])

    def test_strict_rejects_mixed_builds_missing_proofs_and_one_order(self):
        flags = self.experiment()
        path = flags[4] / "meta.json"
        meta = json.loads(path.read_text(encoding="utf8"))
        for patch, error in [({"artifact_id": "d" * 64}, "mixed trial"), ({"trial": "other"}, "mixed trial"),
                              ({"reviewComplete": False}, "incomplete capture"),
                             ({"input_id": "wrong"}, "input_id"), ({"diagnostic": None}, "non-diagnostic"),
                             ({"coveredUntil": 11}, "does not cover"), ({"probe": {}}, "probe evidence"),
                             ({"resolveWork": True}, "heavy diagnostic"), ({"artifact_id": "invalid"}, "SHA-256"),
                             ({"attachAt": None}, "attachAt"), ({"ready": meta["ready"].replace("2560", "1920")}, "ready conditions")]:
            path.write_text(json.dumps(meta | patch), encoding="utf8")
            rc, output = self.cli(*flags)
            self.assertEqual(rc, 2, output)
            self.assertIn(error, output)
            self.assertNotIn("STRICT TIMING GATE MET", output)
        for key in ("start", "end", "ready", "trial", "mode", "pid", "input_id", "artifact_id"):
            path.write_text(json.dumps({k: v for k, v in meta.items() if k != key}), encoding="utf8")
            self.assertEqual(self.cli(*flags)[0], 2, key)
        path.write_text(json.dumps(meta), encoding="utf8")
        summary = flags[4] / "tails/summary.txt"
        for lines in ("", "JFR loss events / skipped tick gaps: 1", "JFR loss events / skipped tick gaps: 0\n" * 2):
            summary.write_text(lines, encoding="utf8")
            self.assertIn("JFR loss summary", self.cli(*flags)[1])
        summary.write_text("JFR loss events / skipped tick gaps: 0", encoding="utf8")
        for i, t in ((7, 30), (8, 40)):
            path = flags[i] / "meta.json"
            m = json.loads(path.read_text(encoding="utf8"))
            m.update(attachAt=t, coveredUntil=t + 6)
            m["start"] = f"CAPTURE_START seq=0 ms={t*1000+1000}"
            m["end"] = m["end"].split(" ms=")[0] + f" ms={t*1000+3200} sections=100:100 pos=0,0,0 rot=0,0"
            path.write_text(json.dumps(m), encoding="utf8")
        self.assertIn("both AB and BA", self.cli(*flags)[1])

    def test_strict_rejects_regression_and_insufficient_absolute_gain(self):
        rc, output = self.cli(*self.experiment(control=23, candidate=28))
        self.assertEqual(rc, 1, output)
        self.assertIn("1x P50, P95 and mean must not regress", output)
        self.assertIn("1/3 P95 improvement below 3 ms", output)
        self.assertNotIn("STRICT TIMING GATE MET", output)

    def test_absolute_gain_and_tail_regressions_are_separate_checks(self):
        from argparse import Namespace

        opts = Namespace(p95_pct=10, third_p95_ms=3, min_frames=1,
                         p99_regression_ms=0.5, long_rate_regression_pp=1)

        def summary(values):
            return review.stats([ms * review.NS_PER_MS for ms in values], 30)

        a, b = summary([20] * 100), summary([18] * 98 + [40] * 2)
        failures = review.pair_metrics(a, b, 3, opts)[-1]
        self.assertEqual(failures, ["1/3 P95 improvement below 3 ms", "P99 worsened by more than 0.5 ms",
                                    "long-frame rate rose by more than 1 pp"])
        clean = summary([18] * 100)
        self.assertFalse(review.pair_metrics(a, clean, 1, opts)[-1])
        self.assertFalse(review.pair_metrics(summary([30] * 100), summary([27] * 100), 3, opts)[-1])
        self.assertIn("P50 and mean must both improve",
                      review.pair_metrics(summary([10] * 80 + [25] * 20), summary([10] * 100), 3, opts)[-1])

    def test_consistent_improvement_within_baseline_spread_is_not_established(self):
        pairs = []
        for i, a_wall in enumerate((28, 30, 32), 1):
            a, b = self.capture(i, (a_wall,) * 4), self.capture(i + 3, (a_wall - 3.5,) * 4)
            pairs.extend(("--pair", a, b))
        rc, output = self.cli("--matched-input", "fixture", "--min-frames", 4, *pairs)
        self.assertEqual(rc, 1)
        self.assertEqual(output.count("Pair thresholds: met"), 3)
        self.assertIn("gains do not clear the observed baseline spread", output)


if __name__ == "__main__":
    unittest.main()
