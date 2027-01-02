#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Verify source revisions and source-built Android engine linkage without execution."""
import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
_NDK_ROOT = ROOT / '.tools/ndk/android-ndk-r27c'
if not (_NDK_ROOT / 'toolchains').is_dir() and (ROOT / '.tools/ndk/toolchains').is_dir():
    _NDK_ROOT = ROOT / '.tools/ndk'
NDK = _NDK_ROOT / 'toolchains/llvm/prebuilt/linux-x86_64'
SYSTEM_LIBRARIES = {'libOpenSLES.so', 'libEGL.so', 'libm.so', 'libdl.so', 'libandroid.so',
                    'libmediandk.so', 'libz.so', 'liblog.so', 'libc.so'}
JNI_METHODS = {'nativeCreate', 'nativeInitialize', 'nativeSet', 'nativeGet', 'nativeDestroy',
               'nativeSurface', 'nativeCommand', 'nativePoll', 'nativeGetCached', 'nativeSetRegion',
               'nativeSubtitleSurface', 'nativeSubtitleVideoRect', 'nativeGetCacheForwardBytes',
               'nativeSyncObserved', 'nativeReadCacheState'}
FILE_JNI_METHODS = {'nativeApiVersion', 'nativeRenameDirectory', 'nativeUnlinkFile'}


def resolve_nm():
    machine = platform.machine().lower()
    if machine in ('x86_64', 'amd64') and (NDK / 'bin/llvm-nm').is_file():
        return str(NDK / 'bin/llvm-nm')
    for candidate in ('/usr/bin/llvm-nm-21', 'llvm-nm-21', 'llvm-nm', 'nm'):
        p = Path(candidate)
        if p.is_absolute():
            if p.is_file() and os.access(p, os.X_OK):
                return str(p)
        else:
            found = shutil.which(candidate)
            if found:
                return found
    raise RuntimeError('Missing llvm-nm')


def resolve_objdump():
    machine = platform.machine().lower()
    if machine in ('x86_64', 'amd64') and (NDK / 'bin/llvm-objdump').is_file():
        return str(NDK / 'bin/llvm-objdump')
    for candidate in ('/usr/bin/llvm-objdump-21', 'llvm-objdump-21', 'llvm-objdump'):
        p = Path(candidate)
        if p.is_absolute():
            if p.is_file() and os.access(p, os.X_OK):
                return str(p)
        else:
            found = shutil.which(candidate)
            if found:
                return found
    raise RuntimeError('Missing llvm-objdump')


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def tree_digest(directory):
    result = hashlib.sha256()
    for entry in sorted(directory.rglob('*')):
        if entry.is_file():
            result.update(entry.relative_to(directory).as_posix().encode() + b'\0' +
                          hashlib.sha256(entry.read_bytes()).digest())
    return result.hexdigest()


def verify(abi, library_path=None, link_map_path=None, output_dir=None):
    prefix = ROOT / 'work/engine/prefix' / abi
    library = Path(library_path).resolve() if library_path else prefix / 'lib/libmpvtv.so'
    out = Path(output_dir).resolve() if output_dir else ROOT / 'work/engine/verify' / abi
    out.mkdir(parents=True, exist_ok=True)
    lock_path = ROOT / 'scripts/native/sources.lock.json'
    lock = json.loads(lock_path.read_text())
    sources = []
    for entry in lock['sources']:
        directory = ROOT / '.tools/mpv-spike' if entry['name'] == 'mpv' else ROOT / '.tools/engine-src' / entry['name']
        if entry.get('fetch_mode') == 'archive':
            assert tree_digest(directory) == entry['source_tree_sha256'], f'Archive source mismatch: {entry["name"]}'
            sources.append({'name': entry['name'], 'commit': entry['commit'],
                            'source_tree_sha256': entry['source_tree_sha256'], 'source_tree_hash_matches': True,
                            'role': entry.get('role')})
        elif entry.get('fetch_mode') == 'raw_files':
            matches = all(digest(directory / file['path']) == file['sha256'] for file in entry['files'])
            assert matches, f'Raw source mismatch: {entry["name"]}'
            sources.append({'name': entry['name'], 'commit': entry['commit'], 'raw_file_hashes_match': matches})
        else:
            commit = subprocess.check_output(['git', '-C', str(directory), 'rev-parse', 'HEAD'], text=True).strip()
            modified = subprocess.check_output(['git', '-C', str(directory), 'diff', '--name-only'], text=True).splitlines()
            assert commit == entry['commit'], f'Source revision mismatch: {entry["name"]}'
            assert not modified, f'Modified tracked source: {entry["name"]}: {modified}'
            sources.append({'name': entry['name'], 'commit': commit, 'modified_tracked_files': modified})
        assert digest(directory / entry['license_file']) == entry['license_sha256'], f'License mismatch: {entry["name"]}'
    import gl_fences
    gl_source = ROOT / 'work/engine/derived' / gl_fences.DIRECTORY
    gl_patch = gl_fences.verify(ROOT / '.tools/engine-src/libplacebo', gl_source)
    gl_commands = ROOT / 'work/engine/build' / abi / gl_fences.DIRECTORY / 'compile_commands.json'
    gl_files = [(Path(row['directory']) / row['file']).resolve()
                for row in json.loads(gl_commands.read_text()) if row['file'].endswith(gl_fences.FILE)]
    assert gl_files == [(gl_source / gl_fences.FILE).resolve()], 'Unexpected OpenGL callbacks source'
    gl_patch['compile_commands_sha256'] = digest(gl_commands)
    gl_patch['compiled_source_directory'] = str(gl_source.resolve())

    ass_source = ROOT / '.tools/engine-src/libass'
    ass_commands = ROOT / 'work/engine/build' / abi / 'libass/compile_commands.json'
    ass_rows = json.loads(ass_commands.read_text())
    ass_c_compiled = [(Path(row['directory']) / row['file']).resolve()
                      for row in ass_rows if row['file'].endswith('ass_render.c')]
    assert ass_c_compiled == [(ass_source / 'libass/ass_render.c').resolve()], 'Unexpected libass compiled source'
    if abi == 'arm64-v8a':
        for rel in ('libass/aarch64/blend_bitmaps.S', 'libass/aarch64/blur.S', 'libass/aarch64/rasterizer.S'):
            matched = [(Path(row['directory']) / row['file']).resolve()
                       for row in ass_rows if row['file'].endswith(rel)]
            assert matched == [(ass_source / rel).resolve()], f'Unexpected libass AArch64 ASM source: {rel}'
            asm_text = (ass_source / rel).read_text()
            assert 'align=4' in asm_text and 'align=16' not in asm_text, (
                f'Unexpected AArch64 .align exponent in upstream {rel}')
    captures = {}
    import importlib.util
    patch_spec = importlib.util.spec_from_file_location('http_origin', ROOT / 'scripts/native/http-origin.py')
    patch_module = importlib.util.module_from_spec(patch_spec); patch_spec.loader.exec_module(patch_module)
    http_patch = patch_module.verify(ROOT / '.tools/engine-src/ffmpeg', ROOT / 'work/engine/derived/ffmpeg')
    actual_source = ROOT / 'work/engine/build' / abi / 'ffmpeg/src'
    assert actual_source.resolve() == (ROOT / 'work/engine/derived/ffmpeg').resolve(), 'FFmpeg source link does not select the audited derived source'
    http_patch['compiled_source_directory'] = str(actual_source.resolve())

    cue_spec = importlib.util.spec_from_file_location('subtitle_cues', ROOT / 'scripts/native/subtitle-cues.py')
    cue_module = importlib.util.module_from_spec(cue_spec); cue_spec.loader.exec_module(cue_module)
    cue_source = ROOT / 'work/engine/derived' / cue_module.DIRECTORY
    tag_patch, cue_patch = cue_module.verify(ROOT / '.tools/mpv-spike', cue_source)

    rtp_spec = importlib.util.spec_from_file_location('rtp_input', ROOT / 'scripts/native/rtp-input.py')
    rtp = importlib.util.module_from_spec(rtp_spec)
    rtp_spec.loader.exec_module(rtp)
    rtp_source = ROOT / 'work/engine/derived' / rtp.DIRECTORY
    rtp_patch = rtp.verify(cue_source, rtp_source)

    spdif_spec = importlib.util.spec_from_file_location('spdif_passthrough', ROOT / 'scripts/native/spdif-passthrough.py')
    spdif = importlib.util.module_from_spec(spdif_spec)
    spdif_spec.loader.exec_module(spdif)
    spdif_source = ROOT / 'work/engine/derived' / spdif.DIRECTORY
    spdif_patch = spdif.verify(rtp_source, spdif_source)

    embed_spec = importlib.util.spec_from_file_location('embed_sub_overlay', ROOT / 'scripts/native/embed-sub-overlay.py')
    embed = importlib.util.module_from_spec(embed_spec)
    embed_spec.loader.exec_module(embed)
    mpv_source = ROOT / 'work/engine/derived' / embed.DIRECTORY
    embed_patch = embed.verify(spdif_source, mpv_source)

    command_file = ROOT / 'work/engine/build' / abi / embed.DIRECTORY / 'compile_commands.json'
    commands = json.loads(command_file.read_bytes())
    # The derivation check above covers headers as well. Only translation
    # units have their own entries in the compilation database.
    embed_c_files = [name for name in embed.UPSTREAM if name.endswith('.c')]
    compiled_sources = {}
    for name in sorted(set(cue_module.tags.FILES) | set(cue_module.C_FILES) | set(rtp.UPSTREAM) | set(spdif.UPSTREAM) | set(embed_c_files)):
        selected = [entry for entry in commands if entry['file'] == name or entry['file'].endswith('/' + name)]
        assert len(selected) == 1, 'Ambiguous mpv compiler input: ' + name
        compiled = (Path(selected[0]['directory']) / selected[0]['file']).resolve()
        expected = (mpv_source / name).resolve()
        assert compiled == expected, 'Compiler did not select audited derived source: ' + name
        compiled_sources[name] = {'path': str(compiled), 'sha256': digest(compiled)}
    for patch, files in ((tag_patch, cue_module.tags.FILES), (cue_patch, cue_module.C_FILES),
                         (rtp_patch, rtp.UPSTREAM), (spdif_patch, spdif.UPSTREAM), (embed_patch, embed_c_files)):
        patch['compiled_source_files'] = {name: compiled_sources[name] for name in files}
        patch['compiled_source_directory'] = str(mpv_source.resolve())
        patch['compile_commands_sha256'] = digest(command_file)
    tag_patch['composed_command_source_sha256'] = cue_patch['derived_files']['player/command.c']

    binary = library.read_bytes()
    assert b'mpvtv-tags\0' in binary, 'Readonly stream-tag accessor absent from linked engine'
    assert b'mpvtv-sub-cue\0' in binary, 'Readonly subtitle cue accessor absent from linked engine'
    assert b'mpvtv_headers_origin\0' in binary, 'Scoped HTTP option is absent from the actual linked engine'
    assert b'libplacebo was compiled without support for dolbyvision reshaping' not in binary, 'libplacebo DOVI reshaping is disabled'
    for name, flags in [('header', ['-hW']), ('dynamic', ['-dW']), ('segments', ['-lW']),
                        ('dyn-symbols', ['--dyn-syms', '-W'])]:
        content = subprocess.check_output(['readelf', *flags, str(library)], text=True)
        (out / (name + '.txt')).write_text(content)
        captures[name] = content
    needed = re.findall(r'\(NEEDED\).*\[(.*?)\]', captures['dynamic'])
    assert set(needed) <= SYSTEM_LIBRARIES, f'Unaccounted dynamic dependency: {needed}'
    methods = set(re.findall(r'Java_io_github_kvelzer_mpvtv_player_MpvEngine_(\w+)', captures['dyn-symbols']))
    assert methods == JNI_METHODS, f'JNI declaration/export mismatch: {methods}'
    file_methods = set(re.findall(r'Java_io_github_kvelzer_mpvtv_core_NativeFileOps_(\w+)', captures['dyn-symbols']))
    assert file_methods == FILE_JNI_METHODS, f'File JNI declaration/export mismatch: {file_methods}'
    expected_jni = ({'Java_io_github_kvelzer_mpvtv_player_MpvEngine_' + name for name in JNI_METHODS}
                    | {'Java_io_github_kvelzer_mpvtv_core_NativeFileOps_' + name for name in FILE_JNI_METHODS})
    assert set(re.findall(r'\bJava_\w+', captures['dyn-symbols'])) == expected_jni, 'Unexpected JNI export'
    assert not re.search(r'UND\s+renameat2(?:@|\s|$)', captures['dyn-symbols']), 'API30 libc renameat2 import is forbidden'
    assert not re.search(r'UND\s+getrandom(?:@|\s|$)', captures['dyn-symbols']), 'API28 libc getrandom import is forbidden'
    assert re.search(r'UND\s+syscall@LIBC', captures['dyn-symbols']), 'Generic API21 syscall binding absent'
    assert 'libc++' not in captures['dynamic']
    assert re.search(r'UND\s+unlinkat@LIBC', captures['dyn-symbols']), 'API21 unlinkat binding absent'

    objdump = resolve_objdump()
    offline = os.environ.copy()
    offline['DEBUGINFOD_URLS'] = ''
    api_code = subprocess.check_output(
        [objdump, '-d', '--disassemble-symbols=Java_io_github_kvelzer_mpvtv_core_NativeFileOps_nativeApiVersion', str(library)],
        text=True, timeout=30, env=offline)
    (out / 'file-api-disassembly.txt').write_text(api_code)
    assert re.search(r'\bmov(?:s|\.w)?\s+(?:w0|r0), #(?:0x)?2\b', api_code), 'Actual file bridge does not return API2'
    native_sources = {str(path.relative_to(ROOT)): digest(path)
                      for path in sorted((ROOT / 'app/src/main/cpp').glob('*')) if path.is_file()}
    alignment = [int(line.split()[-1], 16) for line in captures['segments'].splitlines() if line.strip().startswith('LOAD')]
    assert alignment and all(value >= 16384 for value in alignment)
    symbols = subprocess.check_output(['readelf', '-sW', str(library)], text=True)
    region_symbols = {}
    for function in ['mpvtv_region_set', 'mpvtv_region_open', 'mpvtv_region_read', 'mpvtv_region_seek', 'mpvtv_region_close', 'mpvtv_region_free']:
        rows = [line for line in symbols.splitlines() if line.endswith(' ' + function)]
        assert len(rows) == 1 and ' LOCAL ' in rows[0], 'Bounded input helper must remain private: ' + function
        region_symbols[function] = 'local'
    for function in ['mpvtv_set_embed_sub_window', 'mpvtv_set_embed_sub_video_rect']:
        rows = [line for line in symbols.splitlines() if line.endswith(' ' + function)]
        assert len(rows) == 1 and ' LOCAL ' in rows[0], 'Embed subtitle helper must remain private: ' + function
    assert re.search(r'UND\s+pread64@LIBC', captures['dyn-symbols']), 'API21 64-bit positional read binding absent'
    wrapper = [line for line in symbols.splitlines() if line.endswith(' __wrap_clock_gettime')]
    assert len(wrapper) == 1 and ' LOCAL ' in wrapper[0], 'Clock wrapper must remain private'
    assert '__real_clock_gettime' not in captures['dyn-symbols']
    assert '__wrap_clock_gettime' not in captures['dyn-symbols']
    assert re.search(r'UND\s+clock_gettime@LIBC', captures['dyn-symbols']), 'Original libc clock binding absent'
    clock_code = subprocess.check_output(
        [objdump, '-d', '--disassemble-symbols=mp_raw_time_init,mp_raw_time_ns,__wrap_clock_gettime', str(library)],
        text=True, timeout=30, env=offline)
    (out / 'clock-disassembly.txt').write_text(clock_code)
    assert clock_code.count('<__wrap_clock_gettime>') >= 3, 'mpv timer calls do not reach the wrapper'
    vm_setter = [line for line in symbols.splitlines() if line.endswith(' av_jni_set_java_vm')]
    vm_getter = [line for line in symbols.splitlines() if line.endswith(' av_jni_get_java_vm')]
    assert len(vm_setter) == 1 and len(vm_getter) == 1
    assert ' LOCAL ' in vm_setter[0] and ' LOCAL ' in vm_getter[0]
    link_map = Path(link_map_path).resolve() if link_map_path else ROOT / 'work/engine/logs' / abi / 'adapter-link.map'
    map_text = link_map.read_text()
    arm_attributes = None
    armv7_thumb_verified = None
    if abi == 'armeabi-v7a':
        # Verify Android softfp + VFPv3 + NEONv1 baseline uniformly across the
        # entire engine (prevents host-compiler soft-float drift between ARM64
        # and x86_64 build hosts while preserving softfp calling convention).
        arm_attributes = subprocess.check_output(['readelf', '-A', str(library)], text=True)
        (out / 'arm-attributes.txt').write_text(arm_attributes)
        assert 'Tag_FP_arch: VFPv3' in arm_attributes, 'ARMv7 library missing VFPv3 attribute'
        assert 'Tag_Advanced_SIMD_arch: NEONv1' in arm_attributes, 'ARMv7 library missing NEONv1 attribute'
        assert 'Tag_ABI_VFP_args:' not in arm_attributes, 'ARMv7 library must keep Android softfp calling convention'
        forbidden_softfp = {'__mulsf3', '__muldf3', '__addsf3', '__adddf3', '__subsf3', '__subdf3',
                            '__divsf3', '__divdf3', '__aeabi_fmul', '__aeabi_dmul', '__aeabi_fadd', '__aeabi_dadd'}
        defined_syms = {line.split()[-1] for line in symbols.splitlines() if len(line.split()) >= 8 and line.split()[6] != 'UND'}
        leaked_softfp = sorted(forbidden_softfp & defined_syms)
        assert not leaked_softfp, f'Software FP arithmetic helpers linked into ARMv7 engine: {leaked_softfp}'
        hw_fp_pat = r'\bv(?:add|sub|mul|div|mla|mls|fma|fms|cvt)\.(?:f32|f64)\b'
        for archive, member in [
            ('libavcodec.a', 'aacdec_float.o'),
            ('libavutil.a', 'tx_float.o'),
            ('libswresample.a', 'resample_dsp.o'),
            ('libass.a', 'ass_render.c.o'),
            ('libmpv.a', 'audio_filter_af_scaletempo2_internals.c.o'),
        ]:
            path = prefix / 'lib' / archive
            assert f'{path}({member})' in map_text, f'Missing linker input: {archive}({member})'
            obj = subprocess.check_output(['ar', 'p', path, member], timeout=30)
            code = subprocess.check_output([objdump, '-dr', '--mattr=+neon,+vfp3', '-'], input=obj,
                                           timeout=30, env=offline).decode()
            assert re.search(hw_fp_pat, code), f'Expected hardware FP instruction in {archive}({member})'
            assert '__aeabi_fmul' not in code and '__aeabi_dmul' not in code, (
                f'Unexpected software FP call in {archive}({member})')
        assert f'{prefix / "lib/libdav1d.a"}(arm_32_msac.S.o)' in map_text, (
            'dav1d ARMv7 NEON entropy decoder (arm_32_msac.S.o) is not linked')

        # Verify selective Thumb-2 vs ARM ISA placement across archives.
        nm_bin = resolve_nm()
        thumb_only = ['libmpv.a', 'libharfbuzz.a', 'libfreetype.a', 'libplacebo.a',
                      'libfribidi.a', 'libunibreak.a', 'libmpvtv_charconv.a',
                      'libavformat.a', 'libavfilter.a']
        hybrid_thumb_c_arm_asm = ['libdav1d.a']
        arm_only = ['libavcodec.a', 'libswscale.a', 'libswresample.a', 'libavutil.a',
                    'libmbedcrypto.a', 'libmbedtls.a', 'libmbedx509.a', 'libass.a']
        isa_counts = {}
        for arch_name in thumb_only + hybrid_thumb_c_arm_asm + arm_only:
            arch_path = prefix / 'lib' / arch_name
            nm_out = subprocess.check_output([nm_bin, '--special-syms', str(arch_path)], text=True, timeout=30)
            a_cnt = len(re.findall(r'\s\$a(?:\.\d+)?$', nm_out, re.M))
            t_cnt = len(re.findall(r'\s\$t(?:\.\d+)?$', nm_out, re.M))
            isa_counts[arch_name] = {'arm': a_cnt, 'thumb': t_cnt}
            if arch_name in thumb_only:
                assert t_cnt > 0 and a_cnt == 0, f'Expected pure Thumb-2 in {arch_name}, got arm={a_cnt} thumb={t_cnt}'
            elif arch_name in hybrid_thumb_c_arm_asm:
                assert t_cnt > 0 and a_cnt > 0, f'Expected Thumb-2 C + ARM NEON .S in {arch_name}, got arm={a_cnt} thumb={t_cnt}'
            else:
                assert a_cnt > 0 and t_cnt == 0, f'Expected pure ARM in {arch_name}, got arm={a_cnt} thumb={t_cnt}'
        armv7_thumb_verified = {
            'thumb_only_archives': thumb_only,
            'hybrid_archives': hybrid_thumb_c_arm_asm,
            'arm_preserved_archives': arm_only,
            'mapping_symbol_counts': isa_counts,
        }

    # Verify section-level dead-code elimination with real compiler, object, and linker evidence.
    ff_mak = (ROOT / 'work/engine/build' / abi / 'ffmpeg/ffbuild/config.mak').read_text()
    adapter_log = (ROOT / 'work/engine/logs' / abi / 'adapter.log').read_text()
    assert '-ffunction-sections' in ff_mak and '-fdata-sections' in ff_mak, 'FFmpeg missing function/data section flags'
    for db_path in (command_file, gl_commands, ass_commands):
        db_text = db_path.read_text()
        assert '-ffunction-sections' in db_text and '-fdata-sections' in db_text, (
            f'Missing function/data section flags in {db_path}')
    assert '-Wl,--gc-sections' in adapter_log, 'Final adapter link missing -Wl,--gc-sections'
    sample_mpv_obj = subprocess.check_output(['ar', 'p', prefix / 'lib/libmpv.a', 'player_audio.c.o'], timeout=30)
    with tempfile.NamedTemporaryFile(suffix='.o') as tmp_obj:
        tmp_obj.write(sample_mpv_obj)
        tmp_obj.flush()
        sample_mpv_sec = subprocess.check_output(['readelf', '-SW', tmp_obj.name], text=True, timeout=30)
    text_subsections = len(re.findall(r'\s\.text\.\S+', sample_mpv_sec))
    assert text_subsections >= 5, f'Expected per-function .text.* sections in libmpv.a(player_audio.c.o), got {text_subsections}'

    # Verify toolchain wrapper/cross files and fingerprint against build-engine's shared spec.
    be_spec = importlib.util.spec_from_file_location('build_engine', ROOT / 'scripts/native/build-engine.py')
    build_engine = importlib.util.module_from_spec(be_spec)
    be_spec.loader.exec_module(build_engine)
    verified_fingerprint = build_engine.verify_toolchain_files(abi)

    # Verify libass AArch64 NEON assembly & 16-byte .rodata alignment on arm64-v8a.
    libass_cfg_text = (ROOT / 'work/engine/build' / abi / 'libass/config.h').read_text()
    libass_asm_enabled = bool(re.search(r'^#define\s+CONFIG_ASM\s+1\b', libass_cfg_text, re.M))
    libass_max_rodata_align = None
    if abi == 'arm64-v8a':
        assert libass_asm_enabled, 'libass AArch64 assembly (CONFIG_ASM) is disabled on arm64-v8a'
        ass_sec_out = subprocess.check_output(['readelf', '-SW', str(prefix / 'lib/libass.a')], text=True, timeout=30)
        rodata_aligns = [
            int(m.group(1))
            for m in re.finditer(r'^\s*\[\s*\d+\]\s+\.rodata\S*\s+PROGBITS\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+\S+\s+(\d+)$',
                                 ass_sec_out, re.M)
        ]
        assert rodata_aligns, 'No .rodata sections found in libass.a'
        libass_max_rodata_align = max(rodata_aligns)
        assert libass_max_rodata_align <= 16, (
            f'Oversized .rodata alignment in libass.a ({libass_max_rodata_align} > 16); check align=4 patch')
        for sym in ('ass_add_bitmaps_neon', 'ass_be_blur_neon', 'ass_blur4_horz16_neon', 'ass_fill_generic_tile16_neon'):
            assert re.search(rf'\s{sym}$', symbols, flags=re.M), f'Missing linked libass AArch64 NEON symbol: {sym}'
    archives = sorted(set(re.findall(r'(/[^\s()]+\.a)\(', map_text)))
    archive_rows = []
    for name in archives:
        path = Path(name)
        assert path.exists(), f'Missing linker input: {path}'
        assert path.parent == prefix / 'lib', f'Unaccounted/prebuilt archive input: {path}'
        origin = 'source-built compiler support' if path.name.startswith('libclang_rt.builtins-') else 'source-built playback dependency'
        archive_rows.append({'path': str(path), 'resolved_path': str(path.resolve()), 'sha256': digest(path), 'origin': origin})
    crt_objects = sorted(set(re.findall(r'(/[^\s()]*crt[^\s()]*\.o)', map_text)))
    assert crt_objects, 'No source-built CRT inputs in linker map'
    for name in crt_objects:
        assert Path(name).parent == prefix / 'lib/crt', f'Unaccounted/prebuilt CRT input: {name}'
    crt_rows = [{'path': name, 'sha256': digest(Path(name)), 'origin': 'source-built Bionic shared-object CRT'} for name in crt_objects]

    config = ROOT / 'work/engine/build' / abi / 'ffmpeg/config_components.h'
    flags = dict(re.findall(r'^#define (CONFIG_[A-Z0-9_]+) ([01])$', config.read_text(), re.M))
    ffmpeg_cfg = dict(re.findall(r'^#define (HAVE_[A-Z0-9_]+) ([01])$',
                                 (ROOT / 'work/engine/build' / abi / 'ffmpeg/config.h').read_text(), re.M))
    mpv_cfg = dict(re.findall(r'^#define (HAVE_[A-Z0-9_]+) ([01])$',
                              (ROOT / 'work/engine/build' / abi / embed.DIRECTORY / 'config.h').read_text(), re.M))
    ft_commands = json.loads((ROOT / 'work/engine/build' / abi / 'freetype/compile_commands.json').read_text())
    ft_uses_mmap = any(row['file'].endswith('builds/unix/ftsystem.c') for row in ft_commands)
    assert mpv_cfg.get('HAVE_VECTOR') == '1', 'mpv vector instructions (HAVE_VECTOR) are disabled'
    assert ft_uses_mmap, 'FreeType POSIX mmap ftsystem.c is not compiled'
    if abi == 'armeabi-v7a':
        assert ffmpeg_cfg.get('HAVE_NEON_INLINE') == '1', 'FFmpeg ARMv7 inline NEON is disabled'
        assert ffmpeg_cfg.get('HAVE_INTRINSICS_NEON') == '1', 'FFmpeg ARMv7 NEON intrinsics are disabled'
        ff_h_text = (ROOT / 'work/engine/build' / abi / 'ffmpeg/config.h').read_text()
        assert re.search(r'^#define CONFIG_THUMB 0$', ff_h_text, re.M), 'FFmpeg global CONFIG_THUMB must stay 0 for ARM .S assembly'
        assert 'libavformat/%.o: ECFLAGS += -mthumb' in ff_mak, 'FFmpeg libavformat selective Thumb-2 rule missing'
        assert 'libavfilter/%.o: ECFLAGS += -mthumb' in ff_mak, 'FFmpeg libavfilter selective Thumb-2 rule missing'
    dav1d_config = ROOT / 'work/engine/build' / abi / 'dav1d/config.h'
    dav1d_flags = dict(re.findall(r'^#define ([A-Z0-9_]+) ([01])$', dav1d_config.read_text(), re.M))
    assert flags['CONFIG_LIBDAV1D_DECODER'] == '1', 'Software AV1 decoder is absent'
    assert any(row['path'].endswith('/libdav1d.a') for row in archive_rows), 'dav1d source archive is not linked'
    assert ' dav1d_open' in symbols and ' ff_libdav1d_decoder' in symbols, 'Linked decoder symbols are absent'
    assert re.search(r'\sff_rtp_demuxer$', symbols, flags=re.M), 'Linked FFmpeg RTP demuxer is absent'
    assert re.search(r'\sff_spdif_muxer$', symbols, flags=re.M), 'Linked FFmpeg SPDIF muxer is absent'
    assert flags.get('CONFIG_SPDIF_MUXER') == '1', 'FFmpeg SPDIF muxer config is disabled'
    rtp_patch['linked_demuxer'] = 'ff_rtp_demuxer'
    spdif_patch['linked_muxer'] = 'ff_spdif_muxer'
    assert dav1d_flags['HAVE_ASM'] == '1', 'dav1d architecture assembly is disabled'
    capability_keys = ['DCA_DECODER', 'AC3_DECODER', 'EAC3_DECODER', 'TRUEHD_DECODER', 'MLP_DECODER',
                       'SPDIF_MUXER',
                       'H264_DECODER', 'HEVC_DECODER', 'VP9_DECODER', 'AV1_DECODER', 'LIBDAV1D_DECODER',
                       'ASS_DECODER', 'SSA_DECODER', 'SUBRIP_DECODER', 'WEBVTT_DECODER', 'PGSSUB_DECODER',
                       'HTTP_PROTOCOL', 'HTTPS_PROTOCOL', 'RTSP_DEMUXER', 'HLS_DEMUXER', 'RTMP_PROTOCOL',
                       'UDP_PROTOCOL', 'FTP_PROTOCOL', 'MMSH_PROTOCOL', 'MMST_PROTOCOL']
    result = {'abi': abi, 'android_compile_target': 21, 'path': str(library), 'bytes': library.stat().st_size,
              'verification_script_sha256': digest(Path(__file__)),
              'sha256': digest(library), 'source_lock_sha256': digest(lock_path),
              'needed': needed, 'jni_exports': sorted(methods), 'file_ops_jni_exports': sorted(file_methods),
              'file_ops_api': {'version': 2, 'api21_unlinkat_import': True, 'version_disassembly_sha256': digest(out / 'file-api-disassembly.txt'), 'generic_syscall_binding': True, 'api30_renameat2_import': False},
              'load_alignments': alignment,
              'ffmpeg_jvm_setter_instances': len(vm_setter), 'ffmpeg_jvm_getter_instances': len(vm_getter),
              'sources': sources, 'link_archives': archive_rows, 'http_origin_patch': http_patch, 'stream_tags_patch': tag_patch,
              'subtitle_cues_patch': cue_patch, 'rtp_input_patch': rtp_patch, 'spdif_passthrough_patch': spdif_patch,
              'embed_sub_overlay_patch': embed_patch, 'gl_fences_patch': gl_patch,
              'bounded_regions': {'jni_method': 'nativeSetRegion', 'private_helpers': region_symbols, 'api21_pread64_import': True},
              'compiled_capability_flags': {key: flags.get('CONFIG_' + key) for key in capability_keys},
              'link_map_sha256': digest(link_map), 'adapter_source_sha256': digest(ROOT / 'app/src/main/cpp/mpvtv_mpv.c'),
              'native_source_sha256s': native_sources,
              'native_build_script_sha256': digest(ROOT / 'scripts/native/build-engine.py'),
              'clock_compatibility': {'scope': 'private final-link static references',
                  'wrapper_is_local': True, 'original_libc_binding': True,
                  'timer_disassembly_sha256': digest(out / 'clock-disassembly.txt')},
              'dav1d_configuration': {key: dav1d_flags.get(key) for key in ['HAVE_ASM', 'ARCH_ARM', 'ARCH_AARCH64', 'HAVE_GETAUXVAL']},
              'compiler_optimizations': {
                  'toolchain_fingerprint': verified_fingerprint,
                  'mpv_have_vector': mpv_cfg.get('HAVE_VECTOR') == '1',
                  'freetype_mmap': ft_uses_mmap,
                  'gc_sections_verified': {
                      'adapter_gc_sections_flag': True,
                      'sample_mpv_text_subsections': text_subsections,
                  },
                  'libass_asm_enabled': libass_asm_enabled,
                  **({'libass_max_rodata_align': libass_max_rodata_align} if libass_max_rodata_align is not None else {}),
                  **({'armv7_softfp_neon': True,
                      'ffmpeg_have_neon_inline': ffmpeg_cfg.get('HAVE_NEON_INLINE') == '1',
                      'ffmpeg_have_intrinsics_neon': ffmpeg_cfg.get('HAVE_INTRINSICS_NEON') == '1',
                      'dav1d_armv7_msac_neon_linked': True,
                      'armv7_selective_thumb2': armv7_thumb_verified} if abi == 'armeabi-v7a' else {}),
              },
              'source_built_crt_objects': crt_rows}
    (out / 'source-build-verification.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps({'abi': abi, 'bytes': result['bytes'], 'sha256': result['sha256'], 'needed': needed,
                      'source_revisions_verified': len(sources), 'jni_methods': len(methods)}, indent=2))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--abi', required=True, choices=['armeabi-v7a', 'arm64-v8a'])
    parser.add_argument('--library', help='Verify a staged shared library without replacing the prefix output')
    parser.add_argument('--link-map')
    parser.add_argument('--output-dir')
    args = parser.parse_args()
    verify(args.abi, args.library, args.link_map, args.output_dir)
