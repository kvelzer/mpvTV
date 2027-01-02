#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Integration test: python3 tests/network-subtitles/run.py /path/to/patched/mpv

Requires ffmpeg with libx264 and a host CLI build of the final derived mpv
source tree. No Android device, user media or remote server is needed.
"""
import argparse
import http.server
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time


def fixture(root):
    def stamp(n):
        return f"00:{n // 60:02}:{n % 60:02},000"

    for label in ("first", "second", "styled"):
        (root / f"{label}.srt").write_text("".join(
            f"{n + 1}\n{stamp(n)} --> {stamp(n + 1)}\n{label} {n}\n\n"
            for n in range(90)))
    (root / "long.srt").write_text("1\n00:00:21,000 --> 00:01:00,000\nlong\n\n")
    (root / "sparse.srt").write_text(
        "1\n00:00:17,000 --> 00:00:19,000\nafter gap\n\n"
        "2\n00:01:01,000 --> 00:01:05,000\nsparse\n\n")
    subprocess.run([
        "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=320x180:r=24:d=90",
        "-f", "lavfi", "-i", "anullsrc=r=48000:cl=stereo:d=90",
        "-i", "first.srt", "-i", "second.srt", "-i", "styled.srt",
        "-i", "long.srt", "-i", "sparse.srt",
        "-map", "0:v", "-map", "1:a", "-map", "2:s", "-map", "3:s", "-map", "4:s",
        "-map", "5:s", "-map", "6:s",
        "-c:v", "libx264", "-threads", "1", "-preset", "ultrafast", "-g", "24",
        "-b:v", "1000k", "-c:a", "aac", "-c:s", "srt", "-c:s:2", "ass",
        "-cluster_time_limit", "1000", "video.mkv",
    ], cwd=root, check=True)


class Media(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        value = self.headers.get("Range")
        offset = int(value.split("=")[1].split("-")[0]) if value else 0
        self.server.offsets.append(offset)
        size = self.server.movie.stat().st_size
        self.send_response(206 if value else 200)
        self.send_header("Accept-Ranges", "bytes")
        if value:
            self.send_header("Content-Range", f"bytes {offset}-{size - 1}/{size}")
        self.send_header("Content-Length", str(size - offset))
        self.end_headers()
        try:
            with self.server.movie.open("rb") as movie:
                movie.seek(offset)
                while block := movie.read(16384):
                    self.wfile.write(block)
                    time.sleep(1 / 32)  # 512 KiB/s
        except ConnectionError:
            pass  # The player closed a range request.


def wait_for(predicate, description, timeout=10):
    deadline = time.monotonic() + timeout
    while not predicate():
        if time.monotonic() > deadline:
            raise AssertionError(f"Timed out waiting for {description}")
        time.sleep(0.04)


def controls(pipe):
    def command(*args):
        pipe.write(json.dumps({"command": args}).encode() + b"\n")
        pipe.flush()
        while True:
            result = json.loads(pipe.readline())
            if "event" not in result:
                if result["error"] != "success" and args[0] != "get_property":
                    raise AssertionError((args, result))
                return result.get("data")

    def get(key):
        return command("get_property", key)

    def buffered():
        return (get("demuxer-cache-state") or {}).get("cache-duration", 0)

    return command, get, buffered


def exercise(pipe, server, mode):
    command, get, buffered = controls(pipe)

    def cue(label):
        text = get("sub-text") or ""
        return (text.startswith(label + " ") and
                abs(float(text.split()[-1]) + 0.5 - get("time-pos")) < 0.65)

    if mode == "overlap":
        # With subtitles off at seek time, the long cue starting at 21 s
        # is absent from the short range. Its index entry requires refresh.
        wait_for(lambda: buffered() > 5, "short range without subtitle preroll")
        ranges = len(server.offsets)
        command("set_property", "sid", 4)
        wait_for(lambda: get("sub-text") == "long" and not get("paused-for-cache"),
                 "overlapping cue recovered")
        assert len(server.offsets) > ranges, "missing cue did not trigger refresh"
        return

    wait_for(lambda: buffered() > 10 and cue("first"), "initial A/V cache")
    ranges = len(server.offsets)
    pos = get("time-pos")
    if mode.startswith(("early-", "late-", "resize-", "direct-", "play-", "missing-")):
        if mode == "missing-ram":
            # The old range exhausted its passive budget. Restore the
            # budget so only the new range will have the ASS packets.
            command("set_property", "demuxer-max-back-bytes", 10 * 1024 * 1024)
        else:
            command("set_property", "sid", 2)
            wait_for(lambda: cue("second"), "initial cached switch")
            assert len(server.offsets) == ranges
        command("seek", 12, "absolute+keyframes")

        def spans():
            return (get("demuxer-cache-state") or {}).get("seekable-ranges", [])

        wait_for(lambda: not get("seeking") and get("time-pos") < 15
                 and buffered() > 2 and len(spans()) == 2, "split ranges")
        if mode.startswith("resize-"):
            command("set_property", "demuxer-max-back-bytes", 16384)
            command("set_property", "demuxer-max-back-bytes", 10485760)
            command("set_property", "sid", 3)
            wait_for(lambda: cue("styled") and buffered() > 3, "resize recovery")
            return
        if mode.startswith(("early-", "direct-", "play-", "missing-")):
            command("set_property", "sid", 3)
            wait_for(lambda: cue("styled"), "switch before join", 2)
        if mode == "missing-ram":
            requests = len(server.offsets)
            wait_for(lambda: len(spans()) == 1 and spans()[0]["end"] > 26,
                     "sequential refill through missing range")
            assert len(server.offsets) == requests and not get("paused-for-cache")
            command("seek", 23.35, "absolute+exact")
            wait_for(lambda: get("sub-text") == "styled 23", "recovered missing cue", 2)
            return
        if mode.startswith("direct-"):
            # Jump to a retained non-current range before the two overlap.
            command("set_property", "pause", True)
            command("seek", 23.35, "absolute+exact")
            wait_for(lambda: not get("seeking") and get("sub-text") == "styled 23",
                     "direct return to old range", 2)
            assert buffered() > 5, "old range was lost"
            command("set_property", "sid", 1)
            wait_for(lambda: cue("first"), "old range passive cue", 2)
            return

        # The old range extends beyond 30 s. Check that it was reused,
        # not downloaded again while the reader advanced from 12 s.
        wait_for(lambda: len(spans()) == 1 and buffered() > 14, "joined range", 3)
        if mode.startswith("play-"):
            for t in (18, 21, 23, 27, 31, 34):
                wait_for(lambda: get("time-pos") >= t + 0.25, f"play through {t}")
                assert get("sub-text") == f"styled {t}", f"missing cue at {t}"
                assert not get("paused-for-cache")
            return
        if mode.startswith("late-"):
            if mode == "late-ram":
                wait_for(lambda: spans()[0]["end"] > 35, "reader past old range")
            requests = len(server.offsets)
            start = get("time-pos")
            command("set_property", "sid", "no")
            command("set_property", "sid", 3)

            def switched():
                assert not get("paused-for-cache") and buffered() > 8, "lost joined A/V"
                assert len(server.offsets) == requests, "unexpected refresh after join"
                return cue("styled") and get("time-pos") > start + 0.4

            wait_for(switched, "switch after join", 2)

        wait_for(lambda: spans()[0]["end"] > 36, "new data beyond join")
        requests = len(server.offsets)
        command("set_property", "pause", True)
        for t in (18, 23, 27, 34, 13, 23):
            command("seek", t + 0.35, "absolute+exact")
            wait_for(lambda: not get("seeking") and get("sub-text") == f"styled {t}",
                     f"joined subtitle at {t}", 2)
        command("set_property", "secondary-sid", 2)
        wait_for(lambda: get("secondary-sub-text") == "second 23", "joined secondary", 2)
        command("set_property", "secondary-sid", "no")
        command("set_property", "sid", 2)
        wait_for(lambda: cue("second"), "promoted joined track", 2)
        assert len(server.offsets) == requests, "refetched joined range"
        return

    command("set_property", "secondary-sid", 2)
    if mode == "limited":
        wait_for(lambda: len(server.offsets) > ranges, "refresh after budget exhaustion")
        wait_for(lambda: not get("paused-for-cache") and get("time-pos") > pos + 0.5
                 and (get("secondary-sub-text") or "").startswith("second "),
                 "playback after fallback")
        return

    def uninterrupted():
        assert not get("paused-for-cache"), "playback stopped"
        assert buffered() > 5, "A/V queue flushed"
        assert len(server.offsets) == ranges, server.offsets

    uninterrupted()
    wait_for(lambda: (get("secondary-sub-text") or "").startswith("second "),
             "secondary cue", 2)
    # Mirror the picker clearing a conflicting secondary slot before promotion.
    command("set_property", "secondary-sid", "no")
    for sid, label in [(2, "second"), (3, "styled"), (1, "first")]:
        command("set_property", "sid", sid)
        uninterrupted()
        wait_for(lambda: cue(label), label, 2)
    wait_for(lambda: get("time-pos") > pos + 0.5, "continuous playback", 2)
    command("set_property", "pause", True)
    wait_for(lambda: buffered() > 24, "seek headroom")
    command("seek", 13, "relative+exact")
    wait_for(lambda: not get("seeking") and get("time-pos") > pos + 12, "cached seek")
    command("set_property", "sid", "no")
    command("set_property", "sid", 2)
    wait_for(lambda: cue("second"), "paused cue", 2)
    uninterrupted()
    command("set_property", "sid", 4)
    wait_for(lambda: get("sub-text") == "long", "cue older than normal preroll", 2)
    uninterrupted()
    command("set_property", "sid", 5)
    wait_for(lambda: not get("sub-text"), "silent interval", 2)
    uninterrupted()
    command("set_property", "sid", 1)
    wait_for(lambda: cue("first"), "return from sparse track", 2)
    uninterrupted()
    assert get("pause"), "switch unexpectedly resumed playback"

    # Seek behind the current range after a track change. Switch in the
    # short, fresh range before it joins the old one at 20 s.
    command("seek", 12, "absolute+keyframes")
    wait_for(lambda: not get("seeking") and get("time-pos") < 15 and buffered() > 3,
             "backward seek and refill")
    if mode == "disk":
        command("set_property", "sid", "no")
    command("set_property", "pause", False)
    start = get("time-pos")
    ranges = len(server.offsets)
    command("set_property", "sid", 5)

    def advancing():
        assert not get("paused-for-cache"), "buffering on indexed gap"
        assert buffered() > 2, "lost buffered video on subtitle switch"
        assert len(server.offsets) == ranges, "unexpected subtitle refetch"
        return get("time-pos") > start + 0.5 and buffered() > 4

    wait_for(advancing, "playback and refill after subtitle switch", 3)
    assert not get("sub-text"), "stale cue in silent interval"
    wait_for(lambda: buffered() > 8, "refill across old cache boundary")
    command("seek", 18, "absolute+exact")
    wait_for(lambda: get("sub-text") == "after gap", "cue following gap")
    command("seek", 13, "absolute+keyframes")
    wait_for(lambda: not get("seeking") and 12 <= get("time-pos") < 15,
             "second backward seek")
    resumed = get("time-pos")
    wait_for(lambda: get("time-pos") > resumed + 0.5 and not get("paused-for-cache")
             and not get("sub-text") and buffered() > 4, "playback after rewind", 3)


def run(player, root, server, mode, check=exercise, *, extra_args=()):
    path = root / f"{mode}.sock"
    fallback = mode in ("limited", "missing-ram", "audio-limited")
    args = [
        str(player), "--no-config", "--no-terminal", "--vo=null", "--ao=null",
        "--sub-auto=no", "--secondary-sid=no",
        "--sid=no" if mode == "overlap" else "--sid=1",
        "--start=0" if mode.startswith("budget-") else "--start=26" if mode == "overlap" else "--start=20",
        "--cache=yes", "--demuxer-seekable-cache=yes", "--cache-pause-wait=1",
        "--demuxer-max-bytes=54MiB", "--cache-secs=300", "--demuxer-readahead-secs=300",
        "--demuxer-max-back-bytes=" + ("16KiB" if fallback else "10MiB"),
        "--cache-on-disk=" + ("yes" if mode.endswith("disk") else "no"),
        f"--demuxer-cache-dir={root}", f"--input-ipc-server={path}",
        *extra_args,
        f"http://127.0.0.1:{server.server_port}/{server.movie.name}",
    ]
    with subprocess.Popen(args) as proc:
        try:
            wait_for(lambda: path.exists() or proc.poll() is not None, "mpv IPC")
            with socket.socket(socket.AF_UNIX) as client:
                client.settimeout(5)
                client.connect(str(path))
                with client.makefile("rwb") as pipe:
                    check(pipe, server, mode)
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                proc.kill()
    print(f"PASS {mode}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mpv", type=Path)
    modes = ("ram", "disk", "limited", "overlap", "early-ram", "late-ram",
             "early-disk", "late-disk", "resize-ram", "direct-ram", "play-disk", "missing-ram")
    parser.add_argument("--mode", action="append", choices=modes)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        fixture(root)
        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), Media) as server:
            server.movie = root / "video.mkv"
            server.offsets = []
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                for mode in args.mode or modes:
                    run(args.mpv.resolve(), root, server, mode)
            finally:
                server.shutdown()


if __name__ == "__main__":
    main()
