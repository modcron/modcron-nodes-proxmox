// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** A certificate is trusted by its fingerprint or by the server's authorities, never by default. */
class TlsTest {
  Pve pve;

  @BeforeEach
  void fake() throws Exception {
    pve = Pve.start();
  }

  @AfterEach
  void close() {
    pve.close();
  }

  Message statusWith(String fingerprint) {
    try (NodeHarness h =
        pve.with(ProxmoxStatus.class, Map.of("server", "pve", "what", "Proxmox node", "node", "pve1"), pve.server(fingerprint))
            .start()) {
      h.send("{}");
      return h.next("out");
    }
  }

  String errorWith(String fingerprint, Map<String, ?> config) {
    try (NodeHarness h = pve.with(ProxmoxStatus.class, config, pve.server(fingerprint)).start()) {
      h.send("{}");
      return h.nextError().error().what();
    }
  }

  static final Map<String, ?> NODE = Map.of("server", "pve", "what", "Proxmox node", "node", "pve1");

  @Test
  void theFingerprintAsProxmoxShowsItIsTrusted() {
    assertThat(statusWith(pve.fake.fingerprint()).payload().path("proxmox").path("node").asString()).isEqualTo("pve1");
  }

  @Test
  void theFingerprintInOtherFormsIsTrustedToo() {
    assertThat(statusWith(pve.fake.fingerprintPlain()).payload().has("proxmox")).isTrue();
    assertThat(statusWith("SHA256:" + pve.fake.fingerprint().toLowerCase()).payload().has("proxmox")).isTrue();
    assertThat(statusWith("  " + pve.fake.fingerprint() + "  ").payload().has("proxmox")).isTrue();
  }

  @Test
  void aDifferentCertificateIsRefusedSayingBothFingerprintsAndThatNothingWasSent() throws Exception {
    TestCert other = TestCert.make("someone.else");
    String what = errorWith(other.fingerprint(), NODE);
    assertThat(what)
        .contains("did not present the certificate the service 'pve' trusts")
        .contains("the server presented a certificate with the fingerprint " + pve.fake.fingerprint())
        .contains("the one trusted has the fingerprint " + other.fingerprint())
        .contains("Nothing was sent")
        .contains("intercepting");
    assertThat(pve.fake.seen).isEmpty(); // no request reached the server
  }

  @Test
  void aMismatchIsRefusedAtOnceNotAfterTheKitsWaitsAndTries() throws Exception {
    TestCert other = TestCert.make("someone.else");
    long t0 = System.nanoTime();
    errorWith(other.fingerprint(), NODE);
    // a read is tried again with waits of 1, 2, 4, 8 s after a lost connection; a refused
    // certificate is refused again, so it is said at once
    assertThat((System.nanoTime() - t0) / 1_000_000_000.0).isLessThan(8.0);
  }

  @Test
  void aChangeIsNotLabelledMayHaveBeenCarriedOutWhenTheCertificateWasRefused() throws Exception {
    TestCert other = TestCert.make("someone.else");
    String what =
        errorWith(other.fingerprint(), Map.of("server", "pve", "what", "virtual machine", "vmid", "100", "node", "pve1"));
    assertThat(what).doesNotContain("may or may not");
    try (NodeHarness h =
        pve.with(
                Pve.QuickPower.class,
                Map.of("server", "pve", "node", "pve1", "vmid", "100", "action", "stop"),
                pve.server(other.fingerprint()))
            .start()) {
      h.send("{}");
      String w = h.nextError().error().what();
      assertThat(w).contains("Nothing was sent").doesNotContain("may or may not");
    }
    assertThat(pve.fake.seen).isEmpty();
  }

  @Test
  void aRenewedCertificateIsRefusedUntilItsNewFingerprintIsGiven() throws Exception {
    assertThat(statusWith(pve.fake.fingerprint()).payload().has("proxmox")).isTrue();
    String old = pve.fake.fingerprint();
    pve.fake.renewCertificate();
    String what = errorWith(old, NODE);
    assertThat(what).contains(old).contains(pve.fake.fingerprint()).contains("renewed or replaced");
    assertThat(statusWith(pve.fake.fingerprint()).payload().has("proxmox")).isTrue();
  }

  @Test
  void withoutAFingerprintASelfSignedCertificateIsRefusedWithWhatToDo() {
    String what = errorWith(null, NODE);
    assertThat(what)
        .contains("Modcron does not trust the certificate of the Proxmox server at " + pve.fake.address())
        .contains("not signed by an authority")
        .contains("copy its SHA-256 fingerprint")
        .contains("Trusted certificate fingerprint")
        .contains("Nothing was sent");
    assertThat(pve.fake.seen).isEmpty();
  }

  @Test
  void withoutAFingerprintAWrongCertificateIsNotAcceptedByAnyMeans() {
    // an empty or blank fingerprint is no fingerprint: the same refusal
    assertThat(errorWith("   ", NODE)).contains("does not trust the certificate");
  }

  @Test
  void aFingerprintThatIsNotOneIsSaidAtDraftTimeAndAtRunTime() {
    String what = errorWith("not-a-fingerprint", NODE);
    assertThat(what).contains("The Proxmox server service 'pve'").contains("SHA-256 fingerprint: 64 hex digits");
    assertThatThrownBy(() -> PinnedTrust.parse("AB:CD")).hasMessageContaining("64 hex digits");
    assertThat(pve.fake.seen).isEmpty();
  }

  @Test
  void anHttpAddressIsRefusedBecauseTheTokenTravelsWithEveryCall() {
    ProxmoxServer http = new ProxmoxServer("http://127.0.0.1:8006", FakePve.TOKEN_ID, FakePve.SECRET, null);
    try (NodeHarness h = pve.with(ProxmoxStatus.class, NODE, http).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("only https is accepted");
    }
  }

  @Test
  void aRefusedCertificateRaisesTheAlarmWhenTheNodeStartsAndTheSecretIsNeverShown() throws Exception {
    TestCert other = TestCert.make("someone.else");
    try (NodeHarness h = pve.with(ProxmoxStatus.class, NODE, pve.server(other.fingerprint())).start()) {
      assertThat(h.awaitAlarm().text()).contains("did not present the certificate");
      assertThat(String.join("\n", h.log())).doesNotContain(FakePve.SECRET);
    }
  }

  @Test
  void aRefusedTokenRaisesTheAlarmAndIsSaidInWords() {
    ProxmoxServer bad = new ProxmoxServer(pve.fake.address(), FakePve.TOKEN_ID, "00000000-0000-0000-0000-000000000000", pve.fake.fingerprint());
    try (NodeHarness h = pve.with(ProxmoxStatus.class, NODE, bad).start()) {
      assertThat(h.awaitAlarm().text()).contains("401").contains("does not accept the API token").contains("'pve'");
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("401").contains("token ID and secret").doesNotContain("00000000-0000");
    }
  }

  @Test
  void theAddressMayCarryTheApiPathOrASlashAndStillGoesToTheRightPlace() {
    for (String address : new String[] {pve.fake.address() + "/", pve.fake.address() + "/api2/json"}) {
      ProxmoxServer s = new ProxmoxServer(address, FakePve.TOKEN_ID, FakePve.SECRET, pve.fake.fingerprint());
      try (NodeHarness h = pve.with(ProxmoxStatus.class, NODE, s).start()) {
        h.send("{}");
        assertThat(h.next("out").payload().has("proxmox")).isTrue();
      }
    }
  }

  @Test
  void aTokenIdOfTheWrongFormIsSaid() {
    ProxmoxServer s = new ProxmoxServer(pve.fake.address(), "modcron", FakePve.SECRET, pve.fake.fingerprint());
    try (NodeHarness h = pve.with(ProxmoxStatus.class, NODE, s).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("user@realm!tokenname");
    }
  }

  @Test
  void theServiceNeverPrintsItsSecret() {
    assertThat(pve.server().toString()).doesNotContain(FakePve.SECRET);
  }
}
