# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive the pinned mpv SPDIF passthrough fixes over the RTP input overlay."""

import hashlib
import json
from pathlib import Path
import shutil

DIRECTORY = "mpv-spdif-passthrough"
RECORD = "mpvtv-spdif-passthrough.json"
UPSTREAM = {
    "audio/out/ao_audiotrack.c": "b5e51aeefe2304d9fc4951fc25b5097c7b0a49bd9c43306315176dc6be09c063",
    "audio/decode/ad_spdif.c": "e3587b5494574a55049365da63b310bc8f17aec30f240e58c114e91b77f95a42",
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def replace_once(data, old, new, path):
    old_bytes = old.encode()
    if data.count(old_bytes) != 1:
        raise RuntimeError("SPDIF passthrough patch anchor differs: " + path)
    return data.replace(old_bytes, new.encode(), 1)


def expected(source):
    originals = {name: (source / name).read_bytes() for name in UPSTREAM}
    for name, checksum in UPSTREAM.items():
        if digest(originals[name]) != checksum:
            raise RuntimeError("Pinned SPDIF passthrough input differs: " + name)
    patched = {
        "audio/out/ao_audiotrack.c": b"/* Modified 2026-12-29 by kvelzer for mpvTV: IEC61937 SPDIF rate handling. */\n" + replace_once(
            originals["audio/out/ao_audiotrack.c"],
            "    if (AudioTrack.getNativeOutputSampleRate) {",
            "    if (AudioTrack.getNativeOutputSampleRate && !af_fmt_is_spdif(ao->format)) {",
            "audio/out/ao_audiotrack.c",
        ),
        "audio/decode/ad_spdif.c": b"/* Modified 2026-12-29 by kvelzer for mpvTV: verify FFmpeg spdif muxer before selecting SPDIF. */\n" + replace_once(
            originals["audio/decode/ad_spdif.c"],
            "    if (!find_codec(codec))\n        return list;",
            '    if (!find_codec(codec) || !av_guess_format("spdif", NULL, NULL))\n        return list;',
            "audio/decode/ad_spdif.c",
        ),
    }
    return {
        "kind": "audiotrack_iec61937_rate_and_spdif_fallback",
        "generator_sha256": digest(Path(__file__).read_bytes()),
        "upstream_files": UPSTREAM,
        "derived_files": {name: digest(data) for name, data in patched.items()},
    }, patched


def prepare(source, directory):
    if directory.exists():
        return verify(source, directory)
    record, patched = expected(source)
    temporary = directory.with_name(directory.name + ".preparing")
    if temporary.exists():
        shutil.rmtree(temporary)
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
        raise RuntimeError("SPDIF passthrough derivation record differs")
    inventory = {path.relative_to(source): path for path in source.rglob("*")
                 if path.is_file() or path.is_symlink()}
    entries = {path.relative_to(directory) for path in directory.rglob("*")
               if path.is_file() or path.is_symlink()}
    if entries != set(inventory) | {Path(RECORD)}:
        raise RuntimeError("SPDIF passthrough derivation inventory differs")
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
            raise RuntimeError("Derived SPDIF passthrough input differs: " + str(name))
    return record
