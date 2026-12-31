#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Package a deterministic GPLv3 Corresponding Source archive including pinned native upstream sources."""
import argparse
import gzip
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import re
import stat
import subprocess
import tarfile

ROOT = Path(__file__).resolve().parents[1]
AUTHORED_TREES = ("app", "scripts", "tests", "docs", "licenses", "tools", "fixtures", ".github")
ROOT_FILES = ("LICENSE", "NOTICE.md", "README.md", ".gitignore")
COMPILED_SUFFIXES = (".so", ".a", ".o", ".apk", ".aab", ".class", ".dex", ".jks", ".keystore")
OMITTED_COMPONENTS = {"__pycache__", "autom4te.cache", ".local-dev"}


def sha_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def sha_bytes(data):
    return hashlib.sha256(data).hexdigest()


def json_bytes(value):
    return (json.dumps(value, indent=2, ensure_ascii=False, sort_keys=True) + "\n").encode()


def omitted(relative):
    parts = relative.parts
    if any(part in OMITTED_COMPONENTS for part in parts) or relative.suffix == ".pyc":
        return True
    if relative.as_posix() in {"AGENTS.md", "PAUSE_CHECKPOINT.md"}:
        return True
    if ".git" in parts:
        after = parts[parts.index(".git") + 1:]
        if "logs" in after or (after and after[-1] in {"FETCH_HEAD", "ORIG_HEAD"}):
            return True
    return False


def validate_git_metadata(directory):
    for path in directory.rglob("*"):
        if ".git" not in path.parts or not path.is_file():
            continue
        if path.name.endswith(".lock"):
            raise SystemExit(f"Git metadata is being modified: {path.relative_to(ROOT)}")
        if path.name == "alternates" and path.read_bytes().strip():
            raise SystemExit(f"Git object store relies on excluded external files: {path.relative_to(ROOT)}")
        if path.name == "config":
            content = path.read_text()
            risky = re.search(r"extraheader|credential|sshcommand|hookspath|\[include|"
                              r"://[^/\s]+@|worktree\s*=\s*/", content, re.I)
            if risky:
                raise SystemExit(f"Review local authentication/configuration before archiving: {path.relative_to(ROOT)}")
        if path.parent.name == "hooks" and not path.name.endswith(".sample"):
            raise SystemExit(f"Unexpected local Git hook: {path.relative_to(ROOT)}")


def inventory(lock):
    roots = [(ROOT / name, "implementation") for name in AUTHORED_TREES]
    roots += [(ROOT / name, "implementation") for name in ROOT_FILES]
    roots += [(ROOT / (".tools/mpv-spike" if item["name"] == "mpv" else
                      ".tools/engine-src/" + item["name"]), item["name"])
              for item in lock["sources"]]
    items = {}
    omitted_paths = []
    for base, group in roots:
        if not base.exists():
            raise SystemExit(f"Required snapshot input is absent: {base.relative_to(ROOT)}")
        if group != "implementation":
            validate_git_metadata(base)
        candidates = [base, *sorted(base.rglob("*"))] if base.is_dir() else [base]
        for path in candidates:
            relative = path.relative_to(ROOT)
            if omitted(relative):
                if not path.is_dir():
                    omitted_paths.append(relative.as_posix())
                continue
            info = path.lstat()
            if stat.S_ISDIR(info.st_mode):
                continue
            if path.suffix.lower() in COMPILED_SUFFIXES:
                raise SystemExit(f"Unexpected compiled payload or signing material: {relative}")
            if stat.S_ISLNK(info.st_mode):
                target = os.readlink(path)
                if Path(target).is_absolute() or not path.resolve().is_relative_to(ROOT):
                    raise SystemExit(f"Source symlink points outside the snapshot: {relative}")
                entry = {"path": relative.as_posix(), "kind": "symlink", "target": target,
                         "bytes": len(target.encode()), "sha256": sha_bytes(target.encode()),
                         "mode": "0777", "group": group}
            elif stat.S_ISREG(info.st_mode):
                if group == "implementation" and (path.name in {".env", "id_rsa", "id_ed25519"} or
                                                  path.suffix.lower() in {".p12", ".pfx", ".pem", ".key"}):
                    raise SystemExit(f"Review unexpected private credential material: {relative}")
                entry = {"path": relative.as_posix(), "kind": "file", "bytes": info.st_size,
                         "sha256": sha_file(path), "mode": "0755" if info.st_mode & 0o111 else "0644",
                         "group": group}
            else:
                raise SystemExit(f"Unsupported special file: {relative}")
            items[relative.as_posix()] = entry
    return sorted(items.values(), key=lambda value: value["path"]), sorted(omitted_paths)


def tar_info(name, mode, size=0, kind=tarfile.REGTYPE, target=""):
    info = tarfile.TarInfo(name)
    info.mode, info.size, info.type, info.linkname = mode, size, kind, target
    info.uid = info.gid = info.mtime = 0
    info.uname = info.gname = ""
    return info


def required_git_directories(entries):
    paths = {entry['path'] for entry in entries}
    directories = set()
    for entry in entries:
        path = Path(entry['path'])
        if path.name == 'HEAD' and '.git' in path.parts and str(path.parent / 'config') in paths:
            directories.update(str(path.parent / name) for name in ('objects', 'refs'))
    return sorted(directories)


def make_archive(destination, name, entries, manifest_data):
    temporary = destination.with_suffix(destination.suffix + ".tmp")
    try:
        with temporary.open("wb") as raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw,
                                                       compresslevel=6, mtime=0) as compressed:
            with tarfile.open(fileobj=compressed, mode="w|", format=tarfile.PAX_FORMAT) as package:
                directories = {name}
                directories.update(str(Path(name) / path) for path in required_git_directories(entries))
                for entry in entries:
                    directories.update((Path(name) / entry["path"]).parents)
                for directory in sorted({str(item) for item in directories if str(item) != "."}):
                    package.addfile(tar_info(directory + "/", 0o755, kind=tarfile.DIRTYPE))
                package.addfile(tar_info(name + "/SOURCE_MANIFEST.json", 0o644, len(manifest_data)),
                                io.BytesIO(manifest_data))
                for entry in entries:
                    path = ROOT / entry["path"]
                    target = name + "/" + entry["path"]
                    if entry["kind"] == "symlink":
                        if os.readlink(path) != entry["target"]:
                            raise SystemExit(f"Snapshot input changed: {entry['path']}")
                        package.addfile(tar_info(target, 0o777, kind=tarfile.SYMTYPE, target=entry["target"]))
                    else:
                        data = path.read_bytes()
                        if len(data) != entry["bytes"] or sha_bytes(data) != entry["sha256"]:
                            raise SystemExit(f"Snapshot input changed: {entry['path']}")
                        package.addfile(tar_info(target, int(entry["mode"], 8), len(data)), io.BytesIO(data))
        temporary.replace(destination)
    finally:
        temporary.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--dry-run", action="store_true", help="verify and inventory; write no source archive")
    mode.add_argument("--frozen", action="store_true", help="create deterministic Corresponding Source archive")
    parser.add_argument("--output-dir", type=Path, default=ROOT / "build/source")
    parser.add_argument("--name", default="mpvtv-corresponding-source-1.0.3")
    parser.add_argument("--source-only", action="store_true",
                        help="Verify upstream sources and committed notices without requiring previous build directories")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", args.name):
        parser.error("--name must be a simple archive directory name")
    lock_data = (ROOT / "scripts/native/sources.lock.json").read_bytes()
    lock = json.loads(lock_data)
    if len(lock["sources"]) != 14:
        raise SystemExit("Expected fourteen locked native source inputs")
    if args.source_only:
        location = ROOT / "scripts/native/export-notices.py"
        spec = importlib.util.spec_from_file_location("source_notices", location)
        notices = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(notices)
        _, verified = notices.verify_sources(lock)
        notice_manifest = json.loads((ROOT / "licenses/manifest.json").read_bytes())
        if notice_manifest["source_lock_sha256"] != sha_bytes(lock_data):
            raise SystemExit("Committed notice bundle selects a different source lock")
        if notice_manifest["sources"] != verified:
            raise SystemExit("Committed notice source identities differ")
        for item in notice_manifest["files"]:
            relative = Path(item["export"])
            if relative.is_absolute() or ".." in relative.parts:
                raise SystemExit("Unsafe notice export path")
            target = ROOT / "licenses" / relative
            if target.is_symlink() or sha_file(target) != item["export_sha256"]:
                raise SystemExit(f"Committed notice file differs: {relative}")
        notice_check = "upstream identities/licenses and committed notice file hashes verified"
    else:
        subprocess.run(["python3", str(ROOT / "scripts/native/export-notices.py"), "--check"], check=True)
        notice_check = "full configured/source/generated notice regeneration verified"
    entries, omitted_paths = inventory(lock)
    totals = {}
    for entry in entries:
        group = totals.setdefault(entry["group"], {"files": 0, "bytes": 0})
        group["files"] += 1
        group["bytes"] += entry["bytes"]
    manifest = {
        "schema": 1, "archive_directory": args.name,
        "snapshot_mode": "source_only_bootstrap" if args.source_only else "configured_build",
        "notice_verification": notice_check,
        "scope": "Complete GPL-3.0-or-later Corresponding Source for mpvTV including pinned native upstream sources, patch scripts, and build tooling.",
        "normalization": {"tar_uid": 0, "tar_gid": 0, "tar_mtime": 0, "gzip_mtime": 0,
                          "regular_mode": "0644", "executable_mode": "0755", "directory_mode": "0755"},
        "source_lock_sha256": sha_bytes(lock_data),
        "source_pins": [{"name": item["name"], "commit": item["commit"],
                         "fetch_mode": item.get("fetch_mode", "git"), "url": item["url"]}
                        for item in lock["sources"]],
        "excluded": ["signing keys and local credentials", "SDK/NDK distributions and host compilers",
                     "compiled engines, prefixes, and APK outputs", "project .git metadata"],
        "omitted_local_metadata_and_caches": omitted_paths,
        "required_git_directories": required_git_directories(entries),
        "external_build_inputs": "See README.md and scripts/bootstrap-tools.py for host packages, Android SDK/NDK, and Meson.",
        "inventory_digest": sha_bytes(json_bytes(entries)), "totals_by_group": totals,
        "files": entries,
    }
    data = json_bytes(manifest)
    args.output_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = args.output_dir / (args.name + (".dry-run-manifest.json" if args.dry_run else ".manifest.json"))
    if args.frozen:
        archive = args.output_dir / (args.name + ".tar.gz")
        make_archive(archive, args.name, entries, data)
        archive_hash = sha_file(archive)
        (args.output_dir / (args.name + ".tar.gz.sha256")).write_text(f"{archive_hash}  {archive.name}\n")
        print(f"Archive: {archive.relative_to(ROOT) if archive.is_relative_to(ROOT) else archive}; {archive.stat().st_size} bytes; SHA256 {archive_hash}")
    manifest_path.write_bytes(data)
    print(f"{'Dry run' if args.dry_run else 'Snapshot'}: {len(entries)} files/symlinks; {sum(item['bytes'] for item in entries)} input bytes; fourteen verified source pins.")
    print(f"Manifest: {manifest_path.relative_to(ROOT) if manifest_path.is_relative_to(ROOT) else manifest_path}")


if __name__ == "__main__":
    main()
