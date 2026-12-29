#!/usr/bin/env bash
set -euo pipefail
project_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
test_dir="$project_dir/build/pgs-tests"
java_dir="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-$(dpkg --print-architecture)}"
mkdir -p "$test_dir/classes" "$test_dir/fixtures"
python3 "$project_dir/fixtures/subtitles/generate-pgs.py" --output "$test_dir/fixtures"
"$java_dir/bin/javac" -encoding UTF-8 -source 8 -target 8 -d "$test_dir/classes" \
    "$project_dir/app/src/main/java/io/github/kvelzer/mpvtv/core/PgsSubtitleMuxer.java" "$project_dir/tests/pgs/PgsMuxerTest.java"
"$java_dir/bin/java" -cp "$test_dir/classes" io.github.kvelzer.mpvtv.core.PgsMuxerTest \
    "$test_dir/fixtures/rectangle.sup" "$test_dir/fixtures/indexed.mks"
ffprobe -v error -show_packets -show_frames -show_streams -of json "$test_dir/fixtures/indexed.mks" > "$test_dir/decoded.json"
python3 - "$test_dir/decoded.json" <<'PY'
import json,sys
x=json.load(open(sys.argv[1]))
assert x['streams'][0]['codec_name']=='hdmv_pgs_subtitle',x
frames=[v for v in x['packets_and_frames'] if v['type']=='subtitle']
assert [f['pts_time'] for f in frames]==['1.000000','4.000000'],frames
assert [f['num_rects'] for f in frames]==[1,0],frames
print('PGS host decoder: original timestamps, visible object and clear event pass')
PY
