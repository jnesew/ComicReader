#!/usr/bin/env python3
"""Report integrity and observable pairing tests; standard library only."""
import importlib.util
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location('analyzer', Path(__file__).with_name('analyze-render-bench.py'))
analyzer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(analyzer)


def case(policy, repeat=0, status='completed', dropped=0):
    baseline = policy == 'baseline_high'
    return dict(policy=policy, fixture='raster.cbz', mode='continuous', repeat=repeat, status=status,
                case_id=f'{policy}/raster.cbz/continuous/{repeat}', readiness_timeouts=0,
                ready_p95_ms=100 if baseline else 80,
                metrics=dict(exact_missing_area_ms=60 if baseline else 40, decode_ms=20 if baseline else 10),
                frames=dict(count=10, misses=1, duration_p95_bin_ms=15 if baseline else 10, dropped_reports=dropped))


class Traces(unittest.TestCase):
    def trace(self, rows, dropped=0):
        raw = b''.join(analyzer.RECORD.pack(t * 1000000, event, *args, *([0] * (16 - len(args))))
                       for t, event, *args in rows)
        return analyzer.analyze_trace(raw, dict(trace_format=1, trace_events=len(rows),
                                                trace_dropped=dropped, viewport_height=900),
                                      [dict(action='drag', start_nanos=0, end_nanos=1000000000)])

    def test_gap_duration_and_history_reuse_use_exact_addresses(self):
        a = [0, 0, 1, 100, 0, 0, 800, 900]
        b = [1, *a[1:]]
        rows = [(0, analyzer.HISTORY, *a), (1, analyzer.EVICT, *a, 0, 7),
                (2, analyzer.MISS, *b, 0, 1000, 1000, 10),
                (3, analyzer.MISS, *a, 0, 1000, 1000, 800),
                (4, analyzer.QUEUE, *a, 12, 2), (5, analyzer.FRAME, 100, 500000000, 200000000),
                (6, analyzer.DISPATCH, *a, 12), (7, analyzer.START, *a, 12),
                (8, analyzer.MISS, *a, 0, 1000, 0, 800),
                (25, analyzer.FRAME, 100, 100000000, 0), (26, analyzer.DECODED, *a, 12),
                (27, analyzer.VISIBLE, *a), (28, analyzer.FINISH, *a, 12),
                (33, analyzer.HIT, *a), (35, analyzer.FRAME, 100, 0, 0)]
        result = self.trace(rows)
        self.assertEqual([20], result['gaps'])
        self.assertEqual([30], result['exact'])
        self.assertEqual({'unseen': 1, 'evicted native deficit': 1}, result['states'])
        self.assertEqual([6], result['reuse'])
        self.assertEqual([2], result['waits'])
        self.assertEqual([19], result['decodes'])
        self.assertEqual([1], result['delays'])
        self.assertEqual([6], result['first_draw'])

    def test_retries_match_geometry_and_queue_time_and_require_a_second_start(self):
        addr = [0, 0, 1, 100, 0, 0, 800, 900]
        initial = [(0, analyzer.QUEUE, *addr, 1, 3), (2, analyzer.START, *addr, 1),
                   (10, analyzer.DECODED, *addr, 1), (10, analyzer.STALE, *addr, 1),
                   (10, analyzer.FINISH, *addr, 1), (11, analyzer.FRAME)]
        for delay, key, expected in [(5, addr, [8]), (6, addr, []), (1, [1, *addr[1:]], [])]:
            rows = initial + [(10 + delay, analyzer.QUEUE, *key, 2, 2)]
            self.assertEqual([], self.trace(rows)['retries'])
            result = self.trace(rows + [(25, analyzer.START, *key, 2)])
            self.assertEqual(1, result['stale_prefetch'])
            self.assertEqual(expected, result['retries'])

    def test_experiment_without_flick_gaps_preserves_empty_gap_summary(self):
        meta = dict(model='Fixture', api=36, source='1234567', suite='experiments')
        c = case('trace_reader')
        c.update(mode='single', policy_order=0, _trace=self.trace([(1, analyzer.FRAME)]))
        c['metrics'].update(continued_prefetches=0, deferred_refinements=0, protected_candidates=0)
        text = analyzer.format_report(meta, dict(status='completed'), [c], [], [], True)
        self.assertIn('Longest flick gap ms', text)
        self.assertIn('Closed gaps', text)
        self.assertFalse(c['_trace']['by_action'])

    def test_existing_deficit_and_empty_probe_are_not_induced_trims(self):
        result = self.trace([(0, analyzer.FRAME), (1, analyzer.GUARD, -20, -20, *([0] * 7), 12, *([0] * 5), 1),
                             (2, analyzer.GUARD, 30, -10, *([0] * 13), 1)])
        self.assertEqual(12, result['trimmed'])
        self.assertEqual(1, result['injected'])
        self.assertEqual(0, result['simulated'])

    def test_invalid_or_overflowing_traces_are_excluded(self):
        with self.assertRaisesRegex(ValueError, 'overflowing'):
            self.trace([(1, analyzer.FRAME)], dropped=1)
        with self.assertRaisesRegex(ValueError, 'order'):
            self.trace([(3, analyzer.FRAME), (2, analyzer.FRAME)])
        with self.assertRaisesRegex(ValueError, 'mismatched'):
            self.trace([(1, analyzer.START, 0), (2, analyzer.FRAME)])


class Reports(unittest.TestCase):
    def write(self, cases, *, schema=2, state='completed', actions=(), checkpoints=()):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        path = Path(folder.name) / 'report.zip'
        with zipfile.ZipFile(path, 'w') as z:
            z.writestr('run.json', json.dumps(dict(schema=schema, protocol='render-bench-2', model='Fixture',
                                                  api=26, source='1234567', heap_limit_bytes=256 * 2**20)))
            z.writestr('state.json', json.dumps(dict(status=state)))
            z.writestr('cases.jsonl', '\n'.join(json.dumps(c) for c in cases))
            z.writestr('actions.jsonl', '\n'.join(json.dumps(c) for c in actions))
            z.writestr('checkpoints.jsonl', '\n'.join(json.dumps(c) for c in checkpoints))
        return path

    def test_comparison_requires_matching_geometry_and_renderer_sources(self):
        meta = dict(model='Fixture', api=36, source='1234567', suite='comparison', origin_renderer='abcd')
        cases = [case('origin_reader'), case('reader_candidate')]
        for c, revision in zip(cases, ('abcd', '1234567')):
            c.update(renderer_source=revision, page_sizes=[[640, 705], [640, 1234]], viewport_width=600,
                     viewport_height=900, initial_zoom_mode='fit_width')
        def report():
            return analyzer.format_report(meta, dict(status='completed'), cases, [], [], False)
        self.assertIn('Reference policy: origin_reader', report())
        self.assertIn('| reader_candidate | raster.cbz / continuous | 1 |', report())
        cases[1]['page_sizes'][1][1] += 1
        self.assertIn('unpaired candidate cases', report())
        cases[1]['page_sizes'][1][1] -= 1
        cases[0]['renderer_source'] = '1234567'
        self.assertIn('unpaired candidate cases', report())

    def test_navigation_qualifies_matching_tiles_and_before_turn_protection_only(self):
        cases = [case('trace_reader'), case('trace_retention')]
        actions = []
        for i, c in enumerate(cases):
            actions.extend([dict(case_id=c['case_id'], action='skip_neighbor', status='completed',
                                 tiles_at_start=dict(neighbor_tiles=[[0, 0, 1]])),
                            dict(case_id=c['case_id'], action='return_neighbor', status='completed',
                                 ready_ms=20 - i, protected_at_start=i)])
        def row():
            rows = []
            analyzer.navigation_report('nav_return', cases, actions, lambda _, values: rows.extend(values), lambda _: None)
            return rows[0]
        self.assertEqual(-1, row()[-1])
        actions[-1]['protected_at_start'] = 0
        self.assertIsNone(row()[-1])
        actions[-1]['protected_at_start'] = 1
        actions[-2]['tiles_at_start']['neighbor_tiles'] = [[0, 1, 1]]
        self.assertIsNone(row()[-1])
        actions[-2]['tiles_at_start']['neighbor_tiles'] = []
        self.assertIsNone(row()[-1])

    def test_experiments_compare_against_the_traced_reader(self):
        meta = dict(model='Fixture', api=36, source='1234567', suite='experiments')
        cases = [case('trace_reader'), case('trace_continuity'), case('trace_coverage')]
        text = analyzer.format_report(meta, dict(status='completed'), cases, [], [], False)
        self.assertIn('Reference policy: trace_reader', text)
        self.assertIn('| trace_continuity | raster.cbz / continuous | 1 |', text)
        self.assertIn('| trace_coverage | raster.cbz / continuous | 1 |', text)
        self.assertNotIn('unpaired candidate cases', text)

    def test_turn_experiments_compare_each_turn_to_reader_even_without_high(self):
        meta = dict(model='Fixture', api=36, source='1234567', suite='turns')
        cases = [case('reader_candidate'), case('turn_predict')]
        actions = [dict(case_id=c['case_id'], cycle=0, action='next', occurrence=n, status='completed',
                        ready_ms=10, metrics_delta={}) for c in cases for n in range(2)]
        text = analyzer.format_report(meta, dict(status='completed'), cases, actions, [], True)
        self.assertIn('Reference policy: reader_candidate', text)
        self.assertIn('next #1', text)
        self.assertIn('next #2', text)
        self.assertNotIn('unpaired candidate cases', text)

    def test_seam_probe_distinguishes_incomplete_and_exact_draws(self):
        meta = dict(model='Fixture', api=26, source='1234567')
        row = dict(frames=6, incomplete_frames=1, unexpected_pixels=2)
        state = dict(status='completed_with_case_errors', seam_probe=dict(software=row))
        text = analyzer.format_report(meta, state, [], [], [], False)
        self.assertIn('1 without exact detail, 2 unexpected pixels', text)
        self.assertNotIn('Fractional strip (hardware)', text)
        row['incomplete_frames'] = 7
        with self.assertRaises(ValueError):
            analyzer.format_report(meta, state, [], [], [], False)

    def test_history_keeps_identical_case_ids_separate_and_reports_incomplete_runs(self):
        path = self.write([case('baseline_high'), case('candidate')])
        history = path.with_name('history.zip')
        with zipfile.ZipFile(path) as source, zipfile.ZipFile(history, 'w') as archive:
            for folder in ['runs/11/', 'runs/12/']:
                for name in source.namelist():
                    archive.writestr(folder + name, source.read(name))
            archive.writestr('runs/13/run.json', source.read('run.json'))
        output = analyzer.analyze(history, True)
        self.assertIn('runs/13/ skipped', output)
        self.assertEqual(2, output.count('| candidate | raster.cbz / continuous | 1 | -20.00 | -20.00 | -50.00 |'))
        self.assertLess(output.index('runs/11/'), output.index('runs/12/'))

    def test_history_never_pairs_across_runs(self):
        path = self.write([case('baseline_high')])
        history = path.with_name('history.zip')
        with zipfile.ZipFile(history, 'w') as archive:
            for folder, report in [('runs/1/', path), ('runs/2/', self.write([case('candidate')]))]:
                with zipfile.ZipFile(report) as source:
                    for name in source.namelist():
                        archive.writestr(folder + name, source.read(name))
        self.assertNotIn('| candidate | raster.cbz / continuous | 1 |', analyzer.analyze(history))

    def test_pairs_by_workload_repeat_and_excludes_failed_or_unpaired_cases(self):
        path = self.write([case('baseline_high'), case('candidate'), case('candidate', 1),
                           case('failed', status='readiness_timeout'), case('baseline_high', -1, 'warmup')])
        output = analyzer.analyze(path)
        self.assertIn('| candidate | raster.cbz / continuous | 1 | -20.00 | -20.00 | -50.00 |', output)
        self.assertIn("'candidate': 1", output)
        self.assertIn("'failed': 1", output)

    def test_dropped_frames_do_not_become_a_zero_cost_improvement(self):
        output = analyzer.analyze(self.write([case('baseline_high'), case('candidate', dropped=1)]))
        self.assertIn('incomplete frame diagnostics: 1', output)
        self.assertIn('| -50.00 | 0 | — | — |', output)

    def test_duplicate_case_identity_is_rejected_instead_of_overwriting_baseline(self):
        with self.assertRaisesRegex(ValueError, 'Duplicate case'):
            analyzer.analyze(self.write([case('baseline_high'), case('baseline_high')]))

    def test_legacy_schema_remains_readable(self):
        output = analyzer.analyze(self.write([case('baseline_high'), case('candidate')], schema=1))
        self.assertIn('| candidate |', output)

    def test_action_pairing_respects_cycle_and_reports_unsupported_gpu_as_unavailable(self):
        actions = []
        for policy in ['baseline_high', 'candidate']:
            c = case(policy)
            actions.append(dict(case_id=c['case_id'], cycle=0, action='next', occurrence=0, status='completed',
                                ready_ms=100 if policy == 'baseline_high' else 80,
                                metrics_delta=dict(exact_missing_area_ms=10),
                                frames=dict(count=1, valid=True, phases={'gpu': {'count': 0, 'p95_bin_ms': None}})))
        output = analyzer.analyze(self.write([case('baseline_high'), case('candidate')], actions=actions), True)
        self.assertIn('| next | 1 | -20.00 | +0.00 | — | — | — | — |', output)

    def test_partial_session_checkpoint_is_diagnostic_without_becoming_a_completed_case(self):
        checkpoint = dict(case_id='candidate/raster.cbz/continuous/0', cycle=0,
                          memory=dict(native_allocated_bytes=32 * 2**20), shared_bytes=16 * 2**20)
        output = analyzer.analyze(self.write([], state='running', checkpoints=[checkpoint]))
        self.assertIn('RUN INCOMPLETE', output)
        self.assertIn('| partial | 1 |', output)

    def test_uncovered_coverage_is_unavailable_for_old_reports_and_separate_for_new_reports(self):
        baseline, candidate = case('baseline_high'), case('candidate')
        self.assertNotIn('Candidate uncovered ms', analyzer.analyze(self.write([baseline, candidate])))
        baseline['metrics'].update(uncovered_area_ms=30, fallback_area_ms=30)
        candidate['metrics'].update(uncovered_area_ms=5, fallback_area_ms=35)
        output = analyzer.analyze(self.write([baseline, candidate]))
        self.assertIn('Candidate uncovered ms', output)
        self.assertIn('| 5 | 30 | -25.00 | +5.00 |', output)

    def test_speed_comparison_preserves_delivered_speed_and_motion_only_exposure(self):
        actions = []
        for policy, speed, gap in [('baseline_high', 3.0, 20), ('candidate', 2.0, 5)]:
            actions.append(dict(case_id=case(policy)['case_id'], cycle=0, action='speed_4_forward',
                                occurrence=0, status='completed', ready_ms=10,
                                metrics_delta=dict(exact_missing_area_ms=100), frames=dict(count=0),
                                motion=dict(delivered_viewports_per_second=speed,
                                            metrics_delta=dict(uncovered_area_ms=gap, exact_missing_area_ms=gap))))
        output = analyzer.analyze(self.write([case('baseline_high'), case('candidate')], actions=actions), True)
        self.assertIn('| +2.00 | +3.00 | -15.00 | -15.00 |', output)

    def test_fresh_speed_cases_pair_only_with_their_matching_speed(self):
        cases = []
        for speed in [2, 8]:
            for policy in ['baseline_high', 'candidate']:
                c = case(policy)
                c.update(target_viewports_per_second=speed, case_id=c['case_id'] + f'/speed-{speed}')
                c['ready_p95_ms'] = 100 * speed if policy == 'baseline_high' else 100 * speed - 10
                cases.append(c)
        output = analyzer.analyze(self.write(cases))
        self.assertIn('| candidate | raster.cbz / continuous @ 2 viewport/s | 1 | -10.00 |', output)
        self.assertIn('| candidate | raster.cbz / continuous @ 8 viewport/s | 1 | -10.00 |', output)


if __name__ == '__main__':
    unittest.main()
