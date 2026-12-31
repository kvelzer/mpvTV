#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
# Copyright (C) 2026 kvelzer and contributors
"""Exercise the actual patched poll loop after scripts/native/fetch-engine.py."""

from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts/native'))
import gl_fences

source = gl_fences.patched(ROOT / '.tools/engine-src/libplacebo').decode()
start = source.index('void gl_poll_callbacks(')
poll = source[start:source.index('\n}', start) + 2]
harness = r"""
#include <assert.h>
#include <stdbool.h>
#include <stdlib.h>
typedef unsigned GLenum;
enum { GL_ALREADY_SIGNALED, GL_CONDITION_SATISFIED, GL_WAIT_FAILED, GL_TIMEOUT_EXPIRED };
struct gl_cb { int sync; void (*callback)(void *); void *priv; };
struct pl_gl { struct { int num; struct gl_cb *elem; } callbacks; bool failed; };
typedef struct pl_gl *pl_gpu;
typedef struct { GLenum (*ClientWaitSync)(int,int,int); void (*DeleteSync)(int); } gl_funcs;
static GLenum result[3];
static int deleted, called;
static GLenum wait_sync(int id, int flags, int timeout) {
    assert(!flags && !timeout);
    return result[id];
}
static void release(int id) { assert(id == deleted); deleted++; }
static const gl_funcs ops = { wait_sync, release };
#define gl_funcs_get(gpu) (&ops)
#define PL_PRIV(gpu) (gpu)
#define PL_ARRAY_REMOVE_AT(q,i) ((q).num--, (q).elem++)
#define gl_check_err(gpu,where) assert((gpu)->failed && deleted == 3)
#define pl_unreachable() abort()
""" + poll + r"""
static void complete(void *priv) {
    pl_gpu gpu = priv;
    called++;
    assert(deleted == called && gpu->callbacks.num == 3 - called);
    gl_poll_callbacks(gpu);
}
int main(void) {
    struct pl_gl gpu = {0};
    struct gl_cb queue[3];
    for (int i = 0; i < 3; i++)
        queue[i] = (struct gl_cb){i, complete, &gpu};
    gpu.callbacks.elem = queue;
    gpu.callbacks.num = 3;
    result[0] = GL_TIMEOUT_EXPIRED;
    gl_poll_callbacks(&gpu);
    assert(!called && !deleted && !gpu.failed && gpu.callbacks.num == 3);
    result[0] = GL_ALREADY_SIGNALED;
    result[1] = GL_CONDITION_SATISFIED;
    result[2] = GL_WAIT_FAILED;
    gl_poll_callbacks(&gpu);
    assert(called == 2 && deleted == 3 && gpu.failed && !gpu.callbacks.num);
}
"""
with tempfile.TemporaryDirectory() as tmp:
    binary = Path(tmp) / 'poll'
    subprocess.run(['cc', '-std=c11', '-Wall', '-Werror', '-x', 'c', '-', '-o', binary],
                   input=harness, text=True, check=True)
    subprocess.run([binary], check=True)
print('OpenGL callback lifetime PASS')

# A fresh checkout has no shader generator bytecode until Meson runs.
with tempfile.TemporaryDirectory() as tmp:
    upstream = Path(tmp) / 'source'
    derived = Path(tmp) / 'derived'
    original = upstream / gl_fences.FILE
    original.parent.mkdir(parents=True)
    original.write_bytes((ROOT / '.tools/engine-src/libplacebo' / gl_fences.FILE).read_bytes())
    gl_fences.prepare(upstream, derived)
    cache = derived / 'tools/__pycache__'
    cache.mkdir(parents=True)
    (cache / 'shader.cpython-312.pyc').write_bytes(b'cache')
    gl_fences.verify(upstream, derived)
    (derived / gl_fences.FILE).write_bytes(original.read_bytes())
    try:
        gl_fences.verify(upstream, derived)
    except ValueError as error:
        assert gl_fences.FILE in str(error)
    else:
        raise AssertionError('Unpatched callback source passed verification')
print('OpenGL source verification PASS')
