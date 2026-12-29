#!/usr/bin/env bash
# Build the interop peer from an already unpacked msgtrans-2.1.0.crate.
set -euo pipefail
if [ "$#" -ne 2 ]; then
  echo "usage: $0 <unpacked msgtrans-2.1.0 directory> <new build directory>" >&2
  exit 2
fi
candidate="$(cd "$1" && pwd -P)"
build="$2"
source_dir="$(cd "$(dirname "$0")/rust-peer" && pwd)"
test -f "$candidate/Cargo.toml"
mkdir "$build"
cp -R "$source_dir/src" "$build/"
# Resolve the candidate locally, without overriding the manifest used in CI.
python3 - "$source_dir/Cargo.toml" "$candidate" "$build/Cargo.toml" <<'PYTHON'
from pathlib import Path
import json, re, sys
manifest, candidate, output = sys.argv[1:]
source, hits = re.subn(r'^msgtrans = .*?default-features =',
    lambda _: 'msgtrans = { path = ' + json.dumps(candidate, ensure_ascii=False) +
              ', version = "=2.1.0", default-features =',
    Path(manifest).read_text(), flags=re.M)
if hits != 1:
    raise SystemExit("expected exactly one msgtrans dependency")
Path(output).write_text(source)
PYTHON
cargo build --release --manifest-path "$build/Cargo.toml"
