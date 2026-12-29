// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.core;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java SMB2/SMB3 client (dialects 2.0.2, 2.1, 3.0, 3.0.2)
 * with NTLMv2 & Guest authentication, optional SMB2/3 signing, share discovery,
 * directory browsing, and 64-bit random-access file reads.
 */
public final class Smb2Client implements Closeable {
  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int READ_TIMEOUT_MS = 20000;

  private static final short CMD_NEGOTIATE = 0x0000;
  private static final short CMD_SESSION_SETUP = 0x0001;
  private static final short CMD_LOGOFF = 0x0002;
  private static final short CMD_TREE_CONNECT = 0x0003;
  private static final short CMD_TREE_DISCONNECT = 0x0004;
  private static final short CMD_CREATE = 0x0005;
  private static final short CMD_CLOSE = 0x0006;
  private static final short CMD_READ = 0x0008;
  private static final short CMD_IOCTL = 0x000B;
  private static final short CMD_QUERY_DIRECTORY = 0x000E;

  private static final int STATUS_SUCCESS = 0x00000000;
  private static final int STATUS_MORE_PROCESSING_REQUIRED = 0xC0000016;
  private static final int STATUS_NO_MORE_FILES = 0x80000006;
  private static final int STATUS_END_OF_FILE = 0xC0000011;
  private static final int STATUS_PENDING = 0x00000103;
  private static final int STATUS_BUFFER_OVERFLOW = 0x80000005;

  private static final int SMB2_FLAGS_SIGNED = 0x00000008;
  private static final int SMB2_SEC_SIGNING_REQUIRED = 0x0002;
  private static final int FILE_ATTRIBUTE_DIRECTORY = 0x00000010;

  public static final class Entry {
    public final String name;
    public final String path;
    public final boolean directory;
    public final long size;

    public Entry(String name, String path, boolean directory, long size) {
      this.name = name;
      this.path = path;
      this.directory = directory;
      this.size = size;
    }
  }

  public static final class FileHandle implements Closeable {
    private final Smb2Client client;
    private final int treeId;
    private final byte[] fileId;
    public final long length;
    private boolean closed;

    FileHandle(Smb2Client client, int treeId, byte[] fileId, long length) {
      this.client = client;
      this.treeId = treeId;
      this.fileId = fileId;
      this.length = length;
    }

    public int read(long offset, byte[] buffer, int bufferOffset, int maxLen) throws IOException {
      if (closed) throw new IOException("SMB file closed");
      return client.readFile(treeId, fileId, offset, buffer, bufferOffset, maxLen);
    }

    @Override public void close() {
      if (closed) return;
      closed = true;
      try { client.closeHandle(treeId, fileId); } catch (IOException ignored) { }
    }
  }

  private final String host;
  private final int port;
  private final Socket socket;
  private final DataInputStream in;
  private final OutputStream out;
  private final SecureRandom random = new SecureRandom();

  private long messageId;
  private long sessionId;
  private int dialect;
  private int availableCredits = 1;
  private int maxReadSize = 65536;
  private int maxTransactSize = 65536;
  private boolean signingRequired;
  private byte[] signingKey;

  private Smb2Client(String host, int port) throws IOException {
    this.host = host;
    this.port = port > 0 ? port : 445;
    this.socket = new Socket();
    this.socket.connect(new InetSocketAddress(this.host, this.port), CONNECT_TIMEOUT_MS);
    this.socket.setSoTimeout(READ_TIMEOUT_MS);
    this.socket.setTcpNoDelay(true);
    this.in = new DataInputStream(socket.getInputStream());
    this.out = socket.getOutputStream();
  }

  public static Smb2Client connect(String host, int port, String username, String password, String domain)
      throws IOException {
    Smb2Client client = new Smb2Client(host, port);
    try {
      client.negotiate();
      client.sessionSetup(username, password, domain);
      return client;
    } catch (IOException | RuntimeException ex) {
      client.close();
      throw ex;
    }
  }

  public static Smb2Client connect(NetworkShareStore.Share share) throws IOException {
    return connect(share.host, share.port, share.username, share.password, share.domain);
  }

  public synchronized int connectTree(String shareName) throws IOException {
    String clean = shareName == null ? "" : shareName.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
    if (clean.isEmpty()) throw new IOException("SMB share name is empty");
    byte[] pathBytes = ("\\\\" + host + "\\" + clean).getBytes(StandardCharsets.UTF_16LE);
    ByteBuffer body = leBuffer(8 + pathBytes.length);
    body.putShort((short) 9); // StructureSize
    body.putShort((short) 0); // Reserved
    body.putShort((short) (64 + 8)); // PathOffset
    body.putShort((short) pathBytes.length);
    body.put(pathBytes);
    byte[] resp = transceive(CMD_TREE_CONNECT, 0, body.array(), 1);
    int status = getIntLE(resp, 8);
    if (status != STATUS_SUCCESS)
      throw new IOException("Cannot connect to SMB share '" + clean + "' (0x" + Integer.toHexString(status) + ")");
    return getIntLE(resp, 36);
  }

  public synchronized void disconnectTree(int treeId) {
    if (treeId == 0) return;
    try {
      ByteBuffer body = leBuffer(4);
      body.putShort((short) 4);
      body.putShort((short) 0);
      transceive(CMD_TREE_DISCONNECT, treeId, body.array(), 1);
    } catch (IOException ignored) { }
  }

  /** Enumerate visible disk shares via IPC$\srvsvc NetShareEnumAll (level 1). */
  public synchronized List<Entry> listShares() throws IOException {
    int ipcTree = connectTree("IPC$");
    byte[] pipeId = null;
    try {
      pipeId = create(ipcTree, "srvsvc", 0x0012019F, 0x00000007, 1, 0, false).fileId;
      byte[] bindReq = buildRpcBind();
      byte[] bindResp = pipeTransceive(ipcTree, pipeId, bindReq);
      if (bindResp.length < 24 || (bindResp[2] & 0xFF) != 12) // BIND_ACK
        throw new IOException("SMB share enumeration rejected by server");
      byte[] enumReq = buildNetShareEnumAll(host);
      byte[] enumResp = pipeTransceive(ipcTree, pipeId, enumReq);
      return parseNetShareEnumAll(enumResp);
    } finally {
      if (pipeId != null) {
        try { closeHandle(ipcTree, pipeId); } catch (IOException ignored) { }
      }
      disconnectTree(ipcTree);
    }
  }

  public synchronized List<Entry> listDirectory(String shareName, String dirPath) throws IOException {
    int treeId = connectTree(shareName);
    byte[] dirHandle = null;
    try {
      String smbPath = normalizeSmbPath(dirPath);
      dirHandle = create(treeId, smbPath, 0x00000081, 0x00000007, 1, 0x00000001, true).fileId;
      List<Entry> dirs = new ArrayList<>();
      List<Entry> files = new ArrayList<>();
      byte[] pattern = "*".getBytes(StandardCharsets.UTF_16LE);
      boolean first = true;
      int outBufLen = Math.min(65536, Math.max(4096, maxTransactSize));
      while (true) {
        ByteBuffer body = leBuffer(32 + pattern.length);
        body.putShort((short) 33); // StructureSize
        body.put((byte) 0x25); // FileIdBothDirectoryInformation
        body.put((byte) (first ? 0x01 : 0x00)); // SMB2_RESTART_SCANS on first call
        body.putInt(0); // FileIndex
        body.put(dirHandle); // FileId (16 bytes)
        body.putShort((short) (64 + 32)); // FileNameOffset
        body.putShort((short) pattern.length);
        body.putInt(outBufLen);
        body.put(pattern);
        first = false;
        byte[] resp = transceive(CMD_QUERY_DIRECTORY, treeId, body.array(), 1);
        int status = getIntLE(resp, 8);
        if (status == STATUS_NO_MORE_FILES) break;
        if (status != STATUS_SUCCESS)
          throw new IOException("SMB directory listing failed (0x" + Integer.toHexString(status) + ")");
        int bufOff = getShortLE(resp, 64 + 2) & 0xFFFF;
        int bufLen = getIntLE(resp, 64 + 4);
        if (bufLen <= 0 || bufOff + bufLen > resp.length) break;
        parseDirectoryEntries(resp, bufOff, bufLen, smbPath, dirs, files);
      }
      Comparator<Entry> byName = new Comparator<Entry>() {
        @Override public int compare(Entry a, Entry b) {
          return a.name.compareToIgnoreCase(b.name);
        }
      };
      Collections.sort(dirs, byName);
      Collections.sort(files, byName);
      List<Entry> out = new ArrayList<>(dirs.size() + files.size());
      out.addAll(dirs);
      out.addAll(files);
      return out;
    } finally {
      if (dirHandle != null) {
        try { closeHandle(treeId, dirHandle); } catch (IOException ignored) { }
      }
      disconnectTree(treeId);
    }
  }

  public synchronized FileHandle openFile(int treeId, String filePath) throws IOException {
    String smbPath = normalizeSmbPath(filePath);
    CreateResult created = create(treeId, smbPath, 0x00000081, 0x00000007, 1, 0x00000040, false);
    return new FileHandle(this, treeId, created.fileId, created.endOfFile);
  }

  private synchronized int readFile(int treeId, byte[] fileId, long offset, byte[] dest, int destOff, int maxLen)
      throws IOException {
    if (maxLen <= 0) return 0;
    int cap = dialect >= 0x0210 ? Math.min(maxReadSize, 512 * 1024) : Math.min(maxReadSize, 65536);
    if (dialect >= 0x0210) {
      int maxByCredits = Math.max(1, availableCredits) * 65536;
      cap = Math.min(cap, maxByCredits);
    }
    int reqLen = Math.min(maxLen, Math.max(4096, cap));
    int creditCharge = dialect >= 0x0210 ? Math.max(1, (reqLen + 65535) / 65536) : 1;
    ByteBuffer body = leBuffer(49);
    body.putShort((short) 49); // StructureSize
    body.put((byte) 0); // Padding
    body.put((byte) 0); // Flags
    body.putInt(reqLen); // Length
    body.putLong(offset); // Offset
    body.put(fileId); // FileId (16 bytes)
    body.putInt(0); // MinimumCount
    body.putInt(0); // Channel
    body.putInt(0); // RemainingBytes
    body.putShort((short) 0); // ReadChannelInfoOffset
    body.putShort((short) 0); // ReadChannelInfoLength
    body.put((byte) 0); // Buffer (1 byte minimum)
    byte[] resp = transceive(CMD_READ, treeId, body.array(), creditCharge);
    int status = getIntLE(resp, 8);
    if (status == STATUS_END_OF_FILE) return -1;
    if (status != STATUS_SUCCESS)
      throw new IOException("SMB read failed (0x" + Integer.toHexString(status) + ")");
    int dataOffset = resp[64 + 2] & 0xFF;
    int dataLen = getIntLE(resp, 64 + 4);
    if (dataLen <= 0) return -1;
    if (dataOffset + dataLen > resp.length)
      throw new IOException("Truncated SMB read response");
    int copy = Math.min(dataLen, maxLen);
    System.arraycopy(resp, dataOffset, dest, destOff, copy);
    return copy;
  }

  private synchronized void closeHandle(int treeId, byte[] fileId) throws IOException {
    ByteBuffer body = leBuffer(24);
    body.putShort((short) 24);
    body.putShort((short) 0);
    body.putInt(0);
    body.put(fileId);
    transceive(CMD_CLOSE, treeId, body.array(), 1);
  }

  @Override public synchronized void close() {
    if (sessionId != 0 && !socket.isClosed()) {
      try {
        ByteBuffer body = leBuffer(4);
        body.putShort((short) 4);
        body.putShort((short) 0);
        transceive(CMD_LOGOFF, 0, body.array(), 1);
      } catch (IOException ignored) { }
      sessionId = 0;
    }
    try { socket.close(); } catch (IOException ignored) { }
  }

  private void negotiate() throws IOException {
    byte[] clientGuid = new byte[16];
    random.nextBytes(clientGuid);
    short[] dialects = new short[] {0x0202, 0x0210, 0x0300, 0x0302};
    ByteBuffer body = leBuffer(36 + dialects.length * 2);
    body.putShort((short) 36); // StructureSize
    body.putShort((short) dialects.length);
    body.putShort((short) 1); // SecurityMode: signing enabled
    body.putShort((short) 0); // Reserved
    body.putInt(0x00000005); // Capabilities: DFS | LARGE_MTU
    body.put(clientGuid);
    body.putLong(0); // ClientStartTime
    for (short d : dialects) body.putShort(d);
    byte[] resp = transceive(CMD_NEGOTIATE, 0, body.array(), 1);
    int status = getIntLE(resp, 8);
    if (status != STATUS_SUCCESS || resp.length < 64 + 64)
      throw new IOException("SMB2 negotiate failed (0x" + Integer.toHexString(status) + ")");
    int secMode = getShortLE(resp, 64 + 2) & 0xFFFF;
    dialect = getShortLE(resp, 64 + 4) & 0xFFFF;
    maxTransactSize = Math.max(65536, getIntLE(resp, 64 + 32));
    maxReadSize = Math.max(65536, getIntLE(resp, 64 + 36));
    signingRequired = (secMode & SMB2_SEC_SIGNING_REQUIRED) != 0;
  }

  private void sessionSetup(String username, String password, String domain) throws IOException {
    String user = username == null ? "" : username.trim();
    String pass = password == null ? "" : password;
    String dom = domain == null ? "" : domain.trim();
    boolean guest = user.isEmpty();

    byte[] ntlmType1 = buildNtlmType1();
    byte[] spnego1 = wrapSpnegoInit(ntlmType1);
    byte[] resp1 = sendSessionSetup(spnego1);
    int status1 = getIntLE(resp1, 8);
    sessionId = getLongLE(resp1, 40);
    if (status1 == STATUS_SUCCESS) return;
    if (status1 != STATUS_MORE_PROCESSING_REQUIRED)
      throw new IOException("SMB authentication failed (0x" + Integer.toHexString(status1) + ")");

    int secOff = getShortLE(resp1, 64 + 4) & 0xFFFF;
    int secLen = getShortLE(resp1, 64 + 6) & 0xFFFF;
    byte[] secBuf = Arrays.copyOfRange(resp1, secOff, Math.min(resp1.length, secOff + secLen));
    byte[] ntlmType2 = extractNtlmMessage(secBuf);
    if (ntlmType2 == null) throw new IOException("SMB server did not provide NTLM challenge");

    NtlmAuthResult auth = buildNtlmType3(ntlmType2, user, pass, dom, guest);
    byte[] spnego3 = wrapSpnegoResp(auth.message);
    byte[] resp2 = sendSessionSetup(spnego3);
    int status2 = getIntLE(resp2, 8);
    if (status2 != STATUS_SUCCESS)
      throw new IOException("SMB login rejected (0x" + Integer.toHexString(status2) + ")");
    sessionId = getLongLE(resp2, 40);
    int sessionFlags = getShortLE(resp2, 64 + 2) & 0xFFFF;
    boolean isGuestOrNull = (sessionFlags & 0x0003) != 0 || guest;
    if (signingRequired && !isGuestOrNull && auth.sessionKey != null) {
      signingKey = deriveSigningKey(dialect, auth.sessionKey);
    }
  }

  private byte[] sendSessionSetup(byte[] securityBlob) throws IOException {
    ByteBuffer body = leBuffer(24 + securityBlob.length);
    body.putShort((short) 25); // StructureSize
    body.put((byte) 0); // Flags
    body.put((byte) 1); // SecurityMode: signing enabled
    body.putInt(0); // Capabilities
    body.putInt(0); // Channel
    body.putShort((short) (64 + 24)); // SecurityBufferOffset
    body.putShort((short) securityBlob.length);
    body.putLong(0); // PreviousSessionId
    body.put(securityBlob);
    return transceive(CMD_SESSION_SETUP, 0, body.array(), 1);
  }

  private static final class CreateResult {
    final byte[] fileId;
    final long endOfFile;
    CreateResult(byte[] fileId, long endOfFile) {
      this.fileId = fileId;
      this.endOfFile = endOfFile;
    }
  }

  private CreateResult create(int treeId, String smbPath, int desiredAccess, int shareAccess,
                              int disposition, int options, boolean isDir) throws IOException {
    byte[] nameBytes = smbPath.isEmpty() ? new byte[0] : smbPath.getBytes(StandardCharsets.UTF_16LE);
    int bodyLen = 56 + Math.max(1, nameBytes.length);
    ByteBuffer body = leBuffer(bodyLen);
    body.putShort((short) 57); // StructureSize
    body.put((byte) 0); // SecurityFlags
    body.put((byte) 0); // RequestedOplockLevel: NONE
    body.putInt(2); // ImpersonationLevel: Impersonation
    body.putLong(0); // SmbCreateFlags
    body.putLong(0); // Reserved
    body.putInt(desiredAccess);
    body.putInt(isDir ? FILE_ATTRIBUTE_DIRECTORY : 0x00000080); // FileAttributes
    body.putInt(shareAccess);
    body.putInt(disposition);
    body.putInt(options);
    body.putShort((short) (64 + 56)); // NameOffset
    body.putShort((short) nameBytes.length);
    body.putInt(0); // CreateContextsOffset
    body.putInt(0); // CreateContextsLength
    if (nameBytes.length > 0) body.put(nameBytes);
    else body.put((byte) 0);
    byte[] resp = transceive(CMD_CREATE, treeId, body.array(), 1);
    int status = getIntLE(resp, 8);
    if (status != STATUS_SUCCESS || resp.length < 64 + 80)
      throw new IOException("Cannot open SMB path '" + smbPath + "' (0x" + Integer.toHexString(status) + ")");
    long endOfFile = getLongLE(resp, 64 + 48);
    byte[] fileId = Arrays.copyOfRange(resp, 64 + 64, 64 + 80);
    return new CreateResult(fileId, Math.max(0L, endOfFile));
  }

  private byte[] pipeTransceive(int treeId, byte[] fileId, byte[] input) throws IOException {
    ByteBuffer body = leBuffer(56 + input.length);
    body.putShort((short) 57); // StructureSize
    body.putShort((short) 0); // Reserved
    body.putInt(0x0011C017); // FSCTL_PIPE_TRANSCEIVE
    body.put(fileId); // FileId (16 bytes)
    body.putInt(64 + 56); // InputOffset
    body.putInt(input.length); // InputCount
    body.putInt(0); // MaxInputResponse
    body.putInt(0); // OutputOffset
    body.putInt(0); // OutputCount
    body.putInt(65536); // MaxOutputResponse
    body.putInt(1); // Flags: SMB2_0_IOCTL_IS_FSCTL
    body.putInt(0); // Reserved2
    body.put(input);
    byte[] resp = transceive(CMD_IOCTL, treeId, body.array(), 1);
    int status = getIntLE(resp, 8);
    if (status != STATUS_SUCCESS && status != STATUS_BUFFER_OVERFLOW)
      throw new IOException("SMB pipe IOCTL failed (0x" + Integer.toHexString(status) + ")");
    int outOff = getIntLE(resp, 64 + 32);
    int outLen = getIntLE(resp, 64 + 36);
    if (outLen <= 0 || outOff + outLen > resp.length) return new byte[0];
    return Arrays.copyOfRange(resp, outOff, outOff + outLen);
  }

  private byte[] transceive(short command, int treeId, byte[] body, int creditCharge) throws IOException {
    byte[] packet = new byte[64 + body.length];
    ByteBuffer hdr = ByteBuffer.wrap(packet, 0, 64).order(ByteOrder.LITTLE_ENDIAN);
    hdr.put((byte) 0xFE).put((byte) 'S').put((byte) 'M').put((byte) 'B');
    hdr.putShort((short) 64); // StructureSize
    hdr.putShort((short) (dialect >= 0x0210 ? creditCharge : 0));
    hdr.putInt(0); // Status
    hdr.putShort(command);
    hdr.putShort((short) Math.max(32, creditCharge)); // CreditRequest
    boolean sign = signingKey != null && command != CMD_NEGOTIATE && command != CMD_SESSION_SETUP;
    hdr.putInt(sign ? SMB2_FLAGS_SIGNED : 0);
    hdr.putInt(0); // NextCommand
    long msgId = messageId;
    messageId += Math.max(1, creditCharge);
    hdr.putLong(msgId);
    hdr.putInt(0); // Reserved
    hdr.putInt(treeId);
    hdr.putLong(sessionId);
    System.arraycopy(body, 0, packet, 64, body.length);
    if (sign) {
      byte[] sig = computeSignature(dialect, signingKey, packet);
      System.arraycopy(sig, 0, packet, 48, 16);
    }
    writeNetBios(packet);
    availableCredits = Math.max(0, availableCredits - Math.max(1, creditCharge));
    while (true) {
      byte[] resp = readNetBios();
      if (resp.length < 64 || resp[0] != (byte) 0xFE || resp[1] != 'S' || resp[2] != 'M' || resp[3] != 'B')
        throw new IOException("Invalid SMB2 response header");
      int granted = getShortLE(resp, 14) & 0xFFFF;
      if (granted > 0) availableCredits = Math.min(512, availableCredits + granted);
      int status = getIntLE(resp, 8);
      int flags = getIntLE(resp, 16);
      if (status == STATUS_PENDING && (flags & 0x00000002) != 0) continue;
      return resp;
    }
  }

  private void writeNetBios(byte[] payload) throws IOException {
    int len = payload.length;
    byte[] frame = new byte[4];
    frame[0] = 0;
    frame[1] = (byte) ((len >>> 16) & 0xFF);
    frame[2] = (byte) ((len >>> 8) & 0xFF);
    frame[3] = (byte) (len & 0xFF);
    out.write(frame);
    out.write(payload);
    out.flush();
  }

  private byte[] readNetBios() throws IOException {
    int b0 = in.readUnsignedByte();
    int b1 = in.readUnsignedByte();
    int b2 = in.readUnsignedByte();
    int b3 = in.readUnsignedByte();
    if (b0 != 0) throw new IOException("Unexpected NetBIOS frame type: " + b0);
    int len = (b1 << 16) | (b2 << 8) | b3;
    if (len < 64 || len > 16 * 1024 * 1024) throw new IOException("Invalid SMB2 packet length: " + len);
    byte[] payload = new byte[len];
    in.readFully(payload);
    return payload;
  }

  private static void parseDirectoryEntries(byte[] buf, int offset, int length, String parentPath,
                                            List<Entry> dirs, List<Entry> files) {
    int pos = offset;
    int end = offset + length;
    while (pos + 104 <= end) {
      int nextOffset = getIntLE(buf, pos);
      long endOfFile = getLongLE(buf, pos + 40);
      int attrs = getIntLE(buf, pos + 56);
      int nameLen = getIntLE(buf, pos + 60);
      int nameStart = pos + 104;
      if (nameLen > 0 && nameStart + nameLen <= end) {
        String name = new String(buf, nameStart, nameLen, StandardCharsets.UTF_16LE);
        if (!".".equals(name) && !"..".equals(name) && !name.isEmpty()) {
          String childPath = parentPath.isEmpty() ? name : (parentPath + "\\" + name);
          boolean isDir = (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
          Entry e = new Entry(name, childPath, isDir, Math.max(0L, endOfFile));
          if (isDir) dirs.add(e);
          else files.add(e);
        }
      }
      if (nextOffset <= 0 || pos + nextOffset > end) break;
      pos += nextOffset;
    }
  }

  private static String normalizeSmbPath(String path) {
    if (path == null) return "";
    return path.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
  }

  // ---- DCE/RPC NetShareEnumAll (srvsvc) ----

  private static byte[] buildRpcBind() {
    ByteBuffer b = leBuffer(72);
    b.put((byte) 5).put((byte) 0).put((byte) 11).put((byte) 0x03); // v5.0 BIND PFC_FIRST|LAST
    b.putInt(0x00000010); // Little-endian ASCII IEEE
    b.putShort((short) 72).putShort((short) 0).putInt(1); // FragLen, AuthLen, CallId
    b.putShort((short) 4280).putShort((short) 4280).putInt(0); // MaxXmit, MaxRecv, AssocGroup
    b.put((byte) 1).put((byte) 0).putShort((short) 0); // NumCtxItems=1
    b.putShort((short) 0).put((byte) 1).put((byte) 0); // ContextId=0, NumTrans=1
    // srvsvc UUID: 4b324fc8-1670-01d3-1278-5a47bf6ee188 v3.0
    b.putInt(0x4b324fc8).putShort((short) 0x1670).putShort((short) 0x01d3);
    b.put(new byte[] {0x12, 0x78, 0x5a, 0x47, (byte) 0xbf, 0x6e, (byte) 0xe1, (byte) 0x88});
    b.putInt(3); // Version 3.0
    // NDR UUID: 8a885d04-1ceb-11c9-9fe8-08002b104860 v2.0
    b.putInt(0x8a885d04).putShort((short) 0x1ceb).putShort((short) 0x11c9);
    b.put(new byte[] {(byte) 0x9f, (byte) 0xe8, 0x08, 0x00, 0x2b, 0x10, 0x48, 0x60});
    b.putInt(2); // Version 2.0
    return b.array();
  }

  private static byte[] buildNetShareEnumAll(String host) {
    String server = "\\\\" + host + "\0";
    byte[] srvBytes = server.getBytes(StandardCharsets.UTF_16LE);
    int srvChars = server.length();
    int pad = (4 - (srvBytes.length % 4)) % 4;
    int stubLen = 4 + 12 + srvBytes.length + pad + 28;
    ByteBuffer b = leBuffer(24 + stubLen);
    b.put((byte) 5).put((byte) 0).put((byte) 0).put((byte) 0x03); // v5.0 REQUEST
    b.putInt(0x00000010);
    b.putShort((short) (24 + stubLen)).putShort((short) 0).putInt(2);
    b.putInt(stubLen).putShort((short) 0).putShort((short) 15); // opnum 15 = NetShareEnumAll
    // server_unc pointer + conformant varying UTF-16LE string
    b.putInt(0x00020000);
    b.putInt(srvChars).putInt(0).putInt(srvChars);
    b.put(srvBytes);
    for (int i = 0; i < pad; i++) b.put((byte) 0);
    // level=1, switch=1, ptr to SHARE_INFO_1_CONTAINER (count=0, buf=null)
    b.putInt(1).putInt(1).putInt(0x00020004).putInt(0).putInt(0);
    // prefmaxlen=-1, resume_handle=null
    b.putInt(0xFFFFFFFF).putInt(0);
    return b.array();
  }

  private static List<Entry> parseNetShareEnumAll(byte[] resp) {
    List<Entry> shares = new ArrayList<>();
    if (resp == null || resp.length < 48) return shares;
    int pos = 24; // skip DCE/RPC response header
    pos += 8; // level + switch
    if (pos + 12 > resp.length) return shares;
    int containerPtr = getIntLE(resp, pos); pos += 4;
    if (containerPtr == 0) return shares;
    int count = getIntLE(resp, pos); pos += 4;
    int arrayPtr = getIntLE(resp, pos); pos += 4;
    if (arrayPtr == 0 || count <= 0 || count > 256) return shares;
    int maxCount = getIntLE(resp, pos); pos += 4;
    int n = Math.min(count, maxCount);
    if (pos + n * 12 > resp.length) return shares;
    int[] namePtrs = new int[n];
    int[] types = new int[n];
    int[] remarkPtrs = new int[n];
    for (int i = 0; i < n; i++) {
      namePtrs[i] = getIntLE(resp, pos); pos += 4;
      types[i] = getIntLE(resp, pos); pos += 4;
      remarkPtrs[i] = getIntLE(resp, pos); pos += 4;
    }
    for (int i = 0; i < n; i++) {
      String name = null;
      if (namePtrs[i] != 0) {
        if (pos + 12 > resp.length) break;
        int actual = getIntLE(resp, pos + 8);
        pos += 12;
        int byteLen = actual * 2;
        if (byteLen < 0 || pos + byteLen > resp.length) break;
        name = new String(resp, pos, byteLen, StandardCharsets.UTF_16LE).replace("\0", "").trim();
        pos += byteLen + ((4 - (byteLen % 4)) % 4);
      }
      if (remarkPtrs[i] != 0) {
        if (pos + 12 > resp.length) break;
        int actual = getIntLE(resp, pos + 8);
        pos += 12;
        int byteLen = actual * 2;
        if (byteLen < 0 || pos + byteLen > resp.length) break;
        pos += byteLen + ((4 - (byteLen % 4)) % 4);
      }
      // STYPE_DISKTREE == 0 (mask off STYPE_SPECIAL 0x80000000 and skip hidden $ shares).
      if (name != null && !name.isEmpty() && !name.endsWith("$") && (types[i] & 0x0FFFFFFF) == 0) {
        shares.add(new Entry(name, name, true, 0L));
      }
    }
    Collections.sort(shares, new Comparator<Entry>() {
      @Override public int compare(Entry a, Entry b) {
        return a.name.compareToIgnoreCase(b.name);
      }
    });
    return shares;
  }

  // ---- NTLMv2 + SPNEGO + Signing ----

  private static final class NtlmAuthResult {
    final byte[] message;
    final byte[] sessionKey;
    NtlmAuthResult(byte[] message, byte[] sessionKey) {
      this.message = message;
      this.sessionKey = sessionKey;
    }
  }

  private static byte[] buildNtlmType1() {
    ByteBuffer b = leBuffer(32);
    b.put("NTLMSSP\0".getBytes(StandardCharsets.ISO_8859_1));
    b.putInt(1); // Type 1 Negotiate
    // UNICODE | REQUEST_TARGET | SIGN | NTLM | EXTENDED_SESSIONSECURITY | TARGET_INFO | 128
    b.putInt(0x20880215);
    b.putShort((short) 0).putShort((short) 0).putInt(0); // Domain
    b.putShort((short) 0).putShort((short) 0).putInt(0); // Workstation
    return b.array();
  }

  private static byte[] extractNtlmMessage(byte[] buf) {
    byte[] sig = "NTLMSSP\0".getBytes(StandardCharsets.ISO_8859_1);
    for (int i = 0; i <= buf.length - sig.length; i++) {
      boolean match = true;
      for (int j = 0; j < sig.length; j++) {
        if (buf[i + j] != sig[j]) { match = false; break; }
      }
      if (match) return Arrays.copyOfRange(buf, i, buf.length);
    }
    return null;
  }

  private NtlmAuthResult buildNtlmType3(byte[] type2, String username, String password,
                                        String domain, boolean guest) throws IOException {
    if (type2.length < 32) throw new IOException("Malformed NTLM challenge");
    byte[] serverChallenge = Arrays.copyOfRange(type2, 24, 32);
    byte[] targetInfo = new byte[0];
    if (type2.length >= 48) {
      int tiLen = getShortLE(type2, 40) & 0xFFFF;
      int tiOff = getIntLE(type2, 44);
      if (tiLen > 0 && tiOff >= 0 && tiOff + tiLen <= type2.length) {
        targetInfo = Arrays.copyOfRange(type2, tiOff, tiOff + tiLen);
      }
    }
    byte[] domainBytes = domain.getBytes(StandardCharsets.UTF_16LE);
    byte[] userBytes = username.getBytes(StandardCharsets.UTF_16LE);
    byte[] workstationBytes = "MPVTV".getBytes(StandardCharsets.UTF_16LE);
    byte[] lmResp;
    byte[] ntResp;
    byte[] sessionKey = null;
    if (guest) {
      lmResp = new byte[0];
      ntResp = new byte[0];
    } else {
      long avTimestamp = extractAvTimestamp(targetInfo);
      long timestamp = avTimestamp != 0L ? avTimestamp : (System.currentTimeMillis() + 11644473600000L) * 10000L;
      byte[] clientChallenge = new byte[8];
      random.nextBytes(clientChallenge);
      byte[] ntHash = md4(password.getBytes(StandardCharsets.UTF_16LE));
      byte[] responseKeyNt = hmacMd5(ntHash, (username.toUpperCase(Locale.US) + domain).getBytes(StandardCharsets.UTF_16LE));
      byte[] avPairs = targetInfo.length > 0 ? targetInfo : new byte[4]; // MsvAvEOL when server omitted TargetInfo
      ByteBuffer blob = leBuffer(28 + avPairs.length + 4);
      blob.putInt(0x00000101); // RespType=1, HiRespType=1
      blob.putInt(0); // Reserved
      blob.putLong(timestamp);
      blob.put(clientChallenge);
      blob.putInt(0); // Reserved
      blob.put(avPairs);
      blob.putInt(0); // Reserved4 trailer
      byte[] blobBytes = blob.array();
      byte[] challengeAndBlob = concat(serverChallenge, blobBytes);
      byte[] ntProofStr = hmacMd5(responseKeyNt, challengeAndBlob);
      ntResp = concat(ntProofStr, blobBytes);
      lmResp = avTimestamp != 0L ? new byte[24]
          : concat(hmacMd5(responseKeyNt, concat(serverChallenge, clientChallenge)), clientChallenge);
      sessionKey = hmacMd5(responseKeyNt, ntProofStr);
    }
    int payloadOff = 72;
    int offLm = payloadOff;
    int offNt = offLm + lmResp.length;
    int offDom = offNt + ntResp.length;
    int offUser = offDom + domainBytes.length;
    int offWs = offUser + userBytes.length;
    int total = offWs + workstationBytes.length;
    ByteBuffer b = leBuffer(total);
    b.put("NTLMSSP\0".getBytes(StandardCharsets.ISO_8859_1));
    b.putInt(3); // Type 3 Authenticate
    putSecBuf(b, lmResp.length, offLm);
    putSecBuf(b, ntResp.length, offNt);
    putSecBuf(b, domainBytes.length, offDom);
    putSecBuf(b, userBytes.length, offUser);
    putSecBuf(b, workstationBytes.length, offWs);
    putSecBuf(b, 0, total); // EncryptedRandomSessionKey
    b.putInt(guest ? 0x20880A05 : 0x20880215);
    b.putLong(0); // Version placeholder
    b.put(lmResp).put(ntResp).put(domainBytes).put(userBytes).put(workstationBytes);
    return new NtlmAuthResult(b.array(), sessionKey);
  }

  private static long extractAvTimestamp(byte[] targetInfo) {
    int pos = 0;
    while (pos + 4 <= targetInfo.length) {
      int avId = getShortLE(targetInfo, pos) & 0xFFFF;
      int avLen = getShortLE(targetInfo, pos + 2) & 0xFFFF;
      pos += 4;
      if (avId == 0) break;
      if (avId == 7 && avLen == 8 && pos + 8 <= targetInfo.length) return getLongLE(targetInfo, pos);
      pos += avLen;
    }
    return 0L;
  }

  private static void putSecBuf(ByteBuffer b, int len, int offset) {
    b.putShort((short) len);
    b.putShort((short) len);
    b.putInt(offset);
  }

  private static byte[] wrapSpnegoInit(byte[] mechToken) {
    // SPNEGO OID 1.3.6.1.5.5.2 + NTLMSSP OID 1.3.6.1.4.1.311.2.2.10
    byte[] spnegoOid = new byte[] {0x06, 0x06, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x02};
    byte[] ntlmOid = new byte[] {0x06, 0x0a, 0x2b, 0x06, 0x01, 0x04, 0x01, (byte) 0x82, 0x37, 0x02, 0x02, 0x0a};
    byte[] mechTypes = derTag(0xA0, derTag(0x30, ntlmOid));
    byte[] token = derTag(0xA2, derTag(0x04, mechToken));
    byte[] negTokenInit = derTag(0xA0, derTag(0x30, concat(mechTypes, token)));
    return derTag(0x60, concat(spnegoOid, negTokenInit));
  }

  private static byte[] wrapSpnegoResp(byte[] responseToken) {
    byte[] token = derTag(0xA2, derTag(0x04, responseToken));
    return derTag(0xA1, derTag(0x30, token));
  }

  private static byte[] derTag(int tag, byte[] content) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(tag);
    int len = content.length;
    if (len < 128) {
      out.write(len);
    } else if (len < 256) {
      out.write(0x81);
      out.write(len);
    } else {
      out.write(0x82);
      out.write((len >>> 8) & 0xFF);
      out.write(len & 0xFF);
    }
    out.write(content, 0, content.length);
    return out.toByteArray();
  }

  private static byte[] deriveSigningKey(int dialect, byte[] sessionKey) throws IOException {
    if (dialect < 0x0300) return Arrays.copyOf(sessionKey, 16);
    // SP800-108 KDF in Counter Mode with HMAC-SHA256 for SMB 3.0/3.0.2 signing key
    byte[] label = "SMB2AESCMAC\0".getBytes(StandardCharsets.ISO_8859_1);
    byte[] ctx = "SmbSign\0".getBytes(StandardCharsets.ISO_8859_1);
    ByteBuffer input = ByteBuffer.allocate(4 + label.length + 1 + ctx.length + 4).order(ByteOrder.BIG_ENDIAN);
    input.putInt(1);
    input.put(label);
    input.put((byte) 0);
    input.put(ctx);
    input.putInt(128);
    return Arrays.copyOf(hmacSha256(sessionKey, input.array()), 16);
  }

  private static byte[] computeSignature(int dialect, byte[] key, byte[] packet) throws IOException {
    if (dialect < 0x0300) {
      return Arrays.copyOf(hmacSha256(key, packet), 16);
    }
    return aes128Cmac(key, packet);
  }

  private static byte[] hmacMd5(byte[] key, byte[] data) throws IOException {
    try {
      Mac mac = Mac.getInstance("HmacMD5");
      mac.init(new SecretKeySpec(key, "HmacMD5"));
      return mac.doFinal(data);
    } catch (Exception ex) { throw new IOException("HMAC-MD5 unavailable", ex); }
  }

  private static byte[] hmacSha256(byte[] key, byte[] data) throws IOException {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(data);
    } catch (Exception ex) { throw new IOException("HMAC-SHA256 unavailable", ex); }
  }

  static byte[] aes128Cmac(byte[] key, byte[] msg) throws IOException {
    try {
      Cipher aes = Cipher.getInstance("AES/ECB/NoPadding");
      aes.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
      byte[] L = aes.doFinal(new byte[16]);
      byte[] k1 = leftShiftOne(L);
      if ((L[0] & 0x80) != 0) k1[15] ^= (byte) 0x87;
      byte[] k2 = leftShiftOne(k1);
      if ((k1[0] & 0x80) != 0) k2[15] ^= (byte) 0x87;
      int n = (msg.length + 15) / 16;
      boolean complete = msg.length > 0 && (msg.length % 16 == 0);
      if (n == 0) { n = 1; complete = false; }
      byte[] last = new byte[16];
      int lastOff = (n - 1) * 16;
      int rem = msg.length - lastOff;
      if (rem > 0) System.arraycopy(msg, lastOff, last, 0, rem);
      if (complete) {
        xorInPlace(last, k1);
      } else {
        last[rem] = (byte) 0x80;
        xorInPlace(last, k2);
      }
      byte[] x = new byte[16];
      byte[] y = new byte[16];
      for (int i = 0; i < n - 1; i++) {
        for (int j = 0; j < 16; j++) y[j] = (byte) (x[j] ^ msg[i * 16 + j]);
        x = aes.doFinal(y);
      }
      for (int j = 0; j < 16; j++) y[j] = (byte) (x[j] ^ last[j]);
      return aes.doFinal(y);
    } catch (Exception ex) { throw new IOException("AES-CMAC failed", ex); }
  }

  private static byte[] leftShiftOne(byte[] in) {
    byte[] out = new byte[16];
    int carry = 0;
    for (int i = 15; i >= 0; i--) {
      int v = in[i] & 0xFF;
      out[i] = (byte) ((v << 1) | carry);
      carry = (v >>> 7) & 1;
    }
    return out;
  }

  private static void xorInPlace(byte[] dst, byte[] src) {
    for (int i = 0; i < 16; i++) dst[i] ^= src[i];
  }

  /** Pure-Java RFC 1320 MD4 (Android dropped MD4 from MessageDigest). */
  public static byte[] md4(byte[] input) {
    int origLen = input.length;
    int paddedLen = ((origLen + 8) / 64 + 1) * 64;
    byte[] padded = new byte[paddedLen];
    System.arraycopy(input, 0, padded, 0, origLen);
    padded[origLen] = (byte) 0x80;
    long bitLen = (long) origLen * 8L;
    for (int i = 0; i < 8; i++) padded[paddedLen - 8 + i] = (byte) ((bitLen >>> (i * 8)) & 0xFF);
    int a = 0x67452301, b = 0xEFCDAB89, c = 0x98BADCFE, d = 0x10325476;
    int[] x = new int[16];
    for (int off = 0; off < paddedLen; off += 64) {
      for (int i = 0; i < 16; i++) x[i] = getIntLE(padded, off + i * 4);
      int aa = a, bb = b, cc = c, dd = d;
      int[] r1 = {3, 7, 11, 19};
      for (int i = 0; i < 16; i += 4) {
        a = Integer.rotateLeft(a + ((b & c) | (~b & d)) + x[i], r1[0]);
        d = Integer.rotateLeft(d + ((a & b) | (~a & c)) + x[i + 1], r1[1]);
        c = Integer.rotateLeft(c + ((d & a) | (~d & b)) + x[i + 2], r1[2]);
        b = Integer.rotateLeft(b + ((c & d) | (~c & a)) + x[i + 3], r1[3]);
      }
      int[] r2 = {3, 5, 9, 13};
      for (int i = 0; i < 4; i++) {
        a = Integer.rotateLeft(a + ((b & c) | (b & d) | (c & d)) + x[i] + 0x5A827999, r2[0]);
        d = Integer.rotateLeft(d + ((a & b) | (a & c) | (b & c)) + x[i + 4] + 0x5A827999, r2[1]);
        c = Integer.rotateLeft(c + ((d & a) | (d & b) | (a & b)) + x[i + 8] + 0x5A827999, r2[2]);
        b = Integer.rotateLeft(b + ((c & d) | (c & a) | (d & a)) + x[i + 12] + 0x5A827999, r2[3]);
      }
      int[] idx3 = {0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15};
      int[] r3 = {3, 9, 11, 15};
      for (int i = 0; i < 16; i += 4) {
        a = Integer.rotateLeft(a + (b ^ c ^ d) + x[idx3[i]] + 0x6ED9EBA1, r3[0]);
        d = Integer.rotateLeft(d + (a ^ b ^ c) + x[idx3[i + 1]] + 0x6ED9EBA1, r3[1]);
        c = Integer.rotateLeft(c + (d ^ a ^ b) + x[idx3[i + 2]] + 0x6ED9EBA1, r3[2]);
        b = Integer.rotateLeft(b + (c ^ d ^ a) + x[idx3[i + 3]] + 0x6ED9EBA1, r3[3]);
      }
      a += aa; b += bb; c += cc; d += dd;
    }
    ByteBuffer out = leBuffer(16);
    out.putInt(a).putInt(b).putInt(c).putInt(d);
    return out.array();
  }

  private static ByteBuffer leBuffer(int size) {
    return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
  }

  private static short getShortLE(byte[] b, int o) {
    return (short) ((b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8));
  }

  private static int getIntLE(byte[] b, int o) {
    return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
        | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
  }

  private static long getLongLE(byte[] b, int o) {
    return (getIntLE(b, o) & 0xFFFFFFFFL) | (((long) getIntLE(b, o + 4)) << 32);
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }
}
