"""Check an existing D3D12 ready-clock trace against a StageTails frame window."""

import argparse
import csv
import re
import sys
from pathlib import Path

if __package__:
    from .lighting_frame_review import DataError, read_frames, require
else:
    from lighting_frame_review import DataError, read_frames, require


IDENTITY = 'session event packet queue queue_type adapter slot generation sequence revision fence value'.split()
FIELDS = ['kind', *IDENTITY, *'gpu_tick gpu_frequency qpc_tick qpc_frequency native_before_ns native_after_ns observed_value hresult status'.split()]
FOOTER = 'recorded completed pending dropped calibration_failures output_dropped'.split()
STEPS = [('calibration', 'complete'), ('clock_anchor', 'complete'), ('signal_enqueue', 'enqueued'),
         ('queue_marker', 'complete'), ('fence_observation', 'ready_observed')]
PENDING = ('fence_observation', 'pending')
UINT_MAX = (1 << 64) - 1
NS = 1_000_000_000


def number(text, where):
    require(re.fullmatch('[0-9]{1,20}', text) and int(text) <= UINT_MAX, f'{where}: invalid uint64 {text!r}')
    return int(text)


def ticks(delta, frequency):
    # Never convert absolute ticks to double; the GPU marker can precede calibration.
    return delta * NS // frequency


def parse(path):
    events = {}
    setup = footer = None
    with path.open(encoding='utf-8-sig', newline='') as stream:
        rows = csv.reader(stream, strict=True)
        require(next(rows, []) == FIELDS, f'{path}: wrong ready trace header')
        for cells in rows:
            where = f'{path}:{rows.line_num}'
            require(cells and footer is None, f'{where}: empty row or data after shutdown')
            if cells[0] == '# ready_shutdown':
                require(len(cells) == 1 + len(FOOTER), f'{where}: malformed shutdown')
                footer = []
                for name, item in zip(FOOTER, cells[1:]):
                    key, sep, value = item.partition('=')
                    require(sep and key == name, f'{where}: malformed shutdown {name}')
                    footer.append(number(value, where))
                continue
            if cells[0].startswith('# '):
                continue
            require(len(cells) == len(FIELDS), f'{where}: truncated row')
            row = {k: v if k in ('kind', 'status') else number(v, where) for k, v in zip(FIELDS, cells)}
            require(row['hresult'] == 0, f"{where}: {row['kind']} HRESULT={row['hresult']}")
            if row['kind'] == 'setup':
                require(not setup and row['status'] == 'ready' and row['event'] == 0 and row['session'],
                        f'{where}: setup unavailable or repeated')
                setup = row
                continue
            require(setup and row['session'] == setup['session'] and row['event'] > 0, f'{where}: session/event mismatch')
            require(row['qpc_frequency'] == setup['qpc_frequency'] and 0 < row['qpc_frequency'] <= 10**12
                    and 0 < row['gpu_frequency'] <= 10**12, f'{where}: invalid clock frequency')
            events.setdefault(row['event'], []).append(row)
    require(events and footer is not None, f'{path}: missing events or ready_shutdown')
    require(footer == [len(events), len(events), 0, 0, 0, 0], f'{path}: incomplete ready_shutdown: {dict(zip(FOOTER, footer))}')
    require(min(events) == 1 and max(events) == len(events), f'{path}: event serial gap')
    return events


def check_event(rows):
    cal = rows[0]
    where = f"event {cal['event']} sequence {cal['sequence']}"
    steps = [(r['kind'], r['status']) for r in rows]
    require(steps == STEPS or steps == STEPS[:-1] + [PENDING, STEPS[-1]], f'{where}: incomplete or unordered event: {steps}')
    _, anchor, enqueue, marker, *polls = rows
    require(all(r[k] == cal[k] for r in rows for k in (*IDENTITY, 'gpu_frequency')), f'{where}: identity or frequency mismatch')
    require(cal['packet'] in (1, 2) and cal['queue_type'] in (0, 2) and cal['queue'] and cal['fence']
            and cal['value'] % 2 and cal['value'] != UINT_MAX, f'{where}: invalid packet, queue or ready fence')
    last = 0
    for row in [cal, anchor, enqueue, *polls]:
        require(last <= row['native_before_ns'] <= row['native_after_ns'] and row['native_before_ns'] > 0,
                f'{where}: native clock reversed or missing')
        last = row['native_after_ns']
    require(all((r['observed_value'] >= cal['value']) == (r['status'] == 'ready_observed')
                and r['observed_value'] != UINT_MAX for r in polls), f'{where}: contradictory fence observation')
    require(marker['gpu_tick'] and cal['gpu_tick'] and 0 < cal['qpc_tick'] <= anchor['qpc_tick'],
            f'{where}: missing or reversed calibration ticks')
    qpc_ns = ticks(cal['qpc_tick'] - anchor['qpc_tick'], cal['qpc_frequency'])
    gpu_ns = ticks(marker['gpu_tick'] - cal['gpu_tick'], cal['gpu_frequency'])
    mid = (anchor['native_before_ns'] + anchor['native_after_ns']) // 2
    width = anchor['native_after_ns'] - anchor['native_before_ns']
    call = cal['native_after_ns'] - cal['native_before_ns']
    # Diagnostic sanity guard only, not an assertion of GetClockCalibration accuracy.
    residual = max(0, cal['native_before_ns'] - mid - qpc_ns, mid + qpc_ns - cal['native_after_ns'])
    marker_ns = mid + qpc_ns + gpu_ns
    require(residual <= width + 1_000_000 and 0 < marker_ns <= polls[0]['native_after_ns'] + width + call + 1_000_000,
            f'{where}: implausible clock mapping')
    return dict(marker_ns=marker_ns, enqueue_start_ns=enqueue['native_before_ns'], enqueue_end_ns=enqueue['native_after_ns'],
                pending_poll_ns=polls[0]['native_before_ns'] if len(polls) == 2 else 'NA',
                ready_poll_end_ns=polls[-1]['native_after_ns'], calibration_call_ns=call,
                anchor_span_ns=width, calibration_residual_ns=residual)


def review(ready, frames):
    window, ordered = read_frames(frames)
    events = parse(ready)
    queues, fences, lighting = {}, {}, {}
    source = None
    for event in sorted(events):
        rows = events[event]
        times = check_event(rows)
        cal, anchor, _, marker = rows[:4]
        sequence = cal['sequence']
        where = f'event {event} sequence {sequence}'
        previous = queues.get(cal['queue'])
        if previous:
            old, old_anchor, _, old_marker = previous[:4]
            require(all(cal[k] == old[k] for k in ('gpu_frequency', 'adapter', 'queue_type')), f'{where}: queue identity or frequency changed')
            require(cal['native_before_ns'] >= old_anchor['native_after_ns'] and cal['qpc_tick'] >= old_anchor['qpc_tick']
                    and cal['gpu_tick'] >= old['gpu_tick'] and marker['gpu_tick'] > old_marker['gpu_tick'],
                    f'{where}: clock rollback or duplicate marker')
            dq = ticks(cal['qpc_tick'] - old['qpc_tick'], cal['qpc_frequency'])
            dg = ticks(cal['gpu_tick'] - old['gpu_tick'], cal['gpu_frequency'])
            dn = anchor['native_before_ns'] - old_anchor['native_before_ns']
            da = ticks(anchor['qpc_tick'] - old_anchor['qpc_tick'], cal['qpc_frequency'])
            slack = sum(r['native_after_ns'] - r['native_before_ns'] for r in (anchor, old_anchor))
            require(abs(dq - dg) <= 1_000_000 + dq // 100 and abs(da - dn) <= slack + 2 * (NS // cal['qpc_frequency'] + 1),
                    f'{where}: clock frequency inconsistent with elapsed ticks')
        queues[cal['queue']] = rows
        key = cal['packet'], cal['generation'], cal['fence']
        require(cal['value'] > fences.get(key, 0), f'{where}: fence value rollback')
        fences[key] = cal['value']
        if cal['packet'] != 1:
            continue
        if source is None:
            source = cal['queue']
        require(source == cal['queue'] and sequence not in lighting and (not lighting or sequence > next(reversed(lighting))),
                f'{where}: duplicate/reversed lighting sequence or changed producer queue')
        lighting[sequence] = {k: cal[k] for k in (*IDENTITY, 'gpu_frequency', 'qpc_frequency')} | times
    result = []
    for frame in ordered:
        seq = frame.identity.sequence
        require(seq in lighting, f'{window}: missing lighting ready sequence {seq}')
        result.append(dict(frame=frame.identity.frame, camera=frame.identity.camera) | lighting[seq])
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ready', type=Path, required=True, help='native.csv.ready.csv')
    parser.add_argument('--frames', type=Path, required=True, help='tails/frames.csv')
    args = parser.parse_args(argv)
    try:
        result = review(args.ready, args.frames)
    except (DataError, OSError, UnicodeError, csv.Error) as exc:
        print(f'ready clock review: {exc}', file=sys.stderr)
        return 1
    print(f'# {len(result)} lighting sequences; D3D12 GetClockCalibration -> QPC -> RtrDiagnostics::Now (steady_clock ns).')
    print('# marker_ns estimates producer-list tail, not hardware Signal time. Enqueue and poll are CPU observations only.')
    print('# Anchor midpoint uncertainty: half anchor_span_ns plus tick rounding; calibration call and residual are not exact error bounds.')
    print('# Frame join by sequence only. No absolute Java/GL calibration; do not sum or subtract across clock domains.')
    writer = csv.DictWriter(sys.stdout, fieldnames=list(result[0]), lineterminator='\n')
    writer.writeheader()
    writer.writerows(result)
    return 0


if __name__ == '__main__':
    sys.exit(main())
