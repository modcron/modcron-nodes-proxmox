// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class StatusAndListTest {
  Pve pve;

  @BeforeEach
  void fake() throws Exception {
    pve = Pve.start();
  }

  @AfterEach
  void close() {
    pve.close();
  }

  // ---------------------------------------------------------------- Proxmox Status

  @Test
  void aVirtualMachinesStatusIsFoundByItsIdWhereverItRuns() {
    try (NodeHarness h = pve.status(Map.of("vmid", "102")).start()) {
      h.send("{\"keep\":true}");
      Message out = h.next("out");
      JsonNode r = out.payload().path("proxmox");
      assertThat(r.path("name").asString()).isEqualTo("test1");
      assertThat(r.path("status").asString()).isEqualTo("stopped");
      assertThat(r.path("node").asString()).isEqualTo("pve2");
      assertThat(r.path("kind").asString()).isEqualTo("virtual machine");
      assertThat(r.path("maxmem").asLong()).isEqualTo(2147483648L);
      assertThat(out.payload().path("keep").asBoolean()).isTrue();
      assertThat(pve.fake.seen("GET", "/nodes/pve2/qemu/102/status/current")).hasSize(1);
    }
  }

  @Test
  void aContainersStatus() {
    try (NodeHarness h = pve.status(Map.of("what", "container", "vmid", "{{payload.id}}", "node", "pve1")).start()) {
      h.send("{\"id\":200}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("status").asString()).isEqualTo("running");
      assertThat(r.path("kind").asString()).isEqualTo("container");
      assertThat(pve.fake.seen("GET", "/cluster/resources")).isEmpty();
    }
  }

  @Test
  void aProxmoxNodesStatus() {
    try (NodeHarness h = pve.status(Map.of("what", "Proxmox node", "node", "pve1")).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("node").asString()).isEqualTo("pve1");
      assertThat(r.path("memory").path("total").asLong()).isEqualTo(17179869184L);
      assertThat(r.path("pveversion").asString()).startsWith("pve-manager/8.3.2");
    }
  }

  @Test
  void aProxmoxNodeThatDoesNotExistIsSaidInProxmoxsWords() {
    try (NodeHarness h = pve.status(Map.of("what", "Proxmox node", "node", "pve9")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("500").contains("hostname lookup 'pve9' failed");
    }
  }

  @Test
  void aMissingPrivilegeOnAReadIsNamed() {
    pve.fake.deny("Sys.Audit");
    try (NodeHarness h = pve.status(Map.of("what", "Proxmox node", "node", "pve1")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("Sys.Audit is missing on /nodes/pve1");
    }
  }

  @Test
  void aReadIsTriedAgainAfterALostConnection() {
    pve.fake.onNext("GET /nodes/pve1/status", FakePve.Fault.drop());
    try (NodeHarness h = pve.status(Map.of("what", "Proxmox node", "node", "pve1")).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("node").asString()).isEqualTo("pve1");
      assertThat(pve.fake.seen("GET", "/nodes/pve1/status")).hasSize(2);
    }
  }

  @Test
  void simulatedItReadsAllTheSame() {
    try (NodeHarness h = pve.status(Map.of("vmid", "100")).simulating(true).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("status").asString()).isEqualTo("running");
    }
  }

  @Test
  void simulatedAReadIsTriedOnceAndSaysWhatARealRunWouldDo() {
    pve.fake.onNext("GET /nodes/pve1/status", FakePve.Fault.reply(503, "{\"data\":null,\"message\":\"busy\\n\"}"));
    try (NodeHarness h = pve.status(Map.of("what", "Proxmox node", "node", "pve1")).simulating(true).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("503").contains("a real run would try again");
      assertThat(pve.fake.seen("GET", "/nodes/pve1/status")).hasSize(1);
    }
  }

  @Test
  void theDraftCheckSaysWhatIsWrong() {
    var c =
        new ProxmoxStatus.Config("pve", "Proxmox node", "", null, "payload.x");
    assertThat(new ProxmoxStatus().validate(c, null)).extracting(p -> p.field()).contains("node");
    var bad = new ProxmoxStatus.Config("pve", "virtual machine", "pve 1", "12", "x.y");
    assertThat(new ProxmoxStatus().validate(bad, null)).extracting(p -> p.field()).contains("node", "vmid", "resultPath");
  }

  // ---------------------------------------------------------------- Proxmox List

  JsonNode list(Map<String, ?> config, String in) {
    try (NodeHarness h = pve.list(config).start()) {
      h.send(in);
      return h.next("out").payload().path("proxmox");
    }
  }

  @Test
  void bothKindsOfGuestOrderedById() {
    JsonNode r = list(Map.of(), "{}");
    assertThat(r.path("count").asInt()).isEqualTo(4);
    assertThat(r.path("total").asInt()).isEqualTo(4);
    assertThat(r.path("truncated").asBoolean()).isFalse();
    assertThat(r.path("items").valueStream().map(i -> i.path("vmid").asLong())).containsExactly(100L, 101L, 102L, 200L);
    assertThat(pve.fake.seen("GET", "/cluster/resources").getFirst().query()).containsEntry("type", "vm");
  }

  @Test
  void onlyContainersOrOnlyMachines() {
    assertThat(list(Map.of("what", "containers"), "{}").path("items").valueStream().map(i -> i.path("name").asString()))
        .containsExactly("dns");
    assertThat(list(Map.of("what", "virtual machines"), "{}").path("count").asInt()).isEqualTo(3);
  }

  @Test
  void filtersByProxmoxNodeStatusNameAndTag() {
    assertThat(list(Map.of("node", "pve2"), "{}").path("items").valueStream().map(i -> i.path("vmid").asLong()))
        .containsExactly(102L);
    assertThat(list(Map.of("status", "Running"), "{}").path("count").asInt()).isEqualTo(2);
    assertThat(list(Map.of("name", "DB"), "{}").path("items").valueStream().map(i -> i.path("name").asString()))
        .containsExactly("db1");
    assertThat(list(Map.of("tag", "PROD"), "{}").path("count").asInt()).isEqualTo(2);
    assertThat(list(Map.of("tag", "pro"), "{}").path("count").asInt()).isZero(); // a tag, not part of one
    assertThat(list(Map.of("status", "{{payload.s}}", "tag", "prod"), "{\"s\":\"stopped\"}").path("items").valueStream()
            .map(i -> i.path("vmid").asLong()))
        .containsExactly(101L);
  }

  @Test
  void theListIsCutAtMostEntriesAndSaysHowManyMatched() {
    JsonNode r = list(Map.of("limit", 2), "{}");
    assertThat(r.path("count").asInt()).isEqualTo(2);
    assertThat(r.path("total").asInt()).isEqualTo(4);
    assertThat(r.path("truncated").asBoolean()).isTrue();
  }

  @Test
  void proxmoxNodesAndStorage() {
    JsonNode nodes = list(Map.of("what", "Proxmox nodes"), "{}");
    assertThat(nodes.path("items").valueStream().map(i -> i.path("node").asString())).containsExactly("pve1", "pve2");
    assertThat(list(Map.of("what", "Proxmox nodes", "status", "offline"), "{}").path("count").asInt()).isZero();
    JsonNode storage = list(Map.of("what", "storage", "node", "pve2"), "{}");
    assertThat(storage.path("items").valueStream().map(i -> i.path("storage").asString())).containsExactly("local");
    assertThat(storage.path("items").get(0).path("maxdisk").asLong()).isEqualTo(50000L);
  }

  @Test
  void theResultGoesWhereItIsToldAndTheRestOfThePayloadStays() {
    try (NodeHarness h = pve.list(Map.of("resultPath", "payload.guests", "what", "containers")).start()) {
      h.send("{\"a\":1}");
      Message out = h.next("out");
      assertThat(out.payload().path("a").asInt()).isEqualTo(1);
      assertThat(out.payload().path("guests").path("count").asInt()).isEqualTo(1);
    }
  }

  @Test
  void theDraftCheckSaysWhatIsWrongWithAList() {
    var bad = new ProxmoxList.Config("pve", "everything", "a/b", null, null, null, 0, "x");
    assertThat(new ProxmoxList().validate(bad, null)).extracting(p -> p.field()).contains("what", "node", "limit", "resultPath");
  }
}
