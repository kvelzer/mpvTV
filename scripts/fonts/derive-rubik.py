#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Derive API 21-compatible static weights from the pinned Google Fonts Rubik variable font."""
import argparse
import hashlib
import json
from pathlib import Path
import fontTools
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont

ROOT = Path(__file__).resolve().parents[2]
PIN = '7243c68abd1b9aee3c4a8143bfd119d72e44fb2eb7d64feef21e86f19f00fc39'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    source = ROOT / 'tools/fonts/Rubik[wght].ttf'
    if fontTools.__version__ != '4.60.1' or sha(source.read_bytes()) != PIN:
        raise SystemExit('Requires fontTools 4.60.1 and exact pinned Rubik variable source')
    args.output.mkdir(parents=True, exist_ok=True)
    outputs = []
    for weight, name in [(400, 'Regular'), (500, 'Medium'), (600, 'SemiBold')]:
        font = TTFont(source, recalcTimestamp=False)
        instance = instantiateVariableFont(font, {'wght': weight}, inplace=False, updateFontNames=True)
        instance.recalcTimestamp = False
        path = args.output / ('Rubik-' + name + '.ttf')
        instance.save(path)
        outputs.append({'file': path.name, 'weight': weight, 'bytes': path.stat().st_size,
                        'sha256': sha(path.read_bytes())})
    manifest = {'source_sha256': PIN, 'fonttools_version': fontTools.__version__,
                'generator_sha256': sha(Path(__file__).read_bytes()), 'outputs': outputs,
                'derivation': 'Static weight instances instantiated from the pinned Google Fonts Rubik variable font (SIL OFL 1.1).'}
    (args.output / 'derivation.json').write_text(json.dumps(manifest, indent=2) + '\n')
    print(json.dumps(manifest, indent=2))


if __name__ == '__main__':
    main()
