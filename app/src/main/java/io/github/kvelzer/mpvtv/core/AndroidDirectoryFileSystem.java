// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** API21 observations only. This adapter cannot rename, delete or edit metadata. */
public final class AndroidDirectoryFileSystem implements DirectoryRenamePlan.FileSystem {
    static void requireAbsent(String path) throws IOException {
        try {
            Os.lstat(path);
        } catch (ErrnoException failure) {
            if (failure.errno == OsConstants.ENOENT) return;
            throw new IOException("Cannot establish proposed container absence", failure);
        }
        throw new IOException("Proposed container name is occupied");
    }

    @Override public void checkCaseTargetAbsent(String path) throws IOException { requireAbsent(path); }

    @Override public DirectoryRenamePlan.Node lstat(String absolutePath) throws IOException {
        try {
            StructStat stat=Os.lstat(absolutePath);
            DirectoryRenamePlan.Kind kind=OsConstants.S_ISDIR(stat.st_mode)?DirectoryRenamePlan.Kind.DIRECTORY
                :OsConstants.S_ISREG(stat.st_mode)?DirectoryRenamePlan.Kind.FILE
                :OsConstants.S_ISLNK(stat.st_mode)?DirectoryRenamePlan.Kind.LINK:DirectoryRenamePlan.Kind.OTHER;
            // Do not follow a leaf link even for access observations.
            boolean ordinary=kind==DirectoryRenamePlan.Kind.FILE || kind==DirectoryRenamePlan.Kind.DIRECTORY;
            File file=new File(absolutePath);
            return new DirectoryRenamePlan.Node(kind,stat.st_dev,stat.st_ino,stat.st_size,stat.st_mtime,
                stat.st_nlink,stat.st_mode,ordinary && file.canRead(),ordinary && file.canWrite(),ordinary && file.canExecute());
        } catch (ErrnoException failure) { throw new IOException("Cannot inspect filesystem object",failure); }
    }
    @Override public String canonical(String absolutePath) throws IOException { return new File(absolutePath).getCanonicalPath(); }
    @Override public List<String> children(String absoluteDirectory) throws IOException {
        String[] names=new File(absoluteDirectory).list();
        if (names==null) throw new IOException("Cannot list filesystem directory");
        return Arrays.asList(names);
    }
}
