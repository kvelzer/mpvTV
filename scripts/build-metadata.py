#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Bind each APK to inputs unchanged across its build, without signing secrets."""
import argparse
import datetime
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=("begin", "end"))
    parser.add_argument("module", type=Path)
    parser.add_argument("build", type=Path)
    parser.add_argument("native", choices=("true", "false"))
    parser.add_argument("--engine-prefix", type=Path, default=ROOT / "work/engine/prefix")
    parser.add_argument("--release", action="store_true")
    parser.add_argument("--version-name", default="1.0.3")
    parser.add_argument("--version-code", type=int, default=10003)
    parser.add_argument("--apk", type=Path, help="Actual APK output (including a signed release)")
    args = parser.parse_args()
    sources = {str(path.relative_to(args.module)): digest(path)
        for path in sorted((args.module / "src/main").rglob("*")) if path.is_file()}
    inputs = {"module_sources": sources, "build_script_sha256": digest(ROOT / "scripts/build-android.sh"),
              "metadata_script_sha256": digest(Path(__file__)),
              "build_type": "release" if args.release else "debug",
              "native_library_root": str(args.engine_prefix.resolve()) if args.native == "true" else None,
              "native_libraries": {}, "source_lock_sha256": digest(ROOT / "scripts/native/sources.lock.json")}
    if args.release:
        inputs.update({"version_name": args.version_name, "version_code": args.version_code})
    if args.native == "true":
        for abi in ("armeabi-v7a", "arm64-v8a"):
            inputs["native_libraries"][abi] = digest(args.engine_prefix / abi / "lib/libmpvtv.so")
    suffix = "-release" if args.release else ""
    pending = args.build / ("inputs.pending" + suffix + ".json")
    if args.operation == "begin":
        pending.write_text(json.dumps(inputs, indent=2) + "\n")
    else:
        if inputs != json.loads(pending.read_text()):
            raise SystemExit("Build inputs changed during compilation; rebuild before using this APK")
        default_name = args.module.name + ("-release-unsigned.apk" if args.release else "-debug.apk")
        apk = args.apk if args.apk is not None else args.build / default_name
        inputs.update({"built_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
                       "apk": str(apk.resolve()), "apk_sha256": digest(apk),
                       "module": str(args.module.resolve())})
        if args.release and apk.name.endswith("-release-unsigned.apk"):
            suffix = "-release-unsigned"
        metadata = args.build / ("build-inputs" + suffix + ".json")
        metadata.write_text(json.dumps(inputs, indent=2) + "\n")


if __name__ == "__main__":
    main()
