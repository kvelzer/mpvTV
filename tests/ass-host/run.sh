#!/usr/bin/env bash
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
result_dir="$project_dir/build/ass-host"
mkdir -p "$result_dir"
python3 "$project_dir/tests/ass-host/check_fixtures.py" \
    "$project_dir/tests/ass-host/fixtures" \
    --result "$result_dir/result.json"
