#!/usr/bin/env bash
set -euo pipefail
dest="${1:?Pass a directory for the native library}"
mkdir -p "$dest/arm64-v8a"
apk=$(mktemp)
trap 'rm -f "$apk"' EXIT
curl --fail --silent --show-error --location --retry 3 --max-time 300 \
  https://github.com/Cyletix/CyIME/releases/download/1.16.11/CyIME-1.16.11-arm64-v8a.apk -o "$apk"
echo "39fbb925ac27a237567ed47ba45b04ced830b7db4822b3c3b3111158c75f2bcb  $apk" | sha256sum --check
unzip -p "$apk" lib/arm64-v8a/libcytranslate.so > "$dest/arm64-v8a/libcytranslate.so"
# prepareOfflineTranslateLibraries verifies the extracted file against its own digest.
