#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "${BASH_SOURCE[0]}")/.."
revision=$(git rev-parse --short=12 HEAD)
if [[ -n $(git status --porcelain) ]]; then revision+="-dirty"; fi
./gradlew --dependency-verification strict -PcomicViewerUnsignedRelease=true \
    "-PimportBenchSource=$revision" assembleImportBench
mkdir -p dist
destination="dist/PComics-ImportBench-${revision}.apk"
cp app/build/outputs/apk/importBench/app-importBench.apk "$destination"
sha256sum "$destination"
