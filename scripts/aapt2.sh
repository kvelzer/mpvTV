#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
sdk_dir=""
for candidate in "${MPVTV_ANDROID_SDK:-}" "$project_dir/.tools/android-sdk" "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [[ -n "$candidate" && -d "$candidate/build-tools" ]]; then
        sdk_dir="$candidate"
        break
    fi
done
aapt2_bin=""
if [[ -n "$sdk_dir" ]]; then
    for bt in "$sdk_dir/build-tools/android-15/aapt2" "$sdk_dir/build-tools/35.0.0/aapt2"; do
        if [[ -x "$bt" ]]; then
            aapt2_bin="$bt"
            break
        fi
    done
fi
if [[ -z "$aapt2_bin" ]]; then
    printf '%s\n' 'Missing Android 35 aapt2. Run python3 scripts/bootstrap-tools.py or set ANDROID_HOME.' >&2
    exit 1
fi
case "$(uname -m)" in
    x86_64|amd64) exec "$aapt2_bin" "$@" ;;
    aarch64|arm64)
        if ! command -v qemu-x86_64 >/dev/null || \
            [[ ! -f "$project_dir/.tools/amd64-root/usr/lib64/ld-linux-x86-64.so.2" ]]; then
            printf '%s\n' 'Missing qemu-user or amd64 loader for ARM64 host. Run python3 scripts/bootstrap-tools.py.' >&2
            exit 1
        fi
        exec qemu-x86_64 -L "$project_dir/.tools/amd64-root" "$aapt2_bin" "$@" ;;
    *) printf 'Unsupported aapt2 host architecture: %s\n' "$(uname -m)" >&2; exit 1 ;;
esac
