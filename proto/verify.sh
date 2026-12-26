#!/bin/sh
# Verify vendored protos against the committed checksums (spec §19).
# Exits non-zero on any mismatch or missing file. Used in CI.
set -eu

DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$DIR/vendor"

if [ ! -f ../CHECKSUMS.sha256 ]; then
  echo "proto/CHECKSUMS.sha256 missing — run ./proto/fetch.sh" >&2
  exit 1
fi

shasum -a 256 -c ../CHECKSUMS.sha256
echo "All $(wc -l < ../CHECKSUMS.sha256 | tr -d ' ') proto files verified."
