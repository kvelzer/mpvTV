#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive scoped HTTP sources from pinned FFmpeg; retain auditable patch inputs."""
import hashlib
import json
from pathlib import Path
import shutil

ROOT = Path(__file__).resolve().parents[2]
FILES = ['libavformat/http.c', 'libavformat/aviobuf.c']
MOD_HTTP = '/* Modified 2026-12-29 by kvelzer for mpvTV: scope custom HTTP headers/auth/cookies to origin. */\n'
MOD_AVIO = '/* Modified 2026-12-29 by kvelzer for mpvTV: propagate mpvtv_headers_origin option across AVIO. */\n'


def digest(data):
    return hashlib.sha256(data).hexdigest()


def patched(source):
    http = MOD_HTTP + (source / FILES[0]).read_text()
    changes = [
        ('#include "version.h"', '#include "version.h"\n#include "mpvtv_http_origin.h"'),
        ('    char *headers;\n', '    char *headers;\n    char *mpvtv_headers_origin;\n'),
        ('    { "headers",', '    { "mpvtv_headers_origin", "scope custom HTTP headers to this origin", OFFSET(mpvtv_headers_origin), AV_OPT_TYPE_STRING, { .str = NULL }, 0, 0, D | E },\n    { "headers",'),
        ('    const char *method;\n', '    const char *method;\n    const char *headers, *referer;\n    char origin_protocol[10], origin_host[1024];\n    int origin_port, mpvtv_allowed;\n'),
        ('    av_bprint_init_for_buffer(&request, s->buffer, sizeof(s->buffer));', '    av_url_split(origin_protocol, sizeof(origin_protocol), NULL, 0, origin_host, sizeof(origin_host), &origin_port, NULL, 0, s->location);\n    mpvtv_allowed = mpvtv_http_same_origin(s->mpvtv_headers_origin, origin_protocol, origin_host, origin_port);\n    headers = mpvtv_allowed ? s->headers : NULL;\n    referer = mpvtv_allowed ? s->referer : NULL;\n    av_bprint_init_for_buffer(&request, s->buffer, sizeof(s->buffer));')]
    for before, after in changes:
        if http.count(before) != 1:
            raise RuntimeError('Pinned HTTP patch anchor differs: ' + before)
        http = http.replace(before, after)
    start = http.index('static int http_connect(URLContext *h, const char *path,')
    start = http.index('    const char *method;', start)
    end = http.index('    av_log(h, AV_LOG_DEBUG, "request:', start)
    body = http[start:end]
    body = body.replace('has_header(s->headers,', 'has_header(headers,')
    body = body.replace('if (s->referer)', 'if (referer)').replace('"Referer: %s\\r\\n", s->referer', '"Referer: %s\\r\\n", referer')
    body = body.replace('&& s->cookies)', '&& mpvtv_allowed && s->cookies)')
    body = body.replace('if (s->headers)', 'if (headers)').replace('"%s", s->headers', '"%s", headers')
    body = body.replace('if (authstr)', 'if (authstr && mpvtv_allowed)')
    http = http[:start] + body + http[end:]
    avio = MOD_AVIO + (source / FILES[1]).read_text()
    before = '"headers", "user_agent",'
    if avio.count(before) != 1:
        raise RuntimeError('Pinned AVIO option propagation differs')
    return {FILES[0]: http.encode(), FILES[1]: avio.replace(before, '"headers", "mpvtv_headers_origin", "user_agent",').encode(),
            'libavformat/mpvtv_http_origin.h': (ROOT / 'scripts/native/http-origin.h').read_bytes()}


def prepare(source, directory):
    outputs = patched(source)
    if not directory.exists():
        shutil.copytree(source, directory, symlinks=True)
    for path, data in outputs.items():
        (directory / path).write_bytes(data)
    record = {'kind': 'scoped_http_derivation',
        'generator_sha256': digest(Path(__file__).read_bytes()),
        'upstream_files': {path: digest((source / path).read_bytes()) for path in FILES},
        'derived_files': {path: digest(data) for path, data in outputs.items()}}
    (directory / 'MPVTV_HTTP_PATCH.json').write_text(json.dumps(record, indent=2) + '\n')
    return record


def verify(source, directory):
    expected = patched(source)
    for path, data in expected.items():
        if (directory / path).read_bytes() != data:
            raise RuntimeError('Derived HTTP source differs: ' + path)
    import subprocess
    paths = subprocess.check_output(['git', '-C', str(source), 'ls-files', '-z']).decode().split('\0')
    for path in filter(None, paths):
        if path in FILES:
            continue
        if (source / path).is_symlink():
            if (source / path).readlink() != (directory / path).readlink():
                raise RuntimeError('Derived source symlink differs')
        elif (source / path).read_bytes() != (directory / path).read_bytes():
            raise RuntimeError('Unexpected derived source change: ' + path)
    record = json.loads((directory / 'MPVTV_HTTP_PATCH.json').read_text())
    if record['generator_sha256'] != digest(Path(__file__).read_bytes()):
        raise RuntimeError('HTTP generator changed since build')
    if record['derived_files'] != {path: digest(data) for path, data in expected.items()}:
        raise RuntimeError('HTTP patch record differs')
    return record
