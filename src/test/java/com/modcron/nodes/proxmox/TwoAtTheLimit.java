// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * two at once: Proxmox List and Proxmox Call each read the resource index of a server with {@value
 * #GUESTS} guests (an answer as large as the largest a call reads, 8 MiB). Each must end in a result
 * or a refusal in words, never an exit. Prints what arrived; exits 0 when both ended so, 1 when not.
 */
public final class TwoAtTheLimit {
  static final int GUESTS = 30_000;

  private TwoAtTheLimit() {}

  /** Sends one Modcron message at start. */
  @NodeType(id = "proxmox-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "proxmox-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what)));
    }
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (FakePve pve = FakePve.start()) {
      pve.bulk(GUESTS);
      try (SmallServer server =
          SmallServer.start(
              ProxmoxList.class,
              ProxmoxCall.class,
              ProxmoxServer.class,
              Once.class,
              Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("pve", new ProxmoxServer(pve.address(), FakePve.TOKEN_ID, FakePve.SECRET, pve.fingerprint()));
        server.node("once-a", "proxmox-limit-once", Map.of());
        server.node("once-b", "proxmox-limit-once", Map.of());
        server.node("list", "proxmox-list", Map.of("server", "pve", "limit", 5000));
        server.node(
            "call",
            "proxmox-call",
            Map.of("server", "pve", "path", "/cluster/resources", "answerMib", 8));
        server.node("words-a", "proxmox-limit-words", Map.of());
        server.node("words-b", "proxmox-limit-words", Map.of());
        server.wire("once-a", "out", "list").toSink("list", "out");
        server.wire("once-b", "out", "call").toSink("call", "out");
        server.wire("list", "error", "words-a").toSink("words-a", "out");
        server.wire("call", "error", "words-b").toSink("words-b", "out");
        server.deploy(); // both read at once
        server.awaitArrived(2, Duration.ofSeconds(180));
        List<SmallServer.Arrived> arrived = server.arrived();
        int ended = 0;
        for (SmallServer.Arrived a : arrived) {
          if (a.payload().has("refused")) {
            System.out.println("Refused in words: " + a.payload().path("refused").asString());
            ended++;
          } else if (a.payload().path("proxmox").has("items")) {
            System.out.println(
                "List gave "
                    + a.payload().path("proxmox").path("count").asInt()
                    + " of "
                    + a.payload().path("proxmox").path("total").asInt()
                    + ", truncated="
                    + a.payload().path("proxmox").path("truncated").asBoolean());
            ended++;
          } else if (a.payload().path("proxmox").isArray()) {
            System.out.println("Call gave " + a.payload().path("proxmox").size() + " entries");
            ended++;
          }
        }
        ok = ended == 2;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}
