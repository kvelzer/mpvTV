// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.OperationCanceledException;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

public final class SubtitleRepository {
    public static final int TEXT_LIMIT = 20 * 1024 * 1024;
    private final Context context;
    private final Cancellation cancellation;
    public SubtitleRepository(Context context) { this(context, new Cancellation()); }
    public SubtitleRepository(Context context, Cancellation cancellation) {
        this.context = context.getApplicationContext();
        if (cancellation == null) throw new NullPointerException("cancellation");
        this.cancellation = cancellation;
    }

    public static final class Track {
        public final Uri uri;
        public final String name, format, charset;
        public final List<SubtitleCue> cues;
        public final boolean engineRequired, plainComposition;
        Track(Uri uri, String name, String format, String charset, List<SubtitleCue> cues, boolean engineRequired,
                boolean plainComposition) {
            this.uri = uri; this.name = name; this.format = format; this.charset = charset;
            this.cues = cues; this.engineRequired = engineRequired;
            this.plainComposition = plainComposition;
        }
    }

    /** Open under session ownership: cancellation interrupts both provider open and an acquired read. */
    public InputStream open(Uri uri) throws IOException {
        String scheme = uri.getScheme();
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
            return RemoteSubtitle.open(uri.toString(), cancellation, TEXT_LIMIT);
        }
        final CancellationSignal signal = new CancellationSignal();
        final AtomicReference<ParcelFileDescriptor> descriptor = new AtomicReference<>();
        final AtomicReference<InputStream> input = new AtomicReference<>();
        final Cancellation.Registration registration = cancellation.onCancel(() -> {
            signal.cancel();
            InputStream stream = input.get();
            if (stream != null) closeQuietly(stream);
            else closeQuietly(descriptor.get());
        });
        boolean published = false;
        try {
            cancellation.check();
            ParcelFileDescriptor opened = openDescriptor(uri, signal);
            if (opened == null) throw new IOException("Subtitle source unavailable");
            descriptor.set(opened);
            InputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(opened);
            input.set(stream);
            cancellation.check();
            InputStream result = new FilterInputStream(stream) {
                private boolean closed;
                @Override public void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    registration.close();
                    try { super.close(); }
                    finally { closeQuietly(descriptor.get()); }
                }
            };
            published = true;
            return result;
        } catch (OperationCanceledException cancelled) {
            throw new InterruptedIOException("Subtitle loading cancelled");
        } catch (SecurityException denied) {
            throw new IOException("Subtitle source access denied", denied);
        } finally {
            if (!published) {
                registration.close();
                closeQuietly(input.get());
                closeQuietly(descriptor.get());
            }
        }
    }
    private ParcelFileDescriptor openDescriptor(Uri uri, CancellationSignal signal) throws IOException {
        // ContentResolver's typed compatibility route drops the signal for document providers.
        if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
            ContentProviderClient client = context.getContentResolver().acquireContentProviderClient(uri);
            if (client == null) throw new IOException("Subtitle source unavailable");
            try {
                return client.openFile(uri, "r", signal);
            } catch (RemoteException unavailable) {
                throw new IOException("Subtitle source unavailable", unavailable);
            } finally {
                client.release();
            }
        }
        return context.getContentResolver().openFileDescriptor(uri, "r", signal);
    }
    private static void closeQuietly(AutoCloseable resource) {
        if (resource != null) try { resource.close(); } catch (Exception ignored) { }
    }

    public List<Uri> discover(MediaItem media, File extraFolder) throws IOException {
        LinkedHashMap<String, Uri> found = new LinkedHashMap<>();
        String stem = stem(media.name);
        if (media.file != null) collect(media.file.getParentFile(), stem, found);
        if (extraFolder != null) collect(extraFolder, stem, found);
        if (media.parent.startsWith("content:")) {
            Uri parent = Uri.parse(media.parent);
            if (DocumentsContract.isDocumentUri(context, parent)) {
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(parent, DocumentsContract.getDocumentId(parent));
                try (Cursor c = context.getContentResolver().query(children, new String[]{
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                    if (c != null) while (c.moveToNext()) {
                        String name = c.getString(1);
                        if (matches(stem, name)) {
                            Uri uri = DocumentsContract.buildDocumentUriUsingTree(parent, c.getString(0));
                            found.put(uri.toString(), uri);
                        }
                    }
                } catch (SecurityException e) { throw new IOException("Subtitle folder access denied", e); }
            }
        }
        return new ArrayList<>(found.values());
    }

    /** Pairs only proven same-directory index/data files; never combines separate folder inventories. */
    public Map<Uri,Uri> vobSubPairs(MediaItem media,File extraFolder) throws IOException {
        LinkedHashMap<Uri,Uri> pairs=new LinkedHashMap<>();
        boolean verified=media.file!=null;
        if(!verified && media.parent.startsWith("content:")) {
            try {
                Uri parent=Uri.parse(media.parent);
                if(parent.getAuthority().equals(media.uri.getAuthority()) && DocumentsContract.isDocumentUri(context,parent) && DocumentsContract.isDocumentUri(context,media.uri)) {
                    Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(parent,DocumentsContract.getDocumentId(parent));
                    String id=DocumentsContract.getDocumentId(media.uri);
                    try(Cursor c=context.getContentResolver().query(children,new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID},null,null,null)) {
                        if(c!=null)while(c.moveToNext())if(id.equals(c.getString(0)))verified=true;
                    }
                }
            }catch(RuntimeException unavailable){/* Unknown membership leaves automatic pairing empty. */}
        }
        if(verified)findVobSubPairs(discover(media,null),pairs);
        if(extraFolder!=null) {
            LinkedHashMap<String,Uri> extra=new LinkedHashMap<>();collect(extraFolder,stem(media.name),extra);
            findVobSubPairs(new ArrayList<>(extra.values()),pairs);
        }
        return pairs;
    }
    private void findVobSubPairs(List<Uri> candidates,Map<Uri,Uri> pairs) {
        LinkedHashMap<String,List<Uri>> indices=new LinkedHashMap<>(),data=new LinkedHashMap<>();
        for(Uri uri:candidates) {
            String name=displayName(uri),ext=extension(name);
            if(!ext.equals("idx")&&!ext.equals("sub"))continue;
            Map<String,List<Uri>> group=ext.equals("idx")?indices:data;String base=stem(name).toLowerCase(Locale.US);
            List<Uri> members=group.get(base);if(members==null){members=new ArrayList<>();group.put(base,members);}members.add(uri);
        }
        for(Map.Entry<String,List<Uri>> entry:indices.entrySet()) {
            List<Uri> companions=data.get(entry.getKey());
            if(entry.getValue().size()!=1 || companions==null || companions.size()!=1)continue;
            Uri index=entry.getValue().get(0),binary=companions.get(0);
            try {
                byte[] header=head(index,256),prefix=head(binary,3);
                String text=new String(header,java.nio.charset.StandardCharsets.UTF_8).replace("\ufeff","").trim().toLowerCase(Locale.US);
                if(text.startsWith("# vobsub index file") && prefix.length==3 && prefix[0]==0 && prefix[1]==0 && prefix[2]==1) {
                    pairs.put(index,binary);pairs.put(binary,index);
                }
            }catch(IOException|RuntimeException unavailable){/* A refused/unclassified companion remains an explicit picker case. */}
        }
    }
    private byte[] head(Uri uri,int limit)throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(InputStream input=open(uri)) {
            if(input==null)throw new IOException("Subtitle source unavailable");
            byte[] buffer=new byte[limit];
            while(bytes.size()<limit) {
                if(Thread.currentThread().isInterrupted())throw new IOException("Subtitle loading cancelled");
                int count=input.read(buffer,0,limit-bytes.size());if(count<0)break;
                if(count==0){int value=input.read();if(value<0)break;bytes.write(value);}else bytes.write(buffer,0,count);
            }
        }
        return bytes.toByteArray();
    }
    private static void collect(File directory, String stem, LinkedHashMap<String, Uri> found) {
        File[] files = directory == null ? null : directory.listFiles();
        if (files == null) return;
        // Keep directory traversal order when registering sidecars for playback.
        for (File file : files) if (file.isFile() && matches(stem, file.getName())) {
            Uri uri = Uri.fromFile(file); found.put(uri.toString(), uri);
        }
    }

    public static boolean matches(String mediaStem, String subtitleName) {
        if (subtitleName == null || !isSubtitle(subtitleName)) return false;
        String value = stem(subtitleName).toLowerCase(Locale.US), base = mediaStem.toLowerCase(Locale.US);
        return value.equals(base) || value.startsWith(base + ".");
    }
    public static boolean isSubtitle(String name) {
        return "|srt|vtt|ass|ssa|sub|idx|sup|smi|sami|mpl|txt|psb|pjs|".contains("|" + extension(name) + "|")
                && !extension(name).isEmpty();
    }
    private static String stem(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return name == null ? "" : dot > 0 ? name.substring(0, dot) : name;
    }
    public static String extension(String name) {
        int dot = name == null ? -1 : name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.US);
    }

    public Track read(Uri uri, String requestedCharset) throws IOException {
        return read(uri, requestedCharset, 25.0);
    }
    public Track read(Uri uri, String requestedCharset, double videoFps) throws IOException {
        return read(uri, requestedCharset, videoFps, new Cancellation());
    }
    public Track read(Uri uri, String requestedCharset, double videoFps, Cancellation cancellation) throws IOException {
        return readPrepared(uri, uri, requestedCharset, videoFps, cancellation);
    }
    public Track readPrepared(Uri uri, Uri inputUri, String requestedCharset, double videoFps,
            Cancellation cancellation) throws IOException {
        String name = displayName(uri), format = extension(name);
        if (format.equals("ass") || format.equals("ssa") || format.equals("idx") || format.equals("sup")
                || format.equals("smi") || format.equals("sami") || format.equals("pjs")) {
            return new Track(uri, name, format, requestedCharset, Collections.<SubtitleCue>emptyList(), true, false);
        }
        byte[] bytes;
        try (InputStream input = open(inputUri)) {
            if (input == null) throw new IOException("Subtitle source unavailable");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                cancellation.check();
                if (format.equals("sub") && output.size() == 0 && count >= 3
                        && buffer[0] == 0 && buffer[1] == 0 && buffer[2] == 1)
                    return new Track(uri, name, "vobsub", null, Collections.<SubtitleCue>emptyList(), true, false);
                if (output.size() + count > TEXT_LIMIT) throw new IOException("Subtitle exceeds 20 MiB text limit");
                output.write(buffer, 0, count);
            }
            bytes = output.toByteArray();
        } catch (SecurityException e) { throw new IOException("Subtitle source access denied", e); }
        if (format.equals("sub") && bytes.length >= 4 && bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 1) {
            return new Track(uri, name, "vobsub", null, Collections.<SubtitleCue>emptyList(), true, false);
        }
        Decoded decoded = decode(bytes, requestedCharset);
        List<SubtitleCue> cues = SubtitleParser.parseForPlayback(decoded.text, format, videoFps);
        return new Track(uri, name, format, decoded.charset, cues, false,
                SubtitleParser.canComposePlainText(decoded.text, format, cues));
    }

    public String displayName(Uri uri) {
        if ("file".equals(uri.getScheme())) return new File(uri.getPath()).getName();
        try (Cursor c = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (RuntimeException ignored) { }
        String name = uri.getLastPathSegment();
        return name == null ? "subtitle" : name;
    }

    public static final class Decoded {
        public final String text, charset;
        Decoded(String text, String charset) { this.text = text; this.charset = charset; }
    }
    private static final String[][] CHARSETS = {
        {"Auto detect", ""},
        {"UTF-8", "UTF-8"},
        {"UTF-16LE", "UTF-16LE"},
        {"UTF-16BE", "UTF-16BE"},
        {"UTF-32LE", "UTF-32LE"},
        {"UTF-32BE", "UTF-32BE"},
        {"Western European (Windows-1252)", "windows-1252"},
        {"Western European (ISO-8859-1)", "ISO-8859-1"},
        {"Western European (ISO-8859-15)", "ISO-8859-15"},
        {"Central European (Windows-1250)", "windows-1250"},
        {"Central European (ISO-8859-2)", "ISO-8859-2"},
        {"Cyrillic (Windows-1251)", "windows-1251"},
        {"Cyrillic (KOI8-R)", "KOI8-R"},
        {"Cyrillic (KOI8-U)", "KOI8-U"},
        {"Cyrillic (ISO-8859-5)", "ISO-8859-5"},
        {"Cyrillic (IBM866)", "IBM866"},
        {"Greek (Windows-1253)", "windows-1253"},
        {"Greek (ISO-8859-7)", "ISO-8859-7"},
        {"Turkish (Windows-1254)", "windows-1254"},
        {"Turkish (ISO-8859-9)", "ISO-8859-9"},
        {"Hebrew (Windows-1255)", "windows-1255"},
        {"Hebrew (ISO-8859-8)", "ISO-8859-8"},
        {"Arabic (Windows-1256)", "windows-1256"},
        {"Arabic (ISO-8859-6)", "ISO-8859-6"},
        {"Baltic (Windows-1257)", "windows-1257"},
        {"Baltic (ISO-8859-4)", "ISO-8859-4"},
        {"Baltic (ISO-8859-13)", "ISO-8859-13"},
        {"Vietnamese (Windows-1258)", "windows-1258"},
        {"Thai (TIS-620 / Windows-874)", "windows-874"},
        {"Nordic (ISO-8859-10)", "ISO-8859-10"},
        {"Celtic (ISO-8859-14)", "ISO-8859-14"},
        {"South-Eastern European (ISO-8859-16)", "ISO-8859-16"},
        {"Chinese Simplified (GB18030)", "GB18030"},
        {"Chinese Simplified (GBK)", "GBK"},
        {"Chinese Simplified (GB2312)", "GB2312"},
        {"Chinese Traditional (Big5)", "Big5"},
        {"Chinese Traditional (Big5-HKSCS)", "Big5-HKSCS"},
        {"Japanese (Shift_JIS)", "Shift_JIS"},
        {"Japanese (EUC-JP)", "EUC-JP"},
        {"Japanese (ISO-2022-JP)", "ISO-2022-JP"},
        {"Korean (EUC-KR)", "EUC-KR"},
        {"Korean (Windows-949)", "x-windows-949"},
        {"Mac Roman", "MacRoman"},
        {"US-ASCII", "US-ASCII"}
    };
    public static String[][] availableCharsets() {
        List<String[]> supported = new ArrayList<>();
        for (String[] entry : CHARSETS) {
            if (entry[1].isEmpty() || Charset.isSupported(entry[1])) supported.add(entry);
        }
        return supported.toArray(new String[0][]);
    }
    /** BOM wins; otherwise strict UTF-8, bounded legacy charset heuristics, then windows-1252. */
    public static Decoded decode(byte[] bytes, String requestedCharset) throws IOException {
        int skip = 0;
        String charset = requestedCharset;
        // Check UTF-32LE before its UTF-16LE prefix. BOM always takes precedence
        // over a stale user selection, including on malformed input.
        if (bytes.length >= 4 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 254
                && bytes[2] == 0 && bytes[3] == 0) {
            charset = "UTF-32LE"; skip = 4;
        } else if (bytes.length >= 4 && bytes[0] == 0 && bytes[1] == 0
                && (bytes[2] & 255) == 254 && (bytes[3] & 255) == 255) {
            charset = "UTF-32BE"; skip = 4;
        } else if (bytes.length >= 3 && (bytes[0] & 255) == 239 && (bytes[1] & 255) == 187 && (bytes[2] & 255) == 191) {
            charset = "UTF-8"; skip = 3;
        } else if (bytes.length >= 2 && (bytes[0] & 255) == 255 && (bytes[1] & 255) == 254) {
            charset = "UTF-16LE"; skip = 2;
        } else if (bytes.length >= 2 && (bytes[0] & 255) == 254 && (bytes[1] & 255) == 255) {
            charset = "UTF-16BE"; skip = 2;
        }
        boolean automatic = charset == null || charset.trim().isEmpty();
        if (automatic) {
            charset = "UTF-8";
            // Common UTF-16 subtitle exports occasionally omit a BOM. Require a
            // strong alternating-NUL signal so arbitrary legacy text is untouched.
            if (bytes.length >= 8) {
                int evenNul = 0, oddNul = 0, pairs = Math.min(64, bytes.length / 2);
                for (int i = 0; i < pairs; i++) {
                    if (bytes[i * 2] == 0) evenNul++;
                    if (bytes[i * 2 + 1] == 0) oddNul++;
                }
                if (evenNul >= pairs * 3 / 4 && oddNul == 0) charset = "UTF-16BE";
                else if (oddNul >= pairs * 3 / 4 && evenNul == 0) charset = "UTF-16LE";
            }
        }
        try {
            String text = Charset.forName(charset).newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, skip, bytes.length - skip)).toString();
            return new Decoded(text, charset);
        } catch (CharacterCodingException e) {
            if (automatic) return detectLegacyCharset(bytes);
            throw new IOException("Subtitle does not match selected encoding", e);
        } catch (IllegalArgumentException e) { throw new IOException("Unsupported subtitle encoding", e); }
    }
    private static Decoded detectLegacyCharset(byte[] bytes) {
        int sampleLen = Math.min(bytes.length, 32768);
        // 1. ISO-2022-JP escape sequence check
        for (int i = 0; i + 2 < sampleLen; i++) {
            if (bytes[i] == 0x1B && bytes[i + 1] == '$' && (bytes[i + 2] == 'B' || bytes[i + 2] == '@')) {
                if (Charset.isSupported("ISO-2022-JP")) {
                    try {
                        String t = strictDecode(bytes, "ISO-2022-JP");
                        if (t != null) return new Decoded(t, "ISO-2022-JP");
                    } catch (Exception ignored) { }
                }
                break;
            }
        }
        // 2. Multibyte CJK strict decode + script scoring (only if >= 2 non-ASCII bytes)
        int nonAscii = 0;
        for (int i = 0; i < sampleLen; i++) if ((bytes[i] & 0x80) != 0) nonAscii++;
        if (nonAscii >= 4) {
            String bestCjk = null;
            int bestScore = 0;
            String bestText = null;
            for (String candidate : new String[]{"Shift_JIS", "EUC-KR", "GB18030", "Big5"}) {
                if (!Charset.isSupported(candidate)) continue;
                String decoded = strictDecode(bytes, candidate);
                if (decoded == null) continue;
                int score = scoreCjk(decoded, candidate);
                if (score > bestScore) {
                    bestScore = score;
                    bestCjk = candidate;
                    bestText = decoded;
                }
            }
            if (bestCjk != null && bestScore >= 6) return new Decoded(bestText, bestCjk);
        }
        // 3. Single-byte script frequency heuristics (Cyrillic / Arabic / Hebrew)
        if (nonAscii >= 4) {
            int cyrillicHits = 0, arabicHits = 0, hebrewHits = 0, highCount = 0;
            for (int i = 0; i < sampleLen; i++) {
                int b = bytes[i] & 0xFF;
                if (b < 0x80) continue;
                highCount++;
                if (b >= 0xC0) cyrillicHits++;
                if (b == 0xC7 || b == 0xE4 || b == 0xED || b == 0xE1 || b == 0xE3 || b == 0xE6 || b == 0xD1) arabicHits++;
                if (b >= 0xE0 && b <= 0xFA) hebrewHits++;
            }
            if (highCount >= 6) {
                // Distinguish Cyrillic (many 0xE0..0xFF lowercase letters incl. spaces between Cyrillic words)
                int cyrVowels = 0;
                int latinAccents = 0;
                for (int i = 0; i < sampleLen; i++) {
                    int b = bytes[i] & 0xFF;
                    if (b == 0xE0 || b == 0xE5 || b == 0xE8 || b == 0xEE || b == 0xF3 || b == 0xFF) cyrVowels++;
                    if (b == 0xE9 || b == 0xE8 || b == 0xE0 || b == 0xF1 || b == 0xFC || b == 0xF6 || b == 0xE4) latinAccents++;
                }
                // Count consecutive high-byte runs (>= 3 high bytes in a row strongly indicates non-Latin script)
                int longRuns = 0, run = 0;
                for (int i = 0; i < sampleLen; i++) {
                    if ((bytes[i] & 0x80) != 0) { run++; if (run == 3) longRuns++; }
                    else run = 0;
                }
                if (longRuns >= 2) {
                    if (hebrewHits * 10 >= highCount * 9 && Charset.isSupported("windows-1255")) {
                        // In windows-1255, Hebrew letters are strictly 0xE0..0xFA (zero 0xC0..0xDF)
                        int upperCyr = 0;
                        for (int i = 0; i < sampleLen; i++) {
                            int b = bytes[i] & 0xFF;
                            if (b >= 0xC0 && b <= 0xDF) upperCyr++;
                        }
                        if (upperCyr == 0 && cyrVowels * 2 < highCount) {
                            return new Decoded(new String(bytes, Charset.forName("windows-1255")), "windows-1255");
                        }
                    }
                    if (cyrillicHits * 10 >= highCount * 8 && cyrVowels >= 2 && Charset.isSupported("windows-1251")) {
                        return new Decoded(new String(bytes, Charset.forName("windows-1251")), "windows-1251");
                    }
                    if (arabicHits * 10 >= highCount * 4 && Charset.isSupported("windows-1256")) {
                        return new Decoded(new String(bytes, Charset.forName("windows-1256")), "windows-1256");
                    }
                }
            }
        }
        return new Decoded(new String(bytes, Charset.forName("windows-1252")), "windows-1252");
    }
    private static String strictDecode(byte[] bytes, String charset) {
        try {
            return Charset.forName(charset).newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException | IllegalArgumentException e) {
            return null;
        }
    }
    private static int scoreCjk(String text, String charset) {
        int kana = 0, hangul = 0, han = 0, bad = 0;
        int limit = Math.min(text.length(), 8192);
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c < 0x80) continue;
            if ((c >= 0x3040 && c <= 0x30FF)) kana++;
            else if (c >= 0xAC00 && c <= 0xD7A3) hangul++;
            else if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3000 && c <= 0x303F) || (c >= 0xFF00 && c <= 0xFFEF)) han++;
            else if (c == '\uFFFD' || Character.isISOControl(c)) bad++;
        }
        if (bad > 0) return 0;
        if ("Shift_JIS".equals(charset)) return kana * 4 + han * 2;
        if ("EUC-KR".equals(charset)) return hangul * 4 + han;
        if ("GB18030".equals(charset)) return han * 3 - kana - hangul;
        if ("Big5".equals(charset)) return han * 3 - kana - hangul;
        return 0;
    }
}
