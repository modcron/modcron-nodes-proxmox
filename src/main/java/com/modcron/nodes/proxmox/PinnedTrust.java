// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import java.net.Socket;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Trusts one certificate, named by its SHA-256 fingerprint, and no other: the way to talk to a
 * server with a self-signed certificate without trusting anything else. The server's own
 * certificate (the first of the chain it sends) must hash to the fingerprint; who signed it, its
 * name and its dates are not looked at, as the fingerprint says exactly which certificate is meant.
 * It is never a way to accept any certificate: a different one fails the handshake, in words that
 * name both fingerprints.
 */
final class PinnedTrust extends X509ExtendedTrustManager {
  private final byte[] expected;

  private PinnedTrust(byte[] expected) {
    this.expected = expected;
  }

  /**
   * Reads a fingerprint as Proxmox shows it: 64 hex digits, with or without colons (or spaces), in
   * either case, optionally after {@code SHA256:} or {@code SHA-256:}.
   *
   * @throws IllegalArgumentException in words if it is not one
   */
  static byte[] parse(String text) {
    String t = text == null ? "" : text.strip();
    String lower = t.toLowerCase(Locale.ROOT);
    for (String prefix : new String[] {"sha256:", "sha-256:", "sha256 ", "sha-256 "}) {
      if (lower.startsWith(prefix)) {
        t = t.substring(prefix.length());
        break;
      }
    }
    String hex = t.replace(":", "").replace(" ", "").replace("-", "");
    if (hex.length() != 64 || !hex.chars().allMatch(c -> Character.digit(c, 16) >= 0)) {
      throw new IllegalArgumentException(
          "The trusted certificate fingerprint must be a SHA-256 fingerprint: 64 hex digits, with"
              + " or without colons, such as AB:CD:… as Proxmox shows it under System, Certificates");
    }
    return HexFormat.of().parseHex(hex);
  }

  /** {@code AB:CD:…}, the way Proxmox shows a fingerprint. */
  static String show(byte[] sha256) {
    return HexFormat.ofDelimiter(":").withUpperCase().formatHex(sha256);
  }

  static PinnedTrust of(String fingerprint) {
    return new PinnedTrust(parse(fingerprint));
  }

  /** An SSL context that trusts only this certificate. */
  SSLContext context() {
    try {
      SSLContext c = SSLContext.getInstance("TLS");
      c.init(null, new TrustManager[] {this}, null);
      return c;
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException("This Java has no TLS: " + e.getMessage(), e);
    }
  }

  private void check(X509Certificate[] chain) throws CertificateException {
    if (chain == null || chain.length == 0) {
      throw new CertificateException("the server presented no certificate");
    }
    byte[] got;
    try {
      got = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
    } catch (NoSuchAlgorithmException | CertificateEncodingException e) {
      throw new CertificateException("the server's certificate could not be read", e);
    }
    if (!MessageDigest.isEqual(got, expected)) {
      throw new CertificateException(
          "the server presented a certificate with the fingerprint "
              + show(got)
              + ", but the one trusted has the fingerprint "
              + show(expected));
    }
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType)
      throws CertificateException {
    check(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket)
      throws CertificateException {
    check(chain);
  }

  @Override
  public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
      throws CertificateException {
    check(chain);
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType)
      throws CertificateException {
    throw new CertificateException("this side is a client");
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
      throws CertificateException {
    throw new CertificateException("this side is a client");
  }

  @Override
  public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
      throws CertificateException {
    throw new CertificateException("this side is a client");
  }

  @Override
  public X509Certificate[] getAcceptedIssuers() {
    return new X509Certificate[0];
  }
}
