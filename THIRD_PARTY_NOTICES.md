# Third-party notices

The PComics APK contains no third-party runtime library. It uses Android platform APIs and the
project's own Java, resources, and artwork. The following development components are not linked
into the APK:

| Component | Use | License |
|---|---|---|
| Gradle Wrapper 8.14.6 | Reproducible build bootstrap; the wrapper JAR is vendored | Apache License 2.0 |
| Android Gradle Plugin 8.13.2 | Build tooling downloaded from Google's Maven repository | Apache License 2.0 (AOSP build tooling) |
| Tink 1.14.1 | Transitive build-tool cryptography and generated Protobuf classes | Apache License 2.0 |
| Android SDK Platform/Build Tools | Compilation, packaging, alignment, and signature verification | Android SDK license terms |
| JUnit 4.13.2 | Unit tests only | Eclipse Public License 1.0 |
| Hamcrest Core 1.3 | Transitive unit-test assertions only | BSD 3-Clause License |

The Gradle Wrapper's Apache 2.0 license is reproduced in
[`third_party/gradle-wrapper-LICENSE.txt`](third_party/gradle-wrapper-LICENSE.txt). JUnit and
Hamcrest are resolved at build/test time with pinned SHA-256 checksums and are not redistributed in
the PComics source tree or APK.

The Android Gradle Plugin is AOSP build tooling; see the
[upstream Gradle task source license](https://android.googlesource.com/platform/tools/base/+/studio-master-dev/build-system/gradle-core/src/main/java/com/android/build/gradle/internal/TaskManager.java).
SDK package distribution terms are distinct from the licenses of their individual components.
The pinned AGP POM declares Apache License 2.0, and its JAR includes a `NOTICE` file.
Resolved transitive coordinates and SHA-256 pins are recorded in
`gradle/verification-metadata.xml`; the dependency-security build reports show the
versions actually selected. Inspect artifact licenses/notices when redistributing
the development tools themselves.

## Visual assets

The launcher icon and its Android derivatives are original artwork created for ComicViewer,
now PComics, and are included under the repository's MIT License.

The README's Obtainium badge is copied from the
[Obtainium project](https://github.com/ImranR98/Obtainium/tree/main/assets/graphics) as directed by
its [official badging guide](https://github.com/ImranR98/apps.obtainium.imranr.dev/blob/main/BADGING.md).
Obtainium is distributed under the GNU General Public License version 3; the upstream license is
reproduced in
[`third_party/obtainium-badge-LICENSE.txt`](third_party/obtainium-badge-LICENSE.txt). The badge is
used only in repository documentation and is not included in the PComics APK.

The current documentation and store screenshots show public-domain newspaper pages by Winsor
McCay, Gustave Verbeek, and Richard F. Outcault. The screenshot provenance lists every page and
its source record. [Screenshot provenance](docs/STORE-ASSETS.md)

Earlier promotional screenshots included *Pepper & Carrot — Episode 10: Summer Special*,
with art, scenario, and the Hereva universe by David Revoy and English translation by Alex Gryson
under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). They also included “Signal in the
Rain,” an original AI-generated test sample dedicated under
[CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/).

Comic artwork appears only in screenshots. The APK contains no sample comics.
