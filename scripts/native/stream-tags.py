#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive readonly stream tags and declared video bitrate from pinned mpv source."""
import hashlib
import json
import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
FILE = 'player/command.c'
UPSTREAM_SHA256 = 'c313b26934aa107be95f038db6caacb72b3c63899e0f3f77f55d59d34b073692'
VIDEO_FILE = 'demux/demux_lavf.c'
VIDEO_UPSTREAM_SHA256 = '035eb6fe81646d6e9c0feda98f778c51b068e3533e3f30292b7e19691ac0bb39'
FILES = (FILE, VIDEO_FILE)
MOD_CMD = '/* Modified 2026-12-29 by kvelzer for mpvTV: expose readonly mpvtv-tags and mpvtv-sub-cue properties. */\n'
MOD_LAVF = '/* Modified 2026-12-29 by kvelzer for mpvTV: expose representable AVStream video bitrate. */\n'
VIDEO_ANCHOR = '        sh->codec->disp_w = codec->width;\n'
VIDEO_EXTENSION = '''        /* mpvTV: expose only representable reported AV stream video bitrate. */
        sh->codec->bitrate = codec->bit_rate > 0 && codec->bit_rate <= INT_MAX
                                ? (int)codec->bit_rate : 0;
'''
ANCHOR = '    bool has_rg = track->stream && track->stream->codec->replaygain_data;'
EXTENSION = '    /* mpvTV private readonly view of the demuxer\'s actual stream tags. */\n    if (action == M_PROPERTY_KEY_ACTION) {\n        struct m_property_action_arg *ka = arg;\n        bstr key;\n        char *remaining;\n        m_property_split_path(ka->key, &key, &remaining);\n        if (bstr_equals0(key, "mpvtv-tags")) {\n            struct mp_tags *tags = track->stream ? track->stream->tags : NULL;\n            if (!tags)\n                return M_PROPERTY_UNAVAILABLE;\n            if (!remaining || !remaining[0])\n                return tag_property(ka->action, ka->arg, tags);\n            struct m_property_action_arg nested = *ka;\n            nested.key = remaining;\n            return tag_property(M_PROPERTY_KEY_ACTION, &nested, tags);\n        }\n    }\n\n'
RECORD = 'MPVTV_STREAM_TAGS_PATCH.json'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def paths(source):
    return [p for p in subprocess.check_output(['git', '-C', str(source), 'ls-files', '-z']).decode().split('\0') if p]


def patched(source):
    data = (source / FILE).read_bytes()
    if sha(data) != UPSTREAM_SHA256:
        raise RuntimeError('Pinned upstream stream-tag source differs')
    text = MOD_CMD + data.decode()
    if text.count(ANCHOR) != 1:
        raise RuntimeError('Pinned stream-tag anchor differs')
    return text.replace(ANCHOR, EXTENSION + ANCHOR).encode()


def patched_video(source):
    data = (source / VIDEO_FILE).read_bytes()
    if sha(data) != VIDEO_UPSTREAM_SHA256:
        raise RuntimeError('Pinned upstream video-bitrate source differs')
    text = MOD_LAVF + data.decode()
    if text.count(VIDEO_ANCHOR) != 1:
        raise RuntimeError('Pinned video-bitrate anchor differs')
    return text.replace(VIDEO_ANCHOR, VIDEO_EXTENSION + VIDEO_ANCHOR).encode()


def patched_files(source):
    return {FILE: patched(source), VIDEO_FILE: patched_video(source)}


def inventory(source):
    result = {}
    for name in paths(source):
        path = source / name
        if path.is_symlink():
            result[name] = {'kind': 'symlink', 'target': str(path.readlink())}
        else:
            result[name] = {'kind': 'file', 'sha256': sha(path.read_bytes())}
    return result


def record(source):
    return {'kind': 'readonly_demux_stream_tags_derivation',
            'generator_sha256': sha(Path(__file__).read_bytes()),
            'upstream_inventory': inventory(source),
            'upstream_files': {FILE: UPSTREAM_SHA256, VIDEO_FILE: VIDEO_UPSTREAM_SHA256},
            'derived_files': {name: sha(data) for name, data in patched_files(source).items()},
            'video_bitrate': {'source': 'AVCodecParameters.bit_rate for video streams',
                'property': 'track-list/N/demux-bitrate', 'accepted_range': '1..INT_MAX',
                'unknown_outside_range': 0, 'estimated_by_patch': False,
                'limitation': 'Upstream mp_codec_params.bitrate and demux-bitrate are int; larger reported rates remain unavailable rather than wrapping.'},
            'api': 'track-list/N/mpvtv-tags/list/{count,N/key,N/value}',
            'write_support': False}


def prepare(source, directory):
    expected = record(source)
    if directory.exists():
        verify(source, directory)
        return expected
    directory.mkdir(parents=True)
    for name in paths(source):
        src, dst = source / name, directory / name
        dst.parent.mkdir(parents=True, exist_ok=True)
        if src.is_symlink():
            dst.symlink_to(src.readlink())
        else:
            shutil.copy2(src, dst)
    for name, data in patched_files(source).items():
        (directory / name).write_bytes(data)
    (directory / RECORD).write_text(json.dumps(expected, indent=2) + '\n')
    return verify(source, directory)


def verify(source, directory):
    expected = record(source)
    actual = json.loads((directory / RECORD).read_bytes())
    if actual != expected:
        raise RuntimeError('Stream-tag derivation record differs')
    names = {str(p.relative_to(directory)) for p in directory.rglob('*') if p.is_file() or p.is_symlink()}
    if names != set(expected['upstream_inventory']) | {RECORD}:
        raise RuntimeError('Derived mpv source inventory differs')
    for name, row in expected['upstream_inventory'].items():
        path = directory / name
        if row['kind'] == 'symlink':
            if not path.is_symlink() or str(path.readlink()) != row['target']:
                raise RuntimeError('Derived symlink differs: ' + name)
        elif path.is_symlink() or sha(path.read_bytes()) != expected['derived_files'].get(name, row['sha256']):
            raise RuntimeError('Derived source differs: ' + name)
    return expected
