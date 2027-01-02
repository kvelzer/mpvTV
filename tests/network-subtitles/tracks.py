#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Exercise embedded bitmap subtitles and audio over throttled HTTP."""
import argparse
import http.server
from pathlib import Path
import re
import subprocess
import tempfile
import threading
import time

from run import Media, controls, run, wait_for


def fixture(root, mp4):
    movie = root / ("video.mp4" if mp4 else "video.mkv")
    inputs = ["-f", "lavfi", "-i", "testsrc2=s=320x180:r=24:d=65",
              "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=48000:duration=65"]
    maps = ["-map", "0:v", "-map", "1:a", "-map", "1:a"]
    if mp4:
        text = root / "text.srt"
        text.write_text("1\n00:00:23,000 --> 00:00:26,000\nvisible\n\n")
        inputs += ["-i", str(text)]
        maps += ["-map", "2:s"] * 2
        options = ["-c:s", "mov_text", "-movflags", "faststart"]
    else:
        project = Path(__file__).resolve().parents[2]
        pgs = project / "build/pgs-tests/fixtures/indexed.mks"
        if not pgs.exists():
            subprocess.run(["bash", project / "tests/pgs/run.sh"], check=True)
        flags = subprocess.check_output(
            ["pkg-config", "--cflags", "--libs", "libavcodec", "libavformat", "libavutil"],
            text=True).split()
        subprocess.run(["cc", project / "fixtures/subtitles/generate-vobsub.c",
                        "-o", root / "dvd", *flags], check=True)
        subprocess.run([root / "dvd", "dvd.idx", "dvd.sub"], cwd=root, check=True)
        inputs += ["-itsoffset", "23", "-i", str(pgs),
                   "-itsoffset", "22", "-i", str(root / "dvd.idx")]
        maps += ["-map", "2:s"] * 13 + ["-map", "3:s"] * 2
        options = ["-c:s", "copy", "-c:s:14", "dvbsub", "-cluster_time_limit", "1000"]
    subprocess.run(["ffmpeg", "-v", "error", *inputs, *maps, "-c:v", "libx264",
                    "-threads", "1", "-preset", "ultrafast", "-g", "24", "-b:v", "1000k",
                    "-c:a", "aac", "-c:a:1", "ac3", "-b:a:1", "192k", *options, movie],
                   check=True)
    return movie


def budget_fixture(root, dense):
    # Exceed the old individual quota while fitting the combined allocation.
    movie = root / ("dense.mkv" if dense else "audio.mkv")
    inputs = ["-f", "lavfi", "-i", "testsrc2=s=320x180:r=24:d=120",
              "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=120"]
    maps = ["-map", "0:v", "-map", "1:a"]
    if dense:
        project = Path(__file__).resolve().parents[2]
        pgs = project / "build/pgs-tests/fixtures/indexed.mks"
        if not pgs.exists():
            subprocess.run(["bash", project / "tests/pgs/run.sh"], check=True)
        (root / "cue.mks").write_bytes(pgs.read_bytes())
        playlist = root / "cycles.txt"
        playlist.write_text("file cue.mks\nduration 4\n" * 90)
        inputs += ["-itsscale", "0.3333333333", "-f", "concat", "-i", playlist]
        maps += ["-map", "2:s"] * 13 + ["-c:s", "copy"]
    else:
        inputs += ["-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000:duration=120"]
        maps += ["-map", "2:a", "-c:a:1", "ac3", "-b:a:1", "192k"]
    subprocess.run(["ffmpeg", "-v", "error", *inputs, "-c:a", "aac", *maps,
                    "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast",
                    "-g", "480", "-b:v", "600k", "-cluster_time_limit", "1000", movie],
                   check=True)
    return movie


def check_budget(pipe, server, mode):
    command, get, buffered = controls(pipe)
    wait_for(lambda: (get("demuxer-cache-state") or {}).get("eof"), "full read", 60)
    command("seek", 22, "absolute+exact")
    wait_for(lambda: not get("seeking") and buffered() > 60, "buffered playback")
    before = get("time-pos")
    requests = len(server.offsets)
    dense = mode == "budget-pgs"
    command("set_property", "sid" if dense else "aid", 2)
    decoded = False

    def advanced():
        nonlocal decoded
        if len(server.offsets) != requests or get("paused-for-cache") or buffered() < 5:
            raise AssertionError((mode, "lost cache", server.offsets))
        if dense:
            start = get("sub-start")
            decoded |= get("sid") == 2 and start is not None and abs(start - get("time-pos")) < 1.1
        else:
            decoded |= get("audio-codec-name") == "ac3"
        return decoded and get("time-pos") > before + 2

    wait_for(advanced, "cached track switch and progress")


def check_tracks(pipe, server, mode):
    command, get, buffered = controls(pipe)

    def select(key, value):
        command("set_property", key, value)

    wait_for(lambda: buffered() > 10, "initial cache", 25)
    requests = len(server.offsets)
    if mode == "audio-limited":
        select("aid", 2)
        wait_for(lambda: len(server.offsets) > requests, "audio fallback")
        wait_for(lambda: get("audio-codec-name") == "ac3" and buffered() > 3 and
                 not get("paused-for-cache"), "audio recovery")
        return

    def intact():
        assert len(server.offsets) == requests, (mode, server.offsets, requests)
        assert not get("paused-for-cache") and buffered() > 5, (mode, buffered())

    def visible(key):
        start = get(key + "-start")
        return start is not None and abs(start - 23) < 0.1

    select("pause", True)
    if mode == "join-ram":
        def spans():
            return (get("demuxer-cache-state") or {}).get("seekable-ranges", [])

        command("seek", 12, "absolute+keyframes")
        wait_for(lambda: len(spans()) == 2 and buffered() > 2, "split ranges")
        wait_for(lambda: len(spans()) == 1 and buffered() > 16, "range reuse")
        # A join resumes the network reader at the old tail.
        wait_for(lambda: buffered() > 26, "continued read after join")
        requests = len(server.offsets)
    command("seek", 24, "absolute+exact")
    wait_for(lambda: visible("sub"), "initial cue")
    intact()
    select("secondary-sid", 2)
    wait_for(lambda: visible("secondary-sub"), "secondary cue")
    intact()
    select("secondary-sid", "no")
    for sid in ([2] if mode.startswith("mp4") else [2, 13, 14, 15, 2]):
        select("sid", sid)
        wait_for(lambda: get("sid") == sid and visible("sub"), f"cue on {sid}")
        intact()
    select("sid", "no")
    wait_for(lambda: get("sub-start") is None, "disabled subtitles")
    intact()
    select("sid", 1)
    wait_for(lambda: visible("sub"), "re-enabled subtitles")
    intact()
    select("pause", False)
    for aid, codec in [(2, "ac3"), (1, "aac")]:
        before = get("time-pos")
        select("aid", aid)
        wait_for(lambda: get("audio-codec-name") == codec and
                 get("time-pos") > before + 0.5 and get("avsync") is not None and
                 abs(get("avsync")) < 0.1, f"synchronized {codec}")
        intact()
    wait_for(lambda: get("time-pos") > 26.3 and get("sub-start") is None, "clear")
    intact()
    command("seek", 24, "absolute+exact")
    wait_for(lambda: visible("sub"), "replayed cue")
    intact()


def overflow_fixture(root):
    # 3 audio tracks (2 inactive) whose combined 180s passive queues exceed the
    # 6.25 MiB default pool, plus out-of-order ASS cues across 2 subtitle tracks.
    movie = root / "overflow.mkv"
    ass_lines = [
        "[Script Info]", "ScriptType: v4.00+", "PlayResX: 320", "PlayResY: 180", "",
        "[V4+ Styles]",
        "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding",
        "Style: Default,Sans,16,&H00FFFFFF,&H000000FF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1",
        "", "[Events]",
        "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text",
    ]
    for n in range(1, 175):
        t1 = f"0:{n//60:02d}:{n%60:02d}.50"
        t1e = f"0:{(n+2)//60:02d}:{(n+2)%60:02d}.00"
        t0 = f"0:{n//60:02d}:{n%60:02d}.10"
        t0e = f"0:{(n+1)//60:02d}:{(n+1)%60:02d}.00"
        ass_lines.append(f"Dialogue: 1,{t1},{t1e},Default,,0,0,0,,Sign {n}")
        ass_lines.append(f"Dialogue: 0,{t0},{t0e},Default,,0,0,0,,Line {n}")
    ooo = root / "ooo.ass"
    ooo.write_text("\n".join(ass_lines) + "\n")
    subprocess.run([
        "ffmpeg", "-v", "error",
        "-f", "lavfi", "-i", "testsrc2=s=320x180:r=24:d=180",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=180",
        "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=48000:duration=180",
        "-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000:duration=180",
        "-i", str(ooo),
        "-map", "0:v", "-map", "1:a", "-map", "2:a", "-map", "3:a", "-map", "4:s", "-map", "4:s",
        "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast", "-g", "24", "-b:v", "450k",
        "-c:a:0", "aac", "-b:a:0", "128k",
        "-c:a:1", "aac", "-b:a:1", "128k",
        "-c:a:2", "ac3", "-b:a:2", "192k",
        "-c:s", "copy", "-cluster_time_limit", "1000", movie,
    ], check=True)
    return movie


def check_overflow(pipe, server, mode):
    command, get, buffered = controls(pipe)
    wait_for(lambda: (get("demuxer-cache-state") or {}).get("eof"), "full read", 90)
    requests = len(server.offsets)
    # 1->2->3->1 audio switches and out-of-order ASS switch must all hit cached prefixes.
    for aid, codec in [(2, "aac"), (3, "ac3"), (1, "aac"), (2, "aac")]:
        before = get("time-pos")
        command("set_property", "aid", aid)
        wait_for(lambda: get("aid") == aid and get("audio-codec-name") == codec
                 and get("time-pos") > before + 0.4,
                 f"cached overflow audio {aid}")
        assert len(server.offsets) == requests, (mode, aid, server.offsets)
        assert not get("paused-for-cache"), (mode, aid)
    command("set_property", "sid", 2)
    wait_for(lambda: get("sid") == 2 and (get("sub-text") or ""), "cached out-of-order ASS")
    assert len(server.offsets) == requests, (mode, "sub", server.offsets)
    if mode == "capped-continue":
        # A fixed seek can jump over the retained prefix and silently test a
        # normal seek instead. Play through the actual boundary reported by mpv.
        log = server.movie.with_suffix(".log")
        pattern = re.compile(r"continuing capped audio track 2 .*?\(cap=([0-9.]+)\)")
        command("set_property", "speed", 2)
        wait_for(lambda: pattern.search(log.read_text(errors="replace")),
                 "automatic continuation on audio 2", 85)
        boundary = float(pattern.search(log.read_text(errors="replace"))[1])
        wait_for(lambda: get("time-pos") > boundary + 3 and not get("paused-for-cache")
                 and get("aid") == 2 and get("audio-codec-name") == "aac"
                 and get("avsync") is not None and abs(get("avsync")) < 0.1,
                 "synchronized playback beyond retained audio", 20)
        assert len(server.offsets) > requests, (mode, server.offsets)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mpv", type=Path)
    modes = ("bitmap-ram", "bitmap-disk", "audio-limited", "join-ram", "mp4-ram",
             "budget-audio", "budget-pgs", "overflow-audio", "capped-continue")
    parser.add_argument("--mode", action="append", choices=modes)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Media) as server:
            server.offsets = []
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                for mp4 in (False, True):
                    cases = [m for m in args.mode or modes
                             if not m.startswith(("budget-", "overflow-", "capped-"))
                             and m.startswith("mp4") == mp4]
                    if cases:
                        server.movie = fixture(root, mp4)
                    for mode in cases:
                        run(args.mpv.resolve(), root, server, mode, check_tracks)
                for mode in args.mode or modes:
                    if mode.startswith("budget-"):
                        server.movie = budget_fixture(root, mode == "budget-pgs")
                        run(args.mpv.resolve(), root, server, mode, check_budget)
                overflow_modes = [m for m in args.mode or modes
                                  if m.startswith(("overflow-", "capped-"))]
                if overflow_modes:
                    server.movie = overflow_fixture(root)
                    for mode in overflow_modes:
                        extra = (f"--log-file={server.movie.with_suffix('.log')}",) if mode == "capped-continue" else ()
                        run(args.mpv.resolve(), root, server, mode, check_overflow, extra_args=extra)
            finally:
                server.shutdown()


if __name__ == "__main__":
    main()
