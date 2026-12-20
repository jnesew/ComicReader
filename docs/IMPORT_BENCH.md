# Import Bench

Import Bench measures first imports using generated CBZ files in a separate,
optimized, debug-signed APK. Its application ID ends in `.importbench`. The app
uses a private provider, requests no permissions and has no access to the
reader's library. It does not need any comic files from the device.

## Run on a device

Build with `scripts/build-import-bench.sh` from the checkout. Install the APK
printed by the script and open **PComics Import Bench**. Use **Quick check** to
verify the setup. Keep the app in the foreground with a stable orientation and
similar charging and temperature conditions between runs. Leaving the activity
during a test cancels the run.

| Suite | Coverage |
| --- | --- |
| Quick check | Batch import, watched folder, exact copies, shared prefix, pipe and invalid last page |
| Comprehensive | Quick scenarios, matched prefix control, unknown size, 1,000-page books and all 100-book comparisons |
| Library refresh A/B only | 100 books in the issue and series grids via batch import and watched folders |
| Policy limits | 20,000 and 20,001 pages, 50,000 and 50,001 entries, plus 127 MiB, 128 MiB and 128 MiB + 1 byte |
| Large folder | 500 books in the issue grid via a watched folder |
| Opening | Reader activation, visible tile coverage and the next page, including 20,000-page collections |
| CBZ access | Direct and temporary-copy opening on identical generated books |
| 4 GiB | Optional access comparison at both the byte and page limits |

Run **Policy limits** and **Large folder** separately. Leave at least 300 MiB
free. The limits run checks that over-limit archives are rejected and tests the
manual fingerprint threshold. All seven cases must produce their expected
outcome to pass. Each case recreates the library, fixtures and cover cache.
Files are generated before timing, so the OS file cache may be warm.

**Export all runs as ZIP** writes one JSON file per run to a location selected
in the Android picker. Runs survive an in-place update with the same signing
key. Clearing Import Bench app data deletes local runs. Check `source`, `started`,
`status`, the case count and individual `valid` flags before comparing results.
A file left in the running state indicates an interrupted run.

## Comparison

The A/B cases repeat in **A, B, B, A** order for each workload. Both paths use
the same checkout, importer, SQLite database code, cover loader and library
grid. A refreshes immediately on every notification. B uses the reader's
refresh schedule. The first imported item appears immediately and later items
share 250 ms windows. Import completion and folder reconciliation cancel any
pending update and refresh immediately. Unpaired batch imports and the background
import during the opening suite also use the reader's schedule.

The two prefix cases use equal-size archives. Moving the same padding before
the issue metadata makes the first 256 KiB identical across distinct files.
Both cases must retain every issue. The exact-copy case must produce one title
with all sources linked.

## Reading results

- `elapsed_ms` runs from dispatch until import completion or folder scan and
  reconciliation completion. `tree_done_ms` records the first idle scan status
  before the final reconciliation. `cpu_ms` is process CPU time.
- `first_refresh_ms` records the first importer callback after refreshing the
  grid. `first_cover_predraw_ms` records the first grid pre-draw with a bound
  cover bitmap. This can follow completion by up to the two-second observation
  window. Missing measurements use -1.
- `refresh_ms` sums synchronous refresh work, including querying image folders.
  It overlaps worker time. Compare it with `refreshes` and `max_refresh_ms`.
- `grid_predraws` counts nonempty grid pre-draws during import. The subset
  without any bound cover bitmap is split into `blank_predraws_before_cover`
  and `blank_predraws_after_cover`. Include both when comparing workloads.
  A run that stays blank until completion can have zero later blanks.
  `max_gap_ms` and `gaps_over_50_ms` measure main-thread callback intervals
  including the final partial interval. These are proxies for UI stalls.
- `provider_queries` and `provider_opens` count provider calls. Internal reads
  from open file descriptors are outside those counters.
- `sqlite_bytes` is logical SQLite size. `sampled_heap_bytes` is the maximum
  sampled Java heap use during frame callbacks and at completion. It excludes
  native allocations and can miss short peaks.

Import checks cover the final grid count, available unread titles, covers, page
counts, manual index rows, scanned source count and threshold behavior.
This protocol exercises batch import and watched folders. It excludes the
picker, persistent grants, other formats and real external provider latency.

## Opening a library title

Run **Opening** separately. The first of 22 cases warms up the reader. Each
case seeds a library row and cover, with or without a matching SQLite index.
Timing starts at the same reader command as a cover tap, after grid setup.
It excludes touch dispatch and includes actual document opening, reader
activation and drawing inside the benchmark viewport. The device file cache
can be warm. The generated images are small, so this isolates page-count
costs better than the cost of decoding high-resolution scans.

Compare like cases across revisions. Ordered collections have 50, 500, 2,000,
5,000 or 20,000 pages. Shuffled collections mix portrait, strip and landscape
pages and exercise first opening and indexed resumes at 50% and 95% in each
layout. Additional cases use a pipe or start while another batch is importing.

All `times_ms` values are elapsed since dispatch. Subtract successive checkpoints
to separate index retrieval, ZIP setup, validated entry listing, sorting,
metadata, document setup and activation. Canvas measurements use the renderer's
visible tile areas. `pixels` means some content, `covered` includes cached
fallback pixels and `exact` requires the chosen target resolution. These are
draw times, before physical display scanout. About 100 ms after the first exact
draw, the reader receives a forward command. Subtract `turn` from
`turn_covered` to measure the next page. `turn_gap_frames` counts draws with
uncovered content through 250 ms after the next exact draw. Render counters
include extraction, decoding and speculative work. A pass requires the requested
layout, index state and position, successful forward navigation and no render
failures. Compare timings independently of the pass flag.

## Comparing CBZ access

Both comparisons run entirely within one APK. The regular **CBZ access** suite
warms up each path, then runs direct, copy, copy, direct for each workload.
Compare matching cases after excluding the two warmups. The 500 and 20,000
page books use stored entries with no saved index. The shuffled 5,000-page
book uses DEFLATE, mixed page sizes and an indexed resume at 95%.

**4 GiB** is a separate, optional storage stress test. It needs 8.5 GiB free
and writes about 12 GiB. One 4 GiB CBZ with 20,000 stored JPEGs is reused in
the same four-pass order. JPEG comment segments distribute the extra bytes
across the pages. Each pass resumes on page 19,999 with a saved index and
turns to page 20,000. The file is removed after the suite or on the next
benchmark launch after interruption. Allow the run to finish before exporting.

The private provider returns a seekable descriptor in both trials. The copy
trial deliberately selects the existing temporary file path. Check that
`access` matches `expected_access` and that `copied_bytes` is zero for direct
access or equals `bytes` for a copy. These fields count whole-archive copies
only. Page extraction, indexing, the fixture itself and provider-internal
caches are separate. A path or byte-count mismatch fails the case.

Compare `covered` for time to a readable page. Subtract `descriptor_ready`
from `metadata_ready` to compare archive preparation, including directory
parsing on either path. For copies, subtract `copy_start` from `copy_ready`
to isolate the copy itself. The direct reader parses the central directory
before `zip_ready`. The two readers need not divide work between checkpoints
in the same way. The ordinary **Opening** suite also checks the automatic
temporary-copy fallback for pipes.

Run `./gradlew --dependency-verification strict testImportBenchUnitTest lintImportBench assembleImportBench`
for fixture and plan tests, lint and packaging.
