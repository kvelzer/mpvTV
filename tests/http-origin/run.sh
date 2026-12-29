#!/usr/bin/env bash
set -euo pipefail
project_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
mkdir -p "$project_dir/build/http-origin"
clang "$project_dir/tests/http-origin/OriginTest.c" -o "$project_dir/build/http-origin/origin-test" \
    $(pkg-config --cflags --libs libavformat libavutil)
"$project_dir/build/http-origin/origin-test"
