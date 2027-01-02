#!/usr/bin/env bash
set -euo pipefail
project_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
mkdir -p "$project_dir/build/native-clock"
clang -std=c11 -D_POSIX_C_SOURCE=200809L -D_DEFAULT_SOURCE -Dsyscall=probe_syscall \
  -I "$project_dir/app/src/main/cpp" \
  "$project_dir/app/src/main/cpp/mpvtv_clock.c" \
  "$project_dir/tests/native-clock/ClockCompatTest.c" \
  -o "$project_dir/build/native-clock/clock-contract-test"
"$project_dir/build/native-clock/clock-contract-test"
python3 -B - "$project_dir" <<'PY'
from pathlib import Path
import runpy
import sys
root = Path(sys.argv[1])
patch = runpy.run_path(str(root / "scripts/native/embed-sub-overlay.py"))
(root / "build/native-clock/writer.inc").write_text(patch["AUDIOTRACK_THREAD_NEW"])
(root / "build/native-clock/position.inc").write_text(patch["AUDIOTRACK_CLOCK"])
(root / "build/native-clock/estimate.inc").write_text(patch["AUDIOTRACK_POSITION_NEW"])
PY
clang -std=c11 -I "$project_dir/build/native-clock" "$project_dir/tests/native-clock/AudioWriteTest.c" \
  -o "$project_dir/build/native-clock/audio-write-test"
"$project_dir/build/native-clock/audio-write-test"
clang -std=c11 -D_POSIX_C_SOURCE=200809L -Wall -Wextra -Werror \
  -I "$project_dir/build/native-clock" "$project_dir/tests/native-clock/AudioPositionTest.c" \
  -o "$project_dir/build/native-clock/audio-position-test"
"$project_dir/build/native-clock/audio-position-test"
