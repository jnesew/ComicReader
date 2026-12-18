#!/usr/bin/env python3
"""Offline analysis of one benchmark ZIP (protocols 1 and 2). Never pools different devices/runs."""
import argparse
import collections
import json
import math
import re
import statistics
import struct
import zipfile


def number(value):
    return value if isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) else None


def median(values):
    values = [v for v in values if number(v) is not None]
    return statistics.median(values) if values else None


def difference(a, b):
    return float(a - b) if number(a) is not None and number(b) is not None else None


def cell(value):
    if value is None:
        return '—'
    if isinstance(value, float):
        return f'{value:+.2f}'
    return str(value).replace('|', '\\|').replace('\n', ' ')


def key(case):
    return case['policy'], case['fixture'], case['mode'], case['repeat'], case.get('target_viewports_per_second', 0)


def workload(fixture, mode, speed):
    return f'{fixture} / {mode}' + (f' @ {speed} viewport/s' if speed else '')


def completed(case):
    return (case.get('status') == 'completed' and case.get('repeat', -1) >= 0
            and case.get('readiness_timeouts', 0) == 0
            and case.get('metrics', {}).get('render_failures', 0) == 0
            and (not case.get('session_reuse') or case.get('completed_cycles') == case.get('planned_cycles')))


def frame_valid(frame):
    return (isinstance(frame, dict) and frame.get('count', 0) > 0 and frame.get('valid', True)
            and frame.get('dropped_reports', frame.get('dropped_reports_associated_with_callbacks', 0)) == 0
            and frame.get('frame_buffer_overflow', 0) == 0)


# Trace format 1. All timestamps share System.nanoTime with the per-action windows.
QUEUE, START, DECODED, FINISH, FAILED, PROMOTE, VISIBLE, OPTIONAL, HISTORY, EVICT, DENIED, HIT, MISS, FRAME, GUARD, DISPATCH, STALE = range(1, 18)
REASONS = ('unknown', 'owner cap', 'visible cap', 'session cap', 'optional cap', 'priority',
           'pressure', 'native deficit', 'clear', 'release', 'decoder', 'admission', 'publication')
RECORD = struct.Struct('>18q')


def percentile(values, fraction=.95):
    return sorted(values)[math.ceil(len(values) * fraction) - 1] if values else None


def analyze_trace(raw, case, actions):
    """Track complete geometry and task identity. A draw observation is not a displayed frame."""
    count = case.get('trace_events')
    if (case.get('trace_format') != 1 or case.get('trace_dropped') != 0 or type(count) is not int
            or not 1 <= count <= 16384 or len(raw) != RECORD.size * count):
        raise ValueError('Missing, truncated or overflowing trace')
    windows = sorted((a['start_nanos'], a['end_nanos'], a['action']) for a in actions)
    window = 0
    tasks, states, running, removed, published = {}, {}, {}, {}, {}
    observations, eviction_counts, guards, bands = (collections.Counter() for _ in range(4))
    waits, decodes, first_draw, delays, reuse = [], [], [], [], []
    gaps, exact, by_action = [], [], collections.defaultdict(list)
    per_action = collections.defaultdict(collections.Counter)
    worst = None
    gap_start = detail_start = previous = None
    discarded = {}
    retries = []
    stale_prefetch = 0
    peak = frames = overlaps = demanded = prepared = trimmed = simulated = injected = 0
    for row in RECORD.iter_unpack(raw):
        now, event = row[:2]
        if (previous is not None and now < previous) or not QUEUE <= event <= STALE:
            raise ValueError('Invalid event order or type')
        previous = now
        while window < len(windows) and now >= windows[window][1]:
            window += 1
        action = windows[window][2] if window < len(windows) and windows[window][0] <= now else 'between'
        if event == FRAME:
            frames += 1
            missing, uncovered = row[3:5]
            if not 0 <= uncovered <= missing <= 10**9:
                raise ValueError('Invalid frame coverage')
            peak = max(peak, uncovered)
            if uncovered > 10000:
                per_action[action]['uncovered draws'] += 1
            if uncovered > 10000:
                if gap_start is None:
                    gap_start, label = now, action
            elif gap_start is not None:
                gaps.append((now - gap_start) / 1e6)
                by_action[label].append(gaps[-1])
                gap_start = None
            if missing > 10000:
                if detail_start is None:
                    detail_start = now
            elif detail_start is not None:
                exact.append((now - detail_start) / 1e6)
                detail_start = None
            continue
        if event == GUARD:
            real, room, freed, probe = row[2], row[3], row[11], row[17]
            if probe and room < real:
                injected += 1
                simulated += freed
                guards['probe'] += 1
            else:
                if worst is None or freed > worst[1][11]:
                    worst = (action, row)
                trimmed += freed
                per_action[action]['refusals'] += 1
                per_action[action]['trimmed'] += freed
                guards['pressure' if room == -(2**63) else 'native' if room < 0 else 'growth'] += 1
            continue
        key, owner, task, value = row[2:10], row[2], row[10], row[11]
        if owner not in range(3):
            raise ValueError('Unknown document slot')
        if event == QUEUE:
            tasks[task] = [key, value, now, None, None]
            states[key] = ('queued', task)
            if value != 3 and owner in running and tasks[running[owner]][1] == 3:
                overlaps += 1
        elif event in (DISPATCH, START, DECODED, FINISH, FAILED, STALE, PROMOTE):
            if task not in tasks or tasks[task][0] != key:
                raise ValueError('Missing or mismatched task')
            entry = tasks[task]
            current = states.get(key, (None, None))[1] == task
            if event == DISPATCH:
                running[owner] = task
                if entry[1] != 3:
                    waits.append((now - entry[2]) / 1e6)
            elif event == START:
                entry[3] = now
                prior = discarded.pop(key, None)
                if prior and 0 <= entry[2] - prior[0] <= 5_000_000:
                    retries.append(prior[1])
                if current:
                    states[key] = ('decoding', task)
                if key in removed:
                    reuse.append((now - removed.pop(key)) / 1e6)
                    per_action[action]['re-decodes'] += 1
            elif event == DECODED:
                if entry[3] is None:
                    raise ValueError('Decode without start')
                entry[4] = now
                if entry[1] != 3:
                    decodes.append((now - entry[3]) / 1e6)
                if current:
                    states[key] = ('awaiting publish', task)
            elif event == FINISH:
                if current:
                    states[key] = ('cancelled', None)
                if running.get(owner) == task:
                    del running[owner]
                del tasks[task]
            elif event == PROMOTE:
                demanded += 1
            else:
                if event == STALE and entry[1] == 3 and entry[4] is not None:
                    stale_prefetch += 1
                    discarded[key] = (now, (entry[4] - entry[3]) / 1e6)
                if current:
                    states[key] = ('failed' if event == FAILED else 'stale', None)
        elif event in (VISIBLE, OPTIONAL, HISTORY):
            active = tasks.get(running.get(owner))
            if active and active[0] == key and active[4] is not None:
                delays.append((now - active[4]) / 1e6)
                active[4] = None
            if event == VISIBLE:
                published[key] = now
            elif event == OPTIONAL:
                prepared += 1
            states[key] = ('resident', None)
        elif event == HIT:
            if key in published:
                first_draw.append((now - published.pop(key)) / 1e6)
        elif event in (EVICT, DENIED):
            if not 0 < value < len(REASONS):
                raise ValueError('Unknown removal or refusal reason')
            reason = REASONS[value]
            if event == EVICT:
                removed[key] = now
                eviction_counts[reason] += 1
                published.pop(key, None)
            if not task or states.get(key, (None, None))[1] == task:
                states[key] = (('evicted ' if event == EVICT else 'denied ') + reason, None)
        elif event == MISS and row[12] > 0:
            state = states.get(key, ('unseen', None))[0]
            observations[state] += 1
            per_action[action]['miss ' + state] += 1
            band = min(2, max(0, 3 * row[13] // max(1, case['viewport_height'])))
            bands[band] += row[12]
    if not frames:
        raise ValueError('No draw observations')
    return dict(per_action=per_action, worst=worst, retries=retries, stale_prefetch=stale_prefetch,
                gaps=gaps, exact=exact, peak=peak / 1e7, open_gap=gap_start is not None,
                by_action=by_action, states=observations, bands=bands, evicted=eviction_counts,
                guards=guards, trimmed=trimmed, simulated=simulated, injected=injected,
                reuse=reuse, waits=waits, decodes=decodes, delays=delays, first_draw=first_draw,
                overlaps=overlaps, demanded=demanded, prepared=prepared)


def diagnostic_report(cases, actions, table, emit, include_actions):
    emit('\nDiagnostic traces use draw completion times. Uncovered means no cached fallback. '
         'A gap can span multiple draws. These data cannot confirm physical tearing.\n')
    gap_rows, cache_rows, timing_rows, env_rows, recovery_rows = [], [], [], [], []
    paired = {}
    refusal_rows, detail_rows = [], []
    for c in cases:
        if not completed(c):
            continue
        name = c['case_id']
        before, after = c.get('environment_before', {}), c.get('environment_after', {})
        def change(k):
            return difference(after.get(k), before.get(k))
        def span(k):
            return f"{before.get(k, '—')} → {after.get(k, '—')}"
        env_rows.append((name, span('charging'), span('plugged'), span('battery_celsius'), span('thermal_status'),
                         change('gc-count'), change('blocking-gc-count'), change('gc-time')))
        if c['policy'] == 'reader_candidate':
            continue
        trace = c.get('_trace')
        if not trace:
            emit('Trace excluded for ' + cell(name) + ' · ' + cell(c.get('_trace_error', 'unavailable')))
            continue
        paired[key(c)] = c
        gaps = trace['gaps']
        longest = max(trace['by_action'], key=lambda a: max(trace['by_action'][a]), default=None)
        bands = trace['bands']
        total = sum(bands.values())
        gap_rows.append((name, len(gaps), median(gaps), percentile(gaps), max(gaps, default=None), longest,
                         '/'.join(str(sum(x >= t for x in gaps)) for t in (16.7, 33, 50, 100)),
                         trace['peak'], percentile(trace['exact']), trace['open_gap'],
                         '/'.join(f'{100 * bands[i] / total:.0f}' for i in range(3)) if total else None,
                         dict(trace['states'])))
        if trace['worst']:
            action, row = trace['worst']
            def mib(index):
                return row[index] / 2**20 if row[index] >= 0 else None
            room = row[2] / 2**20 if row[2] != -(2**63) else 'pressure'
            refusal_rows.append((name, action, room, *(mib(i) for i in (4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14))))
        if include_actions:
            for action, values in trace['per_action'].items():
                detail_rows.append((name, action, values['uncovered draws'], max(trace['by_action'].get(action, ()), default=None),
                                    values['refusals'], values['trimmed'] / 2**20, values['re-decodes'],
                                    {k[5:]: v for k, v in values.items() if k.startswith('miss ')}))
        reuse = trace['reuse']
        cache_rows.append((name, dict(trace['guards']), trace['trimmed'] / 2**20, trace['injected'],
                           trace['simulated'] / 2**20, dict(trace['evicted']), len(reuse),
                           sum(x <= 50 for x in reuse), sum(x <= 100 for x in reuse)))
        timing_rows.append((name, *(percentile(trace[k]) for k in ('waits', 'decodes', 'delays', 'first_draw')),
                            trace['overlaps'], trace['prepared'], trace['demanded']))
    table(['Case', 'Closed gaps', 'Median ms', 'p95 ms', 'Max ms', 'Longest began in',
           '≥16.7/33/50/100 ms', 'Peak uncovered %', 'Exact gap p95 ms', 'Open at end',
           'Top/mid/bottom %', 'Last state at uncovered tile draws'], gap_rows)
    emit('\nVertical bands use clipped tile centers weighted by uncovered pixels per draw. '
         'State counts describe observations, including repeated draws of the same tile.\n')
    table(['Case', 'Refusals', 'Natural trim MiB', 'Probe lowered headroom', 'Probe trim MiB',
           'Evictions by reason', 'Re-decodes', '≤50 ms', '≤100 ms'], cache_rows)
    emit('\nQueue and decode timings cover visible work. Publish delay includes optional work. '
         'Overlap counts visible enqueues while the same document was processing speculative work.\n')
    table(['Case', 'Queue p95 ms', 'Decode p95 ms', 'Decoded to publish p95 ms', 'Visible to draw p95 ms',
           'Overlap', 'Optional publications', 'Prefetch demanded in flight'], timing_rows)
    if refusal_rows:
        emit('\nLargest natural trim per case, or the first real refusal if nothing was trimmed. Sizes in MiB.\n')
        table(['Case', 'Action', 'Headroom', 'Request', 'Reserved', 'Growth', 'Visible', 'Backing',
               'Decoding', 'Optional before', 'Trimmed', 'Java free', 'Native', 'System free'], refusal_rows)
    if detail_rows:
        emit('\nActions with uncovered draws, natural refusals or re-decodes. Repeated names are combined.\n')
        table(['Case', 'Action', 'Uncovered draws', 'Longest gap starting here ms', 'Refusals',
               'Trimmed MiB', 'Re-decodes', 'Last state at uncovered tile draws'], detail_rows)
    recovery = collections.defaultdict(list)
    for a in actions:
        if a['action'].startswith('recovery_') and a.get('status') == 'completed':
            recovery[a['case_id']].append(a)
    for identity, c in paired.items():
        if identity[0] != 'trace_deficit':
            continue
        control = paired.get(('trace_reader', *identity[1:]))
        trace = c['_trace']
        if not control or not trace['injected'] or not trace['simulated']:
            emit('No matched induced trim for ' + cell(c['case_id']) + '.')
            continue
        left, right = recovery[c['case_id']], recovery[control['case_id']]
        def profile(rows):
            return [(a['action'], a['occurrence']) for a in rows]
        if not left or profile(left) != profile(right):
            emit('Incomplete recovery actions for ' + cell(c['case_id']) + '.')
            continue
        def total(rows, field):
            return sum(a['metrics_delta'][field] for a in rows)
        recovery_rows.append((c['case_id'], trace['simulated'] / 2**20,
                              *(total(left, k) - total(right, k) for k in
                                ('decoded_tiles', 'decode_ms', 'uncovered_area_ms', 'exact_missing_area_ms'))))
    if recovery_rows:
        emit('\nRecovery actions only, simulated deficit minus matched real-monitor trace. '
             'Only probes that lowered headroom and removed pixels are included.\n')
        table(['Case', 'Probe trim MiB', 'Δ decodes', 'Δ decode ms', 'Δ uncovered ms', 'Δ exact gap ms'], recovery_rows)
    emit('\nCase environment snapshots. GC counters are process-wide. Battery temperature is distinct from thermal status.\n')
    table(['Case', 'Charging', 'Plug type', 'Battery °C', 'Thermal status', 'GCs', 'Blocking GCs', 'GC ms'], env_rows)


EXPERIMENTS = ('experiments', 'crossings', 'nav_return', 'nav_forward')


def stage(metadata):
    return metadata.get('suite', '').removeprefix('smoke_')


def read_report(archive, names, prefix):
    def read(name, optional=False):
        name = prefix + name
        count = names[name]
        if count == 0 and optional:
            return b''
        if count != 1:
            raise ValueError(f'Missing or duplicate report entry: {name}')
        if archive.getinfo(name).file_size > 32 * 1024 * 1024:
            raise ValueError(f'Report entry exceeds 32 MiB: {name}')
        return archive.read(name)
    metadata = json.loads(read('run.json'))
    state = json.loads(read('state.json'))
    if metadata.get('schema') not in (1, 2):
        raise ValueError('Unsupported report schema')
    if metadata['schema'] == 2 and metadata.get('protocol') != 'render-bench-2':
        raise ValueError('Unsupported benchmark protocol')
    def lines(name, optional=False):
        result = [json.loads(line) for line in read(name, optional).splitlines() if line]
        if len(result) > 50000 or any(not isinstance(x, dict) for x in result):
            raise ValueError(f'Invalid or excessive records: {name}')
        return result
    cases = lines('cases.jsonl')
    actions = lines('actions.jsonl', True)
    checkpoints = lines('checkpoints.jsonl', True)
    identities = [key(c) for c in cases]
    if len(identities) != len(set(identities)):
        raise ValueError('Duplicate case identity; refusing ambiguous baseline pairing')
    identities = [(a['case_id'], a['cycle'], a['action'], a['occurrence']) for a in actions]
    if len(identities) != len(set(identities)):
        raise ValueError('Duplicate action identity')
    if stage(metadata) in ('diagnostics', *EXPERIMENTS):
        seen = set()
        for case in cases:
            if not completed(case) or case['policy'] not in (
                    'trace_deficit', 'trace_reader', 'trace_continuity', 'trace_coverage', 'trace_retention',
                    'trace_boundary', 'trace_transition'):
                continue
            case.pop('_trace', None)
            sequence = case['session_sequence']
            if type(sequence) is not int or not 1 <= sequence <= 28 or sequence in seen:
                raise ValueError('Invalid or duplicate trace sequence')
            seen.add(sequence)
            try:
                case['_trace'] = analyze_trace(read(f'trace-{sequence}.bin'), case,
                                               [a for a in actions if a['case_id'] == case['case_id']])
            except ValueError as error:
                case['_trace_error'] = str(error)
    return metadata, state, cases, actions, checkpoints


def analyze(path, include_actions=False):
    with zipfile.ZipFile(path) as archive:
        names = collections.Counter(archive.namelist())
        folders = sorted({name.rsplit('/', 1)[0] + '/' for name in names
                          if re.fullmatch(r'runs/[0-9]+/run\.json', name)})
        if not folders:
            return format_report(*read_report(archive, names, ''), include_actions)
        if 'run.json' in names:
            raise ValueError('Mixed flat report and run history')
        reports = []
        failures = []
        for prefix in folders:
            try:
                report = read_report(archive, names, prefix)
                metadata = report[0]
                title = f"## {prefix} · {cell(metadata.get('suite', 'unknown'))}"
                if 'batch' in metadata:
                    title += f" · batch {cell(metadata['batch'])} · {cell(metadata['stage'])}/{cell(metadata['stage_count'])}"
                reports.append(title + '\n\n' + format_report(*report, include_actions))
            except (ValueError, KeyError, TypeError, zipfile.BadZipFile) as error:
                # A killed run may lack state or end halfway through a record.
                failures.append(f'{prefix} skipped incomplete or invalid report ({error})')
        if not reports:
            raise ValueError('\n'.join(failures))
        return '\n\n'.join(failures + reports)


def experiment_report(cases, actions, table, emit):
    rows, turns = [], []
    for c in cases:
        if not completed(c) or not c.get('_trace'):
            continue
        t = c['_trace']
        m = c['metrics']
        rows.append((c['case_id'], c['policy_order'] + 1, m['continued_prefetches'], m.get('boundary_holds'),
                     m['deferred_refinements'], m['protected_candidates'], t['stale_prefetch'],
                     len(t['retries']), sum(t['retries']), max(t['by_action'].get('flick_train', ()), default=None)))
        if c['mode'] != 'single':
            continue
        for a in actions:
            if a['case_id'] != c['case_id'] or a['status'] != 'completed':
                continue
            if a['action'] in ('return_neighbor', 'continue_forward') or (a['action'] == 'oscillate' and a['occurrence'] == 0):
                page = str(a['end_page']) + '/'
                def tiles(layer):
                    entries = a.get('tiles_at_start', {}).get(layer)
                    return None if entries is None else sum(v for k, v in entries.items() if k.startswith(page))
                turns.append((c['case_id'], a['action'], a['end_page'], tiles('visible'), tiles('optional'),
                              a.get('ready_ms'), a['metrics_delta'].get('uncovered_area_ms')))
    emit('\nExperiment activity per pass. Counters are consecutive plan renewals, covered detail '
         'deferrals and protected eviction candidates. Boundary holds count eligible plan passes paused at an edge. A tile may be counted repeatedly. '
         'Retries count stale completed prefetches queued again within 5 ms that began decoding. '
         'Discarded ms counts their original decode time.\n')
    table(['Case', 'Order', 'Renewals', 'Boundary holds', 'Deferrals', 'Protected', 'Stale prefetch', 'Retries',
           'Discarded ms', 'Longest flick gap ms'], rows)
    if turns:
        emit('\nDestination residency before the first turn after returning and after continuing. '
             'Counts include all sample levels.\n')
        table(['Case', 'Action', 'Page index', 'Visible cache', 'Optional cache', 'Ready ms', 'Uncovered ms'], turns)


def navigation_report(suite, cases, actions, table, emit):
    target = 'continue_forward' if suite == 'nav_forward' else 'return_neighbor'
    by_case = collections.defaultdict(list)
    for action in actions:
        if action['status'] == 'completed':
            by_case[action['case_id']].append(action)

    def route(case):
        events = by_case[case['case_id']]
        start = next((a for a in events if a['action'] == 'skip_neighbor'), None)
        turn = next((a for a in events if a['action'] == target), None)
        if not start or not turn:
            return None
        tiles = start.get('tiles_at_start', {}).get('neighbor_tiles', [])
        return sorted(tiles), turn, turn.get('protected_at_start')

    controls = {key(c)[1:]: c for c in cases if completed(c) and c['policy'] == 'trace_reader'}
    rows = []
    for c in cases:
        if c['policy'] != 'trace_retention' or not completed(c):
            continue
        ref = controls.get(key(c)[1:])
        measured = route(c)
        control = route(ref) if ref else None
        if not measured or not control:
            continue
        tiles, turn, protected = measured
        initial, base, _ = control
        if not tiles or not initial:
            reason = 'empty start'
        elif tiles != initial:
            reason = 'different tiles'
        elif not protected:
            reason = 'no protection observed'
        else:
            reason = 'matched opportunity'
        delta = difference(turn.get('ready_ms'), base.get('ready_ms'))
        rows.append((c['fixture'], c['repeat'] + 1, len(initial), len(tiles), protected, reason,
                     base.get('ready_ms'), turn.get('ready_ms'), delta if reason == 'matched opportunity' else None))
    emit(f'\n{target} after skipping page index 1. Only identical nonempty starting tiles and observed '
         'protection before the turn qualify for the last column. Other timings are descriptive.\n')
    table(['Fixture', 'Pass', 'Control tiles', 'Retention tiles', 'Protected', 'Evidence',
           'Control ms', 'Retention ms', 'Qualified Δ ms'], rows)


def format_report(metadata, state, cases, actions, checkpoints, include_actions):
    out = []
    emit = out.append
    def table(headers, rows):
        emit('| ' + ' | '.join(headers) + ' |')
        emit('| ' + ' | '.join('---' for _ in headers) + ' |')
        for row in rows:
            emit('| ' + ' | '.join(cell(v) for v in row) + ' |')
    emit(f'Device: {cell(metadata["model"])}; API {metadata["api"]}; source {cell(metadata["source"])}; run {cell(state["status"])}')
    emit(f'Protocol: {metadata.get("protocol", "legacy-1")}; app heap: {metadata.get("heap_limit_bytes", 0) / 2**20:.1f} MiB')
    emit('Within-run paired comparisons. Negative deltas mean less time/work. Samples are descriptive, not statistical confidence.\n')
    if 'seam_probe' in state:
        probe = state['seam_probe']
        if not isinstance(probe, dict) or 'software' not in probe:
            raise ValueError('Missing software seam sample')
        for path in ('software', 'hardware'):
            if path not in probe:
                continue
            row = probe[path]
            if not isinstance(row, dict) or not all(type(row.get(k)) is int and row[k] >= 0
                    for k in ('frames', 'incomplete_frames', 'unexpected_pixels')):
                raise ValueError('Invalid seam sample')
            if not row['frames'] or row['incomplete_frames'] > row['frames']:
                raise ValueError('Invalid seam frame count')
            emit(f"Fractional strip ({path}): {row['frames']} draws, {row['incomplete_frames']} "
                 f"without exact detail, {row['unexpected_pixels']} unexpected pixels on exact draws.")
    statuses = collections.Counter(c.get('status', 'unknown') for c in cases)
    emit('Case statuses: ' + str(dict(statuses)))
    emit(f'Completed measured cases eligible for pairing: {sum(completed(c) for c in cases)}; action records: {len(actions)}; sustained checkpoints: {len(checkpoints)}.')
    if state.get('status') == 'completed_with_case_errors':
        emit('RUN FINISHED WITH CASE ERRORS: failed/timed-out cases are excluded; inspect statuses.')
    elif state.get('status') != 'completed':
        emit('RUN INCOMPLETE: recorded completed cases may be inspected; this run is not a passing battery.')
    invalid_frames = sum(1 for c in cases if completed(c) and (c.get('frame_error') or not frame_valid(c.get('frames'))))
    emit(f'Completed cases with unavailable/incomplete frame diagnostics: {invalid_frames}.')
    emit('')
    turns = metadata.get('suite') in ('turns', 'smoke_turns')
    diagnostic = metadata.get('suite') in ('diagnostics', 'smoke_diagnostics')
    experiments = stage(metadata) in EXPERIMENTS
    reference = 'reader_candidate' if turns or diagnostic else 'baseline_high'
    if stage(metadata) == 'comparison':
        reference = 'origin_reader'
        emit('Renderer-only comparison against ' + cell(metadata.get('origin_renderer')) +
             ' with a shared benchmark and document loader.')
    if experiments:
        reference = 'trace_reader'
        emit('All arms use tracing and the real memory monitor. Negative deltas favor the experiment for time and exposure.')
    if diagnostic:
        emit('Use trace_reader vs reader_candidate for instrumentation cost. '
             'trace_deficit also includes a simulated probe. See the matched recovery table below.')
    emit('Reference policy: ' + reference)
    baseline = {key(c)[1:]: c for c in cases if completed(c) and c['policy'] == reference}
    paired_ids = set()
    groups = collections.defaultdict(list)
    excluded = collections.Counter()
    for case in cases:
        if case.get('repeat', -1) < 0 or case['policy'] == reference:
            continue
        ref = baseline.get(key(case)[1:])
        if not completed(case) or ref is None:
            excluded[case['policy']] += 1
            continue
        if stage(metadata) == 'comparison':
            geometry = ('page_sizes', 'viewport_width', 'viewport_height', 'initial_zoom_mode')
            if (not metadata.get('origin_renderer') or ref.get('renderer_source') != metadata['origin_renderer']
                    or case.get('renderer_source') != metadata.get('source') or not case.get('page_sizes')
                    or any(case.get(field) != ref.get(field) for field in geometry)):
                excluded[case['policy']] += 1
                continue
        paired_ids.update((case['case_id'], ref['case_id']))
        groups[case['policy'], case['fixture'], case['mode'], case.get('target_viewports_per_second', 0)].append((case, ref))
    rows = []
    for (policy, fixture, mode, speed), pairs in sorted(groups.items()):
        frames = [(a['frames'], b['frames']) for a, b in pairs if not a.get('frame_error') and not b.get('frame_error')
                  and frame_valid(a.get('frames')) and frame_valid(b.get('frames'))]
        ratios = [100 * (a['metrics']['decode_ms'] / b['metrics']['decode_ms'] - 1)
                  for a, b in pairs if b['metrics'].get('decode_ms', 0) > 0]
        rows.append((policy, workload(fixture, mode, speed), len(pairs),
                     median(difference(a.get('ready_p95_ms'), b.get('ready_p95_ms')) for a, b in pairs),
                     median(difference(a['metrics'].get('exact_missing_area_ms'), b['metrics'].get('exact_missing_area_ms')) for a, b in pairs),
                     median(ratios), len(frames),
                     median(difference(a.get('duration_p95_bin_ms'), b.get('duration_p95_bin_ms')) for a, b in frames),
                     f'{sum(a["misses"] for a, _ in frames)}/{sum(a["count"] for a, _ in frames)} vs '
                     f'{sum(b["misses"] for _, b in frames)}/{sum(b["count"] for _, b in frames)}' if frames else None))
    table(['Policy', 'Workload', 'Pairs', 'Δ case ready p95 ms', 'Δ exact-gap area ms', 'Δ decode %', 'Frame pairs', 'Δ frame p95 bin ms', 'Candidate vs baseline misses/reports'], rows)
    coverage_rows = []
    for (policy, fixture, mode, speed), pairs in sorted(groups.items()):
        supported = [(a, b) for a, b in pairs if all(number(c['metrics'].get('uncovered_area_ms')) is not None for c in (a, b))]
        if supported:
            coverage_rows.append((policy, workload(fixture, mode, speed), len(supported),
                                  median(a['metrics']['uncovered_area_ms'] for a, _ in supported),
                                  median(b['metrics']['uncovered_area_ms'] for _, b in supported),
                                  median(difference(a['metrics']['uncovered_area_ms'], b['metrics']['uncovered_area_ms']) for a, b in supported),
                                  median(difference(a['metrics'].get('fallback_area_ms'), b['metrics'].get('fallback_area_ms')) for a, b in supported)))
    if coverage_rows:
        emit('\nCoverage separates uncovered placeholders from cached fallback; neither uses the comic pixel colors:\n')
        table(['Policy', 'Workload', 'Pairs', 'Candidate uncovered ms', 'Baseline uncovered ms', 'Δ uncovered ms', 'Δ fallback ms'], coverage_rows)
    if excluded:
        emit('\nExcluded failed/interrupted/timed-out/unpaired candidate cases: ' + str(dict(excluded)))
    if include_actions and actions:
        eligible = {c['case_id']: c for c in cases if c['case_id'] in paired_ids}
        base_actions = {}
        action_groups = collections.defaultdict(list)
        for action in actions:
            c = eligible.get(action['case_id'])
            if c and c['policy'] == reference and action.get('status') == 'completed':
                base_actions[(*key(c)[1:], action['cycle'], action['action'], action['occurrence'])] = action
        for action in actions:
            c = eligible.get(action['case_id'])
            if not c or c['policy'] == reference or action.get('status') != 'completed':
                continue
            ref = base_actions.get((*key(c)[1:], action['cycle'], action['action'], action['occurrence']))
            if ref is not None:
                label = action['action']
                if ((turns and label in ('next', 'reverse', 'anchor_forward', 'anchor_reverse')) or
                        ((diagnostic or experiments) and label in ('jump_revisit', 'oscillate', 'anchor_revisit', 'recovery_turn', 'sequential'))):
                    label += f" #{action['occurrence'] + 1}"
                action_groups[c['policy'], c['fixture'], c['mode'], c.get('target_viewports_per_second', 0), label].append((action, ref))
        emit('\nAction windows (readiness kind is preserved in raw records; scroll readiness includes settling after lift):\n')
        rows = []
        for (policy, fixture, mode, speed, action), pairs in sorted(action_groups.items()):
            ff = [(a['frames'], b['frames']) for a, b in pairs if frame_valid(a.get('frames')) and frame_valid(b.get('frames'))]
            def phase_delta(phase):
                return median(difference(a.get('phases', {}).get(phase, {}).get('p95_bin_ms'),
                                         b.get('phases', {}).get(phase, {}).get('p95_bin_ms')) for a, b in ff)
            rows.append((policy, workload(fixture, mode, speed), action, len(pairs),
                         median(difference(a.get('ready_ms'), b.get('ready_ms')) for a, b in pairs),
                         median(difference(a['metrics_delta'].get('exact_missing_area_ms'), b['metrics_delta'].get('exact_missing_area_ms')) for a, b in pairs),
                         phase_delta('draw'), phase_delta('sync'), phase_delta('command_issue'), phase_delta('gpu')))
        table(['Policy', 'Workload', 'Action', 'Pairs', 'Δ ready ms', 'Δ exact-gap ms', 'Δ draw p95', 'Δ sync p95', 'Δ commands p95', 'Δ GPU p95'], rows)
        motion_rows = []
        for (policy, fixture, mode, speed, action), pairs in sorted(action_groups.items()):
            motions = [(a['motion'], b['motion']) for a, b in pairs if 'motion' in a and 'motion' in b]
            if motions:
                motion_rows.append((policy, workload(fixture, mode, speed), action, len(motions),
                                    median(a.get('delivered_viewports_per_second') for a, _ in motions),
                                    median(b.get('delivered_viewports_per_second') for _, b in motions),
                                    median(difference(a['metrics_delta'].get('uncovered_area_ms'), b['metrics_delta'].get('uncovered_area_ms')) for a, b in motions),
                                    median(difference(a['metrics_delta'].get('exact_missing_area_ms'), b['metrics_delta'].get('exact_missing_area_ms')) for a, b in motions)))
        if motion_rows:
            emit('\nSpeed ladder: exposure during delivered motion only, excluding the catch-up wait. '
                 'Inspect delivered speeds and distances before comparing nominal targets; endpoint clamping or host/UI delays can change delivery.\n')
            table(['Policy', 'Workload', 'Action', 'Pairs', 'Candidate actual viewport/s', 'Baseline actual viewport/s', 'Δ moving uncovered ms', 'Δ moving exact-gap ms'], motion_rows)
    if experiments:
        experiment_report(cases, actions, table, emit)
    if stage(metadata) in ('nav_return', 'nav_forward'):
        navigation_report(stage(metadata), cases, actions, table, emit)
    if diagnostic or experiments:
        diagnostic_report(cases, actions, table, emit, include_actions)
    if checkpoints:
        emit('\nSustained-session diagnostics (first/last cycle samples, not leak proof; incomplete cases remain partial):\n')
        groups = collections.defaultdict(list)
        case_index = {c.get('case_id'): c for c in cases}
        for checkpoint in checkpoints:
            groups[checkpoint['case_id']].append(checkpoint)
        rows = []
        for case_id, records in sorted(groups.items()):
            records.sort(key=lambda r: r['cycle'])
            if len({r['cycle'] for r in records}) != len(records):
                raise ValueError('Duplicate sustained cycle checkpoint')
            first, last = records[0], records[-1]
            rows.append((case_id, case_index.get(case_id, {}).get('status', 'partial'), len(records),
                         first['memory']['native_allocated_bytes'] / 2**20,
                         last['memory']['native_allocated_bytes'] / 2**20,
                         first['shared_bytes'] / 2**20, last['shared_bytes'] / 2**20))
        table(['Case', 'Status', 'Cycles', 'First native MiB', 'Last native MiB', 'First shared MiB', 'Last shared MiB'], rows)
    emit('\nExact gaps may display softer fallback. Frame phases can overlap; unsupported phases are unavailable, not zero. Frame counts differ by policy; miss ratios alone do not rank smoothness. Native samples omit full process/GPU memory and may miss peaks.')
    emit('Protocol 2 changes instrumentation, geometry and scroll settling; use its own baseline. Device performance/default decisions require live evidence.')
    return '\n'.join(out)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('results_zip')
    parser.add_argument('--actions', action='store_true', help='Include paired per-action frame-phase and readiness tables')
    args = parser.parse_args()
    try:
        print(analyze(args.results_zip, args.actions))
    except (ValueError, KeyError, TypeError, zipfile.BadZipFile) as error:
        parser.exit(2, f'Invalid benchmark report: {error}\n')


if __name__ == '__main__':
    main()
