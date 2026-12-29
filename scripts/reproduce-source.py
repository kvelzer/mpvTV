#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Build an authenticated mpvTV Corresponding Source snapshot in a fresh output tree."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import tarfile
import time


def digest(path):
    result = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b''):
            result.update(block)
    return result.hexdigest()


def relative(value):
    path = Path(value)
    if not value or path.is_absolute() or '..' in path.parts or str(path) != value:
        raise ValueError('Unsafe source path: ' + value)
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('archive', type=Path)
    parser.add_argument('--sha256', required=True)
    parser.add_argument('--tools-dir', type=Path, required=True,
                        help='External tool cache; engine sources/outputs are never linked from it')
    parser.add_argument('--output-dir', type=Path, required=True, help='Must not already exist')
    args = parser.parse_args()
    archive, tools, out = args.archive.resolve(), args.tools_dir.resolve(), args.output_dir.absolute()
    if digest(archive) != args.sha256:
        parser.error('Source archive SHA256 differs from the expected value')
    out.mkdir(parents=True, exist_ok=False)
    report = {'kind': 'source_snapshot_reproduction', 'result': 'running',
              'started_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
              'source_archive_sha256': args.sha256, 'stages': []}

    def save():
        temporary = out / 'result.json.tmp'
        temporary.write_text(json.dumps(report, indent=2) + '\n')
        temporary.replace(out / 'result.json')

    def stage(name, command):
        start = time.monotonic()
        report['active_stage'] = name
        save()
        with (out / (name + '.log')).open('wb') as log:
            process = subprocess.run(command, cwd=project, stdout=log, stderr=subprocess.STDOUT,
                                     env={**os.environ, 'DEBUGINFOD_URLS': ''})
        report['stages'].append({'name': name, 'command': command, 'returncode': process.returncode,
                                 'elapsed_seconds': time.monotonic() - start})
        save()
        if process.returncode:
            raise RuntimeError(f'{name} failed with status {process.returncode}; see its retained log')

    try:
        save()
        with tarfile.open(archive) as package:
            members = package.getmembers()
            names = [member.name.rstrip('/') for member in members]
            if len(names) != len(set(names)):
                raise ValueError('Duplicate archive members')
            for member, name in zip(members, names):
                relative(name)
                if not (member.isdir() or member.isfile() or member.issym()):
                    raise ValueError('Unsupported source archive member: ' + name)
            roots = {Path(name).parts[0] for name in names}
            if len(roots) != 1:
                raise ValueError('Expected exactly one archive root')
            project = out / roots.pop()
            package.extractall(out, filter='data')
        manifest_file = project / 'SOURCE_MANIFEST.json'
        manifest = json.loads(manifest_file.read_bytes())
        if manifest['archive_directory'] != project.name:
            raise ValueError('Source manifest root mismatch')
        entries = manifest['files']
        encoded = (json.dumps(entries, indent=2, ensure_ascii=False, sort_keys=True) + '\n').encode()
        if hashlib.sha256(encoded).hexdigest() != manifest['inventory_digest']:
            raise ValueError('Source manifest inventory digest mismatch')
        expected = {'SOURCE_MANIFEST.json'}
        for item in entries:
            path = project / relative(item['path'])
            if item['path'] in expected:
                raise ValueError('Duplicate manifest path')
            expected.add(item['path'])
            if item['kind'] == 'symlink':
                valid = path.is_symlink() and str(path.readlink()) == item['target']
                valid = valid and path.resolve().is_relative_to(project)
            else:
                valid = item['kind'] == 'file' and not path.is_symlink() and path.is_file()
                valid = valid and path.stat().st_size == item['bytes'] and digest(path) == item['sha256']
            if not valid:
                raise ValueError('Extracted source differs: ' + item['path'])
        actual = {str(path.relative_to(project)) for path in project.rglob('*')
                  if path.is_symlink() or not path.is_dir()}
        if actual != expected:
            raise ValueError('Extracted file set differs from manifest')
        if any((project / name).exists() for name in ('work', 'build', '.tools/debug.keystore')):
            raise ValueError('Snapshot contains forbidden previous outputs or signing key')
        report.update(source_manifest_sha256=digest(manifest_file),
                      inventory_files_verified=len(entries), snapshot_mode=manifest.get('snapshot_mode', 'configured_build'),
                      extracted_project=str(project))
        externals = ['android-sdk', 'ndk', 'native-venv', 'downloads']
        if platform.machine().lower() in ('aarch64', 'arm64'):
            externals.append('amd64-root')
        for name in externals:
            target = tools / name
            if not target.is_dir() or (project / '.tools' / name).exists():
                raise ValueError('Missing or conflicting external tool: ' + name)
            (project / '.tools' / name).symlink_to(target, target_is_directory=True)
        report['external_tool_directories'] = {name: str(tools / name) for name in externals}
        clang_bin = shutil.which('clang') or str(tools / 'ndk/android-ndk-r27c/toolchains/llvm/prebuilt/linux-x86_64/bin/clang')
        report['host_versions'] = {name: subprocess.check_output(command, text=True).splitlines()[0]
            for name, command in {'clang': [clang_bin, '--version'],
                                  'java': ['java', '--version'], 'python': ['python3', '--version'],
                                  'meson': [str(tools / 'native-venv/bin/meson'), '--version']}.items()}
        save()
        stage('tool-input-check', ['python3', 'scripts/bootstrap-tools.py', '--scope', 'build', '--check'])
        stage('host-regression', ['bash', 'scripts/ci/run-host-regression.sh'])
        for abi in ('armeabi-v7a', 'arm64-v8a'):
            stage('native-build-' + abi, ['python3', 'scripts/native/build-engine.py', '--abi', abi])
            stage('native-verify-' + abi, ['python3', 'scripts/native/verify-engine.py', '--abi', abi])
        stage('notice-export', ['python3', 'scripts/native/export-notices.py'])
        stage('notice-check', ['python3', 'scripts/native/export-notices.py', '--check'])
        stage('app-build', ['bash', 'scripts/build-android.sh'])
        stage('release-build', ['bash', 'scripts/build-android.sh', '--release'])
        stage('package-verify', ['python3', 'scripts/verify-apk.py', 'build/app/app-debug.apk',
                                 '--output', 'work/verify/current-build.json'])
        stage('release-verify', ['python3', 'scripts/verify-apk.py', 'build/app/app-release-unsigned.apk',
                                 '--output', 'work/verify/current-release-build.json'])
        report['outputs'] = {'apk_sha256': digest(project / 'build/app/app-debug.apk'),
            'release_apk_sha256': digest(project / 'build/app/app-release-unsigned.apk'),
            'native_sha256s': {abi: digest(project / 'work/engine/prefix' / abi / 'lib/libmpvtv.so')
                              for abi in ('armeabi-v7a', 'arm64-v8a')},
            'package_verification_sha256': digest(project / 'work/verify/current-build.json'),
            'release_verification_sha256': digest(project / 'work/verify/current-release-build.json')}
        for item in entries:
            if item['group'] != 'implementation' or item['kind'] != 'file':
                continue
            if item['path'].startswith(('licenses/', 'app/src/main/assets/licenses/')):
                continue
            if digest(project / item['path']) != item['sha256']:
                raise ValueError('Authored input changed during build: ' + item['path'])
        report['result'] = 'pass'
        report.pop('active_stage', None)
    except BaseException as error:
        report['result'] = 'fail'
        report['error'] = repr(error)
        raise
    finally:
        report['finished_at'] = datetime.datetime.now(datetime.timezone.utc).isoformat()
        save()


if __name__ == '__main__':
    main()
