// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

/**
 * A self-signed test certificate for the stand-in Proxmox server, made when a test needs it with the
 * JDK's own {@code keytool}: a throwaway key, never committed, valid for 127.0.0.1 and localhost.
 */
final class TestCert {
  final SSLContext context;
  final byte[] sha256;

  private TestCert(SSLContext context, byte[] sha256) {
    this.context = context;
    this.sha256 = sha256;
  }

  /** {@code AB:CD:…}, as Proxmox shows a fingerprint. */
  String fingerprint() {
    return PinnedTrust.show(sha256);
  }

  static TestCert make(String commonName) throws Exception {
    Path dir = Files.createTempDirectory("pve-test-cert");
    try {
      Path store = dir.resolve("store.p12");
      String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
      Process p =
          new ProcessBuilder(
                  List.of(
                      keytool,
                      "-genkeypair",
                      "-alias",
                      "pve",
                      "-keyalg",
                      "EC",
                      "-groupname",
                      "secp256r1",
                      "-dname",
                      "CN=" + commonName,
                      "-ext",
                      "san=ip:127.0.0.1,dns:localhost",
                      "-validity",
                      "3650",
                      "-storetype",
                      "PKCS12",
                      "-keystore",
                      store.toString(),
                      "-storepass",
                      "changeit"))
              .redirectErrorStream(true)
              .start();
      String out = new String(p.getInputStream().readAllBytes());
      if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
        throw new IllegalStateException("keytool failed: " + out);
      }
      KeyStore ks = KeyStore.getInstance("PKCS12");
      try (InputStream in = Files.newInputStream(store)) {
        ks.load(in, "changeit".toCharArray());
      }
      X509Certificate cert = (X509Certificate) ks.getCertificate("pve");
      KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(ks, "changeit".toCharArray());
      SSLContext ctx = SSLContext.getInstance("TLS");
      ctx.init(kmf.getKeyManagers(), null, null);
      return new TestCert(ctx, MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()));
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
      }
    }
  }
}
