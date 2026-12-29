#!/usr/bin/env bash
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
output_dir="$project_dir/build/native-region-host"
mkdir -p "$output_dir"
clang -std=c11 -O2 -g -Wall -Wextra -Werror -pthread -I "$project_dir/app/src/main/cpp" \
  "$project_dir/app/src/main/cpp/mpvtv_region.c" "$project_dir/tests/native-region-host/region.c" -o "$output_dir/region-test"
"$output_dir/region-test"
