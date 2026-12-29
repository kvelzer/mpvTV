// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

/** Deterministic collision naming policy for copied or moved files. */
public final class CopyNames {
    private CopyNames() { }
    public static String numbered(String name, int number) {
        if(name==null || number<1)throw new IllegalArgumentException("A name and positive number are required");
        int dot=name.lastIndexOf('.');String suffix="("+number+")";
        return dot<0?name+suffix:name.substring(0,dot)+suffix+name.substring(dot);
    }
}
