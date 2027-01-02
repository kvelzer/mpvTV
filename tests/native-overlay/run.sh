#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
set -euo pipefail

ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

python3 -B - "$ROOT/scripts/native/embed-sub-overlay.py" "$TMP/blend_extract.h" << 'EOF'
from pathlib import Path
import sys
src = Path(sys.argv[1]).read_text()
start = src.index('/* MPVTV_OVERLAY_BLEND_BEGIN */')
end = src.index('/* MPVTV_OVERLAY_BLEND_END */') + len('/* MPVTV_OVERLAY_BLEND_END */')
Path(sys.argv[2]).write_text(src[start:end] + '\n')
EOF

CC="${CC:-clang}"
"$CC" -O2 -Wall -Wextra -Werror -I"$TMP" \
  "$ROOT/tests/native-overlay/OverlayBlendTest.c" \
  -o "$TMP/overlay_blend_test"
"$TMP/overlay_blend_test"
