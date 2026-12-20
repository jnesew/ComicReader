# Security and privacy model

PComics is an offline document viewer. It requests no Android permission, has no production
dependency, performs no network operation, and accepts content only through Android's Storage
Access Framework grants. Comic files and document-provider metadata are nevertheless untrusted.

## Hostile-input limits

The shared `InputLimits` policy is applied at the point bytes are read, not only to provider or ZIP
size declarations. Declarations remain useful early-rejection signals.

| Input | Limit |
|---|---:|
| Provider/archive/PDF document copy or complete fingerprint | 4 GiB |
| Expanded image page or extracted cover | 256 MiB |
| ZIP entries or listed folder children | 50,000 |
| Comic/EPUB/PDF/folder pages | 20,000 |
| Central directory in a directly read CBZ, including extra fields and comments | 32 MiB |
| Aggregate encoded entry names in a directly read CBZ | 16 MiB |
| Compressed bytes above declared output for a directly read entry | 1 MiB plus 1/16 of declared output |
| Declared aggregate ZIP expansion | 16 GiB |
| Declared compression ratio (entries at least 1 MiB) | 1,000:1 |
| XML metadata document | 4 MiB (ComicInfo.xml remains 1 MiB) |
| Image dimension | 262,144 pixels per axis |
| Image area | 256 megapixels |
| Non-region-decoder fallback bitmap | 32 megapixels after sampling |
| Display title or series name | 512 Unicode code points |
| Issue number | 128 Unicode code points |
| Provider/archive identifier or relative path | 8,192 Unicode code points |

Streams that exceed their byte budget, repeatedly return no data, or observe thread interruption
fail with a controlled I/O error. Temporary archive, PDF, page, and cover writes use a sibling
`.partial` file and remove it on failure or cancellation before any complete cache is replaced.
Image dimensions are checked before preview/full-bitmap allocation, and PDF/CBZ counts are checked
before page-sized arrays are allocated. Explicit image-folder imports apply the same page, child-count,
stream, and image limits, and cap known child-image sizes in aggregate at 4 GiB. Incomplete provider
listings are rejected before the saved page manifest is reconciled.

Seekable CBZ files use positioned reads on the provider's read-only descriptor.
The reader checks the central directory size before reading it and validates
local entry ranges on access. It supports single-disk stored and DEFLATE data,
including ZIP64 offsets. It bounds compressed input independently of expanded
output because empty DEFLATE blocks can consume input without producing bytes.
Each range permits up to 64 short reads returning fewer than 128 bytes.
Requests satisfied in full do not count. An individual provider call can still block.

The reader checks descriptor size and modification time after directory parsing,
around entry reads and before completing the page index. A detected change
invalidates the open archive. These checks cannot detect every edit if a provider
reports unchanged metadata. Full entry reads verify lengths and CRC before a
page extraction can replace an existing cache file. Image bounds probes may
stop early. Invalid directory structures, duplicate names and encrypted entries
fail closed. Non-seekable sources retain the bounded temporary file fallback.
EPUB parsing continues to use the platform ZIP reader.

Visible and optional tiles, sampled backing images, and admitted tile output share one reader
session pixel allowance of half the Java heap class, bounded to 48–192 MiB. The allowance
reserves 4–12 MiB for a shared cache of thumbnails and enlarged page previews. The reader
plans visible pages together across issue boundaries and releases optional pixels and
offscreen history first when visible allocations need room.
Tile decoding and cleanup use one session scheduler with at most three workers and serialized
work for each document, including retiring work that cannot be interrupted inside a platform codec.

Raster formats without region decoding retain at most one sampled full-image backing bitmap per
document. Its 24–64 MiB per-document limit and the 32-megapixel hard fallback limit apply in addition
to the shared session allowance; the decoder increases sampling when the shared allowance cannot
admit the preferred backing image. Actual image headers are validated before decoder construction
and supply allocation dimensions even while page-index metadata is provisional. Extracted page
files can survive decoder eviction within a 256 MiB cache per open document; an atomic extraction
can temporarily require one additional page file. Closing the document removes its page cache.

Memory-pressure trimming releases backing images and tiles; visible allocation failures retry at
a cheaper resolution with bounded attempts. This bounds retained and admitted application pixels,
not all temporary allocations inside Android's decoders, delayed reclamation, or GPU copies.
File-size limits are rejection ceilings rather than a promise that every document below them fits
every device.

EPUB and ComicInfo XML is decoded strictly as UTF-8 or UTF-16 before parsing. DTD and entity
declarations are rejected before the platform DOM parser sees them, and external resolution is
disabled. EPUB may contain the inert HTML5 doctype without an internal subset or external DTD.

## Build and release boundary

- Gradle 8.14.6's binary distribution and wrapper JAR have pinned published SHA-256 values.
- Android Gradle Plugin 8.13.2 and JUnit's transitive graph use strict dependency verification.
- A shared version policy patches affected transitive build-tool libraries in plugin and
  project configurations, including the separate connected-test runner. The
  `verifyToolchainDependencies` task checks resolved coordinates and empty application
  runtime graphs; see [BUILDING.md](BUILDING.md#dependency-verification).
- Repository filters fail closed: Android build groups resolve only from Google, while test and
  ordinary Java groups resolve from Maven Central. Plugin Portal is not configured.
- `scripts/verify-source-security.sh` checks the wrapper, dependency metadata, tracked artifacts,
  permission declarations, and common private-key/credential patterns.
- `scripts/verify-database-roundtrip.sh` checks normalized supplementary-plane Unicode and the
  Java metadata limits across a close/reopen SQLite round trip.
- `scripts/verify-reproducible-build.sh` builds two isolated unsigned source trees and requires
  byte-for-byte identical APKs.
- CI has read-only repository permission, creates no signed artifact, and checks the final APK has
  no requested Android permission and no runtime dependency.

Official release signing occurs outside CI. Signing credentials are never stored in this repository
or included in issues, messages, build logs, or release assets. Public release records may include
the non-secret signing certificate fingerprint and APK checksums.

## Manual reading-state backup

From the library menu, **Reading backup** exports or restores a local JSON file
via Android's file picker. It contains verified full-file SHA-256 fingerprints, page
bookmarks, title favorites, and reading position/status only. It never contains comic
bytes, provider addresses, paths, display titles, or app settings. The file is not
encrypted; keep it private if your reading history is sensitive.

Export shows what it will omit before asking where to write a new, empty local file.
The save path rejects registered comic documents (including picker/tree aliases and image
folder pages), does not request truncation, and checks that the opened file is empty.
An ordinary comic file
needs a recorded full fingerprint that matches a fresh byte-for-byte hash; image
folders and series favorites have no portable identity and are not exported. Import
only matches already imported, freshly verified, unique files. It previews
unmatched/ambiguous entries and out-of-range bookmarks or positions, then asks before
merging. It keeps existing bookmarks and favorites, adds those in the backup, and
applies a newer position or read status. Book files, library membership, grants,
and reader settings are unchanged. Import matching never relies on a title, path,
or prefix hash alone.

Backup files are limited to 4 MiB, 2,000 titles, and 20,000 bookmarks. Each verification
pass reads at most 256 files, 512 MiB per file, and 2 GiB in total. Libraries or providers
that exceed these limits may leave some entries unverified. If a target or one of its
matched files changes between review and restore, review the backup again instead of
applying it to the old match.

## Backup caveat

`android:allowBackup="false"`, pre-Android-12 backup exclusions, and Android-12+ cloud/device
transfer exclusions request that all application data remain in its originating profile. Android
permits device manufacturers to customize some device-to-device transfer behavior, so the project
does not claim control over modified OEM software outside the application sandbox.

## Local verification

Follow the [build verification gate](BUILDING.md#verification), including actual
Android and manual device checks appropriate to the change. Release identity,
certificate pins, and publication checks are described in [RELEASING.md](RELEASING.md).

Vulnerability reports follow the root [security policy](../SECURITY.md).
