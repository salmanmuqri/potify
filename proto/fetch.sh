#!/bin/sh
# Re-fetch the pinned proto set and regenerate checksums (spec §5/§19).
# Reads the pin from PINS.toml. Run from anywhere.
set -eu

DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$DIR"

BASE=$(sed -n 's/^raw_base = "\(.*\)"/\1/p' PINS.toml)
REF=$(sed -n 's/^ref = "\(.*\)"/\1/p' PINS.toml)
API="https://api.github.com/repos/librespot-org/librespot/contents/protocol/proto?ref=$REF"

echo "Fetching proto set at $REF ..."
rm -rf vendor && mkdir -p vendor

curl -fsSL "$API" \
  | node -e 'let d="";process.stdin.on("data",c=>d+=c).on("end",()=>{JSON.parse(d).forEach(f=>{if(f.name.endsWith(".proto"))console.log(f.name)})})' \
  > /tmp/spotifyre_proto_list.txt

while read -r f; do
  curl -fsSL "$BASE/$f" -o "vendor/$f"
done < /tmp/spotifyre_proto_list.txt

( cd vendor && shasum -a 256 *.proto ) > CHECKSUMS.sha256
echo "Wrote $(wc -l < CHECKSUMS.sha256 | tr -d ' ') checksums to CHECKSUMS.sha256"
