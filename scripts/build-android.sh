#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
# Framework-only Android build script supporting both x86_64 and ARM64 Linux hosts.
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
check_only=false
platform_only=false
with_mpv=false
release=false
version_name="1.0.3"
version_code="10003"
engine_prefix_arg=""
module_arg="$project_dir/app"
while [[ $# -gt 0 ]]; do
    case "$1" in
        --check) check_only=true ;;
        --platform-only) platform_only=true ;;
        --with-mpv) with_mpv=true ;;
        --release) release=true ;;
        --version-name)
            shift
            [[ $# -gt 0 ]] || { printf '%s\n' '--version-name requires a value' >&2; exit 2; }
            version_name="$1" ;;
        --version-code)
            shift
            [[ $# -gt 0 ]] || { printf '%s\n' '--version-code requires a value' >&2; exit 2; }
            version_code="$1" ;;
        --engine-prefix)
            shift
            [[ $# -gt 0 ]] || { printf '%s\n' '--engine-prefix requires a path' >&2; exit 2; }
            engine_prefix_arg="$1" ;;
        --help)
            printf '%s\n' 'Usage: scripts/build-android.sh [module] [--check] [--platform-only|--with-mpv] [--engine-prefix path] [--release] [--version-name X.Y.Z] [--version-code N]' \
                '--check validates prerequisites without building or replacing APKs.' \
                '--platform-only permits building without bundled libmpv.' \
                '--release builds a non-debuggable release APK.' \
                '  To sign, set MPVTV_RELEASE_KEYSTORE, MPVTV_RELEASE_KEY_ALIAS,' \
                '  MPVTV_RELEASE_STORE_PASSWORD, and optionally MPVTV_RELEASE_KEY_PASSWORD.'
            exit 0 ;;
        --*) printf 'Unknown build option: %s\n' "$1" >&2; exit 2 ;;
        *) module_arg="$1" ;;
    esac
    shift
done
module_dir="$(realpath "$module_arg")"
module_name="$(basename "$module_dir")"
if [[ "$module_dir" == "$project_dir/app" ]]; then with_mpv=true; fi
if "$platform_only"; then with_mpv=false; fi
build_dir="$project_dir/build/$module_name"

fail() { printf '%s\n' "$*" >&2; exit 1; }

java_home="${MPVTV_JAVA_HOME:-${JAVA_HOME:-}}"
if [[ -z "$java_home" || ! -x "$java_home/bin/javac" ]]; then
    if command -v dpkg >/dev/null 2>&1 && [[ -x "/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)/bin/javac" ]]; then
        java_home="/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)"
    elif command -v javac >/dev/null 2>&1; then
        java_home="$(dirname "$(dirname "$(realpath "$(command -v javac)")")")"
    fi
fi

sdk_dir=""
for candidate in "${MPVTV_ANDROID_SDK:-}" "$project_dir/.tools/android-sdk" "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}"; do
    if [[ -n "$candidate" && -f "$candidate/platforms/android-35/android.jar" ]]; then
        sdk_dir="$candidate"
        break
    fi
done
[[ -n "$sdk_dir" ]] || fail 'Missing Android 35 SDK; run python3 scripts/bootstrap-tools.py or set ANDROID_HOME.'

bt_dir=""
for candidate in "$sdk_dir/build-tools/android-15" "$sdk_dir/build-tools/35.0.0"; do
    if [[ -f "$candidate/lib/d8.jar" && -f "$candidate/core-lambda-stubs.jar" ]]; then
        bt_dir="$candidate"
        break
    fi
done
[[ -n "$bt_dir" ]] || fail "Missing Android 35 build-tools in $sdk_dir/build-tools."

android_jar="$sdk_dir/platforms/android-35/android.jar"
d8_jar="$bt_dir/lib/d8.jar"
apksigner_jar="$bt_dir/lib/apksigner.jar"

release_signing=false
release_keystore=""
release_alias=""
release_key_pass_name=MPVTV_RELEASE_KEY_PASSWORD
build_type_args=()
if "$release"; then
    [[ "$module_dir" == "$project_dir/app" ]] || fail '--release is supported only for the production app module.'
    build_type_args=(--release --version-name "$version_name" --version-code "$version_code")
    if [[ -n "${MPVTV_RELEASE_KEYSTORE:-}${MPVTV_RELEASE_KEY_ALIAS:-}${MPVTV_RELEASE_STORE_PASSWORD:-}${MPVTV_RELEASE_KEY_PASSWORD:-}" ]]; then
        [[ -n "${MPVTV_RELEASE_KEYSTORE:-}" && -n "${MPVTV_RELEASE_KEY_ALIAS:-}" && -n "${MPVTV_RELEASE_STORE_PASSWORD:-}" ]] || \
            fail 'Release signing requires MPVTV_RELEASE_KEYSTORE, MPVTV_RELEASE_KEY_ALIAS, and MPVTV_RELEASE_STORE_PASSWORD.'
        release_signing=true
        release_keystore="$MPVTV_RELEASE_KEYSTORE"
        release_alias="$MPVTV_RELEASE_KEY_ALIAS"
        [[ -f "$release_keystore" ]] || fail 'Release keystore not found; check MPVTV_RELEASE_KEYSTORE.'
        if [[ -z "${MPVTV_RELEASE_KEY_PASSWORD:-}" ]]; then
            release_key_pass_name=MPVTV_RELEASE_STORE_PASSWORD
        fi
    fi
fi
engine_prefix="$project_dir/work/engine/prefix"
if [[ -n "$engine_prefix_arg" ]]; then
    [[ "$module_dir" != "$project_dir/app" ]] || fail 'Staged engine prefixes are allowed only in test modules.'
    "$with_mpv" || fail '--engine-prefix requires --with-mpv.'
    engine_prefix="$(realpath "$engine_prefix_arg")"
fi
for command in realpath find zip zipalign; do
    command -v "$command" >/dev/null || fail "Missing $command; see README.md prerequisites."
done
for executable in java javac keytool; do
    [[ -x "$java_home/bin/$executable" ]] || fail "Missing JDK tool $java_home/bin/$executable; set JAVA_HOME or MPVTV_JAVA_HOME."
done
for input in "$module_dir/src/main/AndroidManifest.xml" "$android_jar" "$d8_jar" \
    "$bt_dir/core-lambda-stubs.jar" "$apksigner_jar"; do
    [[ -f "$input" ]] || fail "Missing build input $input; run python3 scripts/bootstrap-tools.py."
done
if "$with_mpv"; then
    for abi in armeabi-v7a arm64-v8a; do
        [[ -f "$engine_prefix/$abi/lib/libmpvtv.so" ]] || \
            fail "Missing source-built engine for $abi. Build it first, or explicitly use --platform-only."
    done
fi
"$project_dir/scripts/aapt2.sh" version
if "$check_only"; then
    printf 'Build prerequisites ready: %s\n' "$module_dir"
    exit 0
fi

# Synchronize authentic licenses & root GPLv3/NOTICE into APK assets BEFORE recording build metadata.
if [[ "$module_dir" == "$project_dir/app" ]]; then
    rm -rf "$module_dir/src/main/assets/licenses"
    mkdir -p "$module_dir/src/main/assets/licenses"
    cp -R "$project_dir/licenses/." "$module_dir/src/main/assets/licenses/"
    cp "$project_dir/LICENSE" "$module_dir/src/main/assets/licenses/MPVTV-GPL-3.0.txt"
    cp "$project_dir/NOTICE.md" "$module_dir/src/main/assets/licenses/MPVTV-NOTICE.md"
fi

mkdir -p "$build_dir" "$build_dir/generated" "$build_dir/classes" "$build_dir/dex" "$build_dir/staging"
python3 "$project_dir/scripts/build-metadata.py" begin "$module_dir" "$build_dir" "$with_mpv" --engine-prefix "$engine_prefix" "${build_type_args[@]}"
find "$build_dir/generated" "$build_dir/classes" "$build_dir/dex" "$build_dir/staging" -type f -delete

manifest="$module_dir/src/main/AndroidManifest.xml"
version_args=()
if "$release"; then
    version_args=(--replace-version --version-code "$version_code" --version-name "$version_name")
else
    manifest="$build_dir/debug-AndroidManifest.xml"
    python3 - "$module_dir/src/main/AndroidManifest.xml" "$manifest" <<'PY'
from pathlib import Path
import sys

source = Path(sys.argv[1]).read_text()
if 'android:debuggable=' in source:
    raise SystemExit('Base AndroidManifest.xml must not hardcode android:debuggable')
needle = '<application '
if source.count(needle) != 1:
    raise SystemExit('Expected exactly one <application tag in AndroidManifest.xml')
Path(sys.argv[2]).write_text(source.replace(needle, '<application android:debuggable="true" ', 1))
PY
fi

"$project_dir/scripts/aapt2.sh" compile --dir "$module_dir/src/main/res" -o "$build_dir/resources.zip"
asset_args=()
if [[ -d "$module_dir/src/main/assets" ]]; then
    asset_args=(-A "$module_dir/src/main/assets")
fi
"$project_dir/scripts/aapt2.sh" link -I "$android_jar" --manifest "$manifest" \
    -R "$build_dir/resources.zip" --java "$build_dir/generated" \
    --min-sdk-version 21 --target-sdk-version 35 --auto-add-overlay \
    "${asset_args[@]}" "${version_args[@]}" \
    -o "$build_dir/resources.apk"
find "$module_dir/src/main/java" "$build_dir/generated" -name '*.java' | LC_ALL=C sort > "$build_dir/sources.txt"
"$java_home/bin/javac" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$bt_dir/core-lambda-stubs.jar:$android_jar" \
    -d "$build_dir/classes" @"$build_dir/sources.txt"
find "$build_dir/classes" -name '*.class' | LC_ALL=C sort > "$build_dir/classes.txt"
d8_args=()
if "$release"; then d8_args=(--release); fi
"$java_home/bin/java" -cp "$d8_jar" com.android.tools.r8.D8 "${d8_args[@]}" --lib "$android_jar" \
    --min-api 21 --output "$build_dir/dex" @"$build_dir/classes.txt"
cp "$build_dir/resources.apk" "$build_dir/unsigned.apk"
cp "$build_dir/dex"/classes*.dex "$build_dir/staging/"
if "$with_mpv"; then
    for abi in armeabi-v7a arm64-v8a; do
        engine_lib="$engine_prefix/$abi/lib/libmpvtv.so"
        if [[ -f "$engine_lib" ]]; then
            mkdir -p "$build_dir/staging/lib/$abi"
            cp "$engine_lib" "$build_dir/staging/lib/$abi/"
        fi
    done
fi
(
    cd "$build_dir/staging"
    zip -q "$build_dir/unsigned.apk" classes*.dex
    if [[ -d lib ]]; then zip -qr "$build_dir/unsigned.apk" lib; fi
)
zipalign -f 4 "$build_dir/unsigned.apk" "$build_dir/aligned.apk"
if "$release"; then
    if "$release_signing"; then
        output_apk="$build_dir/$module_name-release.apk"
        "$java_home/bin/java" -jar "$apksigner_jar" sign \
            --ks "$release_keystore" --ks-key-alias "$release_alias" \
            --ks-pass env:MPVTV_RELEASE_STORE_PASSWORD --key-pass "env:$release_key_pass_name" \
            --out "$output_apk" "$build_dir/aligned.apk"
        "$java_home/bin/java" -jar "$apksigner_jar" verify --verbose "$output_apk"
    else
        output_apk="$build_dir/$module_name-release-unsigned.apk"
        cp "$build_dir/aligned.apk" "$output_apk"
    fi
else
    output_apk="$build_dir/$module_name-debug.apk"
    keystore="$project_dir/.tools/debug.keystore"
    mkdir -p "$project_dir/.tools"
    if [[ ! -f "$keystore" ]]; then
        "$java_home/bin/keytool" -genkeypair -noprompt -keystore "$keystore" \
            -storepass android -keypass android -alias mpvtv-debug -keyalg RSA -keysize 2048 \
            -validity 3650 -dname 'CN=mpvTV Development'
    fi
    "$java_home/bin/java" -jar "$apksigner_jar" sign \
        --ks "$keystore" --ks-pass pass:android --key-pass pass:android \
        --out "$output_apk" "$build_dir/aligned.apk"
    "$java_home/bin/java" -jar "$apksigner_jar" verify --verbose "$output_apk"
fi
python3 "$project_dir/scripts/build-metadata.py" end "$module_dir" "$build_dir" "$with_mpv" \
    --engine-prefix "$engine_prefix" "${build_type_args[@]}" --apk "$output_apk"
printf '%s\n' "$output_apk"
