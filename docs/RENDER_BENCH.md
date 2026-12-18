# Render Bench

Render Bench is an offline Android app for comparing renderer changes with the same
synthetic comics and scripted gestures. It installs alongside the reader under a
separate application ID ending in `.renderbench`. It requests no permissions. The
reader APK excludes the benchmark launcher, workloads and fixtures.

## Build and run

Use the [Android build environment](BUILDING.md#toolchain-and-local-setup).
From the repository root, run

```bash
scripts/build-render-bench.sh
```

The script verifies the fixtures, builds the optimized APK with the local debug
key and prints its path and SHA-256 digest. The file in `dist/` includes the
benchmark version and source revision. A `-dirty` suffix indicates local changes.
The benchmark has its own version and code in [gradle.properties](../gradle.properties).

The script enables `-PincludeBenchOrigin`. The comparison requires the Git commit
pinned in [prepare-render-origin.py](../scripts/prepare-render-origin.py) to be
available locally. The script reads that commit without fetching a branch. It
compiles the reference renderer and tile scale policy in a separate package.
Updating a branch does not move the reference.

For a source archive or shallow checkout without the pinned commit, use
`./gradlew --dependency-verification strict assembleRenderBench`. This builds the
benchmark without the `comparison` stage. All other stages remain available.

1. Install the APK and open **PComics Render Bench**. Use an in-place update with
   the same signing key to keep saved reports.
2. Select a suite and tap **Run comparison**. Keep the app in the foreground and
   the orientation fixed. Keep test conditions consistent across comparisons.
3. Check each stage's status. Tap **Export all results ZIP** and choose a destination.
   The export includes previously saved stages, even after an interrupted run.

Stopping, rotating, leaving the app or receiving a memory trim can interrupt the
sequence. Completed stages and saved checkpoints remain available. A readiness
timeout ends the affected case and lets the remaining cases run. Check for
`completed_with_case_errors` before using the results. Clearing app data or
uninstalling deletes the local history.

## Choose a comparison

**Round 3** runs the renderer comparison and three focused experiments.
**Comprehensive** runs the full table in order. With the pinned renderer these
suites contain 82 and 311 measured cases respectively. Without it they contain
34 and 263. Counts exclude warm-ups.

| Stage | Cases | What it compares |
| --- | ---: | --- |
| `scrolling` | 48 | Fast drags, reversals and interrupted flicks across three workloads |
| `modes` | 134 | Preparation policies across eight combinations of format and layout |
| `sessions` | 15 | Five cycles with the same documents, renderers and caches |
| `turns` | 8 | Single-page turns, neighbor retention and return-to-start prediction |
| `diagnostics` | 24 | Tracing overhead, cache pressure and recovery |
| `comparison` | 48 | Reference and current renderer defaults across 12 workloads |
| `crossings` | 18 | Page boundaries in two strip archives and an issue boundary |
| `nav_return` | 8 | Returning to a skipped page in uniform and mixed scans |
| `nav_forward` | 8 | Continuing forward after the same jump in a fresh session |

The renderer comparison warms both implementations and uses each one's reader
defaults. Both share the document loader, indexing, layout helpers, fixture
bytes, input scripts and frame collector. This isolates the renderer within one
process. It cannot measure whole-app startup or cold filesystem performance.

The eight core workloads cover single, spread and continuous raster reading,
tall strips, PDF spreads, image EPUB, GIF fallback and continuous series reading.
The renderer comparison adds mixed scans in all three layouts and strips of
varying lengths at a fixed width. The series workload uses three documents and
their renderers. Test library traversal, provider access and progress saving
separately in the reader.

### Focused suites and controls

Use **Fast scroll** for visible gaps, **Diagnostics** for likely causes, and
**Experiments** for independent comparisons of continuity, coverage and retention.
Use the mode and sustained suites to investigate how a policy behaves across
formats or as a session continues. The standalone suites have their own policy
sets. Match controls within the same stage and workload.

| Policy | Purpose |
| --- | --- |
| `origin_reader` | Default policy of the pinned renderer |
| `reader_candidate` | Default policy of the current renderer |
| `baseline_high` | High buffering in the current renderer with the optional preparation experiments disabled |
| `admission_only`, `refill_only` | Bound pending and cached output, then isolate completion-triggered refill |
| `capacity_admission_64`, `refill_64` | Compare refill under the same requested capacity and prospective allocation checks |
| `reader_candidate_64` | Test the current policy with a higher requested cache ceiling |
| `future_frame_only`, `frame_refill`, `lookahead_only` | Separate predicted scale, refill and lookahead on PDF |
| `combined_96_mib_requested` | Exercise several preparation changes together |
| `turn_retain`, `turn_predict` | Test eviction order under pressure or preparation after returning to the first page |

Requested capacities are upper limits. Admission also depends on the shared
session budget, available memory and visible work. A comparison that changes
both admission and capacity cannot isolate the effect of capacity alone.

### Traced experiments

The meaning of `trace_reader` depends on the stage. **Diagnostics** uses the
current reader policy. Compare it with `reader_candidate` to estimate tracing
overhead. `trace_deficit` temporarily limits headroom for one optional admission
check after prefill. It allocates no filler memory. Check that the probe actually
reduced headroom and evicted tiles before comparing recovery.

The isolated experiments use a control with continuity and jump retention
disabled. Each alternative changes a specific behavior.

| Policy | Behavior to look for |
| --- | --- |
| `trace_continuity` | A running prefetch can continue when the next plan needs the same tile. Cancellation, changed geometry, intervening absence or a pressure change breaks continuity. |
| `trace_boundary` | Adds a pause on new optional work during fast motion near an approaching page boundary. |
| `trace_coverage` | Defers sharpening already covered areas during rapid motion. |
| `trace_transition` | Prioritizes the incoming issue and defers covered outgoing detail while an incoming gap remains. |
| `trace_retention` | Protects cached tiles of the first skipped page from optional replacement during a chain of jumps. |

In the reader, continuity applies to continuous raster pages taller than three
viewports. Single-page jumps can retain the first skipped neighbor until an
adjacent turn. Visible work and memory pressure take priority. Boundary holds
and the coverage experiments remain diagnostic options.

For navigation, the return route follows page indices 0 → 2 → 4 → 2 → 0 → 1 → 0.
The forward route starts at 0 → 2 → 3 and continues through 9. Inspect
`tiles_at_start` and `tiles_at_end` for the relevant page and sample divisor.
The analyzer qualifies a retention comparison only when the starting optional
tiles for page 1 match, the set is nonempty and protection was observed before
the turn. A zero event count means the mechanism was not exercised. A timing
difference alone cannot establish its cause.

## Export and analyze

Reports stay in app storage until exported. **Review the entire ZIP before
sharing it.** It contains the saved history, diagnostic metadata and any
optional labels entered for each run. The separate **Export synthetic comics ZIP**
action exports the fixtures for manual testing. Results do not contain comic
images.

```bash
python3 scripts/analyze-render-bench.py path/to/results.zip
python3 scripts/analyze-render-bench.py path/to/results.zip --actions
```

The analyzer accepts history exports under `runs/<timestamp>/` and older flat
archives. Use `batch`, `stage` and `stage_count` to group stages from one launch.
Use the source revision, renderer stamp, protocol and fixture hashes to identify
comparable reports.

| File | Contents |
| --- | --- |
| `run.json`, `state.json` | Run configuration, stage status and checks such as `seam_probe` |
| `cases.jsonl`, `results.csv`, `summary.txt` | Case records and summaries |
| `actions.jsonl`, `events.jsonl` | Action timing, coverage, tile work and events |
| `checkpoints.jsonl` | Per-cycle changes during sustained sessions |
| `trace-<session_sequence>.bin` | Bounded tile and memory events in traced cases |

Compare completed cases by workload, repeat and speed. For action-level
comparisons also match cycle, name and occurrence. Policy order rotates by
workload and reverses on the second pass. Warm-ups use `repeat: -1`. The
analyzer checks for duplicate identities and excludes failed, timed-out,
incomplete or unmatched pairs. Check starting page geometry, viewport, zoom,
delivered motion and the order recorded for each case. Avoid comparing
absolute timings across different protocols.

### Coverage and readiness

The scroll ladder requests 1, 2, 4 and 8 viewport heights per second. Each speed
starts with fresh documents and caches. Four consecutive drags end with a cancel
event to avoid fling acceleration. The fastest cases also run `flick_train`,
four flicks that interrupt one another. Compare delivered distance and speed,
then inspect motion and subsequent settling separately.

| Metric | Interpretation |
| --- | --- |
| `exact_missing_area_ms` | Time weighted by the fraction of the viewport missing requested detail |
| `uncovered_area_ms` | Area-time with neither exact pixels nor fallback |
| `fallback_area_ms` | Area-time covered by cached pixels while exact detail is missing |
| `uncovered_frames` | View draws with more than 0.001% of the viewport uncovered |

A gap starts when a draw exceeds the uncovered threshold and ends when coverage
returns. Check for intervals still open at the end of the action. Readiness
measures when the view has requested detail. Scroll readiness also waits for
motion to finish in the settling-based suites. The action window includes the
gesture and a settling interval. Work can cross action boundaries.

The seam probe samples fractional tile joins in the strip fixture after timed
scrolling. It reports incomplete draws separately from unexpected pixels on
exact draws. A missing path is untested. Neither the sampled pixels nor the
coverage counters establish whether a display tore during motion. Check that
visually in the reader.

### Frame and cache diagnostics

Use [FrameMetrics](https://developer.android.com/reference/android/view/FrameMetrics)
counts, deadlines, distributions and maxima together. The collector assigns
frames to action windows by intended vsync and excludes first draws. Dropped
reports or buffer overflow invalidate frame diagnostics. Unsupported phases
are unavailable. Durations can overlap, and a short action may contain too few
samples for a meaningful percentile.

- Compare `detail_queue_ms`, `coarse_queue_ms` and `speculative_queue_ms` with
  their decoded tile counts. Waits across workers can overlap.
- Compare `growth_refusals`, `native_refusals` and `pressure_refusals` with
  `guard_trims` and `guard_trimmed_bytes`. A refusal can occur without eviction.
- Use `page_extractions`, `decoder_opens`, `decoder_evictions` and
  `decoder_denials` to distinguish decoder turnover from tile-cache misses.
- `peak_shared_plus_pending_bytes` covers optional output and reservations.
  `peak_visible_pending_bytes` and `peak_session_pixel_bytes` track visible
  work and the session pixel budget. These counters omit codec internals and
  delayed reclamation.

Traced cases record up to 16,384 events. Overflow fails the case. Format 1
stores 18 big-endian signed 64-bit integers per event, starting with the
monotonic timestamp in nanoseconds and the event ID. See the
[analyzer](../scripts/analyze-render-bench.py) for the field definitions.
Repeated observations can refer to the same tile.

## Developer checks

```bash
python3 scripts/verify-render-bench-fixtures.py
python3 scripts/test-analyze-render-bench.py
./gradlew --dependency-verification strict testDebugUnitTest testRenderBenchUnitTest lintRenderBench assembleRenderBench
./gradlew --dependency-verification strict connectedDebugAndroidTest
```

For shortened functional checks on an emulator, use the `suite` launch extra
with `smoke_round3`, `smoke_comprehensive`, `smoke_diagnostics`,
`smoke_experiments` or `smoke_scrolling`. These checks exercise the workload
and export paths. Measure performance separately.

The [fixture manifest](../app/src/renderBench/assets/bench/manifest.json) lists
the files and their checksums. `scans.cbz` mixes page sizes and orientations,
`lengths.cbz` varies height at a fixed width, and `strips.cbz` varies both
dimensions. Use those same inputs for manual checks of layout changes and seams.

The fixtures are synthetic and covered by the repository license. To regenerate
them, use [generate-render-bench-fixtures.py](../scripts/generate-render-bench-fixtures.py)
with Pillow 13.0.0 and verify the resulting manifest before committing.
