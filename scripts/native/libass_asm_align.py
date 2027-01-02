# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive libass with 16-byte AArch64 .rodata constant alignment (align=4)."""

from hashlib import sha256
from pathlib import Path
import shutil
import tempfile

DIRECTORY = 'libass-aarch64-align'
UPSTREAM = {
    'libass/aarch64/blend_bitmaps.S': (
        '67ba4213ce428eef152a7b4dc5e4b78049f81a125d16c7f5370a6149525624ca',
        b'const edge_mask, align=16',
        b'const edge_mask, align=4',
    ),
    'libass/aarch64/blur.S': (
        'f97a21f3835fe8544dbbafbabb8fc79da146e2e868ac995388b01a63fdf6466d',
        b'const words_zero, align=16',
        b'const words_zero, align=4',
    ),
    'libass/aarch64/rasterizer.S': (
        'd0342f929db1a388cce3fd971ff2ce18e4c8e840757c2620678e86661e305950',
        b'const words_index, align=16',
        b'const words_index, align=4',
    ),
}
NOTICE = (
    b'/* Modified 2027-01-02 by kvelzer for mpvTV. '
    b'Use power-of-two exponent align=4 (16-byte alignment) for AArch64 ELF .align. */\n'
)


def patched_file(source, rel):
    expected_sha, old, new = UPSTREAM[rel]
    data = (source / rel).read_bytes()
    if sha256(data).hexdigest() != expected_sha or data.count(old) != 1:
        raise ValueError(f'Unexpected libass AArch64 assembly source: {rel}')
    return NOTICE + data.replace(old, new, 1)


def inventory(root):
    return {p.relative_to(root).as_posix(): sha256(p.read_bytes()).hexdigest()
            for p in root.rglob('*') if p.is_file() and '.git' not in p.relative_to(root).parts
            and not (p.parent.name == '__pycache__' and p.suffix == '.pyc')}


def verify(source, derived):
    expected = inventory(source)
    derived_hashes = {}
    for rel in UPSTREAM:
        digest = sha256(patched_file(source, rel)).hexdigest()
        expected[rel] = digest
        derived_hashes[rel] = digest
    actual = inventory(derived)
    if actual != expected:
        changed = sorted(k for k in actual.keys() | expected.keys() if actual.get(k) != expected.get(k))
        raise ValueError(f'Unexpected libass sources in {derived}: {changed[:10]}')
    return {
        'generator_sha256': sha256(Path(__file__).read_bytes()).hexdigest(),
        'upstream_files': {rel: spec[0] for rel, spec in UPSTREAM.items()},
        'derived_files': derived_hashes,
    }


def prepare(source, derived):
    if not derived.exists():
        derived.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.TemporaryDirectory(dir=derived.parent) as tmp:
            tree = Path(tmp) / DIRECTORY
            shutil.copytree(source, tree, ignore=shutil.ignore_patterns('.git', '__pycache__'))
            for rel in UPSTREAM:
                (tree / rel).write_bytes(patched_file(source, rel))
            try:
                tree.rename(derived)
            except OSError:
                if not derived.is_dir():
                    raise
    verify(source, derived)
