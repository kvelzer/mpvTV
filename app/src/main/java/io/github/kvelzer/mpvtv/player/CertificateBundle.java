// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 kvelzer and contributors

package io.github.kvelzer.mpvtv.player;

import android.content.Context;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Adapts Android's readable system trust anchors to the source-built TLS backend. */
public final class CertificateBundle {
  private static final String BUNDLE_NAME = "system-trust-v1.pem";
  private static final String META_NAME = "system-trust-v1.meta";
  private static File cached;

  private CertificateBundle() {}

  public static void warmAsync(Context context) {
    final Context app = context.getApplicationContext();
    Thread thread = new Thread(() -> {
      try {
        system(app);
      } catch (IOException ignored) {
      }
    }, "mpvtv-cert-warm");
    thread.setDaemon(true);
    thread.start();
  }

  public static synchronized File system(Context context) throws IOException {
    if (cached != null && cached.isFile())
      return cached;
    File cacheDir = context.getCacheDir();
    File target = new File(cacheDir, BUNDLE_NAME);
    File meta = new File(cacheDir, META_NAME);
    File[] directories = {
        new File("/apex/com.android.conscrypt/cacerts"), new File("/system/etc/security/cacerts")};
    File chosenDir = null;
    File[] chosenCerts = null;
    String fingerprint = null;
    for (File directory : directories) {
      File[] certificates = directory.listFiles();
      if (certificates == null || certificates.length == 0)
        continue;
      chosenDir = directory;
      chosenCerts = certificates;
      fingerprint = directory.getAbsolutePath() + "\n" + directory.lastModified() + "\n" + certificates.length;
      break;
    }
    File userCertDir = new File("/data/misc/user/0/cacerts-added");
    File[] userCerts = userCertDir.isDirectory() ? userCertDir.listFiles() : null;
    if (fingerprint != null && userCerts != null && userCerts.length > 0) {
      fingerprint += "\n" + userCertDir.lastModified() + "\n" + userCerts.length;
    }
    if (chosenDir != null && target.isFile() && target.length() > 0 && meta.isFile()) {
      String recorded = readAscii(meta);
      if (fingerprint.equals(recorded)) {
        cached = target;
        return target;
      }
    }
    ByteArrayOutputStream bundle = new ByteArrayOutputStream();
    for (File[] group : new File[][] {chosenCerts, userCerts}) {
      if (group == null) continue;
      Arrays.sort(group);
      for (File certificate : group) {
        if (!certificate.isFile())
          continue;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = new FileInputStream(certificate)) {
          byte[] buffer = new byte[4096];
          int count;
          while ((count = input.read(buffer)) >= 0) {
            if (bytes.size() + count > 65536)
              throw new IOException("System certificate exceeds size limit");
            bytes.write(buffer, 0, count);
          }
        } catch (IOException unreadable) {
          if (group == userCerts) continue;
          throw unreadable;
        }
        String pem = new String(bytes.toByteArray(), StandardCharsets.US_ASCII);
        int begin = pem.indexOf("-----BEGIN CERTIFICATE-----");
        int end = pem.indexOf("-----END CERTIFICATE-----", Math.max(0, begin));
        if (begin < 0 || end < 0)
          continue;
        byte[] encoded = (pem.substring(begin, end + 25) + "\n").getBytes(StandardCharsets.US_ASCII);
        if (bundle.size() + encoded.length > 4 * 1024 * 1024)
          throw new IOException("System certificate bundle exceeds size limit");
        bundle.write(encoded);
      }
    }
    if (bundle.size() == 0)
      throw new IOException("Android system certificate store is unavailable");
    if (!cacheDir.isDirectory()) cacheDir.mkdirs();
    File temp = File.createTempFile("system-trust-", ".tmp", cacheDir);
    boolean replaced = false;
    try {
      try (FileOutputStream output = new FileOutputStream(temp)) {
        bundle.writeTo(output);
        output.getFD().sync();
      }
      if (!temp.renameTo(target)) {
        try (FileOutputStream direct = new FileOutputStream(target)) {
          bundle.writeTo(direct);
          direct.getFD().sync();
        }
      }
      replaced = target.isFile() && target.length() > 0;
      if (replaced && fingerprint != null) {
        try (FileOutputStream metaOut = new FileOutputStream(meta)) {
          metaOut.write(fingerprint.getBytes(StandardCharsets.US_ASCII));
        } catch (IOException ignored) {
        }
      }
    } finally {
      if (!replaced || temp.exists()) temp.delete();
    }
    cached = target;
    return target;
  }

  private static String readAscii(File file) {
    try (FileInputStream input = new FileInputStream(file)) {
      byte[] buf = new byte[512];
      int n = input.read(buf);
      return n <= 0 ? "" : new String(buf, 0, n, StandardCharsets.US_ASCII);
    } catch (IOException ignored) {
      return "";
    }
  }
}
