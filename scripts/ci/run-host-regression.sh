#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
set -euo pipefail

export LC_ALL=C.UTF-8
export PYTHONDONTWRITEBYTECODE=1

project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$project_dir"

sdk_candidates=(
  "$project_dir/.tools/android-sdk"
  "${MPVTV_ANDROID_SDK:-}"
  "${ANDROID_HOME:-}"
  "${ANDROID_SDK_ROOT:-}"
)
android_sdk=''
for sdk_candidate in "${sdk_candidates[@]}"; do
  if [[ -n "$sdk_candidate" && -f "$sdk_candidate/platforms/android-35/android.jar" ]]; then
    android_sdk="$sdk_candidate"
    break
  fi
done
if [[ -z "$android_sdk" ]]; then
  printf 'Android 35 SDK unavailable: install platforms/android-35 or set MPVTV_ANDROID_SDK, ANDROID_HOME, or ANDROID_SDK_ROOT.\n' >&2
  exit 1
fi
export MPVTV_ANDROID_SDK="$android_sdk"

suites=(
  tests/ass-host/run.sh
  tests/core/run.sh
  tests/directory-catalog/run.sh
  tests/directory-plan/run.sh
  tests/folder-delete-planner/run.sh
  tests/http-origin/run.sh
  tests/http-webdav-host/run.sh
  tests/library-host/run.sh
  tests/metadata-sort/run.sh
  tests/native-build-hygiene/run.sh
  tests/native-clock/run.sh
  tests/native-overlay/run.sh
  tests/native-region-host/run.sh
  tests/native-track-cache/run.sh
  tests/network-online-host/run.sh
  tests/pgs/run.sh
  tests/playback-state-host/run.sh
  tests/smb-host/run.sh
)

for suite in "${suites[@]}"; do
  if [[ ! -f "$suite" ]]; then
    printf 'Missing test suite: %s\n' "$suite" >&2
    exit 1
  fi
done

shell_passed=0
for suite in "${suites[@]}"; do
  printf '\n==> %s\n' "$suite"
  bash "$suite"
  shell_passed=$((shell_passed + 1))
done

printf '\nShell suites passed: %d\n' "$shell_passed"
printf 'Host regression PASS\n'
