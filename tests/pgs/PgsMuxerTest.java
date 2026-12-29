// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors
package io.github.kvelzer.mpvtv.core;
import java.io.*;
import java.nio.file.*;
import java.util.Arrays;

/** Packet framing, limits, interruption, and real host demux/decoder qualification. */
public final class PgsMuxerTest {
    private static int checks;
    private static void rejected(byte[] input, File output, long limit, String expected) throws Exception {
        try { PgsSubtitleMuxer.convert(new ByteArrayInputStream(input), output, limit); throw new AssertionError("Accepted " + expected); }
        catch (IOException error) { if (!error.getMessage().contains(expected)) throw error; checks++; }
    }
    public static void main(String[] args) throws Exception {
        byte[] bytes = Files.readAllBytes(Paths.get(args[0]));File output = new File(args[1]);
        PgsSubtitleMuxer.convert(new ByteArrayInputStream(bytes), output, 200L*1024*1024);
        if (!output.isFile() || output.length() == 0) throw new AssertionError("No converted file");checks++;
        rejected(new byte[0], new File(args[1]+".empty"), 10000, "empty");
        rejected(Arrays.copyOf(bytes, 8), new File(args[1]+".header"), 10000, "Truncated");
        rejected(Arrays.copyOf(bytes, bytes.length-1), new File(args[1]+".tail"), 10000, "Truncated");
        byte[] invalid=bytes.clone();invalid[0]='X';rejected(invalid,new File(args[1]+".magic"),10000,"Invalid PGS");
        rejected(bytes,new File(args[1]+".limit"),bytes.length-1,"limit");
        rejected(Arrays.copyOf(bytes, bytes.length-13), new File(args[1]+".no-end"), 10000, "Incomplete");
        byte[] unordered=bytes.clone();
        int offset=0;
        while(offset<unordered.length){
            int length=((unordered[offset+11]&255)<<8)|(unordered[offset+12]&255);
            if(offset>0&&(unordered[offset+10]&255)==0x16){Arrays.fill(unordered,offset+2,offset+6,(byte)0);break;}
            offset+=13+length;
        }
        rejected(unordered,new File(args[1]+".unordered"),10000,"not ordered");
        InputStream zeroReads=new ByteArrayInputStream(bytes){@Override public synchronized int read(byte[] b,int off,int len){return 0;}};
        File zeroOutput=new File(args[1]+".zero-read");PgsSubtitleMuxer.convert(zeroReads,zeroOutput,10000);
        if(!Arrays.equals(Files.readAllBytes(output.toPath()),Files.readAllBytes(zeroOutput.toPath())))throw new AssertionError("Zero-read stream changes mux output");checks++;
        Thread.currentThread().interrupt();
        try { rejected(bytes,new File(args[1]+".cancel"),10000,"cancelled"); }
        finally { Thread.interrupted(); }
        System.out.println("PGS mux contract: "+checks+" checks passed");
    }
}
