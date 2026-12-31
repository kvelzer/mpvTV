# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive libplacebo with balanced OpenGL callback fence ownership."""

from hashlib import sha256
from pathlib import Path
import shutil
import tempfile

DIRECTORY = 'libplacebo-gl-fences'
FILE = 'src/opengl/utils.c'
UPSTREAM = '01b1f236464129cea49b565d7b3a4cdd1df5649f06b1eb47c0058693f7f1457f'


def patched(source):
    data = (source / FILE).read_bytes()
    anchor = b'            cb.callback(cb.priv);'
    if sha256(data).hexdigest() != UPSTREAM or data.count(anchor) != 1:
        raise ValueError('Unexpected libplacebo callback implementation')
    return (b'/* Modified 2026-12-31 by kvelzer for mpvTV. Release completed OpenGL fences. */\n'
            + data.replace(anchor, b'            gl->DeleteSync(cb.sync);\n' + anchor))


def inventory(root):
    return {p.relative_to(root).as_posix(): sha256(p.read_bytes()).hexdigest()
            for p in root.rglob('*') if p.is_file() and '.git' not in p.relative_to(root).parts
            and not (p.parent.name == '__pycache__' and p.suffix == '.pyc')}


def verify(source, derived):
    expected = inventory(source)
    expected[FILE] = sha256(patched(source)).hexdigest()
    actual = inventory(derived)
    if actual != expected:
        changed = sorted(k for k in actual.keys() | expected.keys() if actual.get(k) != expected.get(k))
        raise ValueError(f'Unexpected libplacebo sources in {derived}: {changed[:10]}')
    return {'generator_sha256': sha256(Path(__file__).read_bytes()).hexdigest(),
            'upstream_files': {FILE: UPSTREAM}, 'derived_files': {FILE: expected[FILE]}}


def prepare(source, derived):
    if not derived.exists():
        derived.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=derived.parent) as tmp:
            tree = Path(tmp) / DIRECTORY
            shutil.copytree(source, tree, ignore=shutil.ignore_patterns('.git', '__pycache__'))
            (tree / FILE).write_bytes(patched(source))
            try:
                tree.rename(derived)
            except OSError:
                if not derived.is_dir():
                    raise
    verify(source, derived)
