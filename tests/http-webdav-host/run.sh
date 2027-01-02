#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ -n "${MPVTV_JAVA_HOME:-}" ]]; then
    java_dir="$MPVTV_JAVA_HOME"
elif [[ -n "${JAVA_HOME:-}" ]]; then
    java_dir="$JAVA_HOME"
elif command -v dpkg >/dev/null 2>&1; then
    java_dir="/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)"
else
    printf 'Java 21 unavailable: set MPVTV_JAVA_HOME or JAVA_HOME.\n' >&2
    exit 1
fi
if [[ ! -x "$java_dir/bin/javac" || ! -x "$java_dir/bin/java" || ! -x "$java_dir/bin/keytool" ]]; then
    printf 'Java 21 toolchain unavailable at %s.\n' "$java_dir" >&2
    exit 1
fi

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
android_jar="$android_sdk/platforms/android-35/android.jar"

core_lambda_stubs=''
for stubs_candidate in \
    "$android_sdk/build-tools/android-15/core-lambda-stubs.jar" \
    "$android_sdk/build-tools/35.0.0/core-lambda-stubs.jar"; do
    if [[ -f "$stubs_candidate" ]]; then
        core_lambda_stubs="$stubs_candidate"
        break
    fi
done
if [[ -z "$core_lambda_stubs" && -d "$android_sdk/build-tools" ]]; then
    core_lambda_stubs="$(find -L "$android_sdk/build-tools" -mindepth 2 -maxdepth 2 \
        -type f -name core-lambda-stubs.jar -print | sort -V | tail -n 1)"
fi
if [[ -z "$core_lambda_stubs" ]]; then
    printf 'Android core-lambda-stubs.jar unavailable under %s/build-tools.\n' "$android_sdk" >&2
    exit 1
fi

test_dir="$project_dir/build/http-webdav-host-tests"
rm -rf "$test_dir"
mkdir -p "$test_dir"

# Generate ephemeral synthetic loopback TLS keystores (matching 127.0.0.1 vs mismatched CN)
"$java_dir/bin/keytool" -genkeypair -alias loopback -keyalg RSA -keysize 2048 -validity 2 \
    -storetype PKCS12 -keystore "$test_dir/valid.p12" -storepass testpass -keypass testpass \
    -dname "CN=127.0.0.1" -ext "SAN=IP:127.0.0.1" >/dev/null 2>&1
"$java_dir/bin/keytool" -genkeypair -alias mismatch -keyalg RSA -keysize 2048 -validity 2 \
    -storetype PKCS12 -keystore "$test_dir/mismatch.p12" -storepass testpass -keypass testpass \
    -dname "CN=wrong.example.test" -ext "SAN=DNS:wrong.example.test" >/dev/null 2>&1

"$java_dir/bin/javac" -encoding UTF-8 -source 8 -target 8 -bootclasspath "$core_lambda_stubs:$android_jar" \
    -d "$test_dir" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/Cancellation.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/NetworkBrowseCoordinator.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/NetworkRequest.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/NetworkShareStore.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/RemoteSubtitle.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/WebDavClient.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/player/CertificateBundle.java"

"$java_dir/bin/javac" -encoding UTF-8 -cp "$test_dir:$android_jar" \
    -d "$test_dir" \
    "$project_dir/tests/http-webdav-host/HttpWebDavHostTest.java"

"$java_dir/bin/java" -cp "$test_dir:$android_jar" HttpWebDavHostTest "$test_dir"
