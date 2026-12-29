# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive the pinned mpv RTP input routing over the existing subtitle overlay."""

import hashlib
import json
from pathlib import Path
import shutil

DIRECTORY = "mpv-rtp-input"
RECORD = "mpvtv-rtp-input.json"
UPSTREAM = {
    "stream/stream_lavf.c": "8ea2c7b7e0166034ef0ebd66aba2f80e57f2476a7bb47946dd879da5b1e23c9e",
}

ROUTE = '''    if (flags == AVIO_FLAG_READ && !strncmp(filename, "rtp://", 6)) {
        // The RTP demuxer owns the UDP sockets and keeps datagram boundaries.
        stream->demuxer = "lavf";
        stream->lavf_type = "rtp";
        stream->streaming = true;
        stream->is_network = true;
        talloc_free(temp);
        return STREAM_OK;
    }
'''


def digest(data):
    return hashlib.sha256(data).hexdigest()


def insert(data, before, change, path):
    anchor = before.encode()
    if data.count(anchor) != 1:
        raise RuntimeError("RTP patch anchor differs: " + path)
    return data.replace(anchor, change.encode() + anchor, 1)


def expected(source):
    originals = {name: (source / name).read_bytes() for name in UPSTREAM}
    for name, checksum in UPSTREAM.items():
        if digest(originals[name]) != checksum:
            raise RuntimeError("Pinned RTP input differs: " + name)
    stream, = UPSTREAM
    patched = {
        stream: b'/* Modified 2026-12-29 by kvelzer for mpvTV: direct FFmpeg RTP demuxer routing. */\n' + insert(originals[stream], '    if (!strncmp(filename, "rtsp:", 5)', ROUTE, stream),
    }
    return {
        "kind": "direct_ffmpeg_rtp_demuxer_input",
        "generator_sha256": digest(Path(__file__).read_bytes()),
        "upstream_files": UPSTREAM,
        "derived_files": {name: digest(data) for name, data in patched.items()},
    }, patched


def prepare(source, directory):
    if directory.exists():
        return verify(source, directory)
    record, patched = expected(source)
    temporary = directory.with_name(directory.name + ".preparing")
    shutil.copytree(source, temporary, symlinks=True)
    for name, data in patched.items():
        (temporary / name).write_bytes(data)
    (temporary / RECORD).write_text(json.dumps(record, indent=2) + "\n")
    verify(source, temporary)
    temporary.rename(directory)
    return record


def verify(source, directory):
    record, patched = expected(source)
    if json.loads((directory / RECORD).read_bytes()) != record:
        raise RuntimeError("RTP derivation record differs")
    inventory = {path.relative_to(source): path for path in source.rglob("*")
                 if path.is_file() or path.is_symlink()}
    entries = {path.relative_to(directory) for path in directory.rglob("*")
               if path.is_file() or path.is_symlink()}
    if entries != set(inventory) | {Path(RECORD)}:
        raise RuntimeError("RTP derivation inventory differs")
    for name, original in inventory.items():
        derived = directory / name
        if original.is_symlink():
            matches = derived.is_symlink() and derived.readlink() == original.readlink()
        else:
            expected_bytes = patched.get(name.as_posix())
            if expected_bytes is None:
                expected_bytes = original.read_bytes()
            matches = not derived.is_symlink() and derived.read_bytes() == expected_bytes
        if not matches:
            raise RuntimeError("Derived RTP input differs: " + str(name))
    return record
