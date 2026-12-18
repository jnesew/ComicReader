#!/usr/bin/env bash
set -euo pipefail
if [[ $# -ne 3 ]]; then
    echo "Usage: $0 SIGNED_APK REBUILT_UNSIGNED_APK EXPECTED_CERT_SHA256" >&2
    exit 2
fi
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
exec python3 "$script_dir/prepare_obtainium_release.py" --verify-apk "$@"
