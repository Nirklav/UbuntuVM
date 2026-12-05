#!/bin/sh
set -eu

# Run from the directory containing the disk and boot archive.
manifest=${1:?Usage: verify-runtime-manifest.sh RUNTIME_MANIFEST}
if ! awk '
    { sub(/\r$/, "") }
    NF == 2 && length($1) == 64 && $1 ~ /^[0-9a-f]+$/ && $0 == ($1 "  " $2) { files[$2]++ }
    END { exit !(NR == 2 && files["system.img.gz"] == 1 && files["integration.cpio.gz"] == 1) }
' "$manifest"; then
    echo "Invalid Ubuntu runtime checksum manifest: $manifest" >&2
    exit 1
fi
sha256sum -c --strict -- "$manifest"
