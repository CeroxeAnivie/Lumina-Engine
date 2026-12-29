"""Run directly with python -B tools/test_fence_wait_review.py."""

import csv
import io
import json
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import fence_wait_review as review


BASE = 2**53 + 1
SYNC = 2**60 + 1
INDEX = 2**54 + 3
TIMEOUT = 2**63 - 1


def event(id, frame, name, start, end, *, index=INDEX, sync=SYNC, sequence=None):
    return {"type": review.STAGE, "values": dict(
        id=id, frame=frame, stage=name, startNs=BASE + start, endNs=BASE + end,
        startTime="not used", duration="not used", camera=frame - 1 if frame else 0,
        sequence=frame * 101 if sequence is None else sequence,
        units=index if name in review.FENCES else -1,
        detail=f"sync={sync} timeout={TIMEOUT}" if name == review.WAIT else
               f"sync={sync}" if name == review.PUBLISHED else None,
    )}


def json_text(*events):
    return json.dumps({"recording": {"events": list(events)}})


class FenceWaitReviewTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.timeline = Path(temp.name, "timeline.csv")
        self.jfr_json = Path(temp.name, "stages.json")
        self.jfr = Path(temp.name, "capture.jfr")

    def write_timeline(self, *events, omit=()):
        fields = sorted(review.TIMELINE_FIELDS - set(omit))
        with self.timeline.open("w", encoding="utf-8", newline="") as stream:
            writer = csv.DictWriter(stream, fields, extrasaction="ignore")
            writer.writeheader()
            for event in events:
                values = event["values"]
                writer.writerow(values | {"start_ns": values["startNs"], "end_ns": values["endNs"]})

    def cli(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = review.main(list(map(str, args)))
        return code, out.getvalue(), err.getvalue()

    def test_real_pair_key_high_precision_and_cross_frame_lag(self):
        self.write_timeline(event(3, 14, review.WAIT, 17, 20), event(2, 12, review.TICK, 3, 12),
                            event(1, 12, review.PUBLISHED, 7, 9), event(4, 14, review.TICK, 15, 25),
                            event(5, 10, review.PUBLISHED, 1, 2, index=INDEX - 1))
        code, out, err = self.cli("--timeline", self.timeline)
        self.assertEqual((code, err), (0, ""))
        self.assertIn("host wall time only; not GPU execution time", out)
        self.assertIn(f"index={INDEX} sync={SYNC} timeout={TIMEOUT}", out)
        self.assertIn(f"host={BASE + 17}..{BASE + 20} ns elapsed=3 ns", out)
        self.assertIn("published id=1 frame=12 camera=11 sequence=1212", out)
        self.assertIn("Frame 14: camera=13 sequence=1414", out)
        self.assertIn("frame lag=2; publication-to-wait-start=8 ns", out)
        self.assertIn("lag=2: n=1 p50=3 ns", out)
        self.assertIn("Unrecorded render frame range: 13..13", out)
        self.assertIn("wait not observed (not treated as zero)", out)

    def test_zero_lag_multiple_waits_and_no_double_count(self):
        self.write_timeline(event(1, 12, review.PUBLISHED, 4, 5), event(2, 12, review.WAIT, 7, 12),
                            event(3, 12, review.WAIT, 8, 14))
        code, out, err = self.cli("--timeline", self.timeline)
        self.assertEqual((code, err), (0, ""))
        self.assertIn("waits=2; observed wait=7 ns", out)
        self.assertIn("lag=0: n=2 p50=5 ns p95=6 ns", out)

    def test_gaps_are_reported_without_inventing_attribution(self):
        self.write_timeline(event(1, 11, review.PUBLISHED, 2, 3),
                            event(2, 12, review.WAIT, 4, 5, sync=SYNC + 1),
                            event(3, 12, review.WAIT, 6, 7, index=INDEX + 1),
                            event(4, 12, review.WAIT, 8, 9, index=INDEX + 2),
                            event(5, 13, review.PUBLISHED, 10, 11, index=INDEX + 2),
                            event(6, 0, review.PUBLISHED, 0, 1, index=INDEX + 3),
                            event(7, 12, review.WAIT, 12, 13, index=INDEX + 3),
                            event(8, 11, review.PUBLISHED, 4, 5, index=INDEX + 4),
                            event(9, 11, review.PUBLISHED, 6, 7, index=INDEX + 4),
                            event(10, 12, review.WAIT, 9, 10, index=INDEX + 4))
        code, out, err = self.cli("--timeline", self.timeline)
        self.assertEqual((code, err), (0, ""))
        for gap in ("sync-mismatch", "publication-not-recorded", "publication-not-before-wait",
                    "frame-not-recorded", "ambiguous-publication"):
            with self.subTest(gap=gap):
                self.assertIn(f"gap={gap}", out)
                self.assertIn(f"{gap}=1", out)
        self.assertIn("matched waits=0", out)
        self.assertIn("publication-without-proven-wait=5", out)

    def test_timeline_without_metadata_falls_back_to_jfr_json(self):
        pub, wait = event(1, 12, review.PUBLISHED, 2, 3), event(2, 13, review.WAIT, 4, 5)
        self.write_timeline(pub, wait, omit=("units", "detail"))
        self.jfr_json.write_text(json_text(wait, pub, {"type": "jdk.DataLoss", "values": {}}), encoding="utf-8")
        code, out, err = self.cli("--timeline", self.timeline, "--jfr-json", self.jfr_json,
                                  "--first-frame", 13, "--last-frame", 14)
        self.assertEqual((code, err), (0, ""))
        self.assertIn("Using JFR Stage fallback", out)
        self.assertIn("lag=1: n=1 p50=1 ns", out)
        self.assertNotIn("Frame 12:", out)
        self.assertIn("Unrecorded render frame range: 14..14", out)
        self.assertIn("supply --jfr-json or --jfr", self.cli("--timeline", self.timeline)[2])
        self.write_timeline(pub, {"type": review.STAGE, "values": wait["values"] | {"detail": None}})
        code, out, err = self.cli("--timeline", self.timeline, "--jfr-json", self.jfr_json)
        self.assertEqual((code, err), (0, ""))
        self.assertIn("fence row lacks submit index or sync detail", out)

    def test_jfr_command_reads_existing_recording_with_stage_filter(self):
        pub, wait = event(1, 12, review.PUBLISHED, 2, 3), event(2, 13, review.WAIT, 4, 5)
        with patch.object(review.subprocess, "run", return_value=subprocess.CompletedProcess(
                [], 0, json_text(pub, wait), "")) as run:
            code, out, err = self.cli("--jfr", self.jfr, "--jfr-tool", "custom-jfr")
        self.assertEqual((code, err), (0, ""))
        self.assertIn("lag=1: n=1 p50=1 ns", out)
        run.assert_called_once_with(["custom-jfr", "print", "--json", "--events", review.STAGE,
                                     str(self.jfr.resolve())], capture_output=True, encoding="utf-8", check=False)

    def test_rejects_reversed_spans_duplicate_ids_floats_and_malformed_detail(self):
        valid = event(1, 12, review.WAIT, 2, 3)
        for events, error in (
            ((valid, valid), "duplicate Stage id"),
            ((event(1, 12, review.WAIT, 3, 2),), "reversed host span"),
            (({"type": review.STAGE, "values": valid["values"] | {"startNs": float(BASE)}},), "signed 64-bit integer"),
            (({"type": review.STAGE, "values": valid["values"] | {"detail": "sync=7"}},), "sync/timeout detail"),
        ):
            with self.subTest(error=error):
                self.jfr_json.write_text(json_text(*events), encoding="utf-8")
                code, out, err = self.cli("--jfr-json", self.jfr_json)
                self.assertEqual((code, out), (1, ""))
                self.assertIn(error, err)


if __name__ == "__main__":
    unittest.main()
