// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class CallTest {
  Pve pve;

  @BeforeEach
  void fake() throws Exception {
    pve = Pve.start();
  }

  @AfterEach
  void close() {
    pve.close();
  }

  @Test
  void aGetWithParametersInTheQuery() {
    try (NodeHarness h =
        pve.call(Map.of("path", "/cluster/resources", "parameters", List.of(Map.of("name", "type", "value", "{{payload.t}}")))).start()) {
      h.send("{\"t\":\"node\"}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.isArray()).isTrue();
      assertThat(r.size()).isEqualTo(2);
      assertThat(pve.fake.seen("GET", "/cluster/resources").getFirst().query()).containsEntry("type", "node");
    }
  }

  @Test
  void aPostWithParametersInTheBodyAndTheTaskWaitedFor() {
    try (NodeHarness h =
        pve.call(
                Map.of(
                    "method", "POST", "path", "/nodes/{{payload.node}}/qemu/100/snapshot", "waitForTask", true,
                    "parameters", List.of(Map.of("name", "snapname", "value", "from-call"))))
            .start()) {
      h.send("{\"node\":\"pve1\"}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("ok").asBoolean()).isTrue();
      assertThat(r.path("upid").asString()).startsWith("UPID:pve1:");
      var posts = pve.fake.seen("POST", "/nodes/pve1/qemu/100/snapshot");
      assertThat(posts.getFirst().form()).containsEntry("snapname", "from-call");
      assertThat(posts.getFirst().query()).isEmpty();
    }
  }

  @Test
  void withoutWaitingTheTaskIdIsTheResult() {
    try (NodeHarness h =
        pve.call(Map.of("method", "POST", "path", "/nodes/pve1/qemu/101/status/start")).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").asString()).startsWith("UPID:pve1:");
    }
  }

  @Test
  void parametersFromAnObjectInThePayloadWithBooleansAsOneAndZeroAndRowsWinning() {
    try (NodeHarness h =
        pve.call(
                Map.of(
                    "method", "POST", "path", "/nodes/pve1/qemu/100/status/shutdown",
                    "parametersFrom", "payload.params",
                    "parameters", List.of(Map.of("name", "timeout", "value", "30"))))
            .start()) {
      h.send("{\"params\":{\"forceStop\":true,\"keepActive\":false,\"timeout\":99,\"skiplock\":null}}");
      h.next("out");
      assertThat(pve.fake.seen("POST", ".*/shutdown").getFirst().form())
          .containsEntry("forceStop", "1")
          .containsEntry("keepActive", "0")
          .containsEntry("timeout", "30")
          .doesNotContainKey("skiplock");
    }
  }

  @Test
  void aParameterThatIsAnObjectIsSaid() {
    try (NodeHarness h =
        pve.call(Map.of("method", "PUT", "path", "/nodes/pve1/qemu/100/config", "parametersFrom", "payload.p")).start()) {
      h.send("{\"p\":{\"memory\":{\"a\":1}}}");
      assertThat(h.nextError().error().what()).contains("'memory' is an object");
      h.send("{\"p\":5}");
      assertThat(h.nextError().error().what()).contains("is not an object");
      assertThat(pve.fake.seen("PUT", ".*")).isEmpty();
    }
  }

  @Test
  void aPutIsSentOnceEvenAfterALostAnswer() {
    pve.fake.onNext("PUT .*", FakePve.Fault.dropAfterDoing());
    try (NodeHarness h =
        pve.call(Map.of("method", "PUT", "path", "/nodes/pve1/qemu/100/config", "parameters", List.of(Map.of("name", "memory", "value", "4096")))).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may or may not have been carried out").contains("before sending it again");
      assertThat(pve.fake.seen("PUT", ".*")).hasSize(1);
    }
  }

  @Test
  void aPathProxmoxDoesNotHaveIsSaid() {
    try (NodeHarness h = pve.call(Map.of("path", "/nodes/pve1/nothing")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("501").contains("not found");
    }
  }

  @Test
  void pathsThatWouldLeaveTheApiOrCarryAQueryAreRefusedBeforeAnythingIsSent() {
    for (String bad : new String[] {"nodes", "//evil.example/x", "/nodes/../access/users", "/a/%2e%2e/b", "/x?y=1", "/x#y", "/a b", "/a%2fb"}) {
      try (NodeHarness h = pve.call(Map.of("path", "{{payload.p}}")).start()) {
        h.send("{\"p\":\"" + bad + "\"}");
        assertThat(h.nextError().error().what()).as(bad).isNotBlank();
      }
    }
    assertThat(pve.fake.seen.stream().filter(s -> !s.path().equals("/version"))).isEmpty();
  }

  @Test
  void theApiPathMayBeGivenWithItsPrefix() {
    try (NodeHarness h = pve.call(Map.of("path", "/api2/json/version")).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("version").asString()).isEqualTo("8.3.2");
    }
  }

  @Test
  void simulatedAGetRunsAndAChangeOnlySaysWhatItWouldDo() {
    try (NodeHarness h = pve.call(Map.of("path", "/version")).simulating(true).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("release").asString()).isEqualTo("8.3");
    }
    try (NodeHarness h =
        pve.call(
                Map.of("method", "DELETE", "path", "/nodes/pve1/qemu/100/snapshot/before-upgrade", "waitForTask", true,
                    "parameters", List.of(Map.of("name", "force", "value", "1"))))
            .simulating(true)
            .start()) {
      h.send("{}");
      Message out = h.next("out");
      JsonNode r = out.payload().path("proxmox");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("parameters").path("force").asString()).isEqualTo("1");
      assertThat(r.path("summary").asString()).contains("would call DELETE /nodes/pve1/qemu/100/snapshot/before-upgrade").contains("nothing was sent");
      assertThat(pve.fake.seen("DELETE", ".*")).isEmpty();
    }
  }

  @Test
  void anAnswerOverTheLimitIsRefusedInWords() {
    pve.fake.bulk(40_000); // about 8 MB with the others
    try (NodeHarness h = pve.call(Map.of("path", "/cluster/resources", "answerMib", 1)).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).containsIgnoringCase("larger than");
    }
  }

  @Test
  void theDraftCheckSaysWhatIsWrong() {
    var c =
        new ProxmoxCall.Config("pve", "PATCH", "nodes", List.of(new ProxmoxCall.Parameter("", "x"), new ProxmoxCall.Parameter("a", "1"), new ProxmoxCall.Parameter("a", "2")), "bad path!", null, 0, 0, 99, "x");
    assertThat(new ProxmoxCall().validate(c, null)).extracting(p -> p.field()).contains("method", "path", "parameters", "parametersFrom", "waitSeconds", "timeoutSeconds", "answerMib", "resultPath");
    // the words of each range check, as the draft shows them
    assertThat(new ProxmoxCall().validate(c, null))
        .filteredOn(p -> p.field().equals("answerMib"))
        .extracting(p -> p.message())
        .containsExactly("From 1 to 8 MB.")
        .noneMatch(m -> m.matches(".*[KMG]iB.*"));
    assertThat(new ProxmoxCall().validate(c, null))
        .filteredOn(p -> p.field().equals("timeoutSeconds") || p.field().equals("waitSeconds"))
        .extracting(p -> p.message())
        .allMatch(m -> m.startsWith("From 1 to ") && m.endsWith("."));
    var literal = new ProxmoxCall.Config("pve", "GET", "/a/../b", null, null, null, null, null, null, null);
    assertThat(new ProxmoxCall().validate(literal, null)).extracting(p -> p.field()).contains("path");
    var fine = new ProxmoxCall.Config("pve", "GET", "/nodes/{{payload.n}}/status", null, null, null, null, null, null, null);
    assertThat(new ProxmoxCall().validate(fine, null)).isEmpty();
  }
}
