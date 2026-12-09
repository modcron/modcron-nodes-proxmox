// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class SnapshotTest {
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
  void listWithoutProxmoxsCurrentAndWithATime() {
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "list")).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("count").asInt()).isEqualTo(1);
      JsonNode s = r.path("items").get(0);
      assertThat(s.path("name").asString()).isEqualTo("before-upgrade");
      assertThat(s.path("description").asString()).isEqualTo("first");
      assertThat(s.path("time").asString()).startsWith("2025-12-06");
    }
  }

  @Test
  void createWithDescriptionAndMemoryAndWaitingForTheTask() {
    try (NodeHarness h =
        pve.snapshot(
                Map.of(
                    "vmid", "100", "operation", "create", "snapshot", "snap-{{payload.n}}",
                    "description", "taken by a flow", "includeMemory", true, "waitForTask", true))
            .start()) {
      h.send("{\"n\":7}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("ok").asBoolean()).isTrue();
      assertThat(r.path("snapshot").asString()).isEqualTo("snap-7");
      assertThat(r.path("operation").asString()).isEqualTo("create");
      var posts = pve.fake.seen("POST", "/nodes/pve1/qemu/100/snapshot");
      assertThat(posts).hasSize(1);
      assertThat(posts.getFirst().form())
          .containsEntry("snapname", "snap-7")
          .containsEntry("description", "taken by a flow")
          .containsEntry("vmstate", "1");
    }
  }

  @Test
  void aContainerSnapshotCarriesNoMemoryParameter() {
    try (NodeHarness h =
        pve.snapshot(Map.of("kind", "container", "vmid", "200", "operation", "create", "snapshot", "nightly")).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("upid").asString()).contains("vzsnapshot");
      assertThat(pve.fake.seen("POST", "/nodes/pve1/lxc/200/snapshot").getFirst().form()).containsOnlyKeys("snapname");
    }
  }

  @Test
  void rollbackAndStartAfter() {
    try (NodeHarness h =
        pve.snapshot(Map.of("vmid", "100", "operation", "rollback", "snapshot", "before-upgrade", "startAfterRollback", true)).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("upid").asString()).contains("qmrollback");
      var posts = pve.fake.seen("POST", "/nodes/pve1/qemu/100/snapshot/before-upgrade/rollback");
      assertThat(posts).hasSize(1);
      assertThat(posts.getFirst().form()).containsEntry("start", "1");
    }
  }

  @Test
  void deleteWithForce() {
    try (NodeHarness h =
        pve.snapshot(Map.of("vmid", "100", "operation", "delete", "snapshot", "before-upgrade", "forceDelete", true, "waitForTask", true)).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("ok").asBoolean()).isTrue();
      var deletes = pve.fake.seen("DELETE", "/nodes/pve1/qemu/100/snapshot/before-upgrade");
      assertThat(deletes).hasSize(1);
      assertThat(deletes.getFirst().query()).containsEntry("force", "1");
    }
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "list")).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("count").asInt()).isZero();
    }
  }

  @Test
  void aDeleteWhoseAnswerWasLostIsNotSentAgainThoughTheKitWouldRepeatADelete() {
    pve.fake.onNext("DELETE .*", FakePve.Fault.dropAfterDoing());
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "delete", "snapshot", "before-upgrade")).start()) {
      h.send("{}");
      String what = h.nextError().error().what();
      assertThat(what).contains("may or may not have been carried out").contains("Proxmox Snapshot node (list)");
      assertThat(pve.fake.seen("DELETE", ".*")).hasSize(1);
    }
  }

  @Test
  void aRollbackWhoseAnswerWasLostIsNotSentAgain() {
    pve.fake.onNext("POST .*rollback", FakePve.Fault.dropAfterDoing());
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "rollback", "snapshot", "before-upgrade")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("may or may not have been carried out");
      assertThat(pve.fake.seen("POST", ".*rollback")).hasSize(1);
    }
  }

  @Test
  void aSnapshotThatIsNotThereOrIsThereAlreadyIsSaidInProxmoxsWords() {
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "rollback", "snapshot", "nope")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("500").contains("snapshot 'nope' does not exist");
    }
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "create", "snapshot", "before-upgrade")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("snapshot name 'before-upgrade' already exists");
    }
  }

  @Test
  void aNameProxmoxWouldRefuseIsSaidBeforeAnythingIsSent() {
    for (String bad : new String[] {"has space", "1abc", "a.b", "x", "current", "a".repeat(41)}) {
      try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "create", "snapshot", "{{payload.n}}")).start()) {
        h.send("{\"n\":\"" + bad + "\"}");
        assertThat(h.nextError().error().what()).as(bad).containsAnyOf("is not a snapshot name Proxmox takes", "'current' is Proxmox's name");
      }
    }
    assertThat(pve.fake.seen("POST", ".*")).isEmpty();
  }

  @Test
  void aMissingPrivilegeIsNamed() {
    pve.fake.deny("VM.Snapshot");
    try (NodeHarness h = pve.snapshot(Map.of("vmid", "100", "operation", "create", "snapshot", "abc")).start()) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("VM.Snapshot is missing on /vms/100");
    }
  }

  @Test
  void simulatedItListsAndSaysWhatWouldHappenToWhichSnapshot() {
    try (NodeHarness h =
        pve.snapshot(Map.of("vmid", "100", "operation", "rollback", "snapshot", "before-upgrade")).simulating(true).start()) {
      h.send("{}");
      JsonNode r = h.next("out").payload().path("proxmox");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("exists").asBoolean()).isTrue();
      assertThat(r.path("summary").asString()).contains("would roll back to the snapshot before-upgrade").contains("it exists");
      assertThat(pve.fake.seen("POST", ".*")).isEmpty();
    }
    try (NodeHarness h =
        pve.snapshot(Map.of("vmid", "100", "operation", "create", "snapshot", "before-upgrade")).simulating(true).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("summary").asString()).contains("it exists already, so Proxmox would refuse");
    }
    try (NodeHarness h =
        pve.snapshot(Map.of("vmid", "100", "operation", "delete", "snapshot", "gone")).simulating(true).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("proxmox").path("summary").asString()).contains("it does not exist, so Proxmox would refuse");
      assertThat(pve.fake.seen("DELETE", ".*")).isEmpty();
    }
  }

  @Test
  void theDraftCheckSaysWhatIsWrong() {
    var c =
        new ProxmoxSnapshot.Config("pve", "container", null, "5", "create", "bad name", null, true, null, null, null, 0, "x");
    assertThat(new ProxmoxSnapshot().validate(c, null))
        .extracting(p -> p.field())
        .contains("vmid", "snapshot", "includeMemory", "waitSeconds", "resultPath");
  }
}
