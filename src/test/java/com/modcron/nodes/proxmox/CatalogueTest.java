// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types. */
class CatalogueTest {

  /** The words the glossary avoids for a guest: VM, CT, LXC and QEMU as names (not explanations). */
  static final Pattern AVOIDED = Pattern.compile("\\b(VMs?|CTs?|LXC containers?|vm id|guest id)\\b");

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(
                ProxmoxStatus.class,
                ProxmoxList.class,
                ProxmoxPower.class,
                ProxmoxSnapshot.class,
                ProxmoxCall.class,
                ProxmoxServer.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types)
        .extracting(NodeTypeInfo::id)
        .containsExactlyInAnyOrder("proxmox-status", "proxmox-list", "proxmox-power", "proxmox-snapshot", "proxmox-call");
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("proxmox");
      assertThat(t.icon()).as(t.id()).isNotBlank();
      assertThat(t.description()).as(t.id()).contains("Not yet tried against a real Proxmox server");
      assertThat(t.kind()).isEqualTo("processing");
      var server = t.fields().stream().filter(f -> f.name().equals("server")).findFirst().orElseThrow();
      assertThat(server.kind()).isEqualTo("service");
      assertThat(server.serviceType()).isEqualTo("proxmox-server");
      assertThat(server.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
      }
    }
  }

  @Test
  void noNodeTypeOffersToSkipTheCertificateCheck() {
    for (NodeTypeInfo t : load()) {
      assertThat(t.fields()).as(t.id()).noneMatch(f -> f.name().toLowerCase().contains("tls") || f.name().toLowerCase().contains("verify") || f.name().toLowerCase().contains("insecure"));
    }
  }

  @Test
  void noNodeTypeSaysItSkipsTlsChecks() {
    var config = java.util.Map.of("server", "pve", "what", "virtual machine", "vmid", "100");
    assertThat(new ProxmoxStatus().skipsTlsChecks(com.modcron.node.Configs.build(ProxmoxStatus.Config.class, config), null)).isFalse();
    assertThat(new ProxmoxCall().skipsTlsChecks(com.modcron.node.Configs.build(ProxmoxCall.Config.class, java.util.Map.of("server", "pve", "path", "/version")), null)).isFalse();
  }

  @Test
  void theServiceHoldsTheTokenSecretAsASecretAndTheFingerprintAsAnOption() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(ProxmoxServer.class).build();
    engine.start();
    try {
      var s =
          engine.monitor().serviceTypes().stream()
              .filter(x -> x.id().equals("proxmox-server"))
              .findFirst()
              .orElseThrow();
      assertThat(s.fields()).extracting("name").containsExactly("address", "tokenId", "tokenSecret", "certificateFingerprint");
      assertThat(s.fields().get(2).kind()).isEqualTo("secret");
      assertThat(s.fields().get(2).required()).isTrue();
      assertThat(s.fields().get(3).required()).isFalse();
      for (var f : s.fields()) {
        assertThat(f.help()).as(f.name()).isNotBlank();
      }
      assertThat(s.fields().get(2).help())
          .contains("The secret Proxmox showed once when the token was made (a UUID).")
          .contains("encrypted secrets file")
          .doesNotContain("secrets store")
          .contains("never shown again, never written to a log line, an error or a Modcron message");
      assertThat(s.fields().get(3).help()).contains("There is no way to accept any certificate");
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void textsUseTheGlossarysWords() {
    for (NodeTypeInfo t : load()) {
      check(t.id(), t.description());
      for (var f : t.fields()) {
        check(t.id() + "." + f.name(), f.label() + " / " + f.help());
        if (f.fields() != null) {
          for (var g : f.fields()) {
            check(t.id() + "." + f.name() + "." + g.name(), g.label() + " / " + g.help());
          }
        }
      }
    }
  }

  private static void check(String where, String text) {
    var m = AVOIDED.matcher(text);
    if (m.find()) {
      throw new AssertionError(where + ": '" + m.group() + "' is a word the glossary avoids, in: " + text);
    }
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}
