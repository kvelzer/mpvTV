#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Fetch pinned Android SDK/NDK and Meson build tools; verify digests before extraction."""
import argparse
import concurrent.futures
import hashlib
import json
from pathlib import Path
import platform
import shutil
import stat
import subprocess
import sys
import urllib.request
import zipfile

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / '.tools'
DOWNLOADS = TOOLS / 'downloads'
COMMON_ITEMS = [
    ('android-platform-35', 'platform-35_r02.zip',
     'https://dl.google.com/android/repository/platform-35_r02.zip',
     'sha1', '0bb560a90a7a2cbd0dd8348224d518b638fe7949', 'android-sdk/platforms'),
    ('android-build-tools-35', 'build-tools_r35_linux.zip',
     'https://dl.google.com/android/repository/build-tools_r35_linux.zip',
     'sha1', '2cfaa0bbb2336e9ec18ed3ecea84fa2e2af607bc', 'android-sdk/build-tools'),
    ('android-ndk-r27c', 'android-ndk-r27c-linux.zip',
     'https://dl.google.com/android/repository/android-ndk-r27c-linux.zip',
     'sha1', '090e8083a715fdb1a3e402d0763c388abb03fb4e', 'ndk'),
    ('meson', 'meson-1.9.1-py3-none-any.whl',
     'https://files.pythonhosted.org/packages/9c/07/b48592d325cb86682829f05216e4efb2dc881762b8f1bafb48b57442307a/meson-1.9.1-py3-none-any.whl',
     'sha256', 'f824ab770c041a202f532f69e114c971918ed2daff7ea56583d80642564598d0', None),
]
ARM64_ONLY_ITEMS = [
    ('aapt2-libc6-amd64', 'libc6-amd64.deb',
     'https://archive.ubuntu.com/ubuntu/pool/main/g/glibc/libc6_2.43-2ubuntu2.4_amd64.deb',
     'sha256', 'a613b457f3ff9c84ebd28af8a05afdec22605ad9aed87c71e3a6ae710aeb9ca', 'amd64-root'),
    ('aapt2-libgcc-s1-amd64', 'libgcc-s1-amd64.deb',
     'https://archive.ubuntu.com/ubuntu/pool/main/g/gcc-16/libgcc-s1_16-20260322-1ubuntu1_amd64.deb',
     'sha256', '2fb4d81c14fdf34251639ae82f5181f9f98480ea16125d535571ac1be9db3065', 'amd64-root'),
]


def active_items():
    machine = platform.machine().lower()
    if machine in ('aarch64', 'arm64'):
        return COMMON_ITEMS + ARM64_ONLY_ITEMS
    return list(COMMON_ITEMS)


def extract_zip(path, target):
    """Keep archive permissions and NDK symlinks, rejecting paths outside target."""
    root = target.resolve()
    with zipfile.ZipFile(path) as archive:
        for info in archive.infolist():
            destination = target / info.filename
            if not destination.resolve().is_relative_to(root):
                raise RuntimeError('Unsafe archive path: ' + info.filename)
            mode = info.external_attr >> 16
            if stat.S_ISLNK(mode):
                link = archive.read(info).decode('utf-8')
                if not (destination.parent / link).resolve().is_relative_to(root):
                    raise RuntimeError('Unsafe archive symlink: ' + info.filename)
        for info in archive.infolist():
            destination = target / info.filename
            mode = info.external_attr >> 16
            if info.is_dir():
                destination.mkdir(parents=True, exist_ok=True)
            else:
                destination.parent.mkdir(parents=True, exist_ok=True)
                if destination.is_symlink():
                    destination.unlink()
                if stat.S_ISLNK(mode):
                    if destination.exists():
                        destination.unlink()
                    destination.symlink_to(archive.read(info).decode('utf-8'))
                else:
                    with archive.open(info) as source, destination.open('wb') as out:
                        shutil.copyfileobj(source, out)
                    if mode & 0o777:
                        destination.chmod(mode & 0o777)


def digest(path, algorithm):
    h = hashlib.new(algorithm)
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def fetch(item, check=False):
    name, filename, url, algorithm, expected, extract = item
    path = DOWNLOADS / filename
    if not path.exists():
        if check:
            raise RuntimeError('Missing pinned download: ' + str(path))
        temporary = path.with_suffix(path.suffix + '.partial')
        with urllib.request.urlopen(url, timeout=120) as response, temporary.open('wb') as out:
            while chunk := response.read(1024 * 1024):
                out.write(chunk)
        if digest(temporary, algorithm) != expected:
            raise RuntimeError('Pinned digest mismatch for ' + name)
        temporary.replace(path)
    if digest(path, algorithm) != expected:
        raise RuntimeError('Existing download digest mismatch for ' + name)
    if extract and not check:
        target = TOOLS / extract
        stamp = target / ('.' + name + '.verified')
        if not stamp.exists() or stamp.read_text().strip() != expected:
            target.mkdir(parents=True, exist_ok=True)
            if path.suffix == '.deb':
                subprocess.run(['dpkg-deb', '-x', str(path), str(target)], check=True)
            else:
                extract_zip(path, target)
            stamp.write_text(expected + '\n')
    return {'name': name, 'file': filename, algorithm: expected, 'extracted_to': extract}


def ensure_meson_venv(check=False):
    venv = TOOLS / 'native-venv'
    meson = venv / 'bin/meson'
    wheel = DOWNLOADS / 'meson-1.9.1-py3-none-any.whl'
    if check:
        if not meson.is_file():
            raise RuntimeError('Missing Meson venv binary: ' + str(meson))
        return
    if not meson.is_file():
        subprocess.run([sys.executable, '-m', 'venv', str(venv)], check=True)
        subprocess.run([str(venv / 'bin/pip'), 'install', '--no-index', '--no-deps', str(wheel)], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--scope', choices=('build', 'all'), default='build')
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    DOWNLOADS.mkdir(parents=True, exist_ok=True)
    items = active_items()
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        results = list(pool.map(lambda it: fetch(it, check=args.check), items))
    ensure_meson_venv(check=args.check)
    print(json.dumps({'ok': True, 'host_arch': platform.machine(), 'items': results}, indent=2))


if __name__ == '__main__':
    main()
