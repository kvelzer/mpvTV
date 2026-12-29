#!/usr/bin/env bash
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
java_home="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)}"
test_dir="$project_dir/build/directory-catalog-tests"
mkdir -p "$test_dir/classes"
"$java_home/bin/javac" -encoding UTF-8 --release 8 -d "$test_dir/classes" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/DirectoryRenamePlan.java" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/DirectoryRenameCatalog.java" \
    "$project_dir/tests/directory-catalog/DirectoryRenameCatalogTest.java"
"$java_home/bin/java" -cp "$test_dir/classes" io.github.kvelzer.mpvtv.core.DirectoryRenameCatalogTest
