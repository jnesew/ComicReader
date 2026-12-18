# Hybrid APK signing tests

The optional [test script](../scripts/prototype_hybrid_signing.py) exercises
[APK Signature Scheme v3.2](https://source.android.com/docs/security/features/apksigning/v3-2)
using temporary keys and code-free APKs. It checks signer ancestry, verification
across API levels and the effect of signing on reproducible builds.

The [release workflow](RELEASING.md#signing-setup) uses the same verification
probe with separately pinned production identities. These tests leave that configuration unchanged.
Keep test APKs out of release artifacts.

## Requirements

- Python 3.11 or later with [apksigcopier](RELEASING.md#requirements) available
  to the same interpreter.
- An Android SDK selected by `ANDROID_HOME`. The script uses SDK Platform 36 and
  Build Tools 35.0.1 for packaging, plus Build Tools 37.0.0 for hybrid signing
  and verification.
- A JDK with `java`, `javac` and `keytool` and a provider that supports
  ML-DSA-65 key generation and signatures. The script gives `JAVA_HOME/bin`
  precedence when `JAVA_HOME` is set.

These are requirements for the test tools. See [Building](BUILDING.md) for the
reader's build requirements.

## Run the checks

From the repository root, run

```bash
python3 scripts/prototype_hybrid_signing.py
```

Each invocation generates fresh test identities in a temporary directory.
The script prints a JSON report. Temporary keys and signing histories are
removed when the temporary directory closes.

| Option | Effect |
| --- | --- |
| `--fixtures PATH` | Export five signed test APKs and `report.json` into a new directory. Choose a path outside the checkout. |
| `--reader` | Also run the [unsigned rebuild check](../scripts/verify-reproducible-build.sh), then sign and compare the rebuilt reader in temporary storage. Requires a clean commit and an offline build cache. |

The options can be combined. The export excludes keys, signing histories and
reader APKs. Use files from a single invocation for each update test.

## Interpret the report

The test starts with one RSA signer. Two independent rotations authorize a
new RSA signer and an ML-DSA-65 signer from the same parent. The
[verification probe](../scripts/HybridSigningProbe.java) checks the expected
certificate hashes, both lineages and their capabilities. It also checks
verification profiles for API levels 26, 28, 36 and 37.

- `cert_sha256` identifies the generated test certificates. `fixtures` lists
  the version code and hash of each test APK.
- `negative_checks` covers missing hybrid signatures, swapped certificate
  hashes, unexpected rollback capability, mismatched ancestry and altered
  content or certificates.
- `comparison` and the optional `reader` section distinguish two questions.
  Compare `signed` with `repeat` to see whether signing the same input twice
  produced identical bytes. Compare `signed` with `copied` to check whether
  transferring the original signatures to a matching unsigned build reproduced
  the signed APK. The script requires the latter comparison to match and the
  reconstructed APK to verify.

## Test in-place updates

Host verification and package installation exercise different code paths.
Use a fresh, isolated Android test instance for each sequence. Install the
exported APKs in order with `adb -s SERIAL install -r FILE`. Check the package
version and UID after each step. The fixtures have no launcher.

The table describes expected outcomes for the test configurations. Numbers
in parentheses are fixture version codes.

| Sequence | API 36 | API 37 |
| --- | --- | --- |
| legacy (1) → transition (2) → recovery (4) | Accept | Accept with rollback capability |
| legacy (1) → transition (2) → hardened (3) → recovery (4) | Accept | Reject recovery after rollback capability is removed |
| legacy (1) → hardened (3) → unrelated (5) | Reject unrelated signer | Reject unrelated signer |

The recovery fixture has a higher version code to isolate signer authorization
from version downgrade checks. Check each intended distribution channel's
certificate handling, update path and reproducibility requirements separately.
