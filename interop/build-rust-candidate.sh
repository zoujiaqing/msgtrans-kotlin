#!/usr/bin/env bash
# Build the interop peer from an already unpacked msgtrans-2.0.0.crate.
set -euo pipefail
if [ "$#" -ne 2 ]; then
  echo "usage: $0 <unpacked msgtrans-2.0.0 directory> <new build directory>" >&2
  exit 2
fi
candidate="$(cd "$1" && pwd -P)"
build="$2"
source_dir="$(cd "$(dirname "$0")/rust-peer" && pwd)"
test -f "$candidate/Cargo.toml"
mkdir "$build"
cp -R "$source_dir/src" "$build/"
# Resolve the candidate locally, without overriding the manifest used in beta CI.
# JSON-compatible quoting for the TOML string (also handles spaces).
quoted="${candidate//\\/\\\\}"
quoted="${quoted//\"/\\\"}"
awk -v path="$quoted" '
  /^msgtrans = / {
    sub(/version = "[^"]+"/, "version = \"=2.0.0\"")
    sub(/\{ /, "{ path = \"" path "\", ")
  }
  { print }
' "$source_dir/Cargo.toml" > "$build/Cargo.toml"
cargo build --release --manifest-path "$build/Cargo.toml"
