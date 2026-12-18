<p align="center">
  <img src="artwork/comicviewer-launcher-icon-512.png" alt="PComics icon" width="128">
</p>

# PComics for Android

An offline reader for comics stored on your device, with no accounts, ads, analytics,
or network access.

PComics was previously called ComicViewer. Your library and reading progress carry over.

Android 8.0–16 · English and Finnish · [MIT License](LICENSE)

## Features

- CBZ, ZIP, PDF, image-based EPUB, and loose image-folder comics.
- Single-page, two-page spread, and continuous reading, with zoom and reading-direction controls.
  In Single page mode, enable **Split wide pages** in the layout menu to read wide images
  one half at a time in the title’s reading direction. Page numbers and bookmarks stay the same.
- Series defaults for layout and page fit, with separate choices for individual issues.
- A page slider with enlarged previews, nearby thumbnails and numeric page entry.
- Searchable library with multiple folders, series overviews, Continue, and favorites.
- ComicInfo descriptions, creator credits, and publication details in the library and reader.
- Saved reading positions, bookmarks, and read/unread tracking across series.
- Light, Dark, and System default appearance.

## Install

Download the APK from the [latest GitHub release](../../releases/latest), or add
PComics to Obtainium for updates:

<p>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22io.github.jnesew.comicviewer%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fjnesew%2FComicReader%22%2C%22author%22%3A%22jnesew%22%2C%22name%22%3A%22PComics%22%7D">
    <img src="artwork/badge-obtainium.png" alt="Get PComics on Obtainium" width="200">
  </a>
</p>

See [installation and updates](docs/INSTALLING.md) for setup, manual Obtainium
configuration, and upgrade compatibility.

## Screenshots

### Library

<table>
  <tr>
    <td align="center"><a href="docs/screenshots/title-library.png"><img src="docs/screenshots/title-library.png" alt="Dark title library with issue badges, progress, and read status" width="240"></a><br><sub>Titles and progress</sub></td>
    <td align="center"><a href="docs/screenshots/light-library.png"><img src="docs/screenshots/light-library.png" alt="The same title library in Light appearance" width="240"></a><br><sub>Light appearance</sub></td>
    <td align="center"><a href="docs/screenshots/series-details.png"><img src="docs/screenshots/series-details.png" alt="Series overview with Continue, expanded issue description, and creator credits" width="240"></a><br><sub>Series details</sub></td>
  </tr>
</table>

### Reading

<table>
  <tr>
    <td align="center"><a href="docs/screenshots/paged-reading.png"><img src="docs/screenshots/paged-reading.png" alt="Single-page reading with bookmark, favorite, and zoom controls" width="240"></a><br><sub>Single-page reading</sub></td>
    <td align="center"><a href="docs/screenshots/continuous-series.png"><img src="docs/screenshots/continuous-series.png" alt="Continuous reading across a named series issue boundary" width="240"></a><br><sub>Continuous series reading</sub></td>
  </tr>
</table>

[Full screenshot gallery](docs/SCREENSHOTS.md) — title-display comparisons, series,
two-page spreads, folders, and reader options. [Public-domain artwork credits](docs/STORE-ASSETS.md#artwork-sources).

## Documentation

The [user guide](docs/USER_GUIDE.md) covers importing, supported formats, library
management, and reader controls. See the [changelog](CHANGELOG.md) for release history.

For development, see [building from source](docs/BUILDING.md),
[contributing](CONTRIBUTING.md), and [release preparation](docs/RELEASING.md).
For an independently branded app, see [forking and publishing](docs/FORKING.md).
Build-time and test-only components are listed in [third-party notices](THIRD_PARTY_NOTICES.md).

## Privacy and security

PComics requests no Android permissions. Files stay on your device and are
opened through Android's system file picker. See the [privacy policy](PRIVACY.md),
[security model](docs/SECURITY_MODEL.md), or [report a vulnerability](SECURITY.md).
