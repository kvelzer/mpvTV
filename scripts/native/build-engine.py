#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Build the pinned libmpv/FFmpeg native engine stack for Android API 21+ (ARMv7 & ARM64)."""
import argparse
import hashlib
import json
import os
import platform
import re
import shlex
import shutil
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / '.tools/engine-src'
WORK = ROOT / 'work/engine'
_NDK_ROOT = ROOT / '.tools/ndk/android-ndk-r27c'
if not (_NDK_ROOT / 'toolchains').is_dir() and (ROOT / '.tools/ndk/toolchains').is_dir():
    _NDK_ROOT = ROOT / '.tools/ndk'
NDK = _NDK_ROOT / 'toolchains/llvm/prebuilt/linux-x86_64'
RESOURCE = ROOT / '.tools/native-clang-resource'
RECORDED_ROOT = '/usr/src/mpvtv'

# Measured selective ARMv7 Thumb-2 component set (matched -O2 benchmarks):
# - Thumb-2 (-mthumb) on cold/control-plane/text/shader/demux/filter libraries
#   and dav1d C control code (dav1d NEON .S stays ARM via CONFIG_THUMB=0).
# - Keep ARM (-marm) on hot FFmpeg codecs/DSP (libavcodec, libswresample,
#   libswscale, libavutil), mbedtls (avoids +15% AES-128-GCM slowdown),
#   libass (pure-C blur/rasterizer hot loops), compiler-rt, and bionic-crt.
ARMV7_THUMB_COMPONENTS = frozenset({
    'freetype', 'fribidi', 'harfbuzz', 'libunibreak',
    'libplacebo', 'dav1d', 'mpv', 'libcxx-charconv', 'adapter',
})
ARMV7_FFMPEG_THUMB_SUBDIRS = ('libavformat', 'libavfilter')


def find_tool(*candidates):
    for name in candidates:
        p = Path(name)
        if p.is_absolute():
            if p.is_file() and os.access(p, os.X_OK):
                return str(p)
        else:
            found = shutil.which(name)
            if found:
                return found
    raise RuntimeError(f'Missing required build tool (tried {", ".join(candidates)})')


def resolve_toolchain():
    """Select NDK r27c Clang on x86_64 hosts, or host Clang + NDK sysroot on ARM64 hosts."""
    machine = platform.machine().lower()
    if machine in ('x86_64', 'amd64') and (NDK / 'bin/clang').is_file():
        return {
            'cc_bin': str(NDK / 'bin/clang'),
            'cxx_bin': str(NDK / 'bin/clang++'),
            'host_cc': find_tool('/usr/bin/clang', 'clang', 'gcc', '/usr/bin/cc'),
            'ar': str(NDK / 'bin/llvm-ar'),
            'ranlib': str(NDK / 'bin/llvm-ranlib'),
            'nm': str(NDK / 'bin/llvm-nm'),
            'strip': str(NDK / 'bin/llvm-strip'),
            'lld': str(NDK / 'bin/ld.lld'),
            'use_host_resource_bridge': False,
        }
    return {
        'cc_bin': find_tool('/usr/bin/clang', 'clang'),
        'cxx_bin': find_tool('/usr/bin/clang++', 'clang++'),
        'host_cc': find_tool('/usr/bin/clang', 'clang', 'gcc', '/usr/bin/cc'),
        'ar': find_tool('/usr/bin/llvm-ar-21', 'llvm-ar-21', 'llvm-ar'),
        'ranlib': find_tool('/usr/bin/llvm-ranlib-21', 'llvm-ranlib-21', 'llvm-ranlib'),
        'nm': find_tool('/usr/bin/llvm-nm-21', 'llvm-nm-21', 'llvm-nm'),
        'strip': find_tool('/usr/bin/llvm-strip-21', 'llvm-strip-21', 'llvm-strip'),
        'lld': find_tool('/usr/bin/ld.lld-21', 'ld.lld-21', 'ld.lld'),
        'use_host_resource_bridge': True,
    }


def resolve_meson():
    venv_meson = ROOT / '.tools/native-venv/bin/meson'
    if venv_meson.is_file():
        return str(venv_meson)
    return find_tool('meson')


def normalize_build_metadata(header, *macros):
    """Keep host installation paths in the build system and out of the library."""
    contents = header.read_text()
    for macro in macros:
        pattern = re.compile(r'^(#define ' + macro + r' )(".*")$', re.MULTILINE)
        contents, count = pattern.subn(
            lambda match: match[1] + match[2].replace(str(ROOT), RECORDED_ROOT), contents)
        if count != 1:
            raise RuntimeError(f'Expected one {macro} definition in {header}')
    if header.read_text() != contents:
        header.write_text(contents)


def call(command, cwd, environment, log):
    print(shlex.join(str(x) for x in command), flush=True)
    with log.open('a') as f:
        f.write('\n$ ' + shlex.join(str(x) for x in command) + '\n')
        f.flush()
        subprocess.run(command, cwd=cwd, env=environment, stdout=f, stderr=subprocess.STDOUT, check=True)


def apply_ffmpeg_selective_thumb(config_mak, subdirs):
    """Add GNU Make target-specific -mthumb rules for selected pure-C FFmpeg subdirs."""
    if not subdirs:
        return
    contents = config_mak.read_text()
    rules = [f'{sub}/%.o: ECFLAGS += -mthumb' for sub in subdirs]
    if all(rule in contents for rule in rules):
        return
    block = '# Selective ARMv7 Thumb-2 for pure-C FFmpeg subdirs (hot codecs/DSP stay ARM)\n' + '\n'.join(rules) + '\n'
    marker = 'endif # FFMPEG_CONFIG_MAK'
    if marker in contents:
        contents = contents.replace(marker, block + marker, 1)
    else:
        if not contents.endswith('\n'):
            contents += '\n'
        contents += block
    config_mak.write_text(contents)


def compute_toolchain_fingerprint(cc_text, cxx_text, cross_ini_text, cross_cmake_text,
                                  base_cflags, arch_flags, section_flags, cc_version,
                                  cross_thumb_ini_text='', thumb_components=(), ffmpeg_thumb_subdirs=(),
                                  sources_lock_sha256=''):
    payload = json.dumps({
        'cc': cc_text,
        'cxx': cxx_text,
        'cross_ini': cross_ini_text,
        'cross_thumb_ini': cross_thumb_ini_text,
        'cross_cmake': cross_cmake_text,
        'base_cflags': base_cflags,
        'arch_flags': arch_flags,
        'section_flags': section_flags,
        'thumb_components': sorted(thumb_components),
        'ffmpeg_thumb_subdirs': list(ffmpeg_thumb_subdirs),
        'sources_lock_sha256': sources_lock_sha256,
        'cc_version': cc_version,
    }, sort_keys=True).encode()
    return hashlib.sha256(payload).hexdigest()


def reconcile_toolchain_state(abi, component, fingerprint, builds, prefix, tools, logs):
    """Prevent stale incremental objects from being silently reused after toolchain changes."""
    fp_path = tools / 'toolchain.fingerprint'
    has_prior_outputs = (
        (builds.is_dir() and any(builds.iterdir()))
        or (prefix.is_dir() and any((prefix / 'lib').glob('*.a')) if (prefix / 'lib').is_dir() else False)
    )
    previous = fp_path.read_text().strip() if fp_path.is_file() else None
    if previous == fingerprint:
        return 'unchanged'
    if not has_prior_outputs:
        fp_path.write_text(fingerprint + '\n')
        return 'initialized'
    if component != 'all':
        raise RuntimeError(
            f'[{abi}] Toolchain wrapper or flags changed since existing build outputs were produced; '
            f'refusing partial rebuild (--component {component}). Run a clean full rebuild (--component all).'
        )
    for stale in (builds, prefix, logs):
        if stale.exists():
            shutil.rmtree(stale)
        stale.mkdir(parents=True, exist_ok=True)
    fp_path.write_text(fingerprint + '\n')
    return 'cleaned'


def build_toolchain_spec(abi, prefix=None, tools=None, prepare_bridge=False,
                         tc=None, pkg_config=None, cc_version=None):
    """Build deterministic wrapper texts, flags, and toolchain fingerprint for an ABI."""
    target, cpu = {'armeabi-v7a': ('armv7a-linux-androideabi21', 'armv7'),
                   'arm64-v8a': ('aarch64-linux-android21', 'aarch64')}[abi]
    host = 'arm-linux-androideabi' if cpu == 'armv7' else 'aarch64-linux-android'
    tc = tc if tc is not None else resolve_toolchain()
    pkg_config = pkg_config if pkg_config is not None else find_tool('/usr/bin/pkg-config', 'pkg-config')
    prefix = Path(prefix) if prefix is not None else WORK / 'prefix' / abi
    tools = Path(tools) if tools is not None else WORK / 'tools' / abi
    remap = f'-ffile-prefix-map={ROOT}={RECORDED_ROOT}'
    resource_args = []
    if tc['use_host_resource_bridge']:
        if prepare_bridge:
            RESOURCE.mkdir(exist_ok=True)
            host_resource = Path(subprocess.check_output([tc['cc_bin'], '-print-resource-dir'], text=True).strip())
            if not (RESOURCE / 'include').exists():
                (RESOURCE / 'include').symlink_to(host_resource / 'include', target_is_directory=True)
            runtime_dir = RESOURCE / 'lib/linux'
            runtime_dir.mkdir(parents=True, exist_ok=True)
            for runtime in (NDK / 'lib/clang/18/lib/linux').glob('libclang_rt.builtins-*-android.a'):
                if not (runtime_dir / runtime.name).exists():
                    (runtime_dir / runtime.name).symlink_to(runtime)
        resource_args = ['-resource-dir', str(RESOURCE)]

    arch_flags = ['-mfloat-abi=softfp', '-mfpu=neon'] if cpu == 'armv7' else []
    section_flags = ['-ffunction-sections', '-fdata-sections']
    common = [f'--target={target}', f'--sysroot={NDK / "sysroot"}', *arch_flags, remap,
              *resource_args,
              '--start-no-unused-arguments', '-fuse-ld=lld', '--rtlib=compiler-rt', '--unwindlib=none',
              '--end-no-unused-arguments']
    c = [tc['cc_bin'], *common]
    cpp = [tc['cxx_bin'], *common, '-isystem', str(NDK / 'sysroot/usr/include/c++/v1'), '-nostdlib++']
    cc_text = '#!/usr/bin/env bash\nexec ' + shlex.join(c) + ' "$@"\n'
    cxx_text = '#!/usr/bin/env bash\nexec ' + shlex.join(cpp) + ' "$@"\n'
    base_cflags = ' '.join(['-O2', '-fPIC', *section_flags])
    cross_ini_text = f'''[binaries]
c = {repr(c)}
cpp = {repr(cpp)}
ar = {repr(tc['ar'])}
strip = {repr(tc['strip'])}
pkg-config = {repr(pkg_config)}
[built-in options]
c_args = {repr(['-O2', '-fPIC', *section_flags])}
cpp_args = {repr(['-O2', '-fPIC', *section_flags])}
c_link_args = ['-Wl,-z,max-page-size=16384']
cpp_link_args = ['-Wl,-z,max-page-size=16384']
[host_machine]
system = 'android'
cpu_family = '{"arm" if cpu == "armv7" else "aarch64"}'
cpu = '{cpu}'
endian = 'little'
[properties]
needs_exe_wrapper = true
'''
    cross_cmake_text = f'''set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR {cpu})
set(CMAKE_C_COMPILER "{tools / 'cc'}")
set(CMAKE_CXX_COMPILER "{tools / 'cxx'}")
set(CMAKE_AR "{tc['ar']}")
set(CMAKE_RANLIB "{tc['ranlib']}")
set(CMAKE_C_FLAGS "{base_cflags}")
set(CMAKE_EXE_LINKER_FLAGS "-Wl,-z,max-page-size=16384")
set(CMAKE_SHARED_LINKER_FLAGS "-Wl,-z,max-page-size=16384")
set(CMAKE_FIND_ROOT_PATH "{prefix}" "{NDK / 'sysroot'}")
set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)
set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY ONLY)
set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE ONLY)
'''
    thumb_components = sorted(ARMV7_THUMB_COMPONENTS) if cpu == 'armv7' else []
    ffmpeg_thumb_subdirs = list(ARMV7_FFMPEG_THUMB_SUBDIRS) if cpu == 'armv7' else []
    cross_thumb_ini_text = ''
    if cpu == 'armv7':
        cross_thumb_ini_text = f'''[binaries]
c = {repr(c)}
cpp = {repr(cpp)}
ar = {repr(tc['ar'])}
strip = {repr(tc['strip'])}
pkg-config = {repr(pkg_config)}
[built-in options]
c_args = {repr(['-O2', '-fPIC', *section_flags, '-mthumb'])}
cpp_args = {repr(['-O2', '-fPIC', *section_flags, '-mthumb'])}
c_link_args = ['-Wl,-z,max-page-size=16384']
cpp_link_args = ['-Wl,-z,max-page-size=16384']
[host_machine]
system = 'android'
cpu_family = 'arm'
cpu = 'armv7'
endian = 'little'
[properties]
needs_exe_wrapper = true
'''
    if cc_version is None:
        cc_version = subprocess.check_output([tc['cc_bin'], '--version'], text=True).splitlines()[0].strip()
    sources_lock_sha256 = hashlib.sha256((Path(__file__).with_name('sources.lock.json')).read_bytes()).hexdigest()
    fingerprint = compute_toolchain_fingerprint(
        cc_text, cxx_text, cross_ini_text, cross_cmake_text,
        base_cflags, arch_flags, section_flags, cc_version,
        cross_thumb_ini_text=cross_thumb_ini_text,
        thumb_components=thumb_components,
        ffmpeg_thumb_subdirs=ffmpeg_thumb_subdirs,
        sources_lock_sha256=sources_lock_sha256,
    )
    files = {'cc': cc_text, 'cxx': cxx_text, 'cross.ini': cross_ini_text, 'cross.cmake': cross_cmake_text}
    if cross_thumb_ini_text:
        files['cross-thumb.ini'] = cross_thumb_ini_text
    return {
        'target': target, 'cpu': cpu, 'host': host, 'tc': tc, 'remap': remap,
        'arch_flags': arch_flags, 'section_flags': section_flags, 'base_cflags': base_cflags,
        'thumb_components': thumb_components, 'ffmpeg_thumb_subdirs': ffmpeg_thumb_subdirs,
        'sources_lock_sha256': sources_lock_sha256,
        'c': c, 'cpp': cpp, 'cc_version': cc_version, 'fingerprint': fingerprint,
        'files': files,
    }


def verify_toolchain_files(abi, prefix=None, tools=None, tc=None, pkg_config=None, cc_version=None):
    """Verify on-disk wrapper/cross files and toolchain.fingerprint match current build-engine spec."""
    tools = Path(tools) if tools is not None else WORK / 'tools' / abi
    spec = build_toolchain_spec(abi, prefix=prefix, tools=tools, prepare_bridge=False,
                                tc=tc, pkg_config=pkg_config, cc_version=cc_version)
    actual_texts = {}
    for name, expected_text in spec['files'].items():
        path = tools / name
        if not path.is_file():
            raise ValueError(f'[{abi}] Missing toolchain wrapper file: {path}')
        actual = path.read_text()
        if actual != expected_text:
            raise ValueError(f'[{abi}] Toolchain wrapper file differs from build-engine spec: {name}')
        actual_texts[name] = actual
    fp_path = tools / 'toolchain.fingerprint'
    if not fp_path.is_file():
        raise ValueError(f'[{abi}] Missing toolchain fingerprint: {fp_path}')
    recorded = fp_path.read_text().strip()
    recomputed = compute_toolchain_fingerprint(
        actual_texts['cc'], actual_texts['cxx'], actual_texts['cross.ini'], actual_texts['cross.cmake'],
        spec['base_cflags'], spec['arch_flags'], spec['section_flags'], spec['cc_version'],
        cross_thumb_ini_text=actual_texts.get('cross-thumb.ini', ''),
        thumb_components=spec['thumb_components'],
        ffmpeg_thumb_subdirs=spec['ffmpeg_thumb_subdirs'],
        sources_lock_sha256=spec['sources_lock_sha256'],
    )
    if recorded != recomputed or recorded != spec['fingerprint']:
        raise ValueError(f'[{abi}] Toolchain fingerprint mismatch: recorded={recorded} expected={recomputed}')
    return recorded


def build(abi, component, adapter_output=None):
    meson_bin = resolve_meson()
    jobs = str(max(1, min(os.cpu_count() or 2, 8)))

    prefix = WORK / 'prefix' / abi
    builds = WORK / 'build' / abi
    tools = WORK / 'tools' / abi
    logs = WORK / 'logs' / abi
    for directory in (prefix, builds, tools, logs):
        directory.mkdir(parents=True, exist_ok=True)

    tc_spec = build_toolchain_spec(abi, prefix=prefix, tools=tools, prepare_bridge=True)
    target, cpu, host, tc, remap = tc_spec['target'], tc_spec['cpu'], tc_spec['host'], tc_spec['tc'], tc_spec['remap']
    arch_flags, section_flags, base_cflags = tc_spec['arch_flags'], tc_spec['section_flags'], tc_spec['base_cflags']
    thumb_components, ffmpeg_thumb_subdirs = tc_spec['thumb_components'], tc_spec['ffmpeg_thumb_subdirs']
    c, cpp, fingerprint = tc_spec['c'], tc_spec['cpp'], tc_spec['fingerprint']
    cc_text, cxx_text = tc_spec['files']['cc'], tc_spec['files']['cxx']
    cross_ini_text, cross_cmake_text = tc_spec['files']['cross.ini'], tc_spec['files']['cross.cmake']
    state = reconcile_toolchain_state(abi, component, fingerprint, builds, prefix, tools, logs)
    if state == 'cleaned':
        print(f'[{abi}] toolchain fingerprint changed; cleaned stale build/prefix/logs before full rebuild', flush=True)
    for name, text in [('cc', cc_text), ('cxx', cxx_text)]:
        path = tools / name
        path.write_text(text)
        path.chmod(0o755)
    env = os.environ.copy()
    # Keep shader generator bytecode out of the verified native source tree.
    env.update(PYTHONDONTWRITEBYTECODE='1', CC=str(tools / 'cc'), CXX=str(tools / 'cxx'),
               AR=tc['ar'], RANLIB=tc['ranlib'], NM=tc['nm'], STRIP=tc['strip'],
               CFLAGS=base_cflags, CXXFLAGS=base_cflags,
               LDFLAGS='-Wl,-z,max-page-size=16384',
               PKG_CONFIG_LIBDIR=f'{prefix}/lib/pkgconfig:{prefix}/share/pkgconfig', PKG_CONFIG_PATH='')
    pkgdir = prefix / 'lib/pkgconfig'
    pkgdir.mkdir(parents=True, exist_ok=True)
    (pkgdir / 'zlib.pc').write_text('Name: Android platform zlib\n'
        'Description: Android OS libz from NDK API21 headers/system stubs; not bundled\n'
        'Version: 1.2.8\nLibs: -lz\nCflags:\n')
    cross = tools / 'cross.ini'
    cross.write_text(cross_ini_text)
    cross_thumb = tools / 'cross-thumb.ini'
    if 'cross-thumb.ini' in tc_spec['files']:
        cross_thumb.write_text(tc_spec['files']['cross-thumb.ini'])
    elif cross_thumb.exists():
        cross_thumb.unlink()
    cmake_cross = tools / 'cross.cmake'
    cmake_cross.write_text(cross_cmake_text)
    components = ['compiler-rt', 'bionic-crt', 'mbedtls', 'freetype', 'fribidi', 'harfbuzz', 'libunibreak', 'libass', 'libplacebo', 'libcxx-charconv', 'dav1d', 'ffmpeg', 'mpv', 'adapter']
    selected = components if component == 'all' else component.split(',')
    if any(name not in components for name in selected):
        raise ValueError(f'Unknown component selection: {component}')
    for name in selected:
        log = logs / (name + '.log')
        source = ROOT / '.tools/mpv-spike' if name == 'mpv' else SOURCE / name
        build_dir = builds / name
        if name == 'libplacebo':
            import gl_fences
            derived = WORK / 'derived' / gl_fences.DIRECTORY
            gl_fences.prepare(source, derived)
            source = derived
            build_dir = builds / gl_fences.DIRECTORY
        if name == 'mpv':
            import importlib.util
            spec = importlib.util.spec_from_file_location('subtitle_cues', ROOT / 'scripts/native/subtitle-cues.py')
            module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
            derived = WORK / 'derived' / module.DIRECTORY
            module.prepare(source, derived)
            rtp_spec = importlib.util.spec_from_file_location('rtp_input', ROOT / 'scripts/native/rtp-input.py')
            rtp = importlib.util.module_from_spec(rtp_spec)
            rtp_spec.loader.exec_module(rtp)
            rtp_derived = WORK / 'derived' / rtp.DIRECTORY
            rtp.prepare(derived, rtp_derived)
            spdif_spec = importlib.util.spec_from_file_location('spdif_passthrough', ROOT / 'scripts/native/spdif-passthrough.py')
            spdif = importlib.util.module_from_spec(spdif_spec)
            spdif_spec.loader.exec_module(spdif)
            spdif_derived = WORK / 'derived' / spdif.DIRECTORY
            spdif.prepare(rtp_derived, spdif_derived)
            sub_spec = importlib.util.spec_from_file_location('embed_sub_overlay', ROOT / 'scripts/native/embed-sub-overlay.py')
            sub_overlay = importlib.util.module_from_spec(sub_spec)
            sub_spec.loader.exec_module(sub_overlay)
            source = WORK / 'derived' / sub_overlay.DIRECTORY
            sub_overlay.prepare(spdif_derived, source)
            build_dir = builds / sub_overlay.DIRECTORY
        print(f'[{abi}] {name}: {log}', flush=True)
        if name == 'compiler-rt':
            rt_arch = (' ' + ' '.join(arch_flags)) if arch_flags else ''
            call(['cmake', '-S', source / 'lib/builtins', '-B', build_dir, '-G', 'Ninja',
                  f'-DCMAKE_C_COMPILER={tc["cc_bin"]}', f'-DCMAKE_ASM_COMPILER={tc["cc_bin"]}',
                  f'-DCMAKE_C_COMPILER_TARGET={target}', f'-DCMAKE_ASM_COMPILER_TARGET={target}',
                  f'-DCMAKE_SYSROOT={NDK / "sysroot"}', '-DCMAKE_SYSTEM_NAME=Linux',
                  f'-DCMAKE_SYSTEM_PROCESSOR={"arm" if cpu == "armv7" else "aarch64"}',
                  f'-DCMAKE_AR={tc["ar"]}', f'-DCMAKE_RANLIB={tc["ranlib"]}',
                  f'-DCMAKE_C_FLAGS=-O2 -fPIC{rt_arch} {shlex.quote(remap)}',
                  f'-DCMAKE_ASM_FLAGS=-fPIC{rt_arch} {shlex.quote(remap)}',
                  '-DLLVM_RUNTIMES_BUILD=ON', '-DANDROID=TRUE', '-DCOMPILER_RT_DEFAULT_TARGET_ONLY=ON',
                  '-DCOMPILER_RT_OS_DIR=linux', '-DCOMPILER_RT_INCLUDE_TESTS=OFF',
                  '-DCOMPILER_RT_BUILTINS_ENABLE_PIC=ON'], ROOT, env, log)
            call(['cmake', '--build', build_dir, '--parallel', jobs], ROOT, env, log)
            archive_name = f'libclang_rt.builtins-{"arm" if cpu == "armv7" else "aarch64"}-android.a'
            shutil.copy2(build_dir / 'lib/linux' / archive_name, prefix / 'lib' / archive_name)
        elif name == 'bionic-crt':
            build_dir.mkdir(exist_ok=True)
            crt_dir = prefix / 'lib/crt'
            crt_dir.mkdir(exist_ok=True)
            for filename in ['crtbegin_so.c', 'crtbrand.S', 'crtend_so.S']:
                obj = build_dir / (filename + '.o')
                call([*c, '-O2', '-fPIC', '-fno-addrsig', '-I' + str(source),
                      '-DPLATFORM_SDK_VERSION=21', '-c', source / filename, '-o', obj], ROOT, env, log)
            call([tc['lld'], '-r', build_dir / 'crtbegin_so.c.o', build_dir / 'crtbrand.S.o',
                  '-o', crt_dir / 'crtbegin_so.o'], ROOT, env, log)
            shutil.copy2(build_dir / 'crtend_so.S.o', crt_dir / 'crtend_so.o')
        elif name == 'mbedtls':
            call(['cmake', '-S', source, '-B', build_dir, '-G', 'Ninja',
                  f'-DCMAKE_TOOLCHAIN_FILE={cmake_cross}', f'-DCMAKE_INSTALL_PREFIX={prefix}',
                  '-DENABLE_PROGRAMS=OFF', '-DENABLE_TESTING=OFF', '-DUSE_SHARED_MBEDTLS_LIBRARY=OFF',
                  '-DUSE_STATIC_MBEDTLS_LIBRARY=ON', '-DCMAKE_POSITION_INDEPENDENT_CODE=ON'], ROOT, env, log)
            call(['cmake', '--build', build_dir, '--parallel', jobs], ROOT, env, log)
            call(['cmake', '--install', build_dir], ROOT, env, log)
        elif name == 'ffmpeg':
            import importlib.util
            spec = importlib.util.spec_from_file_location('http_origin', ROOT / 'scripts/native/http-origin.py')
            origin = importlib.util.module_from_spec(spec); spec.loader.exec_module(origin)
            derived = WORK / 'derived/ffmpeg'
            origin.prepare(source, derived)
            source = derived
            source_link = build_dir / 'src'
            if source_link.is_symlink() and source_link.resolve() != source.resolve():
                source_link.unlink()
                for relative in ['libavformat/http.o', 'libavformat/aviobuf.o']:
                    (build_dir / relative).unlink(missing_ok=True)
            build_dir.mkdir(exist_ok=True)
            call([source / 'configure', f'--prefix={prefix}', '--target-os=android', f'--arch={"arm" if cpu == "armv7" else "aarch64"}',
                  '--enable-cross-compile', f'--cc={tools / "cc"}', f'--cxx={tools / "cxx"}',
                  f'--host-cc={tc["host_cc"]}',
                  f'--ar={tc["ar"]}', f'--ranlib={tc["ranlib"]}', f'--nm={tc["nm"]}', f'--strip={tc["strip"]}',
                  '--pkg-config=pkg-config', '--pkg-config-flags=--static', '--enable-static', '--disable-shared',
                  '--enable-pic', '--disable-autodetect', '--enable-version3', '--enable-mbedtls', '--enable-jni', '--enable-mediacodec',
                  '--enable-zlib', '--enable-libdav1d', '--disable-programs', '--disable-doc', '--disable-avdevice', '--disable-postproc',
                  '--disable-encoders', '--enable-encoder=png,mjpeg', '--disable-muxers', '--enable-muxer=image2,spdif',
                  '--disable-debug', f'--extra-cflags={base_cflags}',
                  '--extra-ldflags=-Wl,-z,max-page-size=16384', '--extra-libs=-lm'], build_dir, env, log)
            normalize_build_metadata(build_dir / 'config.h', 'FFMPEG_CONFIGURATION')
            if ffmpeg_thumb_subdirs:
                apply_ffmpeg_selective_thumb(build_dir / 'ffbuild/config.mak', ffmpeg_thumb_subdirs)
            call(['make', f'-j{jobs}'], build_dir, env, log)
            call(['make', 'install'], build_dir, env, log)
        elif name == 'libunibreak':
            # Run autoreconf in an isolated derived copy so .tools/engine-src/libunibreak stays pristine.
            derived_ub = WORK / 'derived/libunibreak'
            ub_commit = subprocess.check_output(['git', '-C', str(source), 'rev-parse', 'HEAD'], text=True).strip()
            marker = derived_ub / '.source-commit'
            if derived_ub.exists() and (not marker.is_file() or marker.read_text().strip() != ub_commit):
                shutil.rmtree(derived_ub)
            if not derived_ub.exists():
                shutil.copytree(source, derived_ub, symlinks=True)
                marker.write_text(ub_commit + '\n')
            if not (derived_ub / 'configure').exists():
                call(['autoreconf', '-fi'], derived_ub, env, log)
            build_dir.mkdir(exist_ok=True)
            ub_env = env.copy()
            if name in thumb_components:
                ub_env['CFLAGS'] = f'{base_cflags} -mthumb'
            call([derived_ub / 'configure', f'--host={host}', f'--prefix={prefix}', '--enable-static', '--disable-shared'], build_dir, ub_env, log)
            call(['make', f'-j{jobs}'], build_dir, ub_env, log)
            call(['make', 'install'], build_dir, ub_env, log)
        elif name == 'libcxx-charconv':
            build_dir.mkdir(exist_ok=True)
            objects = []
            cc_thumb = ['-mthumb'] if name in thumb_components else []
            for path in ['charconv.cpp', 'ryu/d2fixed.cpp', 'ryu/d2s.cpp', 'ryu/f2s.cpp']:
                object_file = build_dir / (path.replace('/', '_') + '.o')
                call([*cpp, '-std=c++20', '-O2', '-fPIC', *section_flags, *cc_thumb, '-fno-exceptions', '-fno-rtti',
                      '-D_LIBCPP_BUILDING_LIBRARY', '-include', ROOT / 'scripts/native/charconv-compat.h',
                      '-I' + str(source), '-c', source / path,
                      '-o', object_file], ROOT, env, log)
                objects.append(object_file)
            call([tc['ar'], 'rcs', prefix / 'lib/libmpvtv_charconv.a', *objects], ROOT, env, log)
        elif name == 'adapter':
            source_file = ROOT / 'app/src/main/cpp/mpvtv_mpv.c'
            link_flags = shlex.split(subprocess.check_output(
                ['pkg-config', '--static', '--libs', 'mpv'], env=env, text=True))
            link_flags = [flag for flag in link_flags if flag != '-latomic']
            output = Path(adapter_output).resolve() if adapter_output else prefix / 'lib/libmpvtv.so'
            output.parent.mkdir(parents=True, exist_ok=True)
            link_map = output.with_suffix('.link.map') if adapter_output else logs / 'adapter-link.map'
            archive_name = f'libclang_rt.builtins-{"arm" if cpu == "armv7" else "aarch64"}-android.a'
            runtime_archive = prefix / 'lib' / archive_name
            crt_dir = prefix / 'lib/crt'
            for required in [runtime_archive, crt_dir / 'crtbegin_so.o', crt_dir / 'crtend_so.o']:
                if not required.exists():
                    raise RuntimeError(f'Build compiler-rt,bionic-crt before adapter: {required}')
            adapter_thumb = ['-mthumb'] if name in thumb_components else []
            call([*c, '-O2', '-fPIC', *section_flags, *adapter_thumb, '-shared', '-nostartfiles', '-nodefaultlibs',
                  '-Wl,-z,max-page-size=16384', '-Wl,--gc-sections',
                  '-Wl,--wrap=clock_gettime',
                  '-Wl,--no-undefined', '-Wl,--exclude-libs,ALL', '-I' + str(prefix / 'include'),
                  '-Wl,-Map,' + str(link_map),
                  crt_dir / 'crtbegin_so.o', source_file, ROOT / 'app/src/main/cpp/mpvtv_clock.c',
                  ROOT / 'app/src/main/cpp/mpvtv_files.c',
                  ROOT / 'app/src/main/cpp/mpvtv_region.c',
                  '-Wl,--start-group', *link_flags,
                  '-lmpvtv_charconv', runtime_archive, '-Wl,--end-group', '-llog', '-ldl', '-lc',
                  crt_dir / 'crtend_so.o', '-o', output], ROOT, env, log)
        else:
            options = {
                'dav1d': ['-Denable_asm=true', '-Denable_tools=false', '-Denable_examples=false',
                          '-Denable_tests=false', '-Denable_docs=false'],
                'freetype': ['-Dharfbuzz=disabled', '-Dbrotli=disabled', '-Dbzip2=disabled', '-Dpng=disabled',
                             '-Dzlib=internal', '-Dmmap=enabled', '-Dtests=disabled'],
                'fribidi': ['-Ddocs=false', '-Dbin=false', '-Dtests=false'],
                'harfbuzz': ['-Dglib=disabled', '-Dgobject=disabled', '-Dcairo=disabled', '-Dchafa=disabled',
                             '-Dicu=disabled', '-Dfreetype=disabled', '-Dtests=disabled', '-Dutilities=disabled',
                             '-Ddocs=disabled', '-Dintrospection=disabled', '-Dwith_libstdcxx=false'],
                'libass': ['-Dfontconfig=disabled', '-Ddirectwrite=disabled', '-Dcoretext=disabled',
                           '-Drequire-system-font-provider=false', '-Dlibunibreak=enabled',
                           f'-Dasm={"enabled" if abi == "arm64-v8a" else "disabled"}'],
                'libplacebo': ['-Dvulkan=disabled', '-Dopengl=enabled', '-Dgl-proc-addr=enabled',
                              '-Dglslang=disabled', '-Dshaderc=disabled', '-Dlcms=disabled', '-Dlibdovi=disabled',
                              '-Ddovi=enabled', '-Dunwind=disabled', '-Dxxhash=disabled', '-Ddemos=false', '-Dtests=false',
                              '-Dcpp_eh=none', '-Dcpp_rtti=false'],
                'mpv': ['-Dlibmpv=true', '-Dcplayer=false', '-Dbuild-date=false',
                        '-Dlua=disabled', '-Djavascript=disabled', '-Dvulkan=disabled', '-Dgl=enabled',
                        '-Degl-android=enabled', '-Dandroid-media-ndk=disabled', '-Diconv=disabled',
                        '-Dmanpage-build=disabled', '-Dlibavdevice=disabled', '-Dx11=disabled',
                        '-Dwayland=disabled', '-Dopensles=enabled', '-Dvector=enabled', '-Dzlib=enabled'],
            }[name]
            selected_cross = cross_thumb if name in thumb_components else cross
            setup = [meson_bin, 'setup', build_dir, source, f'--cross-file={selected_cross}',
                     f'--prefix={prefix}', '--libdir=lib', '--buildtype=release', '-Ddefault_library=static',
                     '-Dauto_features=disabled', *options]
            if (build_dir / 'meson-private/coredata.dat').exists():
                setup.insert(2, '--reconfigure')
            call(setup, ROOT, env, log)
            if name == 'mpv':
                normalize_build_metadata(build_dir / 'config.h', 'CONFIGURATION', 'MPV_CONFDIR')
            call([meson_bin, 'compile', '-C', build_dir, '-j', jobs], ROOT, env, log)
            call([meson_bin, 'install', '-C', build_dir], ROOT, env, log)


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--abi', choices=['armeabi-v7a', 'arm64-v8a'], required=True)
    parser.add_argument('--component', default='all')
    parser.add_argument('--adapter-output', help='Stage the final JNI shared library at this path without replacing the prefix library')
    args = parser.parse_args()
    build(args.abi, args.component, args.adapter_output)
