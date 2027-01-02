#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Host regression tests for build-engine toolchain invalidation and libass alignment patch."""
import importlib.util
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts/native'))

import libass_asm_align

spec = importlib.util.spec_from_file_location('build_engine', ROOT / 'scripts/native/build-engine.py')
build_engine = importlib.util.module_from_spec(spec)
spec.loader.exec_module(build_engine)


def test_toolchain_fingerprint_invalidation():
    with tempfile.TemporaryDirectory() as td:
        base = Path(td)
        builds = base / 'build'
        prefix = base / 'prefix'
        tools = base / 'tools'
        logs = base / 'logs'
        for d in (builds, prefix, tools, logs):
            d.mkdir()

        fp1 = build_engine.compute_toolchain_fingerprint(
            'cc1', 'cxx1', 'ini1', 'cmake1', '-O2 -fPIC', ['-mfloat-abi=softfp', '-mfpu=neon'],
            ['-ffunction-sections', '-fdata-sections'], 'clang 21',
        )
        fp2 = build_engine.compute_toolchain_fingerprint(
            'cc2', 'cxx1', 'ini1', 'cmake1', '-O2 -fPIC', ['-mfloat-abi=softfp', '-mfpu=neon'],
            ['-ffunction-sections', '-fdata-sections'], 'clang 21',
        )
        fp3 = build_engine.compute_toolchain_fingerprint(
            'cc1', 'cxx1', 'ini1', 'cmake1', '-O2 -fPIC', ['-mfloat-abi=softfp', '-mfpu=neon'],
            ['-ffunction-sections', '-fdata-sections'], 'clang 21',
            cross_thumb_ini_text='thumb-ini', thumb_components=['mpv'], ffmpeg_thumb_subdirs=['libavformat'],
        )
        assert fp1 != fp2 and fp1 != fp3 and fp2 != fp3

        # 1. Empty workspace initializes fingerprint cleanly
        assert build_engine.reconcile_toolchain_state('armeabi-v7a', 'all', fp1, builds, prefix, tools, logs) == 'initialized'
        assert (tools / 'toolchain.fingerprint').read_text().strip() == fp1

        # Create simulated build output
        (builds / 'ffmpeg').mkdir()
        (builds / 'ffmpeg/stale.o').write_bytes(b'old-obj')
        (prefix / 'lib').mkdir()
        (prefix / 'lib/libavcodec.a').write_bytes(b'old-archive')

        # 2. Matching fingerprint keeps outputs unchanged for both full and partial builds
        assert build_engine.reconcile_toolchain_state('armeabi-v7a', 'ffmpeg', fp1, builds, prefix, tools, logs) == 'unchanged'
        assert (builds / 'ffmpeg/stale.o').is_file()

        # 3. Changed fingerprint with partial component MUST fail closed
        try:
            build_engine.reconcile_toolchain_state('armeabi-v7a', 'ffmpeg', fp2, builds, prefix, tools, logs)
            raise AssertionError('Expected partial rebuild to fail closed on toolchain change')
        except RuntimeError as exc:
            assert 'refusing partial rebuild' in str(exc)
        assert (builds / 'ffmpeg/stale.o').is_file()

        # 4. Changed fingerprint with component='all' auto-cleans stale build/prefix/logs and updates fingerprint
        assert build_engine.reconcile_toolchain_state('armeabi-v7a', 'all', fp2, builds, prefix, tools, logs) == 'cleaned'
        assert not (builds / 'ffmpeg/stale.o').exists()
        assert not (prefix / 'lib/libavcodec.a').exists()
        assert (tools / 'toolchain.fingerprint').read_text().strip() == fp2

        # 5. Missing fingerprint with pre-existing build outputs also fails closed on partial rebuild
        (tools / 'toolchain.fingerprint').unlink()
        (builds / 'mpv').mkdir()
        (builds / 'mpv/old.o').write_bytes(b'old')
        try:
            build_engine.reconcile_toolchain_state('armeabi-v7a', 'mpv', fp2, builds, prefix, tools, logs)
            raise AssertionError('Expected missing fingerprint with prior outputs to fail closed')
        except RuntimeError as exc:
            assert 'refusing partial rebuild' in str(exc)


def _run_tamper_suite(abi, tc=None, pkg_config=None, cc_version=None):
    with tempfile.TemporaryDirectory() as td:
        base = Path(td)
        prefix = base / 'prefix'
        tools = base / 'tools'
        prefix.mkdir()
        tools.mkdir()
        spec = build_engine.build_toolchain_spec(
            abi, prefix=prefix, tools=tools, prepare_bridge=False,
            tc=tc, pkg_config=pkg_config, cc_version=cc_version,
        )
        for name, text in spec['files'].items():
            (tools / name).write_text(text)
        (tools / 'toolchain.fingerprint').write_text(spec['fingerprint'] + '\n')

        # 1. Exact generated wrappers + matching fingerprint pass
        assert build_engine.verify_toolchain_files(
            abi, prefix=prefix, tools=tools, tc=tc, pkg_config=pkg_config, cc_version=cc_version,
        ) == spec['fingerprint']

        # 2. Tampering with each wrapper/cross file MUST be rejected
        expected_files = list(spec['files'].keys())
        if abi == 'armeabi-v7a':
            assert 'cross-thumb.ini' in expected_files
            assert '-mthumb' in spec['files']['cross-thumb.ini']
            assert '-mthumb' not in spec['files']['cross.ini']
            assert spec['ffmpeg_thumb_subdirs'] == ['libavformat', 'libavfilter']
        else:
            assert 'cross-thumb.ini' not in expected_files
            assert spec['thumb_components'] == []
            assert spec['ffmpeg_thumb_subdirs'] == []
        for name in expected_files:
            orig = (tools / name).read_text()
            (tools / name).write_text(orig + '\n# tampered\n')
            try:
                build_engine.verify_toolchain_files(
                    abi, prefix=prefix, tools=tools, tc=tc, pkg_config=pkg_config, cc_version=cc_version,
                )
                raise AssertionError(f'Expected tampered {name} to fail verification')
            except ValueError as exc:
                assert name in str(exc)
            (tools / name).write_text(orig)

        # 3. Tampering with toolchain.fingerprint MUST be rejected
        (tools / 'toolchain.fingerprint').write_text('0' * 64 + '\n')
        try:
            build_engine.verify_toolchain_files(
                abi, prefix=prefix, tools=tools, tc=tc, pkg_config=pkg_config, cc_version=cc_version,
            )
            raise AssertionError('Expected tampered fingerprint to fail verification')
        except ValueError as exc:
            assert 'fingerprint mismatch' in str(exc)


def test_verify_toolchain_files_tamper_detection():
    # Synthetic toolchain test runs unconditionally (including minimal CI without ld.lld/NDK).
    synthetic_tc = {
        'cc_bin': '/usr/bin/clang',
        'cxx_bin': '/usr/bin/clang++',
        'host_cc': '/usr/bin/clang',
        'ar': '/usr/bin/llvm-ar',
        'ranlib': '/usr/bin/llvm-ranlib',
        'nm': '/usr/bin/llvm-nm',
        'strip': '/usr/bin/llvm-strip',
        'lld': '/usr/bin/ld.lld',
        'use_host_resource_bridge': False,
    }
    _run_tamper_suite('armeabi-v7a', tc=synthetic_tc, pkg_config='/usr/bin/pkg-config', cc_version='clang test')
    _run_tamper_suite('arm64-v8a', tc=synthetic_tc, pkg_config='/usr/bin/pkg-config', cc_version='clang test')
    # Also exercise real resolved toolchain whenever available on the host.
    try:
        build_engine.resolve_toolchain()
    except RuntimeError:
        print('Native build hygiene: skipped live resolve_toolchain tamper check (lld/llvm tools absent in CI)')
        return
    _run_tamper_suite('armeabi-v7a')
    _run_tamper_suite('arm64-v8a')


def test_libass_asm_align_patch():
    real_libass = ROOT / '.tools/engine-src/libass'
    if not real_libass.is_dir():
        print('Native build hygiene: skipped real libass tree check (upstream mirror absent in CI)')
        return
    with tempfile.TemporaryDirectory() as td:
        base = Path(td)
        upstream = base / 'upstream'
        derived = base / 'derived'
        for rel in libass_asm_align.UPSTREAM:
            dst = upstream / rel
            dst.parent.mkdir(parents=True, exist_ok=True)
            dst.write_bytes((real_libass / rel).read_bytes())
        libass_asm_align.prepare(upstream, derived)
        meta = libass_asm_align.verify(upstream, derived)
        assert len(meta['derived_files']) == 3
        for rel in libass_asm_align.UPSTREAM:
            text = (derived / rel).read_text()
            assert 'align=4' in text and 'align=16' not in text
            assert 'Modified 2027-01-02 by kvelzer for mpvTV' in text
        # Tamper detection
        first_rel = next(iter(libass_asm_align.UPSTREAM))
        (derived / first_rel).write_bytes((upstream / first_rel).read_bytes())
        try:
            libass_asm_align.verify(upstream, derived)
            raise AssertionError('Expected libass_asm_align.verify to reject unpatched file')
        except ValueError as exc:
            assert first_rel in str(exc)


def test_ffmpeg_selective_thumb_config_mak():
    with tempfile.TemporaryDirectory() as td:
        mak = Path(td) / 'config.mak'
        mak.write_text('ifndef FFMPEG_CONFIG_MAK\nCFLAGS=-O2 -marm\nendif # FFMPEG_CONFIG_MAK\n')
        build_engine.apply_ffmpeg_selective_thumb(mak, ('libavformat', 'libavfilter'))
        first = mak.read_text()
        assert 'libavformat/%.o: ECFLAGS += -mthumb\n' in first
        assert 'libavfilter/%.o: ECFLAGS += -mthumb\n' in first
        assert first.index('libavfilter/%.o: ECFLAGS += -mthumb') < first.index('endif # FFMPEG_CONFIG_MAK')
        # Idempotent on repeat application
        build_engine.apply_ffmpeg_selective_thumb(mak, ('libavformat', 'libavfilter'))
        assert mak.read_text() == first


if __name__ == '__main__':
    test_toolchain_fingerprint_invalidation()
    test_verify_toolchain_files_tamper_detection()
    test_ffmpeg_selective_thumb_config_mak()
    test_libass_asm_align_patch()
    print('Native build hygiene checks passed')
