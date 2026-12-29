#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Fetch pinned upstream source revisions for mpvTV's native engine; never reset a dirty tree."""
import base64
import hashlib
import json
import os
import subprocess
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

root = Path(__file__).resolve().parents[2]
lock = json.loads((Path(__file__).with_name('sources.lock.json')).read_text())
base = root / '.tools/engine-src'
base.mkdir(parents=True, exist_ok=True)


def fetch_bytes(url, timeout=60, retries=4):
    headers = {'User-Agent': 'mpvTV-build/1.0'}
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    if token and 'api.github.com' in url:
        headers['Authorization'] = f'Bearer {token}'
    last_err = None
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return resp.read()
        except (TimeoutError, urllib.error.URLError) as err:
            last_err = err
            if attempt + 1 < retries:
                time.sleep(2 ** attempt)
    raise last_err


def tree_digest(directory):
    digest = hashlib.sha256()
    for entry in sorted(directory.rglob('*')):
        if entry.is_file():
            digest.update(entry.relative_to(directory).as_posix().encode() + b'\0' +
                          hashlib.sha256(entry.read_bytes()).digest())
    return digest.hexdigest()


for source in lock['sources']:
    path = root / '.tools/mpv-spike' if source['name'] == 'mpv' else base / source['name']
    if source.get('fetch_mode') == 'archive':
        if not path.exists():
            downloads = root / '.tools/engine-downloads'
            downloads.mkdir(exist_ok=True)
            archive = downloads / source['archive_url'].rsplit('/', 1)[1]
            if not archive.exists():
                archive.write_bytes(fetch_bytes(source['archive_url'], timeout=90))
            if hashlib.sha256(archive.read_bytes()).hexdigest() != source['archive_sha256']:
                raise SystemExit(f'{archive}: archive checksum mismatch')
            with tempfile.TemporaryDirectory(dir=base) as temporary:
                with tarfile.open(archive) as packaged:
                    packaged.extractall(temporary, filter='data')
                Path(temporary, source['archive_directory']).rename(path)
        if tree_digest(path) != source['source_tree_sha256']:
            raise SystemExit(f'{path}: extracted source tree checksum mismatch')
        print(f"{source['name']}: {source['commit']} (verified release source archive)", flush=True)
        continue
    if source.get('fetch_mode') == 'raw_files':
        for entry in source['files']:
            destination = path / entry['path']
            if destination.exists():
                if hashlib.sha256(destination.read_bytes()).hexdigest() != entry['sha256']:
                    raise SystemExit(f'{destination}: bytes differ from sources.lock.json')
            else:
                try:
                    data = fetch_bytes(entry['url'], timeout=45)
                    if entry.get('encoding') == 'googlesource_base64':
                        data = base64.b64decode(data)
                except (TimeoutError, urllib.error.URLError):
                    if not source['url'].startswith('https://github.com/'):
                        raise
                    repository = source['url'].removeprefix('https://github.com/').removesuffix('.git')
                    api = f'https://api.github.com/repos/{repository}/contents/{entry["source_path"]}?ref={source["commit"]}'
                    content = json.loads(fetch_bytes(api, timeout=45).decode())
                    data = base64.b64decode(content['content'])
                if hashlib.sha256(data).hexdigest() != entry['sha256']:
                    raise SystemExit(f'{entry["url"]}: source download checksum mismatch')
                destination.parent.mkdir(parents=True, exist_ok=True)
                destination.write_bytes(data)
        print(f"{source['name']}: {source['commit']} (verified raw source files)", flush=True)
        continue
    if path.exists():
        revision = subprocess.check_output(['git', '-C', str(path), 'rev-parse', 'HEAD'], text=True).strip()
        if revision != source['commit']:
            raise SystemExit(f'{path}: revision differs from sources.lock.json; preserve it and resolve explicitly')
        modified = subprocess.check_output(['git', '-C', str(path), 'diff', '--name-only'], text=True).strip()
        if modified:
            raise SystemExit(f'{path}: modified tracked source: {modified}')
    else:
        subprocess.run(['git', 'init', str(path)], check=True)
        subprocess.run(['git', '-C', str(path), 'remote', 'add', 'origin', source['url']], check=True)
        subprocess.run(['git', '-C', str(path), 'fetch', '--depth', '1', 'origin', source['commit']], check=True)
        subprocess.run(['git', '-C', str(path), 'checkout', '--detach', 'FETCH_HEAD'], check=True)
    if source.get('tag'):
        tag_ref = 'refs/tags/' + source['tag']
        present = subprocess.run(['git', '-C', str(path), 'rev-parse', '--verify', tag_ref],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0
        if not present:
            subprocess.run(['git', '-C', str(path), 'fetch', '--depth', '1', 'origin',
                            tag_ref + ':' + tag_ref], check=True)
        tagged_commit = subprocess.check_output(['git', '-C', str(path), 'rev-parse',
                                                tag_ref + '^{commit}'], text=True).strip()
        if tagged_commit != source['commit']:
            raise SystemExit(f'{path}: tag {source["tag"]} does not resolve to the pinned commit')
    if source.get('submodules'):
        subprocess.run(['git', '-C', str(path), 'submodule', 'update', '--init', '--recursive', '--depth', '1'], check=True)
    print(f"{source['name']}: {source['commit']}", flush=True)
