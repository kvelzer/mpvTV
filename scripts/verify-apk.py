#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Verify the packaged APK, native libraries, licenses, alignment, and signature."""
import argparse
import datetime
import hashlib
import json
import os
from pathlib import Path
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ABIS = ("armeabi-v7a", "arm64-v8a")


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def find_apksigner():
    sdk_candidates = [
        os.environ.get("MPVTV_ANDROID_SDK", ""),
        str(ROOT / ".tools/android-sdk"),
        os.environ.get("ANDROID_HOME", ""),
        os.environ.get("ANDROID_SDK_ROOT", ""),
    ]
    for sdk in sdk_candidates:
        if not sdk:
            continue
        for bt in ("android-15", "35.0.0"):
            jar = Path(sdk) / "build-tools" / bt / "lib/apksigner.jar"
            if jar.is_file():
                return jar
    return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    apk_resolved = args.apk.resolve()
    try:
        apk_label = str(apk_resolved.relative_to(ROOT))
    except ValueError:
        apk_label = apk_resolved.name
    is_release = args.apk.stem.endswith(("-release", "-release-unsigned"))
    report = {"kind": "packaged_source_engine_verification", "apk": apk_label,
              "verified_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "apk_sha256": sha256(args.apk.read_bytes()), "native_libraries": []}
    metadata_name = "build-inputs-release.json" if is_release else "build-inputs.json"
    if args.apk.stem.endswith("-release-unsigned"):
        metadata_name = "build-inputs-release-unsigned.json"
    metadata = json.loads((args.apk.parent / metadata_name).read_text())
    if Path(metadata["apk"]).name != args.apk.name or metadata["build_type"] != ("release" if is_release else "debug"):
        raise SystemExit("APK variant differs from its build input record")
    if metadata["apk_sha256"] != report["apk_sha256"]:
        raise SystemExit("APK differs from its build input record")
    current_sources = {str(path.relative_to(ROOT / "app")): sha256(path.read_bytes())
        for path in sorted((ROOT / "app/src/main").rglob("*")) if path.is_file()}
    if current_sources != metadata["module_sources"]:
        raise SystemExit("App source changed after this APK was built")
    with zipfile.ZipFile(args.apk) as archive:
        if archive.testzip() is not None:
            raise SystemExit("APK contains a corrupt ZIP entry")
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise SystemExit("APK contains duplicate ZIP entries")
        native = sorted(name for name in names if name.startswith("lib/") and not name.endswith("/"))
        expected = sorted("lib/" + abi + "/libmpvtv.so" for abi in ABIS)
        if native != expected:
            raise SystemExit("Unexpected native package contents: " + repr(native))
        for required_notice in (
            "assets/licenses/MPVTV-GPL-3.0.txt",
            "assets/licenses/MPVTV-NOTICE.md",
            "assets/licenses/THIRD_PARTY_NOTICES.txt",
            "assets/licenses/CC0-1.0.txt",
            "assets/licenses/rubik/OFL.txt",
            "assets/licenses/manifest.json",
        ):
            if required_notice not in names:
                raise SystemExit("Missing required APK license asset: " + required_notice)
        notice = json.loads(archive.read("assets/licenses/manifest.json"))
        configured = notice.get("configured_engines", [])
        if len(configured) != len(ABIS) or {row.get("abi") for row in configured} != set(ABIS):
            raise SystemExit("Notice manifest does not bind exactly both packaged ARM engines")
        for abi in ABIS:
            member = "lib/" + abi + "/libmpvtv.so"
            data = archive.read(member)
            prefix = ROOT / "work/engine/prefix" / abi / "lib/libmpvtv.so"
            verification = ROOT / "work/engine/verify" / abi / "source-build-verification.json"
            if data != prefix.read_bytes():
                raise SystemExit("Packaged library differs from current source-build output: " + abi)
            recorded = json.loads(verification.read_text())
            digest = sha256(data)
            if digest != recorded["sha256"]:
                raise SystemExit("Library digest differs from current source verification: " + abi)
            if recorded["source_lock_sha256"] != sha256((ROOT / "scripts/native/sources.lock.json").read_bytes()):
                raise SystemExit("Source lock has changed since native verification: " + abi)
            if recorded["adapter_source_sha256"] != sha256((ROOT / "app/src/main/cpp/mpvtv_mpv.c").read_bytes()):
                raise SystemExit("JNI adapter source has changed since native verification: " + abi)
            native_sources = {str(path.relative_to(ROOT)): sha256(path.read_bytes())
                for path in sorted((ROOT / 'app/src/main/cpp').glob('*')) if path.is_file()}
            if recorded.get('native_source_sha256s') != native_sources:
                raise SystemExit('Native source inventory changed since verification: ' + abi)
            if recorded.get('native_build_script_sha256') != sha256((ROOT / 'scripts/native/build-engine.py').read_bytes()):
                raise SystemExit('Native build recipe changed since verification: ' + abi)
            if recorded.get('verification_script_sha256') != sha256((ROOT / 'scripts/native/verify-engine.py').read_bytes()):
                raise SystemExit('Native verifier changed since proof: ' + abi)
            for patch_key, script_rel in (
                ('stream_tags_patch', 'scripts/native/stream-tags.py'),
                ('subtitle_cues_patch', 'scripts/native/subtitle-cues.py'),
                ('rtp_input_patch', 'scripts/native/rtp-input.py'),
                ('spdif_passthrough_patch', 'scripts/native/spdif-passthrough.py'),
                ('embed_sub_overlay_patch', 'scripts/native/embed-sub-overlay.py'),
                ('gl_fences_patch', 'scripts/native/gl_fences.py'),
                ('libass_asm_align_patch', 'scripts/native/libass_asm_align.py'),
                ('http_origin_patch', 'scripts/native/http-origin.py'),
            ):
                if recorded.get(patch_key, {}).get('generator_sha256') != sha256((ROOT / script_rel).read_bytes()):
                    raise SystemExit(f'{patch_key} changed since verification: {abi}')
            declared = next(row for row in configured if row["abi"] == abi)
            if declared.get("engine_sha256") != digest or declared.get("verification_sha256") != sha256(verification.read_bytes()):
                raise SystemExit("Notice manifest selects different native bytes or verification: " + abi)
            report["native_libraries"].append({"abi": abi, "member": member, "bytes": len(data),
                "sha256": digest, "source_verification": str(verification.relative_to(ROOT)),
                "verification_report_sha256": sha256(verification.read_bytes())})
        report["dex_entries"] = sorted(name for name in names if name.startswith("classes") and name.endswith(".dex"))
    badging = subprocess.run([str(ROOT / "scripts/aapt2.sh"), "dump", "badging", str(apk_resolved)],
                             text=True, capture_output=True, check=True).stdout
    if "package: name='io.github.kvelzer.mpvtv'" not in badging or "minSdkVersion:'21'" not in badging:
        raise SystemExit("Unexpected app identity or Android minimum")
    if is_release and "application-debuggable" in badging:
        raise SystemExit("Release APK must not be debuggable")
    zipalign_res = subprocess.run(["zipalign", "-c", "-v", "4", str(apk_resolved)],
                                  text=True, capture_output=True)
    if zipalign_res.returncode != 0:
        raise SystemExit("APK failed zipalign -c 4 check:\n" + zipalign_res.stdout + zipalign_res.stderr)
    report["zipalign_4_verified"] = True
    if not args.apk.stem.endswith("-unsigned"):
        apksigner = find_apksigner()
        if apksigner is None:
            raise SystemExit("Cannot verify signed APK: apksigner.jar not found in Android build-tools")
        java_bin = Path(os.environ.get("JAVA_HOME", "")) / "bin/java"
        java_cmd = str(java_bin) if java_bin.is_file() else "java"
        sig = subprocess.run([java_cmd, "-jar", str(apksigner), "verify", str(apk_resolved)],
                             text=True, capture_output=True)
        if sig.returncode != 0:
            raise SystemExit("APK signature verification failed:\n" + sig.stdout + sig.stderr)
        report["apksigner_verified"] = True
    report["badging"] = badging
    report["build_inputs"] = metadata
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n")
    print("Verified source-native package: " + report["apk_sha256"])


if __name__ == "__main__":
    main()
