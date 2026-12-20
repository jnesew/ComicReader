# Changelog

All notable public changes to PComics for Android are recorded here.

## 1.9.0 - 2026-12-20

### Imports and reading

- Read seekable CBZ files directly to reduce opening time and temporary storage
  use. Keep the temporary copy fallback for providers that only support streaming.
- Collect page names and ComicInfo metadata in one pass through the CBZ directory.
- Show the first imported comic immediately, group subsequent library updates
  into 250 ms windows and refresh again when the import or folder scan finishes.
- Prioritize the opening page over background indexing and reuse page layouts
  as the reader learns the remaining page sizes.
- Check entry sizes and checksums during extraction and stop using a directly
  opened archive if its reported size or modification time changes.

### Developer tools

- Add [Import Bench](docs/IMPORT_BENCH.md) to compare bulk imports, library
  refresh schedules and direct versus copied CBZ access.
- Compare fully rendered pages pixel for pixel before and after a background
  memory trim, recording differences in earlier previews separately.

## 1.8.0 - 2026-12-18

### Reading and navigation

- Set a default layout for a series, choose an exception directly from the
  layout menu, or return an issue to the series default.
- Choose Fit width or Fit page for a series in the zoom menu. Other issues
  keep their remembered zoom. The tap hint appears only when a tap opens the page.
- Share one page picker between the page counter, slider and **Jump to page**.
  Drag and release to jump, or tap to browse without changing reading progress.
- Enlarge the selected preview, show the top of tall strips and keep the
  selection when rotating the screen.
- Make layout and zoom menus easier to find, show the zoom lock state and
  remove duplicate bookmark and favorite notifications.
- Move page buffering to **Reader options → Advanced settings** and retain
  existing preferences.

### Library and rendering

- Fix issue covers that kept their old size after a cover-size change inside a series.
- Prioritize uncovered areas, reuse page indexes and reduce repeated tile planning.
- Let relevant tile work continue while scrolling through tall strips. Keep
  the first skipped page available during single-page jumps when memory permits.

### Developer tools

- Compare a pinned renderer and the current renderer in one Render Bench APK.
  Add mixed-size fixtures, gap and cache diagnostics, and export saved runs together.
- Add hybrid APK signing for Android 17 and later while retaining the original
  signer for earlier versions. Verify both rotation histories and reuse the
  tested APK for prerelease and final distribution.

## 1.7.1 - 2026-12-09

- Fix the Android series scrolling test so the fixture overflows on wider layouts.
  No changes to reader or library behavior.

## 1.7.0 - 2026-12-09

### Reading tools

- Jump to a page using thumbnails or a page number.
- Split wide scans into two reading halves in Single page mode, without changing
  page numbers or bookmarks.
- Back up positions, read status, bookmarks, and comic favorites to local JSON.
  Add comics without opening them, then review exact matches before merging.

### Library

- ComicViewer is now PComics. Existing libraries and reading progress carry over.
- Keep saved entries after incomplete scans or failed replacements, preserve manual
  series choices when merging duplicates, and rebuild cached pages after unverifiable reimports.
- Cancel pending reader work when leaving the opening screen.
- Add an optional Liberapay link for development support from outside Finland.
  The menu entry is hidden in the Finnish interface.

## 1.6.0 - 2026-11-16

### Series and publication details

- Open a series overview with a compact cover, issue counts, and a Continue action.
  Expand the Continue issue’s title row for its description, creator credits, publisher,
  language, volume, and publication date. The target stays consistent when filtering issues.
- Let the overview scroll away while the title and issue filter stay available. The info
  button restores offscreen details and toggles visible details; recreation preserves the view.
- Show the active issue’s publication details from the reader info button, with an overflow
  fallback on narrow layouts. Credits and descriptions follow continuous issue changes.
- Read ComicInfo titles, right-to-left and cover hints, publication fields, and page/spread
  hints. Cache publication details locally; explicit user edits and reader preferences win.

### Image comics and folders

- Import a selected folder of loose images as one comic in natural filename order, with
  optional ComicInfo.xml beside its pages. Subfolders remain separate from that comic.
- Preserve reading positions and bookmarks by image identity when pages move or temporarily
  disappear, including across restarts. Existing libraries migrate without a reset.
- Put Add folder and Import image folder together in the folder manager. List both source
  types, explain their behavior through a help button, and show status only during scans
  or when attention is needed.
- Rescan image comics for changed pages and metadata. Defer refreshes during reading and
  reject canceled results; failed or incomplete listings preserve saved state.

### Reader controls

- Move 90% of one viewport with volume keys in continuous mode, retaining overlap.
  Single-page and spread layouts keep their existing page-turn behavior.
- Add expanded series and folder-manager screenshots using the existing public-domain samples.

## 1.5.0 - 2026-11-02

### Library display

- Choose Cover only, 1 line, or 2 lines for titles below library covers. Progress bars
  and status text move with the selected title space and stay aligned across cards.
- Remember the title-display choice across library views, restarts, and appearance changes.
- Keep routine folder scans silent on the main library screen. Show persistent notices
  only for incomplete scans or unavailable folder access; retain detailed status in the
  folder manager and preserve a failed folder's notice when another scan succeeds.
- Refresh the screenshots with shorter sample titles and comparisons of all title-display modes.

### Rendering policy

- Share a session pixel allowance across visible tiles, optional tiles, sampled backing
  images, and admitted decoding output, with an allowance reserved for slider previews.
- Plan visible pages together across issue boundaries and keep reduced resolution stable
  near the budget boundary instead of repeatedly changing levels while scrolling.
- Show inexpensive coarse page or strip coverage before detailed tiles and retry allocation
  failures at a cheaper resolution with bounded attempts.
- Schedule tile decoding and cleanup through one session queue while keeping each document
  serialized and retaining the existing three-worker concurrency ceiling.
- Keep a bounded extracted-page cache independently of decoder eviction to avoid inflating
  the same archive page again on a backward turn.

### Rendering and library recovery

- Discard superseded visible requests, reject results invalidated by background trimming,
  and release decoders/documents off the UI thread while preserving decoder ownership.
- Recover transient visible tile failures with bounded retries and restore optional
  preparation after memory refusal without increasing cache limits or decoder concurrency.
- Restore healthy visible pages after allocation failures exhaust a neighboring tile's
  retries or cancel optional work; discard superseded requests after waiting for decoder capacity.
- Continue inspecting valid pages after an unreadable page while retaining incomplete-index
  status; preserve continuous reading motion during background dimension updates.
- Deliver coalesced cover results to current recycled views and cancel obsolete/background
  thumbnail work, restoring current requests on return to the library.
- Reuse extracted files for fallback decoding, reuse resident rendered tiles across scale
  changes, coalesce index refreshes, and reuse prefetch geometry only when its full inputs match.
- Protect visible raster decoders from optional churn and add extraction/decoder counters
  to local rendering diagnostics.

## 1.4.1 - 2026-10-29

### Rendering

- Prioritized immediate page preparation and reused cached tiles within the existing
  memory limits, with bounded reservations and protection against repeated speculative decoding.
- Matched preparation to the expected next frame and limited tall-page/PDF work to
  nearby bands while preserving visible priority and memory-pressure handling.

### Development

- Added a separate offline Render Bench APK with synthetic fixtures, local exports
  and per-action coverage/frame diagnostics, plus an optimized side-by-side reader test build.
- Patched Guava across the Android build and test tooling for CVE-2026-102554,
  retaining strict dependency verification and an empty app runtime dependency graph.

## 1.4.0 - 2026-10-28

### Library and appearance

- Added System default, Light, and Dark appearance choices. The library and its dialogs
  follow the selected appearance; reader controls and the selected canvas color stay independent.
- Simplified the Titles/Series tabs and sort/filter controls. File and folder import remain
  directly accessible from the toolbar and the empty library.
- Moved issue numbers onto compact cover badges and cover actions to the top corner,
  with the same actions available by long-pressing a card.
- Replaced in-progress page counts with a bar in the Unread/Completed status area.
  Progress includes saved scrolling within a page, including single-page long strips,
  while completion remains an explicit reading state.
- Fixed cover alignment after scrolling mixed PDF and numbered-comic results down and back up.
  Missing issue numbers, reading status, and favorites no longer change card heights.
- Refreshed the screenshots using public-domain sample comics, including light appearance.

### Development

- Consolidated build/release instructions and added a fork publication guide, with
  configurable distribution identity and test fixtures that follow the application ID.
- Updated Gradle to 8.14.6 and Tink's generated Protobuf classes, and replaced
  deprecated Gradle property syntax. Unsafe legacy generated code now fails the build.
- Updated vulnerable transitive Android build and test-tool libraries, removed obsolete
  verification pins, and added resolved dependency checks to CI and release builds.
- Added Android regression coverage for both appearance palettes, recycled status and issue
  badges, and mixed-format cover alignment across cover sizes and larger Finnish text.

## 1.3.1 - 2026-10-25

### Fixes

- Fixed missing GIF cover thumbnails and failed GIF comic imports. Covers retain
  their existing crop policy with bounded decoding for formats without region support.
- Fixed the doubled percent sign in the English and Finnish Actual size zoom option.

### Development

- Added a tracked local release preparation script with explicit version bumps,
  published APK version checks, reproducible builds, and verified release bundles.
- Release preparation prompts for signing passwords with hidden terminal input by
  default, reuses the store password when possible, and validates the private key
  before building. Unattended operation requires explicit environment-based configuration.
- Added one-time signing setup and a tracked public certificate pin, removing
  repeated keystore selection and manual certificate configuration.
- Fixed signature-aware APK comparison on newer Python versions that clear ZIP
  filename flags, with real SDK signing and comparison regression tests.
- Documented release preparation and versioning rules for release staging branches.

## 1.3.0 - 2026-10-24

### Library

- Added multiple library folders with per-folder scan status, removal, and a shared rescan action.
  Existing single-folder selections migrate automatically. Verified identical copies across
  folders share one library entry and retain reading state when another copy becomes the source.
- Added independent series favorites. Favoriting a series includes future issues without changing
  individual comic favorites; opening it from Favorites shows all its issues.
- Refreshed the library toolbar, Titles/Series selector, cover cards, issue labels, and icons.
  Favorite markers no longer cover the artwork, and unread cards hide empty progress tracks.
- Preserve search, filters, and scroll position when returning from a series and across recreation.
- Fixed cover alignment in compact series grids, including mixed reading states and larger text.

### Reader

- Added a comic favorite action beside the separate page-bookmark control.
- Fixed zoom buttons starting from the wrong scale after Fit page, Actual size changing after
  relayout, and continuous zoom shifting the focused content.
- Fixed stale tiles remaining distorted after background indexing corrects page dimensions.
- Preserve precise scrolling and flinging through very long continuous collections.
- Fixed previews for very tall PDF pages and restored EPUB/ComicInfo parsing on Android while
  retaining rejection of DTDs and external entities.
- Bound retained full-image fallback bitmaps to the renderer's working-set budget and validate
  actual image headers before decoder allocation, including while page dimensions are provisional.

### Maintenance

- Added real Android coverage for multi-folder reconciliation, migrations, library navigation,
  mixed-format rendering, maximum-size pages, and long-document scrolling.
- Fixed host-side connected-test dependency resolution.

## 1.2.0 - 2026-10-20

### Reader

- Retain recently visible tiles within the existing extra-buffer limit for backward page turns,
  and reuse cached CBZ/raster pixels while changing sampling levels during scrolling or zooming.
- Added Standard, Increased and High page buffering. Device default selects Increased for
  the 4 GB RAM class and above, High for 8 GB and above, and Standard below 4 GB. Detection allows
  for kernel-reserved RAM; explicit saved choices take priority. Runtime memory safeguards
  remain active regardless of the selected tier.
- Added a Device default option to restore automatic buffering selection. Backgrounding suspends
  speculative work; Java heap, native allocation and system pressure checks limit extra decoding.
- Added global layout and reading-direction defaults, with per-title overrides and inheritance.
- Completion follows deliberate forward navigation beyond an issue or an explicit read action,
  independently of the saved page position.

### Library

- Added read/unread actions for individual issues and complete series, with unread and caught-up
  counts. Newly imported issues remain unread in an already-read series.
- Rescans can reconnect moved, unavailable comics after a verified full-content match, preserving
  positions, read status, bookmarks, favorites and metadata edits. Fingerprints for accessible
  imports up to 128 MiB are retained through bounded background work.

### Maintenance

- Separated library imports/scans, reader controls, indexing and open-document ownership, with
  cancellation and stale-completion checks. Database delegate extraction remains a separate
  follow-up pending the connected Android baseline.
- Prepared English/Finnish store metadata, release notes and build-verification tools for F-Droid.

## 1.1.0 - 2026-09-08

### Library

- Added consistent forget actions for unavailable titles and complete series, including explicit
  confirmation that comic files are never deleted.
- Added a review-and-remove flow for entries proven missing by a complete folder scan. Titles made
  unavailable by lost or released folder access are excluded from bulk removal.
- Added a per-comic metadata editor for custom display titles, automatic/manual/standalone series
  grouping, existing-series suggestions, issue numbers, and restoring the detected title.

### Reader

- Failed opening/retry attempts preserve saved titles, grouping, availability, and page indexes.
- Extend visible-frame tile budgeting to CBZ/raster images and avoid offscreen high-resolution
  tile requests that compete with currently visible pages.
- Mirror the page slider, preview position, and bottom navigation arrows for RTL reading.
- Unavailable series issues now have named notices that ordinary navigation can pass, with Retry
  and no changes to the missing issues' reading progress, page counts, or bookmarks.
- Budget PDF tile resolution across all visible pages together to prevent cache churn in
  continuous and two-page views, including viewports straddling page boundaries.
- Added cover-aware two-page spreads with natural LTR and RTL placement, standalone landscape
  pages, spread navigation, and shared zoom and pan controls.
- Added forward navigation from the end of an issue into the next available issue in its series.
- Added backward navigation from the first page into the final page or spread of the previous issue.
- Continuous mode now buffers adjacent issues and crosses issue boundaries through ordinary
  scrolling, with inline separators and loading, unavailable, and retry states.
- Fixed continuous scrolling stalling on short single-page issues and restoring into the previous
  issue when the buffered content is shorter than the viewport.
- Simplified the reader menu and moved Background color and Hardware shortcuts into Reader options.

## 1.0.3 - 2026-08-31

### Reader

- Fixed flashing dark tile placeholders when zooming PDF pages in paged or continuous mode.

## 1.0.2 - 2026-08-30

### Reader

- Added a configurable global default zoom with per-title remembered zoom taking precedence and
  Fit width as the built-in fallback.

## 1.0.1 - 2026-08-29

### Compatibility

- Changed the Android application ID from `com.localtools.comicviewer` to
  `io.github.jnesew.comicviewer` before F-Droid submission, giving the app a project-owned namespace.
- Android treats 1.0.1 as a separate app from 1.0.0. The retired 1.0.0 build must be uninstalled
  first; its settings, reading state, and folder grants do not migrate automatically.

## 1.0.0 - 2026-08-29

Initial public release.

### Library

- Searchable, recycled cover grid with configurable density, filters, sorting, favorites, and
  persistent reading progress.
- Multi-file import through Android's system document picker.
- Optional recursive scan of one user-selected folder without broad storage access.
- Conservative series grouping from embedded metadata or folder structure, with manual overrides.
- Duplicate reconciliation that preserves progress, bookmarks, favorites, covers, and document
  access.

### Reader

- CBZ, ZIP, fixed-layout or image-centric EPUB, and PDF support.
- Paged and continuous-scroll modes with memory-bounded tiled decoding.
- Fit width, fit page, actual size, explicit zoom controls, pinch zoom, double-tap zoom, and an
  optional per-title gesture lock.
- Per-title progress, page-relative position, zoom, reading direction, bookmarks, and favorites.
- Page previews while scrubbing, natural page ordering, immersive controls, configurable canvas
  colors, tap zones, volume keys, and external-keyboard shortcuts.
- English and Finnish resources.

### Privacy, security, and release engineering

- Offline operation with no requested Android permissions, accounts, ads, analytics, telemetry,
  proprietary Google runtime dependency, or third-party production library.
- Storage Access Framework file selection and explicit backup/device-transfer exclusions.
- Bounded hostile-input handling for archives, EPUB metadata, PDFs, images, provider streams, and
  cache writes.
- Pinned Gradle wrapper and Android build tooling, strict dependency verification, read-only CI,
  source/security checks, and byte-reproducible unsigned release builds.
- Custom adaptive and legacy launcher artwork.
