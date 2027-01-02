#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
set -euo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

python3 -B - "$ROOT/scripts/native/embed-sub-overlay.py" "$TMP/track_cache_helpers.inc" <<'EOF'
from pathlib import Path
import sys

src = Path(sys.argv[1]).read_text()
begin = "/* MPVTV_TRACK_CACHE_HELPERS_BEGIN */"
end = "/* MPVTV_TRACK_CACHE_HELPERS_END */"
s = src.index(begin)
e = src.index(end) + len(end)
# Unescape Python triple-quoted string escapes used inside patch_track_cache().
code = src[s:e].replace("\\\\n", "\\n")
Path(sys.argv[2]).write_text(code + "\n")
EOF

CC="${CC:-clang}"
"$CC" -std=c11 -O2 -Wall -Wextra -Werror -I"$TMP" \
  "$ROOT/tests/native-track-cache/TrackCacheTest.c" \
  -o "$TMP/track_cache_test"
"$TMP/track_cache_test"
