#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
java_home="${MPVTV_JAVA_HOME:-${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)}}"
build_dir="$project_dir/build/network-online-host"
rm -rf "$build_dir/classes"
mkdir -p "$build_dir/classes"
"$java_home/bin/javac" --release 8 -encoding UTF-8 -d "$build_dir/classes" \
    "$project_dir/tests/network-online-host/host/org/json/"*.java \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/Cancellation.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/RemoteSubtitle.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/NetworkRequest.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/SubtitleSearchProvider.java" \
    "$project_dir/tests/network-online-host/NetworkOnlineHostTest.java"
"$java_home/bin/java" --add-modules jdk.httpserver -cp "$build_dir/classes" \
    io.github.kvelzer.mpvtv.core.NetworkOnlineHostTest "$project_dir"
python3 -m unittest discover -s "$project_dir/tests/network-online-host" -p 'test_*.py' -v
