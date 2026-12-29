#!/usr/bin/env bash
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
out="$root/build/metadata-sort-host"
mkdir -p "$out"
javac -encoding UTF-8 -d "$out" "$root/app/src/main/java/io/github/kvelzer/mpvtv/core/Cancellation.java" "$root/app/src/main/java/io/github/kvelzer/mpvtv/core/MetadataSortScope.java" "$root/tests/metadata-sort/MetadataSortScopeTest.java"
java -cp "$out" io.github.kvelzer.mpvtv.core.MetadataSortScopeTest
