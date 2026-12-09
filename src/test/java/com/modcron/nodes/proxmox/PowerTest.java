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

class PowerTest {
  Pve pve;

  @BeforeEach
  void fake() throws Exception {
    pve = Pve.start();
  }

  @AfterEach
  void close() {
    pve.close();
  }

  static final String PATH_POWER = "/nodes/pve1/qemu/100/status/shutdown";

  @Test
  void aGracefulShutdownWithATimeLimitReturnsTheTaskId() {
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "shutdown", "timeoutSeconds", 90, "forceStop", true)).start()) {
      h.send("{\"keep\":1}");
      Message out = h.next("out");
      JsonNode r = out.payload().path("proxmox");
      assertThat(r.path("upid").asString()).startsWith("UPID:pve1:");
      assertThat(r.path("node").asString()).isEqualTo("pve1");
      assertThat(r.path("vmid").asLong()).isEqualTo(100);
      assertThat(r.path("kind").asString()).isEqualTo("virtual machine");
      assertThat(r.path("waited").asBoolean()).isFalse();
      assertThat(out.payload().path("keep").asInt()).isEqualTo(1);
      var posts = pve.fake.seen("POST", ".*/status/shutdown");
      assertThat(posts).hasSize(1);
      // the parameters are in the body, as Proxmox's documentation shows, not in the query
      assertThat(posts.getFirst().form()).containsEntry("timeout", "90").containsEntry("forceStop", "1");
      assertThat(posts.getFirst().query()).isEmpty();
      assertThat(pve.fake.guests.get(100L).status).isEqualTo("stopped");
      // the node was found by asking where the guest is
      assertThat(pve.fake.seen("GET", "/cluster/resources")).hasSize(1);
      assertThat(h.log()).anyMatch(l -> l.contains("Connected to Proxmox VE 8.3.2"));
    }
  }

  @Test
  void aNamedProxmoxNodeNeedsNoLookup() {
    try (NodeHarness h = pve.power(Map.of("node", "pve1", "vmid", "100", "action", "stop")).start()) {
      h.send("{}");
      h.next("out");
      assertThat(pve.fake.seen("GET", "/cluster/resources")).isEmpty();
      assertThat(pve.fake.seen("POST", ".*/status/stop")).hasSize(1);
      assertThat(pve.fake.seen("POST", ".*/status/stop").getFirst().form()).isEmpty();
    }
  }

  @Test
  void aContainerAndTheIdFromThePayload() {
    try (NodeHarness h =
        pve.power(Map.of("kind", "container", "vmid", "{{payload.id}}", "action", "reboot")).start()) {
      h.send("{\"id\":200}");
      Message out = h.next("out");
      assertThat(out.payload().path("proxmox").path("kind").asString()).isEqualTo("container");
      var posts = pve.fake.seen("POST", "/nodes/pve1/lxc/200/status/reboot");
      assertThat(posts).hasSize(1);
      assertThat(posts.getFirst().form()).containsEntry("timeout", "60");
    }
  }

  @Test
  void waitingForTheTaskSaysHowItEnded() {
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "shutdown", "waitForTask", true, "waitSeconds", 30)).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("finished").asBoolean()).isTrue();
      assertThat(r.path("ok").asBoolean()).isTrue();
      assertThat(r.path("exitstatus").asString()).isEqualTo("OK");
      assertThat(r.path("summary").asString()).contains("ended OK");
      assertThat(r.path("upid").asString()).startsWith("UPID:");
      // 2 looks running, then stopped: 3 looks
      assertThat(pve.fake.seen("GET", ".*/tasks/.*/status")).hasSize(3);
    }
  }

  @Test
  void aTaskThatEndsWithWarningsIsOkWithTheWarningsSaid() {
    pve.fake.nextTaskExit("WARNINGS: 1");
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "start", "waitForTask", true)).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("ok").asBoolean()).isTrue();
      assertThat(r.path("warnings").asBoolean()).isTrue();
      assertThat(r.path("summary").asString()).contains("warnings").contains("WARNINGS: 1");
    }
  }

  @Test
  void aFailedTaskGoesToTheErrorOutputWithItsExitStatusInWords() {
    pve.fake.nextTaskExit("VM quit/powerdown failed - got timeout");
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "shutdown", "waitForTask", true)).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("ended with an error: VM quit/powerdown failed - got timeout")
          .contains("UPID:pve1:")
          .contains("GET /nodes/pve1/tasks/");
    }
  }

  @Test
  void aTaskStillRunningWhenTheWaitIsUpIsSaidWithHowToCheckIt() {
    pve.fake.taskLooks(1000);
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "shutdown", "waitForTask", true, "waitSeconds", 5)).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("did not end within the 5 s")
          .contains("keeps running at Proxmox")
          .contains("UPID:pve1:")
          .contains("/status");
      assertThat(pve.fake.seen("POST", ".*/status/shutdown")).hasSize(1);
    }
  }

  @Test
  void aLostAnswerIsNeverSentAgainAndSaysItMayHaveBeenCarriedOut() {
    pve.fake.onNext("POST .*/status/shutdown", FakePve.Fault.dropAfterDoing());
    try (NodeHarness h = pve.power(Map.of("vmid", "100", "action", "shutdown")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("may or may not have been carried out")
          .contains("not repeated")
          .contains("Proxmox Status");
      // it happened, and happened once
      assertThat(pve.fake.seen("POST", ".*/status/shutdown")).hasSize(1);
      assertThat(pve.fake.guests.get(100L).status).isEqualTo("stopped");
    }
  }

  @Test
  void aConnectionDroppedBeforeAnythingIsDoneIsAlsoNotRepeated() {
    pve.fake.onNext("POST .*/status/start", FakePve.Fault.drop());
    try (NodeHarness h = pve.power(Map.of("node", "pve1", "vmid", "101", "action", "start")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may or may not have been carried out");
      assertThat(pve.fake.seen("POST", ".*/status/start")).hasSize(1);
    }
  }

  @Test
  void aServerThatGoesSilentIsGivenUpOnInWords() {
    pve.fake.onNext("POST .*/status/start", FakePve.Fault.silent());
    try (NodeHarness h =
        pve.call(
                Map.of(
                    "method", "POST", "path", "/nodes/pve1/qemu/101/status/start", "timeoutSeconds", 1))
            .start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("did not answer within 1 s").contains("may or may not have been carried out");
      assertThat(pve.fake.seen("POST", ".*/status/start")).hasSize(1);
    }
  }

  @Test
  void aRefusedPrivilegeNamesTheMissingOne() {
    pve.fake.deny("VM.PowerMgmt");
    try (NodeHarness h = pve.power(Map.of("vmid", "100", "action", "shutdown")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("403")
          .contains("VM.PowerMgmt is missing on /vms/100")
          .contains("privilege separation");
      assertThat(what).doesNotContain("may or may not");
    }
  }

  @Test
  void aRefusedPrivilegeWithoutProxmoxNamingItGetsTheNodesOwnHint() {
    pve.fake.onNext("POST .*/status/shutdown", FakePve.Fault.reply(403, "{\"data\":null}"));
    try (NodeHarness h = pve.power(Map.of("vmid", "100", "action", "shutdown")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("did not say which privilege").contains("VM.PowerMgmt on /vms/100");
    }
  }

  @Test
  void aParameterProxmoxRefusesIsSaidWithItsName() {
    // a container's stop takes no time limit; Call can send one, and Proxmox's schema refuses it
    try (NodeHarness h =
        pve.call(
                Map.of(
                    "method",
                    "POST",
                    "path",
                    "/nodes/pve1/lxc/200/status/stop",
                    "parameters",
                    java.util.List.of(Map.of("name", "timeout", "value", "5"))))
            .start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what)
          .contains("400")
          .contains("Parameter verification failed")
          .contains("timeout: property is not defined in schema");
    }
  }

  @Test
  void aProxmoxErrorIsSaidInProxmoxsWords() {
    try (NodeHarness h = pve.power(Map.of("node", "pve1", "vmid", "999", "action", "start")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("500").contains("Configuration file 'nodes/pve1/qemu-server/999.conf' does not exist");
    }
  }

  @Test
  void a595IsSaidAsTheNodeNotBeingReachable() {
    pve.fake.onNext(
        "POST .*/status/start",
        FakePve.Fault.reply(595, "{\"data\":null,\"message\":\"No route to host\\n\"}"));
    try (NodeHarness h = pve.power(Map.of("node", "pve2", "vmid", "102", "action", "start")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("595").contains("No route to host").contains("may be down");
    }
  }

  @Test
  void aWrongKindForTheIdIsSaid() {
    try (NodeHarness h = pve.power(Map.of("kind", "container", "vmid", "100", "action", "start")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what())
          .contains("no container with the ID 100")
          .contains("has a virtual machine with that ID");
    }
  }

  @Test
  void anIdProxmoxDoesNotHaveIsSaid() {
    try (NodeHarness h = pve.power(Map.of("vmid", "777", "action", "start")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("no virtual machine with the ID 777").contains("VM.Audit");
    }
  }

  @Test
  void badInputIsSaidInWords() {
    try (NodeHarness h = pve.power(Map.of("vmid", "{{payload.id}}", "action", "start")).start()) {
      h.send("{\"id\":\"abc\"}");
      assertThat(h.nextError().error().what()).contains("is a whole number, not 'abc'");
      h.send("{\"id\":5}");
      assertThat(h.nextError().error().what()).contains("from 100 to 999999999");
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("There is no ID");
    }
    try (NodeHarness h = pve.power(Map.of("node", "{{payload.n}}", "vmid", "100", "action", "start")).start()) {
      h.send("{\"n\":\"../../x\"}");
      assertThat(h.nextError().error().what()).contains("is not a Proxmox node name");
      assertThat(pve.fake.seen("POST", ".*")).isEmpty();
    }
  }

  @Test
  void simulatedReadsTheStateAndSendsNothingThatChanges() {
    try (NodeHarness h =
        pve.power(Map.of("vmid", "100", "action", "shutdown", "waitForTask", true)).simulating(true).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("currentStatus").asString()).isEqualTo("running");
      assertThat(r.path("request").asString()).startsWith("POST /nodes/pve1/qemu/100/status/shutdown");
      assertThat(r.path("summary").asString()).contains("Simulated: would shut down the virtual machine 100").contains("nothing was sent");
      assertThat(pve.fake.seen("POST", ".*")).isEmpty();
      assertThat(pve.fake.guests.get(100L).status).isEqualTo("running");
      assertThat(h.log()).anyMatch(l -> l.contains("Simulated: would shut down"));
    }
  }

  @Test
  void theTokenSecretIsInNoLogLineNoErrorAndNoResult() {
    pve.fake.deny("VM.PowerMgmt");
    try (NodeHarness h = pve.power(Map.of("vmid", "100", "action", "start")).start()) {
      h.send("{}");
      Message err = h.nextError();
      assertThat(err.error().what()).doesNotContain(FakePve.SECRET);
      assertThat(String.join("\n", h.log())).doesNotContain(FakePve.SECRET);
    }
  }
}
