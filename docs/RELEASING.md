# Preparing a release

The tracked `scripts/prepare-obtainium-release.sh` verifies and stages a signed APK
for GitHub releases and Obtainium. It never commits, pushes, creates/moves tags,
or publishes. For development setup and checks, see [BUILDING.md](BUILDING.md).
For a new app or repository with no published APK, follow
[first publication](FORKING.md#publish-the-first-release) instead.

For PComics, prepare a [signed candidate](#signed-candidate-before-tagging) for direct
testing, then promote the same APK to a GitHub prerelease for Obtainium testing.
The [disposable signing tests](HYBRID_SIGNING.md) use separate identities.

## Requirements

Use the toolchain in [BUILDING.md](BUILDING.md#toolchain-and-local-setup), plus:

- Python 3.11+, Bash, Git, and authenticated GitHub CLI (`gh`).
- For hybrid signing, a JDK 17 build with ML-DSA-65 support and Android Build Tools
  37.0.0 alongside 35.0.1. The packaging tools and Android target are unchanged.
- `origin` identifying your GitHub.com repository over HTTPS or SSH.
- A populated Gradle dependency cache for the isolated offline rebuilds.
- The `apksigcopier` Python module importable by the same `python3` interpreter.

A system package providing that module works. Alternatively, use an external
virtual environment with the pinned, hash-verified host tools:

```bash
python3 -m venv "$HOME/.venvs/reader-release"
source "$HOME/.venvs/reader-release/bin/activate"
python3 -m pip install --require-hashes --only-binary=:all: -r scripts/release-tools.requirements.txt
python3 scripts/compare_apk_signatures.py --check
```

`gradle.properties` holds the public app ID, artifact prefix, release-note name,
release branch, retired IDs, version name, and version code. Defaults preserve
older checkouts; [FORKING.md](FORKING.md#choose-your-distribution-identity) describes
the settings. Signing credentials and local SDK settings remain untracked.

## Signing setup

The tracked public fingerprint in `scripts/release-certificate.sha256` is the
independent signing identity. Setup verifies your key against it; it never learns
or replaces the pin from a selected key or downloaded APK. A fork must establish
its own pin using [its trusted certificate](FORKING.md#establish-your-signing-identity).

From `comicViewerHybridFromCode` (14 upstream), the release also requires two
independently reviewed **certificate SHA-256** digests in
[`scripts/release-hybrid.json`](../scripts/release-hybrid.json). Keep the original
key and its pin for v2/v3. Android 17 and later verify the additional v3.2 block.
See [Android's v3.2 specification](https://source.android.com/docs/security/features/apksigning/v3-2).

Use the following files under `~/pcomics-hybrid-1` or set
`COMICVIEWER_HYBRID_DIR` to an absolute directory outside the checkout.
Keep the keystores, passwords and recovery copies private.

| File | Expected contents |
| --- | --- |
| `classical.p12` | Fresh RSA-4096 key with alias `pcomics-classical` |
| `pqc.p12` | Fresh ML-DSA-65 key with alias `pcomics-pqc` |
| `classical.lineage` | Original release certificate → new classical certificate |
| `pqc.lineage` | Original release certificate → new PQC certificate |

Each new PKCS12 store uses its own password for its key. Both independent lineages
must grant the original signer installed-data access and matching capabilities.
During rollout, `remove_rollback_from_code: null` requires rollback on both.
This authorizes a higher-code update signed with the original key alone, including
if someone compromises it. After validating the rollout, update both lineages to
remove rollback and set the cutoff to the first code requiring that change.
The verifier applies the earlier policy to earlier published codes.

For initial setup or to change the original key location, run

```bash
scripts/prepare-obtainium-release.sh --setup
```

Enter the keystore path and hidden password. Setup discovers matching private-key
aliases, selects a sole match or offers a choice, and reuses the store password
for the key if possible. It asks for a different key password only when needed.
The JDK inspector validates the private key before saving only the path and alias
to Git-ignored `signing/release.local.json`. It never exports the key. Rerun setup
to change that local selection. Setup does not build or contact GitHub.

An existing original key configuration works unchanged. Setup and fresh signing
check both lineages and prompt for the original keystore, any separate original
key password, then the new classical and PQC passwords in that order. The helper keeps
passwords in memory, sends them to the inspector/signer via standard input, and
excludes them from child environments, command arguments, and staged files.
Empty input, EOF, Ctrl+C, failed unlocking, or unavailable hidden entry stops the run.

Nonsecret path/alias settings have this precedence:

1. `COMICVIEWER_KEYSTORE_PATH` and `COMICVIEWER_KEY_ALIAS` environment variables.
2. An explicit `COMICVIEWER_SIGNING_PROPERTIES` properties file.
3. Saved `signing/release.local.json` settings.
4. The legacy ignored `signing/keystore.properties` file.

Relative paths resolve from the repository root. Properties use Java escapes and
continuations. Stored password fields are ignored; interactive mode also ignores
environment passwords. The compatibility variable `COMICVIEWER_EXPECTED_CERT_SHA256`,
if present, must agree with the tracked pin and cannot override it.

For unattended operation, explicitly use `--non-interactive` with
`COMICVIEWER_STORE_PASSWORD` supplied by a trusted local secret provider. Optional
`COMICVIEWER_KEY_PASSWORD` selects a separate password; otherwise reuse is attempted.
For hybrid signing also supply `COMICVIEWER_CLASSICAL_PASSWORD` and
`COMICVIEWER_PQC_PASSWORD`. Values must be single-line. This mode supports `--setup` too, never prompts or
falls back to stored passwords, and needs an explicit alias if discovery is ambiguous.
Upstream CI builds unsigned artifacts and does not receive release credentials.

## Version, notes, and source

Choose the version once for the complete release cycle:

| Bump | Use |
| --- | --- |
| Patch | Compatible fixes, cleanup, build tooling, or documentation |
| Minor | Compatible features or substantial functionality improvements |
| Major | Deliberate breaking changes, such as dropping Android support or requiring data resets |

A data-preserving schema migration alone is not a major change. Feature/bugfix
branches inherit their staging branch's version. Skip bumping if it is already set.
Every newly distributed APK with changed contents needs a higher Android code.

From a clean checkout, start a new cycle with, for example:

```bash
scripts/prepare-obtainium-release.sh --bump patch
```

The selected component increments from the higher local/published version base;
lower components reset. The code becomes one above the highest local/published
code for the configured app ID. The command updates `gradle.properties` and creates:

- a dated `CHANGELOG.md` section;
- `docs/RELEASE-NOTES-<version>.md`, headed `# <release name> <version>`;
- English/Finnish `fastlane/metadata/android/<locale>/changelogs/<code>.txt` files.

Replace generated TODO text, review the release date, and commit. Localized listing
changelogs must contain 1–500 characters. Existing notes are not overwritten.
Normal preparation never bumps the version automatically.

### Writing release notes

Lead with the most useful change and keep each bullet to one topic. Use these
lengths as guidelines, with room for upgrade steps, compatibility or security notices.

| Where | What to include | Typical length |
| --- | --- | --- |
| GitHub release notes | Changes readers will notice. Leave walkthroughs to the user guide. | 60–120 words |
| Repository changelog | Notable user and technical changes, including developer tools. | 100–180 words |
| Store listings | Highlights in English and Finnish. | 250–500 characters per language |

Skip section headings for short updates. Include performance figures only
when representative, repeatable measurements support them.

### Source and release history

Push the intended source to the configured release branch (upstream uses `main`)
and create/push its exact `v<versionName>` tag. Public preparation requires a clean
checkout at that local and remote tag, with the commit reachable from the freshly
fetched release branch. It will not move tags or push source on your behalf.

Published releases, including prereleases, establish the version-code baseline;
drafts and local test tags do not. The helper reads package/version/certificate
from published APKs, caches them under ignored `dist/release-cache/`, and checks
GitHub's SHA-256 asset digest on each run. Live history/network failures stop the run.

Only explicitly configured retired IDs are excluded. A release missing an APK is
excluded only when its tagged source proves a retired ID. Foreign packages,
ambiguous APK assets, missing digests, or tag/APK disagreements require inspection.
Published prereleases count, while new release targets use stable `X.Y.Z` names.

## Signed candidate before tagging

On a clean committed checkout with current release notes, run

```bash
scripts/prepare-obtainium-release.sh --candidate
```

Add `--check` for preflight only. This mode checks live GitHub release history
and runs the full build and signing checks without requiring a pushed branch or
tag. It writes the production-signed APK and checksum to
`dist/candidate-v<version>/`. The bundle is marked `publishable: false`.
Keep it intact. Test the direct update over a previous published installation.
Reserve an independent installation of that version for the Obtainium test.

After review, push the source and exact tag as described above. Run normal
preparation below in the same checkout. The candidate must match the Git tree,
version, pins and independent unsigned rebuild. Signing or amending the Git
commit may change its ID while preserving the tree. The release manifest records
the commit and tree IDs. Gradle omits the commit ID from the APK so these Git
operations can preserve the tested bytes. A conflicting candidate
stops preparation. Keep a backup before moving an obsolete candidate aside.
Changed externally distributed APKs require a new version code.

## Prepare and review

After signing setup and the source/tag steps, run:

```bash
scripts/prepare-obtainium-release.sh
```

It checks source, published versions, notes and signer identities. Use `--check`
for preflight alone. With a saved candidate, existing bundle or already published
version, it reuses and verifies the signed APK without asking for keys. For a new
release with no saved APK, it checks credentials and signs after the build gate.

The full run performs the [build verification gate](BUILDING.md#verification),
compares the canonical unsigned candidate with two isolated builds, inspects
package/version/permissions and debuggable status, and checks ZIP alignment,
signatures and equality with the rebuild. Hybrid verification checks both branches
and simulates the platform decisions at API levels 26, 28, 36 and 37.
Source and live release-history checks run again before final staging.

The comparison helper preserves explicit UTF-8 ZIP filename flags on newer Python
versions. For hybrid releases it verifies signatures with Build Tools 37.0.0,
copies the original signatures to the independent rebuild and requires byte-for-byte
equality with the tested APK. Signing the same input again can change its hash.

The bundle appears atomically under `dist/obtainium-v<version>/`:

| File | Purpose |
| --- | --- |
| `<artifact prefix>-v<version>.apk` | Verified signed APK |
| `<APK filename>.sha256` | Checksum usable with `sha256sum --check` |
| `release-notes.md` | Reviewed versioned release notes |
| `changelog-en-US.txt`, `changelog-fi-FI.txt` | Listing changelogs |
| `release.json` | Source, identity, toolchain, baseline, hashes, and actual check results |

Conflicting, incomplete, modified, or older-format bundles are not overwritten.
Identical reruns preserve them. Rebuilding a published version requires its exact
source/code and byte-identical signed APK; otherwise bump the version. The helper
prints no new-publication command for an already published exact rebuild.

A directory lock prevents concurrent preparation. Normal failures clean temporary
work and release the lock. After a forced kill or power loss, inspect running
processes before removing `dist/.release-preparation.lock` or `.release-*` leftovers.
Existing completed bundles and earlier unsigned candidates are preserved.

Run the [connected Android suite](BUILDING.md#android-instrumentation-tests) and
manual installation/upgrade/reader checks before publishing. Preparation does not
perform device tests and records them as `not_run` in the manifest. It then prints
a repository-specific `gh release create` command with exact assets/tag and
`--notes-file`; execute it only after reviewing the bundle and device evidence.
For hybrid releases the suggested command includes `--prerelease`. Keep the stable
`vX.Y.Z` tag and matching APK version. Enable prereleases in the test Obtainium
entry, check a real in-place update with saved data, and promote that GitHub
release by clearing its prerelease flag. Keep the APK and checksum unchanged.
A device running Android 16 or earlier exercises the legacy signer. Also test
on Android 17 or later before concluding that the hybrid migration works. F-Droid review
templates and fork metadata are described in [FORKING.md](FORKING.md#store-metadata).

## Verification before tagging

From a clean committed checkout:

```bash
scripts/prepare-obtainium-release.sh --check --development
scripts/prepare-obtainium-release.sh --development
```

Development mode runs the unsigned build/reproducibility checks without GitHub,
credentials, or `apksigcopier`. Its separate bundle at
`dist/development-v<version>-<commit>/` uses a `-development-unsigned.apk` suffix,
records `publishable: false`, and prints no publication command. An unsigned APK
cannot replace a signed installation. Use this for unmerged/untagged source.

## Release-tool tests

```bash
COMICVIEWER_REQUIRE_SIGNING_TESTS=1 python3 -m unittest discover -s scripts/tests -v
```

With the SDK, JDK 17, and host Python tools installed, this includes policy tests
with temporary Git remotes/fake external tools plus real disposable PKCS12/JKS
inspection and SDK signing/comparison tests. It covers hidden terminal entry,
certificate failures, fork identity/branch handling, version guards, cancellation,
reruns, and rejected corrupted/mismatched APKs. It does not use release credentials
or publish. Without the environment flag, missing native prerequisites cause skips;
CI requires them. These tests complement actual build and device evidence.

The upstream public certificate pin was verified against the
[v1.3.0 APK](https://github.com/jnesew/ComicReader/releases/tag/v1.3.0), SHA-256
`961b49dd32e0e27a6e1cd287ec59e082eaff8be2dc48389eed6cd4a5caa5ad23`, and five earlier
published APKs for the current upstream application ID. Retain independent
certificate evidence when adapting the release identity.
