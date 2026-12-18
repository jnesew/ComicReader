#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$project_dir"

fail() {
    echo "Source security check failed: $*" >&2
    exit 1
}

expected_wrapper_sha="ad16bca46cb71bb5887c546860d93992aeee35c1fdaf4a242b0a612375d937e0"
actual_wrapper_sha="$(sha256sum gradle/wrapper/gradle-wrapper.jar | cut -d' ' -f1)"
[[ "$actual_wrapper_sha" == "$expected_wrapper_sha" ]] || fail "unexpected Gradle wrapper JAR"

grep -Fxq \
    'distributionSha256Sum=7988ed071b2a07900e2ec715fca15c6ab72bce6db433af301fa7fa7e9407bd24' \
    gradle/wrapper/gradle-wrapper.properties || fail "Gradle distribution checksum is missing"
grep -Fxq 'distributionUrl=https\://services.gradle.org/distributions/gradle-8.14.6-bin.zip' \
    gradle/wrapper/gradle-wrapper.properties || fail "Gradle distribution URL is not pinned"
grep -Fxq 'validateDistributionUrl=true' gradle/wrapper/gradle-wrapper.properties ||
    fail "Gradle distribution URL validation is disabled"
[[ -s gradle/verification-metadata.xml ]] || fail "dependency verification metadata is missing"

tracked_sensitive="$(git ls-files | grep -E \
    '(^|/)(keystore\.properties|.*\.(jks|keystore|p12|pfx|pem|key|lineage))$' || true)"
if [[ -n "$tracked_sensitive" ]]; then
    fail "tracked signing/private-key material: $tracked_sensitive"
fi

tracked_packages="$(git ls-files | grep -E '\.(apk|aab|apks)$' || true)"
if [[ -n "$tracked_packages" ]]; then
    fail "tracked Android package artifact: $tracked_packages"
fi

if git grep -I -n -E \
        -- '-----BEGIN ([A-Z ]+ )?PRIVATE KEY-----|AKIA[0-9A-Z]{16}|gh[pousr]_[A-Za-z0-9_]{20,}' \
        -- . ':!third_party/**'; then
    fail "a private-key or credential pattern is present"
fi

password_matches="$(git grep -I -n -E -- \
    '(storePassword|keyPassword)[[:space:]]*=[[:space:]]*[^[:space:]]+' -- . || true)"
if [[ -n "$password_matches" ]]; then
    printf '%s\n' "$password_matches" >&2
    fail "a signing password assignment is present in tracked source"
fi

if grep -R -n '<uses-permission' app/src/main; then
    fail "the source manifest requests an Android permission"
fi

if grep -R -n -E 'android\.permission\.|<uses-library' app/src/main; then
    fail "an Android permission or runtime library reference is present"
fi

echo "Source security checks passed"
