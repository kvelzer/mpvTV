// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.atomic.AtomicReference;

/** Fetch once on a worker. The session owns the returned file until engine teardown. */
public final class RemoteSubtitle {
    private RemoteSubtitle() {}

    // disconnect() can race response parsing or a read. Some HTTP stacks then
    // throw an unchecked exception instead of reporting the cancelled I/O.
    private static IOException transportFailure(Cancellation cancellation, RuntimeException error) {
        if (!cancellation.isCancelled()) throw error;
        InterruptedIOException cancelled = new InterruptedIOException("Subtitle download cancelled");
        cancelled.initCause(error);
        return cancelled;
    }

    public static File download(String address, String extension, File directory,
            Cancellation cancellation, int limit) throws IOException {
        cancellation.check();
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
            throw new IOException("Subtitle cache unavailable");
        String suffix = extension.matches("[a-z0-9]{1,12}") ? "." + extension : ".txt";
        File file = File.createTempFile("remote-", suffix, directory);
        try {
            try (InputStream input = open(address, cancellation, limit);
                    FileOutputStream output = new FileOutputStream(file)) {
                byte[] buffer = new byte[16384];
                int n;
                while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
            }
            cancellation.check();
            if (file.length() == 0) throw new IOException("Empty remote subtitle");
            return file;
        } catch (IOException | RuntimeException error) {
            file.delete();
            throw error;
        }
    }

    static InputStream open(String current, Cancellation cancellation, int limit) throws IOException {
        cancellation.check();
        final AtomicReference<java.net.HttpURLConnection> connRef = new AtomicReference<>();
        final Cancellation.Registration registration = cancellation.onCancel(() -> {
            java.net.HttpURLConnection c = connRef.get();
            if (c != null) try { c.disconnect(); } catch (Exception ignored) { }
        });
        boolean published = false;
        try {
            for (int redirects = 0; redirects < 6; redirects++) {
                cancellation.check();
                java.net.URL url = new java.net.URL(current);
                if (!"http".equalsIgnoreCase(url.getProtocol()) && !"https".equalsIgnoreCase(url.getProtocol()))
                    throw new IOException("Unsupported remote subtitle protocol");
                java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
                connRef.set(conn);
                cancellation.check();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("User-Agent", NetworkRequest.DEFAULT_AGENT);
                int code = conn.getResponseCode();
                cancellation.check();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || loc.isEmpty()) throw new IOException("Subtitle redirect missing location");
                    java.net.URL next = new java.net.URL(url, loc);
                    if (!"http".equalsIgnoreCase(next.getProtocol()) && !"https".equalsIgnoreCase(next.getProtocol()))
                        throw new IOException("Unsupported subtitle redirect scheme");
                    if ("https".equalsIgnoreCase(url.getProtocol()) && !"https".equalsIgnoreCase(next.getProtocol()))
                        throw new IOException("Subtitle redirect downgraded HTTPS");
                    current = next.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    conn.disconnect();
                    throw new IOException("Subtitle HTTP error " + code);
                }
                String contentLen = conn.getHeaderField("Content-Length");
                if (contentLen != null) {
                    try {
                        if (Long.parseLong(contentLen.trim()) > limit) {
                            conn.disconnect();
                            throw new IOException("Remote subtitle exceeds size limit");
                        }
                    } catch (NumberFormatException ignored) { }
                }
                final InputStream raw = conn.getInputStream();
                cancellation.check();
                final java.net.HttpURLConnection active = conn;
                InputStream bounded = new FilterInputStream(raw) {
                    private long read;
                    private boolean closed;
                    @Override public int read() throws IOException {
                        cancellation.check();
                        int b;
                        try { b = super.read(); }
                        catch (RuntimeException error) { throw transportFailure(cancellation, error); }
                        if (b >= 0 && ++read > limit) throw new IOException("Remote subtitle exceeds size limit");
                        return b;
                    }
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        cancellation.check();
                        int n;
                        try { n = super.read(b, off, len); }
                        catch (RuntimeException error) { throw transportFailure(cancellation, error); }
                        if (n > 0) {
                            read += n;
                            if (read > limit) throw new IOException("Remote subtitle exceeds size limit");
                        }
                        return n;
                    }
                    @Override public void close() throws IOException {
                        if (closed) return;
                        closed = true;
                        registration.close();
                        try { super.close(); }
                        catch (RuntimeException error) { throw transportFailure(cancellation, error); }
                        finally { try { active.disconnect(); } catch (Exception ignored) { } }
                    }
                };
                published = true;
                return bounded;
            }
            throw new IOException("Too many subtitle redirects");
        } catch (RuntimeException error) {
            throw transportFailure(cancellation, error);
        } finally {
            if (!published) {
                registration.close();
                java.net.HttpURLConnection c = connRef.get();
                if (c != null) try { c.disconnect(); } catch (Exception ignored) { }
            }
        }
    }
}
