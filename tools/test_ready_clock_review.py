import csv
import io
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

import ready_clock_review as review


def event(i):
    common = dict.fromkeys(review.FIELDS, 0) | dict(session=1, event=i, packet=1, queue=23, adapter=1,
        generation=1, sequence=19+i, revision=5, fence=9, value=i*2-1, gpu_frequency=100_000_000,
        qpc_frequency=10_000_000)
    now = 9_000_000_000 + i*20_000_000
    gpu = 2**56 + i*2_000_000
    qpc = 2**55 + i*200_000
    def row(step, dt=0, **kw):
        kind, status = step
        return common | dict(kind=kind, status=status, native_before_ns=now+dt if dt else 0,
                              native_after_ns=now+dt+100 if dt else 0) | kw
    return [row(review.STEPS[0], 100, gpu_tick=gpu, qpc_tick=qpc),
            row(review.STEPS[1], 300, qpc_tick=qpc+2), row(review.STEPS[2], 500),
            row(review.STEPS[3], gpu_tick=gpu-1), row(review.PENDING, 1000, observed_value=2*i-2),
            row(review.STEPS[4], 5000, observed_value=2*i)]


class ReadyClockTest(unittest.TestCase):
    def setUp(self):
        d = TemporaryDirectory()
        self.addCleanup(d.cleanup)
        self.frames = Path(d.name, 'frames.csv')
        self.path = Path(d.name, 'native.csv.ready.csv')
        self.frames.write_text('group,window,index,frame,camera,sequence,yaw_pitch,start_ns,end_ns,ms,missing\n'
                               '1,fixed,2,42,32,22,1/2,20000001,40000001,20.0,\n'
                               '1,fixed,1,41,31,21,1/2,1,20000001,20.0,\n', encoding='utf8')

    def write(self, *events, dropped=0, footer=True):
        with self.path.open('w', encoding='utf8', newline='') as f:
            w = csv.DictWriter(f, fieldnames=review.FIELDS)
            w.writeheader()
            f.write('# packet=1:lighting,2:surface\n')
            w.writerow(dict.fromkeys(review.FIELDS, 0) | dict(kind='setup', status='ready', session=1,
                                                            queue_type=2**32-1, qpc_frequency=10_000_000))
            for e in events:
                w.writerows(e)
            if footer:
                f.write(f'# ready_shutdown,recorded={len(events)},completed={len(events)},pending=0,dropped={dropped},calibration_failures=0,output_dropped=0\n')

    def cli(self):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            code = review.main(['--ready', str(self.path), '--frames', str(self.frames)])
        return code, out.getvalue(), err.getvalue()

    def test_ranked_frames_signed_ticks_and_late_poll(self):
        e = event(3)
        e.pop(4)
        self.write(event(1), event(2), e)
        rows = review.review(self.path, self.frames)
        self.assertEqual([r['sequence'] for r in rows], [21, 22])
        self.assertEqual(rows[0]['marker_ns'], 9_040_000_140)
        self.assertEqual(rows[0]['pending_poll_ns'], 9_040_001_000)
        self.assertEqual(rows[1]['pending_poll_ns'], 'NA')
        code, out, err = self.cli()
        self.assertEqual((code, err), (0, ''))
        for token in ('GetClockCalibration', 'not hardware Signal', 'not exact error bounds', 'No absolute Java/GL'):
            self.assertIn(token, out)

    def test_no_partial_event_or_ambiguous_join(self):
        for i in (0, 1, 2, 3, 5):
            with self.subTest(step=i):
                broken = event(2)
                broken.pop(i)
                self.write(event(1), broken, event(3))
                self.assertEqual(self.cli()[:2], (1, ''))
        self.write(event(1), event(2))
        self.assertIn('missing lighting ready sequence 22', self.cli()[2])
        self.write(event(1), event(2), [row | {'packet': 2} for row in event(3)])
        self.assertIn('missing lighting ready sequence 22', self.cli()[2])
        self.write(event(1), event(2), [row | {'sequence': 21} for row in event(3)])
        self.assertIn('duplicate/reversed', self.cli()[2])

    def test_rollbacks_failures_and_impossible_observations(self):
        for i, fields in [(0, {'gpu_frequency': 0}), (0, {'qpc_frequency': 9}), (0, {'hresult': 1}),
                          (1, {'qpc_tick': 1}), (2, {'value': 5}), (2, {'native_after_ns': 1}),
                          (3, {'gpu_tick': event(1)[3]['gpu_tick']-1}), (3, {'gpu_tick': 0}),
                          (4, {'observed_value': 4}), (5, {'observed_value': 2}), (5, {'fence': 55}),
                          (5, {'status': 'device_removed'}), (5, {'session': 2})]:
            with self.subTest(step=i, fields=fields):
                broken = event(2)
                broken[i].update(fields)
                self.write(event(1), broken, event(3))
                self.assertEqual(self.cli()[:2], (1, ''))
        for hz in (1, 101_000_000, 10**15):
            self.write(event(1), [r | {'gpu_frequency': hz} for r in event(2)], event(3))
            self.assertEqual(self.cli()[:2], (1, ''))
        self.write(*[[r | {'gpu_frequency': 50_000_000} for r in event(i)] for i in (1, 2, 3)])
        self.assertIn('frequency inconsistent', self.cli()[2])

    def test_shutdown_and_incomplete_formal_window(self):
        self.write(event(1), event(2), event(3), footer=False)
        self.assertIn('ready_shutdown', self.cli()[2])
        self.write(event(1), event(2), event(3), dropped=1)
        self.assertIn('incomplete ready_shutdown', self.cli()[2])
        self.write(event(1), event(2), event(3))
        with self.frames.open('a', encoding='utf8') as f:
            f.write('1,fixed,3,43,33,23,1/2,40000001,60000001,20.0,gl\n')
        self.assertIn('incomplete frame', self.cli()[2])


if __name__ == '__main__':
    unittest.main()
