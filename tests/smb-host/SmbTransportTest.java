// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

import io.github.kvelzer.mpvtv.core.NetworkShareStore;
import io.github.kvelzer.mpvtv.core.Smb2Client;
import io.github.kvelzer.mpvtv.player.SmbStreamProxy;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Repeatable host regression suite exercising production Smb2Client and SmbStreamProxy
 * against a synthetic loopback SMB2/3 server (zero real shares, zero external deps).
 */
public final class SmbTransportTest {
  private static int passed = 0;

  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError("FAIL: " + msg);
    passed++;
  }

  /** Virtual file served by FakeSmb2Server with deterministic content or explicit byte array. */
  static final class VirtualFile {
    final long length;
    final byte[] literal;
    final int seed;

    VirtualFile(long length, int seed) {
      this.length = length;
      this.literal = null;
      this.seed = seed;
    }

    VirtualFile(byte[] literal) {
      this.length = literal.length;
      this.literal = literal;
      this.seed = 0;
    }

    byte byteAt(long offset) {
      if (literal != null) return literal[(int) offset];
      return (byte) (((offset * 31L) + seed) % 251);
    }
  }

  /** Fault-injectable synthetic SMB2/3 server for loopback host testing. */
  static final class FakeSmb2Server implements AutoCloseable {
    final ServerSocket server;
    final int dialect;
    final int maxReadSize;
    final boolean requireSigning;
    final String expectedUser;
    final String expectedPass;
    final String expectedDomain;
    final Map<String, VirtualFile> files = new ConcurrentHashMap<>();
    final CopyOnWriteArrayList<Socket> sockets = new CopyOnWriteArrayList<>();

    final AtomicInteger tcpAccepts = new AtomicInteger();
    final AtomicInteger authSetups = new AtomicInteger();
    final AtomicInteger treeConnects = new AtomicInteger();
    final AtomicInteger creates = new AtomicInteger();
    final AtomicInteger reads = new AtomicInteger();
    final AtomicInteger closes = new AtomicInteger();
    final AtomicInteger signedVerified = new AtomicInteger();
    final AtomicReference<String> signatureError = new AtomicReference<>();

    // Fault injection knobs
    volatile int readDelayOnceMs = 0;
    volatile int readDelayAllMs = 0;
    volatile int pendingCountOnce = 0;
    volatile int createPendingOnce = 0;
    volatile int padBytesOnce = 0;
    volatile int trailingPadOnce = 0;
    volatile int corruptReadModeOnce = 0; // 1=claimedLen>pkt, 2=dataOffset<80, 3=intOverflowLen, 4=zeroDataLen, 5=oversizedDataLen>reqLen
    volatile int corruptCreateModeOnce = 0; // 1=truncatedSuccessCreate, 2=wrongMsgIdCreate, 3=wrongCmdCreate
    volatile int corruptCloseModeOnce = 0; // 1=headerOnlySuccessClose
    volatile int closeDelayOnceMs = 0;
    volatile int truncateReadAfterOnce = 0; // >0: return EOF after returning this many reads on handle
    volatile int createErrorOnce = 0;
    volatile int createDelayOnceMs = 0;
    volatile int dropMidStreamAfterReads = 0;
    volatile boolean closed;

    FakeSmb2Server(int dialect, int maxReadSize, boolean requireSigning,
                   String expectedUser, String expectedPass, String expectedDomain) throws IOException {
      this.dialect = dialect;
      this.maxReadSize = maxReadSize;
      this.requireSigning = requireSigning;
      this.expectedUser = expectedUser == null ? "" : expectedUser;
      this.expectedPass = expectedPass == null ? "" : expectedPass;
      this.expectedDomain = expectedDomain == null ? "" : expectedDomain;
      this.server = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
      Thread t = new Thread(this::acceptLoop, "test-smb2-accept");
      t.setDaemon(true);
      t.start();
    }

    int port() { return server.getLocalPort(); }

    void putFile(String name, VirtualFile file) { files.put(name, file); }

    void killAllSockets() {
      for (Socket s : sockets) {
        try { s.close(); } catch (IOException ignored) { }
      }
    }

    private void acceptLoop() {
      while (!closed) {
        try {
          Socket s = server.accept();
          s.setTcpNoDelay(true);
          tcpAccepts.incrementAndGet();
          sockets.add(s);
          Thread w = new Thread(() -> serveConn(s), "test-smb2-conn");
          w.setDaemon(true);
          w.start();
        } catch (IOException ignored) {
          if (closed) break;
        }
      }
    }

    private void serveConn(Socket s) {
      long sessId = 0x2000L + tcpAccepts.get();
      int nextTreeId = 100;
      int nextHandle = 1;
      Map<Long, String> handleToPath = new ConcurrentHashMap<>();
      byte[] serverChallenge = new byte[] {0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, (byte) 0x88};
      byte[] signingKey = null;
      long lastMsgId = -1L;
      int connReads = 0;

      try {
        DataInputStream in = new DataInputStream(s.getInputStream());
        OutputStream out = s.getOutputStream();
        while (!closed && !s.isClosed()) {
          int b0;
          try { b0 = in.readUnsignedByte(); } catch (EOFException eof) { break; }
          int b1 = in.readUnsignedByte(), b2 = in.readUnsignedByte(), b3 = in.readUnsignedByte();
          if (b0 != 0) break;
          int len = (b1 << 16) | (b2 << 8) | b3;
          byte[] req = new byte[len];
          in.readFully(req);

          int cmd = le16(req, 12);
          int flags = le32(req, 16);
          long msgId = le64(req, 24);
          int treeId = le32(req, 36);

          if (msgId <= lastMsgId) {
            signatureError.compareAndSet(null, "Non-monotonic messageId: " + msgId + " <= " + lastMsgId);
          }
          lastMsgId = msgId;

          // Verify SMB2/3 request signature whenever signing is active.
          if (requireSigning && signingKey != null && cmd != 0x0000 && cmd != 0x0001) {
            if ((flags & 0x00000008) == 0) {
              signatureError.compareAndSet(null, "Missing SMB2_FLAGS_SIGNED on cmd=" + cmd);
            } else {
              byte[] gotSig = Arrays.copyOfRange(req, 48, 64);
              byte[] copy = Arrays.copyOf(req, req.length);
              Arrays.fill(copy, 48, 64, (byte) 0);
              byte[] expectSig = computeSig(dialect, signingKey, copy);
              if (!Arrays.equals(gotSig, expectSig)) {
                signatureError.compareAndSet(null, "Invalid signature on cmd=" + cmd + " msgId=" + msgId);
              } else {
                signedVerified.incrementAndGet();
              }
            }
          }

          if (cmd == 0x0000) { // NEGOTIATE
            byte[] body = new byte[65];
            put16(body, 0, 65);
            put16(body, 2, requireSigning ? 0x0003 : 0x0001);
            put16(body, 4, dialect);
            put32(body, 32, maxReadSize);
            put32(body, 36, maxReadSize);
            put32(body, 40, maxReadSize);
            sendResp(out, cmd, 0, 32, 1, msgId, 0, 0, body);
          } else if (cmd == 0x0001) { // SESSION_SETUP
            authSetups.incrementAndGet();
            int secOff = le16(req, 64 + 12);
            int secLen = le16(req, 64 + 14);
            byte[] secBlob = Arrays.copyOfRange(req, secOff, Math.min(req.length, secOff + secLen));
            byte[] ntlm = findNtlm(secBlob);
            if (!requireSigning && expectedUser.isEmpty()) {
              byte[] body = new byte[9];
              put16(body, 0, 9);
              put16(body, 2, 0x0001); // guest
              sendResp(out, cmd, 0, 32, 1, msgId, 0, sessId, body);
            } else if (ntlm != null && le32(ntlm, 8) == 1) {
              // NTLM Type 2 challenge with MsvAvTimestamp
              byte[] av = new byte[16];
              put16(av, 0, 7); put16(av, 2, 8); put64(av, 4, 133000000000000000L);
              put16(av, 12, 0); put16(av, 14, 0); // EOL
              byte[] type2 = new byte[56 + av.length];
              System.arraycopy("NTLMSSP\0".getBytes(StandardCharsets.ISO_8859_1), 0, type2, 0, 8);
              put32(type2, 8, 2);
              put32(type2, 20, 0x00880215);
              System.arraycopy(serverChallenge, 0, type2, 24, 8);
              put16(type2, 40, av.length); put16(type2, 42, av.length); put32(type2, 44, 56);
              System.arraycopy(av, 0, type2, 56, av.length);

              byte[] body = new byte[8 + type2.length];
              put16(body, 0, 9);
              put16(body, 2, 0);
              put16(body, 4, 64 + 8);
              put16(body, 6, type2.length);
              System.arraycopy(type2, 0, body, 8, type2.length);
              sendResp(out, cmd, 0xC0000016, 32, 1, msgId, 0, sessId, body);
            } else if (ntlm != null && le32(ntlm, 8) == 3) {
              int ntLen = le16(ntlm, 20), ntOff = le32(ntlm, 24);
              int domLen = le16(ntlm, 28), domOff = le32(ntlm, 32);
              int usrLen = le16(ntlm, 36), usrOff = le32(ntlm, 40);
              String gotUser = new String(ntlm, usrOff, usrLen, StandardCharsets.UTF_16LE);
              String gotDom = new String(ntlm, domOff, domLen, StandardCharsets.UTF_16LE);
              if (!expectedUser.equals(gotUser) || !expectedDomain.equals(gotDom) || ntLen < 16) {
                byte[] err = new byte[9]; put16(err, 0, 9);
                sendResp(out, cmd, 0xC000006D, 1, 1, msgId, 0, sessId, err);
                continue;
              }
              byte[] ntProof = Arrays.copyOfRange(ntlm, ntOff, ntOff + 16);
              byte[] blob = Arrays.copyOfRange(ntlm, ntOff + 16, ntOff + ntLen);
              byte[] ntHash = Smb2Client.md4(expectedPass.getBytes(StandardCharsets.UTF_16LE));
              byte[] respKeyNt = hmacMd5(ntHash,
                  (expectedUser.toUpperCase(java.util.Locale.US) + expectedDomain).getBytes(StandardCharsets.UTF_16LE));
              byte[] cb = new byte[8 + blob.length];
              System.arraycopy(serverChallenge, 0, cb, 0, 8);
              System.arraycopy(blob, 0, cb, 8, blob.length);
              byte[] expectProof = hmacMd5(respKeyNt, cb);
              if (!Arrays.equals(ntProof, expectProof)) {
                byte[] err = new byte[9]; put16(err, 0, 9);
                sendResp(out, cmd, 0xC000006D, 1, 1, msgId, 0, sessId, err);
                continue;
              }
              byte[] sessionBaseKey = hmacMd5(respKeyNt, ntProof);
              signingKey = deriveKey(dialect, sessionBaseKey);
              byte[] body = new byte[9];
              put16(body, 0, 9);
              put16(body, 2, 0); // authenticated user
              sendResp(out, cmd, 0, 32, 1, msgId, 0, sessId, body);
            } else {
              byte[] err = new byte[9]; put16(err, 0, 9);
              sendResp(out, cmd, 0xC000006D, 1, 1, msgId, 0, sessId, err);
            }
          } else if (cmd == 0x0002) { // LOGOFF
            byte[] body = new byte[4]; put16(body, 0, 4);
            sendResp(out, cmd, 0, 1, 1, msgId, 0, sessId, body);
            break;
          } else if (cmd == 0x0003) { // TREE_CONNECT
            treeConnects.incrementAndGet();
            byte[] body = new byte[16];
            put16(body, 0, 16);
            body[2] = 1;
            sendResp(out, cmd, 0, 32, 1, msgId, nextTreeId++, sessId, body);
          } else if (cmd == 0x0004) { // TREE_DISCONNECT
            byte[] body = new byte[4]; put16(body, 0, 4);
            sendResp(out, cmd, 0, 1, 1, msgId, treeId, sessId, body);
          } else if (cmd == 0x0005) { // CREATE
            creates.incrementAndGet();
            int cDelay = createDelayOnceMs;
            if (cDelay > 0) {
              createDelayOnceMs = 0;
              Thread.sleep(cDelay);
            }
            int cPend = createPendingOnce;
            if (cPend > 0) {
              createPendingOnce = 0;
              byte[] pBody = new byte[9]; put16(pBody, 0, 9);
              for (int p = 0; p < cPend; p++) {
                sendResp(out, cmd, 0x00000103, 0, 0x00000003, msgId, treeId, sessId, pBody);
              }
            }
            int cCorrupt = corruptCreateModeOnce;
            if (cCorrupt != 0) {
              corruptCreateModeOnce = 0;
              if (cCorrupt == 1) {
                // Truncated successful CREATE (8 bytes instead of 89)
                byte[] shortBody = new byte[8];
                put16(shortBody, 0, 89);
                sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, shortBody);
              } else if (cCorrupt == 2) {
                byte[] body = new byte[89];
                put16(body, 0, 89);
                sendResp(out, cmd, 0, 32, 1, msgId + 99, treeId, sessId, body);
              } else if (cCorrupt == 3) {
                byte[] body = new byte[89];
                put16(body, 0, 89);
                sendResp(out, 0x0006, 0, 32, 1, msgId, treeId, sessId, body);
              }
              continue;
            }
            int injectErr = createErrorOnce;
            if (injectErr != 0) {
              createErrorOnce = 0;
              byte[] err = new byte[9]; put16(err, 0, 9);
              sendResp(out, cmd, injectErr, 32, 1, msgId, treeId, sessId, err);
              continue;
            }
            int nameOff = le16(req, 64 + 44);
            int nameLen = le16(req, 64 + 46);
            String path = nameLen > 0 ? new String(req, nameOff, nameLen, StandardCharsets.UTF_16LE) : "";
            VirtualFile vf = files.get(path);
            if (vf == null) {
              byte[] err = new byte[9]; put16(err, 0, 9);
              sendResp(out, cmd, 0xC0000034, 32, 1, msgId, treeId, sessId, err); // OBJECT_NAME_NOT_FOUND
              continue;
            }
            long hid = nextHandle++;
            handleToPath.put(hid, path);
            byte[] body = new byte[89];
            put16(body, 0, 89);
            put64(body, 48, vf.length);
            put64(body, 64, hid);
            put64(body, 72, 0xCAFE0000L);
            sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, body);
          } else if (cmd == 0x0006) { // CLOSE
            closes.incrementAndGet();
            int clDelay = closeDelayOnceMs;
            if (clDelay > 0) {
              closeDelayOnceMs = 0;
              Thread.sleep(clDelay);
            }
            long hid = le64(req, 64 + 8);
            handleToPath.remove(hid);
            int clCorrupt = corruptCloseModeOnce;
            if (clCorrupt == 1) {
              corruptCloseModeOnce = 0;
              // Header-only successful CLOSE (0-byte body)
              sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, new byte[0]);
              continue;
            }
            byte[] body = new byte[60];
            put16(body, 0, 60);
            sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, body);
          } else if (cmd == 0x0008) { // READ
            reads.incrementAndGet();
            connReads++;
            int dropAfter = dropMidStreamAfterReads;
            if (dropAfter > 0 && connReads > dropAfter) {
              s.close();
              break;
            }
            int truncAfter = truncateReadAfterOnce;
            if (truncAfter > 0 && connReads > truncAfter) {
              truncateReadAfterOnce = 0;
              byte[] err = new byte[9]; put16(err, 0, 9);
              sendResp(out, cmd, 0xC0000011, 32, 1, msgId, treeId, sessId, err);
              continue;
            }
            int dOnce = readDelayOnceMs;
            if (dOnce > 0) {
              readDelayOnceMs = 0;
              Thread.sleep(dOnce);
            } else if (readDelayAllMs > 0) {
              Thread.sleep(readDelayAllMs);
            }
            int pending = pendingCountOnce;
            if (pending > 0) {
              pendingCountOnce = 0;
              byte[] pBody = new byte[9]; put16(pBody, 0, 9);
              for (int p = 0; p < pending; p++) {
                sendResp(out, cmd, 0x00000103, 0, 0x00000003, msgId, treeId, sessId, pBody);
              }
            }
            int reqLen = le32(req, 64 + 4);
            long offset = le64(req, 64 + 8);
            long hid = le64(req, 64 + 16);
            String path = handleToPath.get(hid);
            VirtualFile vf = path != null ? files.get(path) : null;
            if (vf == null) {
              byte[] err = new byte[9]; put16(err, 0, 9);
              sendResp(out, cmd, 0xC0000008, 32, 1, msgId, treeId, sessId, err);
              continue;
            }
            int corrupt = corruptReadModeOnce;
            if (corrupt != 0) {
              corruptReadModeOnce = 0;
              byte[] body = new byte[16 + 16];
              put16(body, 0, 17);
              if (corrupt == 1) {
                body[2] = (byte) 80;
                put32(body, 4, 200); // claims 200 bytes inside 96-byte packet!
              } else if (corrupt == 2) {
                body[2] = (byte) 64; // invalid dataOffset < 80
                put32(body, 4, 16);
              } else if (corrupt == 3) {
                body[2] = (byte) 80;
                put32(body, 4, Integer.MAX_VALUE); // 32-bit overflow trap
              } else if (corrupt == 4) {
                body[2] = (byte) 80;
                put32(body, 4, 0); // zero length with STATUS_SUCCESS
              } else if (corrupt == 5) {
                // Valid-framed response returning MORE bytes (200) than requested reqLen (100)
                byte[] big = new byte[16 + 200];
                put16(big, 0, 17);
                big[2] = (byte) 80;
                put32(big, 4, 200);
                sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, big);
                continue;
              }
              sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, body);
              continue;
            }
            if (offset >= vf.length) {
              byte[] err = new byte[9]; put16(err, 0, 9);
              sendResp(out, cmd, 0xC0000011, 32, 1, msgId, treeId, sessId, err);
              continue;
            }
            int n = (int) Math.min(Math.min(reqLen, maxReadSize), vf.length - offset);
            int pad = padBytesOnce; padBytesOnce = 0;
            int trail = trailingPadOnce; trailingPadOnce = 0;
            byte[] body = new byte[16 + pad + n + trail];
            put16(body, 0, 17);
            body[2] = (byte) (80 + pad);
            put32(body, 4, n);
            for (int i = 0; i < pad; i++) body[16 + i] = (byte) 0xAA;
            for (int i = 0; i < n; i++) body[16 + pad + i] = vf.byteAt(offset + i);
            for (int i = 0; i < trail; i++) body[16 + pad + n + i] = (byte) 0xBB;
            sendResp(out, cmd, 0, 32, 1, msgId, treeId, sessId, body);
          } else {
            byte[] err = new byte[9]; put16(err, 0, 9);
            sendResp(out, cmd, 0xC0000002, 1, 1, msgId, treeId, sessId, err);
          }
        }
      } catch (Exception ignored) {
      } finally {
        sockets.remove(s);
        try { s.close(); } catch (IOException ignored) { }
      }
    }

    private static void sendResp(OutputStream out, int cmd, int status, int credits, int flags,
                                 long msgId, int treeId, long sessId, byte[] body) throws IOException {
      int total = 64 + body.length;
      byte[] pkt = new byte[4 + total];
      pkt[0] = 0;
      pkt[1] = (byte) ((total >>> 16) & 0xFF);
      pkt[2] = (byte) ((total >>> 8) & 0xFF);
      pkt[3] = (byte) (total & 0xFF);
      pkt[4] = (byte) 0xFE; pkt[5] = 'S'; pkt[6] = 'M'; pkt[7] = 'B';
      put16(pkt, 4 + 4, 64);
      put32(pkt, 4 + 8, status);
      put16(pkt, 4 + 12, cmd);
      put16(pkt, 4 + 14, credits);
      put32(pkt, 4 + 16, flags);
      put64(pkt, 4 + 24, msgId);
      put32(pkt, 4 + 36, treeId);
      put64(pkt, 4 + 40, sessId);
      System.arraycopy(body, 0, pkt, 4 + 64, body.length);
      out.write(pkt);
      out.flush();
    }

    @Override public void close() {
      closed = true;
      try { server.close(); } catch (IOException ignored) { }
      killAllSockets();
    }
  }

  private static byte[] findNtlm(byte[] buf) {
    byte[] sig = "NTLMSSP\0".getBytes(StandardCharsets.ISO_8859_1);
    for (int i = 0; i <= buf.length - sig.length; i++) {
      boolean ok = true;
      for (int j = 0; j < sig.length; j++) if (buf[i + j] != sig[j]) { ok = false; break; }
      if (ok) return Arrays.copyOfRange(buf, i, buf.length);
    }
    return null;
  }

  private static byte[] hmacMd5(byte[] key, byte[] data) throws Exception {
    Mac m = Mac.getInstance("HmacMD5");
    m.init(new SecretKeySpec(key, "HmacMD5"));
    return m.doFinal(data);
  }

  private static byte[] hmacSha256(byte[] key, byte[] data) throws Exception {
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(key, "HmacSHA256"));
    return m.doFinal(data);
  }

  private static byte[] deriveKey(int dialect, byte[] sessionKey) throws Exception {
    if (dialect < 0x0300) return Arrays.copyOf(sessionKey, 16);
    byte[] label = "SMB2AESCMAC\0".getBytes(StandardCharsets.ISO_8859_1);
    byte[] ctx = "SmbSign\0".getBytes(StandardCharsets.ISO_8859_1);
    ByteBuffer input = ByteBuffer.allocate(4 + label.length + 1 + ctx.length + 4).order(ByteOrder.BIG_ENDIAN);
    input.putInt(1).put(label).put((byte) 0).put(ctx).putInt(128);
    return Arrays.copyOf(hmacSha256(sessionKey, input.array()), 16);
  }

  private static byte[] computeSig(int dialect, byte[] key, byte[] pkt) throws Exception {
    if (dialect < 0x0300) return Arrays.copyOf(hmacSha256(key, pkt), 16);
    Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
    aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
    byte[] L = aes.doFinal(new byte[16]);
    byte[] k1 = lshift1(L); if ((L[0] & 0x80) != 0) k1[15] ^= (byte) 0x87;
    byte[] k2 = lshift1(k1); if ((k1[0] & 0x80) != 0) k2[15] ^= (byte) 0x87;
    int n = (pkt.length + 15) / 16;
    boolean complete = pkt.length > 0 && (pkt.length % 16 == 0);
    if (n == 0) { n = 1; complete = false; }
    byte[] last = new byte[16];
    int lastOff = (n - 1) * 16;
    int rem = pkt.length - lastOff;
    if (rem > 0) System.arraycopy(pkt, lastOff, last, 0, rem);
    if (complete) { for (int i = 0; i < 16; i++) last[i] ^= k1[i]; }
    else { last[rem] = (byte) 0x80; for (int i = 0; i < 16; i++) last[i] ^= k2[i]; }
    byte[] x = new byte[16], y = new byte[16];
    for (int i = 0; i < n - 1; i++) {
      for (int j = 0; j < 16; j++) y[j] = (byte) (x[j] ^ pkt[i * 16 + j]);
      x = aes.doFinal(y);
    }
    for (int j = 0; j < 16; j++) y[j] = (byte) (x[j] ^ last[j]);
    return aes.doFinal(y);
  }

  private static byte[] lshift1(byte[] in) {
    byte[] out = new byte[16];
    int carry = 0;
    for (int i = 15; i >= 0; i--) {
      int v = in[i] & 0xFF;
      out[i] = (byte) ((v << 1) | carry);
      carry = (v >>> 7) & 1;
    }
    return out;
  }

  private static int le16(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
  private static int le32(byte[] b, int o) {
    return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
  }
  private static long le64(byte[] b, int o) {
    return (le32(b, o) & 0xFFFFFFFFL) | (((long) le32(b, o + 4)) << 32);
  }
  private static void put16(byte[] b, int o, int v) { b[o] = (byte) v; b[o + 1] = (byte) (v >>> 8); }
  private static void put32(byte[] b, int o, int v) {
    b[o] = (byte) v; b[o + 1] = (byte) (v >>> 8); b[o + 2] = (byte) (v >>> 16); b[o + 3] = (byte) (v >>> 24);
  }
  private static void put64(byte[] b, int o, long v) { put32(b, o, (int) v); put32(b, o + 4, (int) (v >>> 32)); }

  static final class HttpRes {
    final int code;
    final long contentLength;
    final String contentRange;
    final byte[] body;
    HttpRes(int code, long contentLength, String contentRange, byte[] body) {
      this.code = code; this.contentLength = contentLength; this.contentRange = contentRange; this.body = body;
    }
  }

  private static HttpRes httpReq(String method, String urlStr, String range) throws IOException {
    HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
    c.setRequestMethod(method);
    if (range != null) c.setRequestProperty("Range", range);
    c.setConnectTimeout(5000);
    c.setReadTimeout(8000);
    int code = c.getResponseCode();
    long cl = c.getContentLengthLong();
    String cr = c.getHeaderField("Content-Range");
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
    if (in != null) {
      try (InputStream is = in) {
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
      }
    }
    c.disconnect();
    return new HttpRes(code, cl, cr, out.toByteArray());
  }

  private static void verifyPattern(byte[] actual, VirtualFile vf, long startOffset, String label) {
    for (int i = 0; i < actual.length; i++) {
      byte exp = vf.byteAt(startOffset + i);
      if (actual[i] != exp) {
        throw new AssertionError("FAIL: " + label + " byte mismatch at " + (startOffset + i)
            + " got=" + (actual[i] & 0xFF) + " exp=" + (exp & 0xFF));
      }
    }
  }

  private static void waitForAtLeast(AtomicInteger counter, int target) throws InterruptedException {
    long deadline = System.nanoTime() + 1_000_000_000L;
    while (counter.get() < target && System.nanoTime() < deadline) Thread.sleep(5);
  }

  private static NetworkShareStore.Share guestShare(int port) {
    return new NetworkShareStore.Share("s", "Lab", "SMB", "127.0.0.1", port, "LAB", "", "", "", false);
  }

  // ---- Test 1: HTTP ranges, methods, 64-bit offsets, empty file, error codes ----
  private static void testHttpRangesAndMethods() throws Exception {
    VirtualFile big64 = new VirtualFile(5_000_004_096L, 17); // > 4 GiB
    VirtualFile medium = new VirtualFile(300_000L, 41);
    VirtualFile empty = new VirtualFile(new byte[0]);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("big.mkv", big64);
      srv.putFile("med.mkv", medium);
      srv.putFile("empty.srt", empty);
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String medUrl = proxy.register("med.mkv", "My Movie [4K].mkv");
        String bigUrl = proxy.register("big.mkv", "big.mkv");
        String emptyUrl = proxy.register("empty.srt", "empty.srt");

        // Full 200 OK
        HttpRes r200 = httpReq("GET", medUrl, null);
        check(r200.code == 200 && r200.body.length == 300_000, "200 OK full length");
        verifyPattern(r200.body, medium, 0, "200 OK full body");

        // HEAD returns length with empty body
        HttpRes rHead = httpReq("HEAD", medUrl, null);
        check(rHead.code == 200 && rHead.contentLength == 300_000 && rHead.body.length == 0, "HEAD metadata");

        // 206 start-end
        HttpRes rPart = httpReq("GET", medUrl, "bytes=1000-2023");
        check(rPart.code == 206 && rPart.body.length == 1024
            && "bytes 1000-2023/300000".equals(rPart.contentRange), "206 start-end");
        verifyPattern(rPart.body, medium, 1000, "206 start-end bytes");

        // 206 open-ended bytes=N-
        HttpRes rOpen = httpReq("GET", medUrl, "bytes=299000-");
        check(rOpen.code == 206 && rOpen.body.length == 1000, "206 open-ended");
        verifyPattern(rOpen.body, medium, 299000, "206 open-ended bytes");

        // 206 suffix bytes=-128
        HttpRes rSuf = httpReq("GET", medUrl, "bytes=-128");
        check(rSuf.code == 206 && rSuf.body.length == 128, "206 suffix");
        verifyPattern(rSuf.body, medium, 300_000 - 128, "206 suffix bytes");

        // 64-bit offset > 4 GiB
        long off64 = 5_000_000_000L;
        HttpRes r64 = httpReq("GET", bigUrl, "bytes=" + off64 + "-" + (off64 + 4095));
        check(r64.code == 206 && r64.body.length == 4096
            && ("bytes " + off64 + "-" + (off64 + 4095) + "/" + big64.length).equals(r64.contentRange),
            "64-bit >4GiB range");
        verifyPattern(r64.body, big64, off64, "64-bit >4GiB bytes");

        // Empty file 200 OK
        HttpRes rEmpty = httpReq("GET", emptyUrl, "bytes=0-");
        check(rEmpty.code == 200 && rEmpty.body.length == 0, "Empty 0-byte file");

        // 416 cases (OOB, inverted, malformed, -0)
        check(httpReq("GET", medUrl, "bytes=300000-300010").code == 416, "416 OOB");
        check(httpReq("GET", medUrl, "bytes=500-100").code == 416, "416 inverted");
        check(httpReq("GET", medUrl, "bytes=abc-def").code == 416, "416 malformed");
        check(httpReq("GET", medUrl, "bytes=-0").code == 416, "416 zero suffix");

        // 404 & 405
        String badUrl = medUrl.substring(0, medUrl.indexOf('/', 8)) + "/wrongtoken/0/x.mkv";
        check(httpReq("GET", badUrl, null).code == 404, "404 wrong token");
        check(httpReq("POST", medUrl, null).code == 405, "405 POST");
      }
    }
  }

  // ---- Test 2: Short response after long response + padding + strict packetLen validation ----
  private static void testShortAfterLongAndMalformedPacket() throws Exception {
    VirtualFile vf = new VirtualFile(512 * 1024L, 73);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("a.bin", vf);
      try (Smb2Client c = Smb2Client.connect(guestShare(srv.port()))) {
        int tid = c.connectTree("LAB");
        try (Smb2Client.FileHandle fh = c.openFile(tid, "a.bin")) {
          byte[] buf = new byte[256 * 1024];
          // 1. Long 256 KiB read
          int n1 = fh.read(0, buf, 0, buf.length);
          check(n1 == 256 * 1024, "Long read returns 256 KiB");
          verifyPattern(buf, vf, 0, "Long 256 KiB bytes");

          // 2. Short 17-byte read into same buffer (sentinel in rest of buffer must remain untouched)
          Arrays.fill(buf, 0, 256, (byte) 0x5A);
          int n2 = fh.read(12345, buf, 0, 17);
          check(n2 == 17, "Short read returns exact 17 bytes");
          verifyPattern(Arrays.copyOf(buf, 17), vf, 12345, "Short 17 bytes");
          for (int i = 17; i < 256; i++) {
            check(buf[i] == (byte) 0x5A, "No buffer overrun past short read at " + i);
          }

          // 3. Padded DataOffset (>80) + trailing pad bytes; verify stream stays aligned for next read
          srv.padBytesOnce = 8;
          srv.trailingPadOnce = 12;
          int n3 = fh.read(20000, buf, 0, 100);
          check(n3 == 100, "Padded read returns 100 bytes");
          verifyPattern(Arrays.copyOf(buf, 100), vf, 20000, "Padded read bytes");

          // 4. Subsequent normal read proves zero framing drift after padded read
          int n4 = fh.read(30000, buf, 0, 64);
          check(n4 == 64, "Post-pad read aligned");
          verifyPattern(Arrays.copyOf(buf, 64), vf, 30000, "Post-pad bytes");

          // 5. EOF via STATUS_END_OF_FILE returns -1 and leaves client untainted
          int nEof = fh.read(vf.length, buf, 0, 64);
          check(nEof == -1 && !c.isTainted(), "EOF returns -1 without tainting client");

          // 6. Zero dataLen with STATUS_SUCCESS returns -1 cleanly
          srv.corruptReadModeOnce = 4;
          int nZero = fh.read(0, buf, 0, 64);
          check(nZero == -1 && !c.isTainted(), "Zero dataLen returns -1 cleanly");
        }
        c.disconnectTree(tid);
      }

      // Malformed packet tests (each must throw IOException AND taint the client):
      for (int mode = 1; mode <= 3; mode++) {
        try (Smb2Client c = Smb2Client.connect(guestShare(srv.port()))) {
          int tid = c.connectTree("LAB");
          try (Smb2Client.FileHandle fh = c.openFile(tid, "a.bin")) {
            byte[] buf = new byte[4096];
            // First do a valid long read, then immediately inject malformed short packet
            check(fh.read(0, buf, 0, 4096) == 4096, "Pre-malformed valid read mode=" + mode);
            srv.corruptReadModeOnce = mode;
            boolean threw = false;
            try {
              fh.read(0, buf, 0, 4096);
            } catch (IOException expected) {
              threw = true;
            }
            check(threw && c.isTainted(), "Malformed packet mode=" + mode + " rejected & tainted");
          }
        }
      }
    }
  }

  // ---- Test 3: STATUS_PENDING async interim responses before STATUS_SUCCESS ----
  private static void testStatusPendingOnRead() throws Exception {
    VirtualFile vf = new VirtualFile(65536L, 19);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("p.bin", vf);
      try (Smb2Client c = Smb2Client.connect(guestShare(srv.port()))) {
        int tid = c.connectTree("LAB");
        try (Smb2Client.FileHandle fh = c.openFile(tid, "p.bin")) {
          srv.pendingCountOnce = 2;
          byte[] buf = new byte[4096];
          int n1 = fh.read(0, buf, 0, 4096);
          check(n1 == 4096, "STATUS_PENDING x2 followed by data succeeds");
          verifyPattern(buf, vf, 0, "STATUS_PENDING payload");
          int n2 = fh.read(4096, buf, 0, 4096);
          check(n2 == 4096 && !c.isTainted(), "Subsequent read after STATUS_PENDING aligned");
          verifyPattern(buf, vf, 4096, "Post-pending payload");
        }
        c.disconnectTree(tid);
      }
    }
  }

  // ---- Test 4: SMB2.1 (HMAC-SHA256) & SMB3.0.2 (AES-128-CMAC) signing across idle reuse ----
  private static void testSignedDialectsAndReuse() throws Exception {
    int[] dialects = new int[] {0x0210, 0x0302};
    for (int d : dialects) {
      VirtualFile vf = new VirtualFile(512 * 1024L, d & 0xFF);
      try (FakeSmb2Server srv = new FakeSmb2Server(d, 256 * 1024, true, "alice", "S3cr3t!Pass", "WORK")) {
        srv.putFile("signed.mkv", vf);
        NetworkShareStore.Share share = new NetworkShareStore.Share(
            "auth", "Signed", "SMB", "127.0.0.1", srv.port(), "LAB", "alice", "S3cr3t!Pass", "WORK", false);
        try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(share, "LAB")) {
          String url = proxy.register("signed.mkv", "signed.mkv");
          for (int k = 0; k < 4; k++) {
            long off = k * 65536L;
            HttpRes r = httpReq("GET", url, "bytes=" + off + "-" + (off + 4095));
            check(r.code == 206 && r.body.length == 4096, "Signed dialect 0x" + Integer.toHexString(d) + " req " + k);
            verifyPattern(r.body, vf, off, "Signed bytes dialect 0x" + Integer.toHexString(d));
          }
          waitForAtLeast(srv.closes, 4);
          check(srv.signatureError.get() == null, "Zero signature errors: " + srv.signatureError.get());
          check(srv.signedVerified.get() >= 12, "Verified >=12 signed packets, got " + srv.signedVerified.get());
          check(srv.tcpAccepts.get() <= 2, "Reused signed SMB connection across 4 ranges, tcp=" + srv.tcpAccepts.get());
          check(srv.creates.get() == 4 && srv.closes.get() == 4,
              "Fresh CREATE/CLOSE per request on signed reuse (creates=" + srv.creates.get() + " closes=" + srv.closes.get() + ")");
        }
      }
    }
  }

  // ---- Test 5: Simultaneous video + sidecar subtitle streaming ----
  private static void testSimultaneousVideoAndSubtitles() throws Exception {
    final VirtualFile video = new VirtualFile(2 * 1024 * 1024L, 11);
    final VirtualFile sub = new VirtualFile("1\n00:00:01,000 --> 00:00:03,000\nHello SMB!\n".getBytes(StandardCharsets.UTF_8));
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("ep1.mkv", video);
      srv.putFile("ep1.srt", sub);
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        final String videoUrl = proxy.register("ep1.mkv", "ep1.mkv");
        final String subUrl = proxy.register("ep1.srt", "ep1.srt");
        final AtomicReference<Throwable> err = new AtomicReference<>();
        Thread tVid = new Thread(() -> {
          try {
            HttpRes r = httpReq("GET", videoUrl, "bytes=0-" + (video.length - 1));
            check(r.code == 206 && r.body.length == video.length, "Concurrent video complete");
            verifyPattern(r.body, video, 0, "Concurrent video bytes");
          } catch (Throwable t) { err.compareAndSet(null, t); }
        });
        Thread tSub = new Thread(() -> {
          try {
            for (int i = 0; i < 4; i++) {
              HttpRes r = httpReq("GET", subUrl, null);
              check(r.code == 200 && Arrays.equals(r.body, sub.literal), "Concurrent subtitle exact " + i);
            }
          } catch (Throwable t) { err.compareAndSet(null, t); }
        });
        tVid.start(); tSub.start();
        tVid.join(10000); tSub.join(10000);
        check(err.get() == null, "Zero errors in concurrent video+sub: " + err.get());
      }
    }
  }

  // ---- Test 6: New seek is never serialized behind a stalled obsolete read ----
  private static void testSeekNotSerializedBehindObsoleteRead() throws Exception {
    VirtualFile vf = new VirtualFile(2 * 1024 * 1024L, 29);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("seek.mkv", vf);
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String url = proxy.register("seek.mkv", "seek.mkv");
        // Warmup idle session
        check(httpReq("GET", url, "bytes=0-4095").code == 206, "Seek warmup");
        // Stall next SMB read for 1500 ms
        srv.readDelayOnceMs = 1500;
        Thread slow = new Thread(() -> {
          try { httpReq("GET", url, "bytes=0-65535"); } catch (Exception ignored) { }
        });
        slow.start();
        Thread.sleep(100);
        long t0 = System.nanoTime();
        HttpRes seekRes = httpReq("GET", url, "bytes=1048576-1052671");
        long seekMs = (System.nanoTime() - t0) / 1_000_000L;
        check(seekRes.code == 206 && seekRes.body.length == 4096, "Seek succeeded while obsolete read stalled");
        verifyPattern(seekRes.body, vf, 1048576, "Seek bytes");
        check(seekMs < 400, "Seek not serialized behind 1500ms stalled read (took " + seekMs + " ms)");
        proxy.close();
        slow.join(2000);
      }
    }
  }

  // ---- Test 7: Prompt cancellation & teardown during blocked socket I/O ----
  private static void testPromptBlockedTeardown() throws Exception {
    VirtualFile vf = new VirtualFile(1024 * 1024L, 53);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("stall.mkv", vf);

      // 7a. Smb2Client.close() during 3000 ms blocked read
      Smb2Client c1 = Smb2Client.connect(guestShare(srv.port()));
      int tid1 = c1.connectTree("LAB");
      Smb2Client.FileHandle fh1 = c1.openFile(tid1, "stall.mkv");
      srv.readDelayOnceMs = 3000;
      AtomicLong end1 = new AtomicLong();
      Thread r1 = new Thread(() -> {
        try { fh1.read(0, new byte[4096], 0, 4096); } catch (Exception ignored) { }
        end1.set(System.nanoTime());
      });
      r1.start();
      Thread.sleep(100);
      long t0 = System.nanoTime();
      c1.close();
      long closeMs = (System.nanoTime() - t0) / 1_000_000L;
      r1.join(1000);
      long unblockMs = end1.get() > 0 ? (end1.get() - t0) / 1_000_000L : 9999;
      check(closeMs < 300 && unblockMs < 300,
          "Smb2Client.close unblocks stalled read promptly (close=" + closeMs + "ms unblock=" + unblockMs + "ms)");

      // 7b. Smb2Client.abort() during 3000 ms blocked read
      Smb2Client c2 = Smb2Client.connect(guestShare(srv.port()));
      int tid2 = c2.connectTree("LAB");
      Smb2Client.FileHandle fh2 = c2.openFile(tid2, "stall.mkv");
      srv.readDelayOnceMs = 3000;
      AtomicLong end2 = new AtomicLong();
      Thread r2 = new Thread(() -> {
        try { fh2.read(0, new byte[4096], 0, 4096); } catch (Exception ignored) { }
        end2.set(System.nanoTime());
      });
      r2.start();
      Thread.sleep(100);
      long t1 = System.nanoTime();
      c2.abort();
      r2.join(1000);
      long abortUnblockMs = end2.get() > 0 ? (end2.get() - t1) / 1_000_000L : 9999;
      check(abortUnblockMs < 300, "Smb2Client.abort unblocks promptly (" + abortUnblockMs + "ms)");

      // 7c. SmbStreamProxy.close() during 3000 ms blocked read
      SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB");
      String url = proxy.register("stall.mkv", "stall.mkv");
      srv.readDelayOnceMs = 3000;
      AtomicLong end3 = new AtomicLong();
      Thread r3 = new Thread(() -> {
        try { httpReq("GET", url, "bytes=0-65535"); } catch (Exception ignored) { }
        end3.set(System.nanoTime());
      });
      r3.start();
      Thread.sleep(100);
      long t2 = System.nanoTime();
      proxy.close();
      long pCloseMs = (System.nanoTime() - t2) / 1_000_000L;
      r3.join(1000);
      long pUnblockMs = end3.get() > 0 ? (end3.get() - t2) / 1_000_000L : 9999;
      check(pCloseMs < 300 && pUnblockMs < 300,
          "SmbStreamProxy.close unblocks stalled client promptly (close=" + pCloseMs + "ms unblock=" + pUnblockMs + "ms)");

      // 7d. SmbStreamProxy.close() during 3000 ms blocked CREATE (in-flight openFile before source returned)
      SmbStreamProxy proxy2 = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB");
      String url2 = proxy2.register("stall.mkv", "stall.mkv");
      srv.createDelayOnceMs = 3000;
      AtomicLong end4 = new AtomicLong();
      Thread r4 = new Thread(() -> {
        try { httpReq("GET", url2, "bytes=0-4095"); } catch (Exception ignored) { }
        end4.set(System.nanoTime());
      });
      r4.start();
      Thread.sleep(100);
      long t3 = System.nanoTime();
      proxy2.close();
      long p2CloseMs = (System.nanoTime() - t3) / 1_000_000L;
      r4.join(1000);
      long p2UnblockMs = end4.get() > 0 ? (end4.get() - t3) / 1_000_000L : 9999;
      check(p2CloseMs < 300 && p2UnblockMs < 300,
          "SmbStreamProxy.close unblocks stalled CREATE promptly (close=" + p2CloseMs + "ms unblock=" + p2UnblockMs + "ms)");
    }
  }

  // ---- Test 12: SMB 2.0.2 dialect (64 KiB cap, no large-MTU creditCharge) ----
  private static void testSmb202SmallMtu() throws Exception {
    VirtualFile vf = new VirtualFile(150_000L, 13);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0202, 65536, false, "", "", "")) {
      srv.putFile("legacy.mkv", vf);
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String url = proxy.register("legacy.mkv", "legacy.mkv");
        HttpRes r = httpReq("GET", url, "bytes=0-149999");
        check(r.code == 206 && r.body.length == 150_000, "SMB 2.0.2 multi-chunk 64 KiB stream");
        verifyPattern(r.body, vf, 0, "SMB 2.0.2 bytes");
        check(srv.reads.get() >= 3, "SMB 2.0.2 split 150 KB into >=3 64 KiB reads, got " + srv.reads.get());
      }
    }
  }

  // ---- Test 8: Stale idle recovery, expired session recovery, missing file no-retry, no mid-stream retry ----
  private static void testStaleIdleRecoveryAndNoMidStreamRetry() throws Exception {
    VirtualFile vf = new VirtualFile(600 * 1024L, 83);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("rec.mkv", vf);
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String url = proxy.register("rec.mkv", "rec.mkv");
        String missingUrl = proxy.register("missing.mkv", "missing.mkv");

        // 8a. First request parks an idle session
        check(httpReq("GET", url, "bytes=0-4095").code == 206, "Initial request");
        waitForAtLeast(srv.closes, 1);
        Thread.sleep(20);
        check(srv.tcpAccepts.get() == 1, "1 TCP connect initially");

        // Server drops idle TCP socket
        srv.killAllSockets();
        Thread.sleep(30);
        HttpRes afterDrop = httpReq("GET", url, "bytes=4096-8191");
        check(afterDrop.code == 206 && afterDrop.body.length == 4096, "Recovered from dropped idle socket");
        verifyPattern(afterDrop.body, vf, 4096, "Post-drop bytes");
        check(srv.tcpAccepts.get() == 2, "Exactly 1 reconnect on stale TCP drop");
        waitForAtLeast(srv.closes, 2);
        Thread.sleep(20);

        // 8b. Server expires SMB session (STATUS_USER_SESSION_DELETED) on idle session
        srv.createErrorOnce = 0xC0000203;
        HttpRes afterExp = httpReq("GET", url, "bytes=8192-12287");
        check(afterExp.code == 206 && afterExp.body.length == 4096, "Recovered from STATUS_USER_SESSION_DELETED");
        verifyPattern(afterExp.body, vf, 8192, "Post-expired bytes");
        check(srv.tcpAccepts.get() == 3, "Exactly 1 reconnect on expired session");
        waitForAtLeast(srv.closes, 3);
        Thread.sleep(20);

        // 8c. Genuine missing file returns 502 with ZERO reconnect retry and keeps healthy session alive
        HttpRes miss = httpReq("GET", missingUrl, "bytes=0-100");
        check(miss.code == 502, "Missing file returns 502, got " + miss.code);
        check(srv.tcpAccepts.get() == 3, "No reconnect retry on STATUS_OBJECT_NAME_NOT_FOUND");
        Thread.sleep(20);
        HttpRes stillHealthy = httpReq("GET", url, "bytes=12288-16383");
        check(stillHealthy.code == 206 && srv.tcpAccepts.get() == 3, "Healthy session reused after missing-file error");
        waitForAtLeast(srv.closes, 4);
        Thread.sleep(20);

        // 8d. Mid-stream drop after 1st 256 KiB read: NO mid-stream retry, and tainted connection NOT reused
        srv.dropMidStreamAfterReads = 1;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestProperty("Range", "bytes=0-524287");
        check(conn.getResponseCode() == 206, "Mid-stream drop initial 206");
        int gotBytes = 0;
        try (InputStream is = conn.getInputStream()) {
          byte[] tmp = new byte[16384];
          int n;
          while ((n = is.read(tmp)) > 0) gotBytes += n;
        } catch (IOException ignored) { }
        conn.disconnect();
        check(gotBytes <= 256 * 1024, "Mid-stream drop did not silently retry/stitch bytes: got=" + gotBytes);
        srv.dropMidStreamAfterReads = 0;
        // Next request must open a fresh TCP connection (tainted one was discarded)
        HttpRes fresh = httpReq("GET", url, "bytes=0-1023");
        check(fresh.code == 206 && srv.tcpAccepts.get() == 4, "Tainted mid-stream socket discarded, fresh connect opened");
      }
    }
  }

  // ---- Test 9: File freshness preserved across reused idle connection ----
  private static void testFileFreshnessAcrossReuse() throws Exception {
    VirtualFile v1 = new VirtualFile(4096L, 5);
    VirtualFile v2 = new VirtualFile(6144L, 97);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("live.mkv", v1);
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String url = proxy.register("live.mkv", "live.mkv");
        HttpRes r1 = httpReq("GET", url, null);
        check(r1.code == 200 && r1.body.length == 4096, "Version 1 length 4096");
        verifyPattern(r1.body, v1, 0, "Version 1 bytes");
        waitForAtLeast(srv.closes, 1);
        Thread.sleep(20);

        // Mutate file length and contents on server
        srv.putFile("live.mkv", v2);
        HttpRes r2 = httpReq("GET", url, null);
        check(r2.code == 200 && r2.body.length == 6144, "Version 2 fresh length 6144");
        verifyPattern(r2.body, v2, 0, "Version 2 fresh bytes");
        check(srv.tcpAccepts.get() == 1 && srv.creates.get() == 2,
            "Reused TCP session while refreshing CREATE metadata");
      }
    }
  }

  // ---- Test 10: Credentials/session isolation & stopIfMatches lifecycle ----
  private static void testSessionIsolationAndLifecycle() throws Exception {
    VirtualFile fA = new VirtualFile("SERVER_A_SECRET".getBytes(StandardCharsets.UTF_8));
    VirtualFile fB = new VirtualFile("SERVER_B_PUBLIC".getBytes(StandardCharsets.UTF_8));
    try (FakeSmb2Server srvA = new FakeSmb2Server(0x0302, 65536, true, "alice", "passA", "DOMA");
         FakeSmb2Server srvB = new FakeSmb2Server(0x0302, 65536, true, "bob", "passB", "DOMB")) {
      srvA.putFile("item.txt", fA);
      srvB.putFile("item.txt", fB);
      NetworkShareStore.Share shareA = new NetworkShareStore.Share(
          "a", "A", "SMB", "127.0.0.1", srvA.port(), "SA", "alice", "passA", "DOMA", false);
      NetworkShareStore.Share shareB = new NetworkShareStore.Share(
          "b", "B", "SMB", "127.0.0.1", srvB.port(), "SB", "bob", "passB", "DOMB", false);

      SmbStreamProxy proxyA = SmbStreamProxy.startForShare(shareA, "SA");
      String urlA = proxyA.register("item.txt", "item.txt");
      HttpRes rA = httpReq("GET", urlA, null);
      check(rA.code == 200 && Arrays.equals(rA.body, fA.literal), "Share A served cleanly");

      // Starting proxy B must immediately tear down proxy A (no shared pool, old URL dead)
      SmbStreamProxy proxyB = SmbStreamProxy.startForShare(shareB, "SB");
      String urlB = proxyB.register("item.txt", "item.txt");
      boolean oldDead = false;
      try { httpReq("GET", urlA, null); } catch (IOException expected) { oldDead = true; }
      check(oldDead, "Old proxy A stopped when proxy B started");

      HttpRes rB = httpReq("GET", urlB, null);
      check(rB.code == 200 && Arrays.equals(rB.body, fB.literal), "Share B served strictly with Bob credentials");

      // stopIfMatches with stale URL A must NOT stop active proxy B
      SmbStreamProxy.stopIfMatches(urlA);
      check(httpReq("GET", urlB, null).code == 200, "stopIfMatches(oldUrl) preserves active proxy B");

      // stopIfMatches with URL B MUST stop proxy B
      SmbStreamProxy.stopIfMatches(urlB);
      boolean bDead = false;
      try { httpReq("GET", urlB, null); } catch (IOException expected) { bDead = true; }
      check(bDead, "stopIfMatches(activeUrl) stops proxy B");
    }
  }

  // ---- Test 11: Bounded worker ceiling (503 when saturated) & zero-alloc READ regression guard ----
  private static void testBoundedWorkersAndLowAllocations() throws Exception {
    // 11a. Saturate all 8 workers with a custom blocking StreamSource and verify 9th gets 503
    final CountDownLatch eightEntered = new CountDownLatch(8);
    final CountDownLatch release = new CountDownLatch(1);
    SmbStreamProxy.SourceOpener blockingOpener = new SmbStreamProxy.SourceOpener() {
      @Override public SmbStreamProxy.StreamSource open(String key) {
        eightEntered.countDown();
        return new SmbStreamProxy.AbortableStreamSource() {
          @Override public long length() { return 1024; }
          @Override public int read(long offset, byte[] buf, int off, int len) throws IOException {
            try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
            return -1;
          }
          @Override public void abort() { release.countDown(); }
          @Override public void close() { }
        };
      }
    };
    try (SmbStreamProxy proxy = new SmbStreamProxy(blockingOpener)) {
      String url = proxy.register("hold", "hold.bin");
      Thread[] holders = new Thread[8];
      for (int i = 0; i < 8; i++) {
        holders[i] = new Thread(() -> {
          try { httpReq("GET", url, null); } catch (Exception ignored) { }
        });
        holders[i].start();
      }
      check(eightEntered.await(5, TimeUnit.SECONDS), "8 workers active concurrently");
      HttpRes ninth = httpReq("GET", url, null);
      check(ninth.code == 503, "9th concurrent request rejected with 503, got " + ninth.code);
      release.countDown();
      for (Thread t : holders) t.join(5000);
    }

    // 11b. Direct Smb2Client allocation regression guard (4 MiB read must allocate < 32 KiB)
    VirtualFile vf = new VirtualFile(8 * 1024 * 1024L, 61);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("alloc.mkv", vf);
      try (Smb2Client c = Smb2Client.connect(guestShare(srv.port()))) {
        int tid = c.connectTree("LAB");
        byte[] dest = new byte[256 * 1024];
        try (Smb2Client.FileHandle fh = c.openFile(tid, "alloc.mkv")) {
          // Warmup 1 read
          check(fh.read(0, dest, 0, dest.length) == dest.length, "Alloc warmup");
          com.sun.management.ThreadMXBean bean =
              (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
          long a0 = bean.getCurrentThreadAllocatedBytes();
          long pos = 0;
          while (pos < 4L * 1024 * 1024) {
            int n = fh.read(pos, dest, 0, dest.length);
            check(n == dest.length, "Alloc loop full chunk");
            pos += n;
          }
          long delta = bean.getCurrentThreadAllocatedBytes() - a0;
          check(delta < 32 * 1024, "4 MiB direct SMB reads allocated " + delta + " bytes (< 32 KiB guard)");
        }
        c.disconnectTree(tid);
      }
    }
  }

  // ---- Test 13: Proactive idle eviction with NO subsequent traffic (including buried entry & reuse race) ----
  private static void testProactiveIdleEvictionAndReuseRace() throws Exception {
    VirtualFile vf = new VirtualFile(256 * 1024L, 31);

    // 13a. Dialect 0x0210: single GET, then wait past TTL with ZERO traffic -> socket evicted & reaper exits
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0210, 256 * 1024, false, "", "", "")) {
      srv.putFile("idle.mkv", vf);
      try (SmbStreamProxy proxy = SmbStreamProxy.createForShare(guestShare(srv.port()), "LAB", 220)) {
        String url = proxy.register("idle.mkv", "idle.mkv");
        HttpRes r1 = httpReq("GET", url, "bytes=0-4095");
        check(r1.code == 206 && r1.body.length == 4096, "Idle eviction initial 206");
        waitForAtLeast(srv.closes, 1);
        check(srv.sockets.size() == 1, "1 idle socket parked initially");

        // Wait with ZERO traffic for proactive eviction
        long deadline = System.nanoTime() + 1_500_000_000L;
        while (!srv.sockets.isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
        check(srv.sockets.isEmpty(), "Idle SMB socket proactively evicted with zero traffic (sockets=" + srv.sockets.size() + ")");

        // Ensure reaper thread exited cleanly (no retained idle thread)
        Thread.sleep(50);
        int liveReapers = countThreadsNamed("mpvtv-smb-reaper");
        check(liveReapers == 0, "Zero retained reaper threads after pool drains, got " + liveReapers);

        // Next request after eviction reconnects cleanly
        HttpRes r2 = httpReq("GET", url, "bytes=4096-8191");
        check(r2.code == 206 && r2.body.length == 4096 && srv.tcpAccepts.get() == 2,
            "Fresh reconnect after proactive idle eviction");
        verifyPattern(r2.body, vf, 4096, "Post-eviction bytes");
      }
    }

    // 13b. Buried idle entry evicted while LIFO top entry stays hot
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0210, 256 * 1024, false, "", "", "")) {
      srv.putFile("buried.mkv", vf);
      try (SmbStreamProxy proxy = SmbStreamProxy.createForShare(guestShare(srv.port()), "LAB", 300)) {
        String url = proxy.register("buried.mkv", "buried.mkv");
        // Create 2 concurrent requests so 2 SMB connections are parked in the LIFO pool
        srv.readDelayAllMs = 80;
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread t1 = new Thread(() -> {
          try { check(httpReq("GET", url, "bytes=0-4095").code == 206, "Buried setup 1"); }
          catch (Throwable t) { err.compareAndSet(null, t); }
        });
        Thread t2 = new Thread(() -> {
          try { check(httpReq("GET", url, "bytes=4096-8191").code == 206, "Buried setup 2"); }
          catch (Throwable t) { err.compareAndSet(null, t); }
        });
        t1.start(); t2.start();
        t1.join(5000); t2.join(5000);
        check(err.get() == null, "Buried setup no error: " + err.get());
        waitForAtLeast(srv.closes, 2);
        srv.readDelayAllMs = 0;
        check(srv.tcpAccepts.get() == 2 && srv.sockets.size() == 2,
            "2 idle sockets parked before hot loop (tcp=" + srv.tcpAccepts.get() + " open=" + srv.sockets.size() + ")");

        // Keep ONLY top LIFO entry hot every 75 ms for 525 ms (> 300 ms TTL)
        for (int i = 0; i < 7; i++) {
          Thread.sleep(75);
          HttpRes r = httpReq("GET", url, "bytes=0-1023");
          check(r.code == 206 && r.body.length == 1024, "Hot top reuse iter " + i);
        }
        check(srv.tcpAccepts.get() == 2, "Hot top entry stayed reused without reconnect");
        long deadline = System.nanoTime() + 500_000_000L;
        while (srv.sockets.size() > 1 && System.nanoTime() < deadline) Thread.sleep(20);
        check(srv.sockets.size() == 1,
            "Buried 2nd idle entry evicted while top stayed hot (open=" + srv.sockets.size() + ")");
      }
    }

    // 13c. Expiry vs reuse race: checkout right near TTL boundary must NEVER abort a checked-out client
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("race.mkv", vf);
      try (SmbStreamProxy proxy = SmbStreamProxy.createForShare(guestShare(srv.port()), "LAB", 90)) {
        String url = proxy.register("race.mkv", "race.mkv");
        srv.readDelayAllMs = 35; // hold checked-out client across TTL boundary
        for (int i = 0; i < 16; i++) {
          long off = (i * 4096L) % (vf.length - 4096);
          HttpRes r = httpReq("GET", url, "bytes=" + off + "-" + (off + 4095));
          check(r.code == 206 && r.body.length == 4096, "Expiry/reuse race iter " + i + " succeeded");
          verifyPattern(r.body, vf, off, "Expiry/reuse race bytes " + i);
          Thread.sleep(75 + (i % 5) * 10); // straddle 90 ms TTL boundary
        }
      }
    }
  }

  private static int countThreadsNamed(String name) {
    int count = 0;
    for (Thread t : Thread.getAllStackTraces().keySet()) {
      if (t.isAlive() && name.equals(t.getName())) count++;
    }
    return count;
  }

  // ---- Test 14: Malformed control responses, response correlation, oversized READ & async CREATE ----
  private static void testMalformedControlAndOversizedRead() throws Exception {
    VirtualFile vf = new VirtualFile(65536L, 47);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 256 * 1024, false, "", "", "")) {
      srv.putFile("ctrl.mkv", vf);

      // 14a. Oversized READ returning dataLen=200 when reqLen=100 (even though packet fits) MUST throw & taint
      try (Smb2Client c = Smb2Client.connect(guestShare(srv.port()))) {
        int tid = c.connectTree("LAB");
        try (Smb2Client.FileHandle fh = c.openFile(tid, "ctrl.mkv")) {
          srv.corruptReadModeOnce = 5;
          boolean threw = false;
          try {
            fh.read(0, new byte[4096], 0, 100);
          } catch (IOException expected) {
            threw = true;
          }
          check(threw && c.isTainted(), "Oversized READ (dataLen > reqLen) rejected and tainted");
        }
      }

      // 14b. Truncated successful CREATE, wrong MessageId, wrong Command on reused proxy session: MUST taint & discard (never repark)
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String url = proxy.register("ctrl.mkv", "ctrl.mkv");
        int baseTcp = srv.tcpAccepts.get();
        // Warm idle session
        check(httpReq("GET", url, "bytes=0-1023").code == 206, "Control warm");
        waitForAtLeast(srv.closes, 1);
        Thread.sleep(20);
        check(srv.tcpAccepts.get() == baseTcp + 1, "1 pooled session created");

        // Inject each corrupt CREATE mode onto the reused idle session:
        // Proxy sees tainted reused session -> discards it and opens 1 fresh connection -> request succeeds cleanly!
        for (int mode = 1; mode <= 3; mode++) {
          int beforeTcp = srv.tcpAccepts.get();
          srv.corruptCreateModeOnce = mode;
          HttpRes r = httpReq("GET", url, "bytes=0-1023");
          check(r.code == 206 && r.body.length == 1024, "Corrupt CREATE mode=" + mode + " discarded & recovered fresh");
          check(srv.tcpAccepts.get() == beforeTcp + 1,
              "Corrupt CREATE mode=" + mode + " tainted & discarded old session (tcp " + beforeTcp + " -> " + srv.tcpAccepts.get() + ")");
          waitForAtLeast(srv.closes, srv.creates.get() - mode);
          Thread.sleep(20);
        }

        // 14c. Header-only successful CLOSE MUST fail closeCleanly() & discard session (NOT reparked!)
        int beforeCloseCorruptTcp = srv.tcpAccepts.get();
        srv.corruptCloseModeOnce = 1;
        check(httpReq("GET", url, "bytes=0-1023").code == 206, "Request with header-only CLOSE still served data");
        Thread.sleep(40);
        check(httpReq("GET", url, "bytes=1024-2047").code == 206, "Next request after header-only CLOSE succeeds");
        check(srv.tcpAccepts.get() == beforeCloseCorruptTcp + 1,
            "Header-only CLOSE tainted & discarded session instead of reparking");
        Thread.sleep(40);

        // 14d. Legitimate STATUS_PENDING on CMD_CREATE preserves healthy session reuse
        int beforePendTcp = srv.tcpAccepts.get();
        srv.createPendingOnce = 2;
        HttpRes rPend = httpReq("GET", url, "bytes=2048-3071");
        check(rPend.code == 206 && rPend.body.length == 1024, "Async STATUS_PENDING on CREATE succeeds");
        verifyPattern(rPend.body, vf, 2048, "Async CREATE bytes");
        check(srv.tcpAccepts.get() == beforePendTcp, "Async STATUS_PENDING reused healthy idle session");
      }
    }
  }

  // ---- Test 15: Stalled CMD_CLOSE delivers prompt HTTP EOF and bounds worker cleanup ----
  private static void testStalledClosePromptHttpEofAndBoundedWorker() throws Exception {
    VirtualFile vf = new VirtualFile(65536L, 59);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 16 * 1024, false, "", "", "")) {
      srv.putFile("trunc.mkv", vf);

      // 15a. Direct FileHandle.closeCleanly() bounds a 5000 ms stalled CMD_CLOSE to ~1000 ms and taints client
      try (Smb2Client c = Smb2Client.connect(guestShare(srv.port()))) {
        int tid = c.connectTree("LAB");
        Smb2Client.FileHandle fh = c.openFile(tid, "trunc.mkv");
        srv.closeDelayOnceMs = 5000;
        long tc0 = System.nanoTime();
        boolean clean = fh.closeCleanly();
        long closeElapsedMs = (System.nanoTime() - tc0) / 1_000_000L;
        check(!clean && c.isTainted(), "Stalled CMD_CLOSE returns clean=false and taints client");
        check(closeElapsedMs < 2000,
            "Stalled CMD_CLOSE timed out within bounded window (took " + closeElapsedMs + " ms, not 5000/20000 ms)");
      }

      // 15b. Proxy truncated stream + 5000 ms stalled CMD_CLOSE: prompt HTTP EOF (<400 ms) AND worker freed (<2000 ms)
      try (SmbStreamProxy proxy = SmbStreamProxy.startForShare(guestShare(srv.port()), "LAB")) {
        String url = proxy.register("trunc.mkv", "trunc.mkv");
        int tcpBefore = srv.tcpAccepts.get();
        srv.truncateReadAfterOnce = 1;
        srv.closeDelayOnceMs = 5000;
        long t0 = System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestProperty("Range", "bytes=0-65535");
        conn.setReadTimeout(4000);
        check(conn.getResponseCode() == 206, "Truncated+stalled-close initial 206");
        int totalRead = 0;
        try (InputStream is = conn.getInputStream()) {
          byte[] tmp = new byte[4096];
          int n;
          while ((n = is.read(tmp)) > 0) totalRead += n;
        } catch (IOException ignored) { }
        conn.disconnect();
        long httpEofMs = (System.nanoTime() - t0) / 1_000_000L;
        check(totalRead == 16 * 1024, "Observed exact 16 KiB before early EOF, got " + totalRead);
        check(httpEofMs < 400, "HTTP client observed prompt EOF despite 5s stalled CMD_CLOSE (took " + httpEofMs + " ms)");

        // Immediately send next request: must NOT wait for stalled CMD_CLOSE and must open a fresh TCP connection
        long tNext = System.nanoTime();
        HttpRes r2 = httpReq("GET", url, "bytes=0-4095");
        long nextMs = (System.nanoTime() - tNext) / 1_000_000L;
        check(r2.code == 206 && r2.body.length == 4096 && nextMs < 400,
            "Next request proceeds promptly on fresh SMB connection (took " + nextMs + " ms)");
        check(srv.tcpAccepts.get() == tcpBefore + 2,
            "Stalled CMD_CLOSE connection was not reused (tcp=" + (srv.tcpAccepts.get() - tcpBefore) + ")");
      }
    }
  }

  // ---- Test 16: Signed direct allocation check & token helper hardening ----
  private static void testSignedAllocAndTokenHelpers() throws Exception {
    check(SmbStreamProxy.sameProxyToken("http://127.0.0.1:41234/abc/0/a.mkv", "http://127.0.0.1:41234/abc/1/b.srt"),
        "sameProxyToken matches same port and token");
    check(!SmbStreamProxy.sameProxyToken("http://127.0.0.1:41234/abc/0/a.mkv", "http://127.0.0.1:41235/abc/0/a.mkv"),
        "sameProxyToken rejects different port");
    check(!SmbStreamProxy.sameProxyToken("http://127.0.0.1:41234/abc/0/a.mkv", "http://127.0.0.1:41234/xabc/0/a.mkv"),
        "sameProxyToken rejects prefix-spoofed token");
    check(!SmbStreamProxy.sameProxyToken("https://example.com/abc/0/a.mkv", "https://example.com/abc/0/a.mkv"),
        "sameProxyToken rejects non-loopback");

    // Signed SMB2.1 & SMB3.0.2 direct 4 MiB reads stay far below baseline (~4,194 KiB)
    VirtualFile vf = new VirtualFile(8 * 1024 * 1024L, 71);
    for (int d : new int[] {0x0210, 0x0302}) {
      try (FakeSmb2Server srv = new FakeSmb2Server(d, 256 * 1024, true, "alice", "S3cr3t!Pass", "WORK")) {
        srv.putFile("s.mkv", vf);
        NetworkShareStore.Share share = new NetworkShareStore.Share(
            "sa", "Signed", "SMB", "127.0.0.1", srv.port(), "LAB", "alice", "S3cr3t!Pass", "WORK", false);
        try (Smb2Client c = Smb2Client.connect(share)) {
          int tid = c.connectTree("LAB");
          byte[] dest = new byte[256 * 1024];
          try (Smb2Client.FileHandle fh = c.openFile(tid, "s.mkv")) {
            check(fh.read(0, dest, 0, dest.length) == dest.length, "Signed alloc warmup 0x" + Integer.toHexString(d));
            com.sun.management.ThreadMXBean bean =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
            long a0 = bean.getCurrentThreadAllocatedBytes();
            long pos = 0;
            while (pos < 4L * 1024 * 1024) {
              int n = fh.read(pos, dest, 0, dest.length);
              check(n == dest.length, "Signed alloc chunk");
              pos += n;
            }
            long delta = bean.getCurrentThreadAllocatedBytes() - a0;
            check(delta < 256 * 1024,
                "Signed dialect 0x" + Integer.toHexString(d) + " 4 MiB direct read alloc=" + delta + " B (< 256 KiB)");
          }
          c.disconnectTree(tid);
        }
        check(srv.signatureError.get() == null, "Zero signature errors on signed alloc test");
      }
    }
  }

  // ---- Test 17: Atomic startForShareIfCurrent proxy ownership race & hasActiveProxyForUrl ----
  private static void testStartForShareIfCurrentRaceAndHasActiveProxy() throws Exception {
    VirtualFile vf = new VirtualFile(65536L, 83);
    try (FakeSmb2Server srv = new FakeSmb2Server(0x0302, 64 * 1024, false, "", "", "")) {
      srv.putFile("live.mkv", vf);
      NetworkShareStore.Share share = guestShare(srv.port());

      try (SmbStreamProxy proxyB = SmbStreamProxy.startForShare(share, "LAB")) {
        String urlB = proxyB.register("live.mkv", "live.mkv");
        check(SmbStreamProxy.hasActiveProxyForUrl(urlB),
            "hasActiveProxyForUrl matches active loopback proxy URL");
        check(!SmbStreamProxy.hasActiveProxyForUrl("http://127.0.0.1:9999/other/0/a.mkv"),
            "hasActiveProxyForUrl rejects non-active loopback port");
        check(!SmbStreamProxy.hasActiveProxyForUrl("https://example.com/a.mkv"),
            "hasActiveProxyForUrl rejects remote HTTPS URL");

        // 17a. Pre-flight superseded worker (guard returns false immediately) MUST NOT kill proxyB
        SmbStreamProxy stale1 = SmbStreamProxy.startForShareIfCurrent(share, "LAB", () -> false);
        check(stale1 == null, "Pre-flight superseded startForShareIfCurrent returned null");
        check(SmbStreamProxy.hasActiveProxyForUrl(urlB), "Live proxyB still active after stale pre-flight");
        HttpRes r1 = httpReq("GET", urlB, "bytes=0-1023");
        check(r1.code == 206 && r1.body.length == 1024, "Live proxyB still serves HTTP 206");

        // 17b. Mid-creation supersession: guard returns true on check #1 (pre-create) and false on check #2 (under lock)
        AtomicInteger calls = new AtomicInteger();
        SmbStreamProxy stale2 = SmbStreamProxy.startForShareIfCurrent(share, "LAB",
            () -> calls.incrementAndGet() == 1);
        check(stale2 == null && calls.get() == 2,
            "Mid-creation superseded startForShareIfCurrent checked guard twice and returned null");
        check(SmbStreamProxy.hasActiveProxyForUrl(urlB),
            "Live proxyB remained active and was NOT closed by mid-creation superseded worker");
        HttpRes r2 = httpReq("GET", urlB, "bytes=1024-2047");
        check(r2.code == 206 && r2.body.length == 1024, "Live proxyB still serves HTTP 206 after mid-creation race");

        // 17c. Current worker (guard stays true) atomically replaces proxyB with proxyC
        try (SmbStreamProxy proxyC = SmbStreamProxy.startForShareIfCurrent(share, "LAB", () -> true)) {
          check(proxyC != null, "Current startForShareIfCurrent activated proxyC");
          String urlC = proxyC.register("live.mkv", "live.mkv");
          check(SmbStreamProxy.hasActiveProxyForUrl(urlC) && !SmbStreamProxy.hasActiveProxyForUrl(urlB),
              "proxyC atomically replaced proxyB as active proxy");
          HttpRes r3 = httpReq("GET", urlC, "bytes=0-1023");
          check(r3.code == 206 && r3.body.length == 1024, "New proxyC serves HTTP 206");
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    testHttpRangesAndMethods();
    testShortAfterLongAndMalformedPacket();
    testStatusPendingOnRead();
    testSignedDialectsAndReuse();
    testSimultaneousVideoAndSubtitles();
    testSeekNotSerializedBehindObsoleteRead();
    testPromptBlockedTeardown();
    testStaleIdleRecoveryAndNoMidStreamRetry();
    testFileFreshnessAcrossReuse();
    testSessionIsolationAndLifecycle();
    testBoundedWorkersAndLowAllocations();
    testSmb202SmallMtu();
    testProactiveIdleEvictionAndReuseRace();
    testMalformedControlAndOversizedRead();
    testStalledClosePromptHttpEofAndBoundedWorker();
    testSignedAllocAndTokenHelpers();
    testStartForShareIfCurrentRaceAndHasActiveProxy();
    SmbStreamProxy.stopActive();
    System.out.println("SmbTransportTest PASS (" + passed + " checks)");
  }
}
