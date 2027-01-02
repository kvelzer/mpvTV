#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Export authentic notices from the pinned local engine sources, without network access.

This is a notice bundle, not a substitute for GPLv3 Corresponding Source.
Run after fetch-engine.py and both ABI builds. --check verifies the bundle.
"""
import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
LOCK_PATH = ROOT / 'scripts/native/sources.lock.json'
SOURCE = ROOT / '.tools/engine-src'
ABIS = ('armeabi-v7a', 'arm64-v8a')


def sha(data):
    return hashlib.sha256(data).hexdigest()


def tree_sha(directory):
    digest = hashlib.sha256()
    for entry in sorted(directory.rglob('*')):
        if entry.is_file():
            digest.update(entry.relative_to(directory).as_posix().encode() + b'\0' +
                          hashlib.sha256(entry.read_bytes()).digest())
    return digest.hexdigest()


def verify_sources(lock):
    """Verify offline upstream identities/licenses independently of build outputs."""
    roots, verified = {}, []
    for source in lock['sources']:
        name = source['name']
        directory = ROOT / '.tools/mpv-spike' if name == 'mpv' else SOURCE / name
        roots[name] = directory
        mode = source.get('fetch_mode', 'git')
        if mode == 'raw_files':
            for item in source['files']:
                if sha((directory / item['path']).read_bytes()) != item['sha256']:
                    raise SystemExit(f'{name}: source checksum mismatch: {item["path"]}')
        elif mode == 'archive':
            if tree_sha(directory) != source['source_tree_sha256']:
                raise SystemExit(f'{name}: extracted source tree checksum mismatch')
        else:
            actual = subprocess.check_output(['git', '-C', str(directory), 'rev-parse', 'HEAD'], text=True).strip()
            changed = subprocess.check_output(['git', '-C', str(directory), 'diff', 'HEAD', '--name-only'], text=True).strip()
            if actual != source['commit'] or changed:
                raise SystemExit(f'{name}: revision differs or tracked source was changed')
            if source.get('submodules'):
                actual_modules = subprocess.check_output(['git', '-C', str(directory), 'submodule', 'status', '--recursive'], text=True).splitlines()
                def module_pins(lines):
                    return sorted((line[1:].split()[0], line[1:].split()[1]) for line in lines)
                if module_pins(actual_modules) != module_pins(source['submodules']) or any(x.startswith(('+', 'U')) for x in actual_modules):
                    raise SystemExit(f'{name}: submodule revisions differ from lock')
                for line in actual_modules:
                    if line.startswith(' '):
                        module_path = directory / line[1:].split()[1]
                        dirty = subprocess.check_output(['git', '-C', str(module_path), 'diff', 'HEAD', '--name-only'], text=True).strip()
                        if dirty:
                            raise SystemExit(f'{name}: modified tracked submodule source')
        license_data = (directory / source['license_file']).read_bytes()
        if sha(license_data) != source['license_sha256']:
            raise SystemExit(f'{name}: top-level license differs from lock')
        verified.append({'name': name, 'commit': source['commit'], 'url': source['url'],
                         'role': source.get('role', 'bundled engine'),
                         'license_label_from_lock': source['license_label']})
    return roots, verified


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    parser.add_argument('--output', type=Path, default=ROOT / 'licenses')
    args = parser.parse_args()
    lock_bytes = LOCK_PATH.read_bytes()
    lock = json.loads(lock_bytes)
    output = {}
    entries = []
    roots, verified = verify_sources(lock)

    def add(name, relative, kind='full', destination=None, base=None):
        path = (base or roots[name]) / relative
        original = path.read_bytes()
        spans = []
        if kind == 'full':
            content = original
        elif kind == 'leading-comments':
            match = re.match(rb'(?:\s|/\*[\s\S]*?\*/|//[^\n]*(?:\n|$))+', original)
            if not match:
                raise SystemExit(f'{path}: no leading comment region')
            content = match.group()
            spans = [{'start_byte': 0, 'end_byte_exclusive': match.end()}]
        elif kind == 'legal-comments':
            comments = list(re.finditer(rb'/\*[\s\S]*?\*/', original))
            chosen = [m for m in comments if re.search(rb'SPDX-License-Identifier|Copyright|Permission is hereby', m.group(), re.I)]
            if not chosen:
                raise SystemExit(f'{path}: no legal comments found')
            content = b'\n\n'.join(m.group() for m in chosen) + b'\n'
            spans = [{'start_byte': m.start(), 'end_byte_exclusive': m.end()} for m in chosen]
        else:
            raise ValueError(kind)
        target = destination or f'{name}/{relative}'
        if target in output:
            raise SystemExit(f'duplicate destination: {target}')
        output[target] = content
        entries.append({'export': target, 'component': name,
                        'source_path': path.relative_to(ROOT).as_posix(),
                        'source_sha256': sha(original), 'export_sha256': sha(content),
                        'bytes': len(content), 'mode': kind, 'source_byte_spans': spans})

    for source in lock['sources']:
        destination = f'{source["name"]}/LICENSE.txt' if source['name'] == 'cmake' else None
        add(source['name'], source['license_file'], destination=destination)

    full_files = {
        'ffmpeg': ['LICENSE.md', 'COPYING.LGPLv3', 'COPYING.GPLv3'],
        'mpv': ['LICENSE.GPL', 'LICENSE.LGPL'],
        'freetype': ['docs/FTL.TXT', 'docs/GPLv2.TXT', 'src/bdf/README', 'src/pcf/README',
                     'src/gzip/README.freetype', 'subprojects/dlg/LICENSE'],
        'harfbuzz': ['src/ms-use/COPYING'],
        'libplacebo': ['3rdparty/glad/LICENSE', '3rdparty/glad/README.md',
                       '3rdparty/fast_float/LICENSE-MIT', '3rdparty/fast_float/LICENSE-APACHE',
                       '3rdparty/fast_float/LICENSE-BOOST', '3rdparty/fast_float/README.md',
                       '3rdparty/jinja/LICENSE.rst', '3rdparty/markupsafe/LICENSE.rst',
                       '3rdparty/Vulkan-Headers/LICENSE.txt'],
    }
    for name, files in full_files.items():
        for relative in files:
            add(name, relative)

    headers = {
        'ffmpeg': ['libavcodec/jfdctfst.c', 'libavcodec/jfdctint_template.c', 'libavcodec/jrevdct.c'],
        'freetype': ['src/gzip/zlib.h', 'src/base/fthash.c', 'include/freetype/internal/fthash.h',
                     'src/autofit/ft-hb.c', 'src/autofit/ft-hb.h',
                     'src/autofit/ft-hb-ft.c', 'src/autofit/ft-hb-decls.h',
                     'src/autofit/ft-hb-types.h', 'src/autofit/hb-script-list.h',
                     'include/freetype/freetype.h'],
        'fribidi': ['lib/fribidi.c'],
        'mbedtls': ['3rdparty/everest/library/everest.c',
                    '3rdparty/everest/library/legacy/Hacl_Curve25519.c',
                    '3rdparty/p256-m/p256-m/p256-m.c'],
    }
    for name, files in headers.items():
        for relative in files:
            add(name, relative, kind='leading-comments', destination=f'{name}/headers/{relative}.notice')
    for name in ('libcxx-charconv', 'bionic-crt'):
        for item in next(x for x in lock['sources'] if x['name'] == name)['files']:
            if item['path'] != 'LICENSE.TXT':
                add(name, item['path'], kind='leading-comments',
                    destination=f'{name}/headers/{item["path"]}.notice')

    # Include bundled Rubik font SIL OFL 1.1 license and verbatim CC0-1.0 text for generated GLAD.
    add('rubik', 'OFL.txt', base=ROOT / 'tools/fonts', destination='rubik/OFL.txt')
    add('cc0', 'CC0-1.0.txt', base=ROOT / 'licenses', destination='CC0-1.0.txt')

    configured = []
    abi_sources = []
    for abi in ABIS:
        build = ROOT / 'work/engine/build' / abi
        options = json.loads((build / 'mpv-embed-sub-overlay/meson-info/intro-buildoptions.json').read_text())
        gpl = next(x['value'] for x in options if x['name'] == 'gpl')
        verification = ROOT / 'work/engine/verify' / abi / 'source-build-verification.json'
        evidence_bytes = verification.read_bytes()
        evidence = json.loads(evidence_bytes)
        ffconfig_path = build / 'ffmpeg/config.h'
        ffconfig = ffconfig_path.read_text()
        fflicense = re.search(r'^#define FFMPEG_LICENSE "([^"]+)"', ffconfig, re.M).group(1)
        if not gpl or fflicense != 'LGPL version 3 or later':
            raise SystemExit(f'{abi}: configured license audit needs updating')
        engine = ROOT / 'work/engine/prefix' / abi / 'lib/libmpvtv.so'
        if evidence['source_lock_sha256'] != sha(lock_bytes) or evidence['sha256'] != sha(engine.read_bytes()):
            raise SystemExit(f'{abi}: source-build verification is stale')
        abi_sources.append(evidence['sources'])
        configured.append({'abi': abi, 'mpv_gpl': gpl, 'ffmpeg_license': fflicense,
                           'engine_sha256': evidence['sha256'], 'needed_os_libraries': evidence['needed'],
                           'verification_sha256': sha(evidence_bytes)})
        for header in ('gl.h', 'egl.h'):
            base = build / 'libplacebo-gl-fences/src/opengl/include/glad'
            dest = f'libplacebo/generated/{abi}/{header}.notice'
            if (base / header).is_file():
                add('libplacebo', header, kind='legal-comments', base=base, destination=dest)
            else:
                retained = ROOT / 'licenses' / dest
                if not retained.is_file():
                    raise SystemExit(f'{abi}: missing generated notice {retained}')
                data = retained.read_bytes()
                output[dest] = data
                entries.append({'source': 'libplacebo', 'source_path': header, 'kind': 'retained-generated-notice',
                                'export': dest, 'bytes': len(data), 'export_sha256': sha(data)})
    if len(abi_sources) == 2 and abi_sources[0] != abi_sources[1]:
        raise SystemExit('Cross-ABI source digest mismatch between armeabi-v7a and arm64-v8a')

    ndk = ROOT / '.tools/ndk/android-ndk-r27c'
    if not (ndk / 'NOTICE').is_file() and (ROOT / '.tools/ndk/NOTICE').is_file():
        ndk = ROOT / '.tools/ndk'
    add('ndk-headers', 'NOTICE.toolchain', base=ndk, destination='ndk-headers/NOTICE.toolchain')
    add('ndk-headers', 'toolchains/llvm/prebuilt/linux-x86_64/sysroot/NOTICE', base=ndk,
        destination='ndk-headers/sysroot-NOTICE')
    manifest = {'schema': 1, 'source_lock_sha256': sha(lock_bytes),
                'scope': 'Pinned engine, font, and selected nested notices; accompanied by complete Corresponding Source on binary release.',
                'sources': verified, 'configured_engines': configured,
                'files': sorted(entries, key=lambda x: x['export'])}
    output['manifest.json'] = (json.dumps(manifest, indent=2, ensure_ascii=False) + '\n').encode()
    for relative, data in output.items():
        destination = args.output / relative
        if args.check:
            if not destination.exists() or destination.read_bytes() != data:
                raise SystemExit(f'notice bundle differs: {destination}')
        else:
            destination.parent.mkdir(parents=True, exist_ok=True)
            destination.write_bytes(data)
    print(f'{"Verified" if args.check else "Exported"} {len(entries)} authentic notice files for {len(verified)} pinned source inputs and both ABIs.')


if __name__ == '__main__':
    main()
