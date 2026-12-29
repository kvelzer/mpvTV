// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Low-level primitive only: callers must prepare durable recovery before mutation. */
public final class NativeFileOps {
    private static final int BRIDGE_VERSION;
    static {
        int version;
        try {System.loadLibrary("mpvtv");version=nativeApiVersion();if(version!=1&&version!=2)version=0;}
        catch(UnsatisfiedLinkError unavailable){version=0;}
        BRIDGE_VERSION=version;
    }
    private NativeFileOps() {}
    /** Symbol availability does not establish syscall, filesystem or seccomp support. */
    public static boolean bridgeAvailable(){return BRIDGE_VERSION!=0;}
    public static int bridgeVersion(){return BRIDGE_VERSION;}
    /** API1 remains usable for Rename and never authorizes Delete. */
    public static boolean unlinkAvailable(){return BRIDGE_VERSION==2;}
    public static final class UnlinkResult {
        /** True for either verified or unresolved physical success; NEVER replay on unresolved success. */
        public final boolean removed,identityVerified;
        public final int errno;
        public final long parentDevice,parentInode,sourceDevice,sourceInode,sourceSize,sourceMtime,remainingLinks;
        private UnlinkResult(long[] values) {
            if(values==null||values.length!=9||values[0]<0||values[0]>2||values[1]<0||values[1]>Integer.MAX_VALUE||values[8]<-1)throw new IllegalStateException("Invalid native unlink result");
            removed=values[0]!=0;identityVerified=values[0]==1;errno=(int)values[1];
            parentDevice=values[2];parentInode=values[3];sourceDevice=values[4];sourceInode=values[5];sourceSize=values[6];sourceMtime=values[7];remainingLinks=values[8];
            if(identityVerified&&(errno!=0||remainingLinks!=0))throw new IllegalStateException("Inconsistent verified unlink result");
        }
    }
    /**
     * Remove one confirmed single-link regular file through a retained no-follow parent/file FD.
     * Linux has no atomic compare-and-unlink; substitutions after the final check can mutate
     * another object. Such unverified results retain the caller's durable conflict/fence.
     * Verified success is not power-loss durability or a complete physical alias proof.
     */
    public static UnlinkResult unlinkFile(String parent,String name,long parentDevice,long parentInode,
            long sourceDevice,long sourceInode,long sourceSize,long sourceMtime) {
        if(!unlinkAvailable())throw new UnsupportedOperationException("Checked native unlink unavailable");
        if(parent==null||!parent.startsWith("/"))throw new IllegalArgumentException("Absolute parent required");
        leaf(name);if(parentDevice<0||parentInode<=0||sourceDevice<0||sourceInode<=0||sourceSize<0)throw new IllegalArgumentException("Confirmed file and parent identity required");
        return new UnlinkResult(nativeUnlinkFile(utf8(parent),utf8(name),parentDevice,parentInode,sourceDevice,sourceInode,sourceSize,sourceMtime));
    }
    public static final class Result {
        public final boolean renamed,identityVerified;
        public final int errno;
        public final long parentDevice,parentInode,sourceDevice,sourceInode,targetDevice,targetInode;
        private Result(long[] values) {
            if(values==null || values.length!=8 || values[0]<0 || values[0]>2)throw new IllegalStateException("Invalid native file-operation result");
            renamed=values[0]!=0;identityVerified=values[0]==1;errno=(int)values[1];
            parentDevice=values[2];parentInode=values[3];sourceDevice=values[4];sourceInode=values[5];targetDevice=values[6];targetInode=values[7];
        }
    }
    /**
     * Rename sibling directories without replacing any existing destination.
     * A verified parent FD anchors the operation. Source substitution after the
     * final identity check and power-loss durability require separate handling.
     * A renamed but unverified result MUST remain pending in the caller's journal.
     */
    public static Result renameDirectory(String parent,String source,String target,
            long parentDevice,long parentInode,long sourceDevice,long sourceInode) {
        if(!bridgeAvailable())throw new UnsupportedOperationException("Native file operations unavailable");
        if(parent==null || !parent.startsWith("/"))throw new IllegalArgumentException("Absolute parent required");
        leaf(source);leaf(target);if(source.equals(target))throw new IllegalArgumentException("Different destination required");
        return new Result(nativeRenameDirectory(utf8(parent),utf8(source),utf8(target),parentDevice,parentInode,sourceDevice,sourceInode));
    }
    private static void leaf(String value) {
        if(value==null || value.isEmpty() || value.equals(".") || value.equals("..") || value.indexOf('/')>=0 || value.indexOf('\\')>=0)
            throw new IllegalArgumentException("Plain leaf name required");
    }
    private static byte[] utf8(String value) {
        if(value.indexOf('\0')>=0)throw new IllegalArgumentException("NUL in path");
        try {
            ByteBuffer bytes=StandardCharsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value));
            byte[] encoded=new byte[bytes.remaining()];bytes.get(encoded);return encoded;
        }catch(CharacterCodingException invalid){throw new IllegalArgumentException("Invalid Unicode path",invalid);}
    }
    private static native long[] nativeUnlinkFile(byte[] parent,byte[] name,long parentDevice,long parentInode,
        long sourceDevice,long sourceInode,long sourceSize,long sourceMtime);
    private static native int nativeApiVersion();
    private static native long[] nativeRenameDirectory(byte[] parent,byte[] source,byte[] target,
        long parentDevice,long parentInode,long sourceDevice,long sourceInode);
}
