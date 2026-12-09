// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Proxmox List: the Proxmox nodes, virtual machines, containers or storage of a Proxmox server, one
 * list from the server's resource index, filtered here. It only reads, so a simulated run does the
 * same.
 */
@NodeType(
    id = "proxmox-list",
    name = "Proxmox List",
    category = "proxmox",
    icon = "list-details",
    simulateSafe = true,
    description =
        "Lists the Proxmox nodes (hosts), virtual machines, containers or storage of a Proxmox"
            + " server, with their status and resource use as Proxmox's resource index gives"
            + " them, for the whole cluster. Filter by Proxmox node, status, name (contains) and"
            + " tag; the list is cut at Most entries (default 500) and says how many matched. The"
            + " result is items (an array), count, total (all that matched) and truncated. It only"
            + " reads, so a simulated run does the same. Errors go to the error output in words."
            + Help.NOT_TRIED)
public class ProxmoxList implements ProcessNode<ProxmoxList.Config> {

  static final String VMS = "virtual machines";
  static final String CTS = "containers";
  static final String GUESTS = "virtual machines and containers";
  static final String NODES = "Proxmox nodes";
  static final String STORAGE = "storage";

  /** The most entries a list may be cut at. */
  static final int MAX_ENTRIES = 5000;

  static final int DEFAULT_ENTRIES = 500;

  /** The largest resource index read, in bytes. */
  static final long ANSWER_CAP = 8L * 1024 * 1024;

  public record Config(
      @Field(
              label = "Proxmox server",
              kind = FieldKind.SERVICE,
              serviceType = "proxmox-server",
              required = true,
              help = Help.SERVER)
          String server,
      @Field(
              label = "List",
              kind = FieldKind.SELECT,
              options = {GUESTS, VMS, CTS, NODES, STORAGE},
              defaultValue = "\"" + GUESTS + "\"",
              help =
                  "What to list: the Proxmox nodes (hosts) of the cluster, its virtual machines,"
                      + " its containers, both, or its storage.")
          String what,
      @Field(
              label = "Proxmox node",
              templates = true,
              help =
                  "Optional. Only entries on this Proxmox node, such as pve1 (for Proxmox nodes:"
                      + " only that one). May use {{path}}.")
          String node,
      @Field(
              label = "Status",
              templates = true,
              help =
                  "Optional. Only entries with this status, as Proxmox says it: running or stopped"
                      + " for guests; online or offline for Proxmox nodes; available for"
                      + " storage. May use {{path}}.")
          String status,
      @Field(
              label = "Name contains",
              templates = true,
              help =
                  "Optional. Only entries whose name has this text in it, upper or lower case."
                      + " May use {{path}}.")
          String name,
      @Field(
              label = "Tag",
              templates = true,
              showWhen = "what=" + GUESTS + "|" + VMS + "|" + CTS,
              help =
                  "Optional. Only guests that carry this tag (as set in Proxmox), upper or lower"
                      + " case. May use {{path}}.")
          String tag,
      @Field(
              label = "Most entries",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_ENTRIES,
              help =
                  "The list is cut after this many entries, 1 to 5000. The result says how many"
                      + " matched in all (total) and whether it was cut (truncated).")
          Integer limit,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload.proxmox\"",
              help =
                  "Where the list is written: an object with items, count, total and truncated. "
                      + Help.RESULT)
          String resultPath) {}

  private final Connection connection = new Connection();

  @Override
  public void start(NodeHost<Config> host) {
    connection.check(host, host.config().server());
  }

  @Override
  public void stop(NodeHost<Config> host) {
    connection.close();
  }

  static int limit(Config c) {
    int n = c.limit() == null ? DEFAULT_ENTRIES : c.limit();
    return Math.max(1, Math.min(MAX_ENTRIES, n));
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String what = Support.blank(c.what()) ? GUESTS : c.what().strip();
    String type =
        switch (what) {
          case NODES -> "node";
          case STORAGE -> "storage";
          default -> "vm";
        };
    String guestType = what.equals(VMS) ? "qemu" : what.equals(CTS) ? "lxc" : null;
    String node = Support.optionalNode(c.node(), in);
    String status = Support.text(c.status(), in).toLowerCase(Locale.ROOT);
    String name = Support.text(c.name(), in).toLowerCase(Locale.ROOT);
    String tag = Support.text(c.tag(), in).toLowerCase(Locale.ROOT);

    JsonNode all;
    try (Connection.Use use = connection.use(host, c.server(), ANSWER_CAP, null)) {
      all = use.api().get("/cluster/resources", java.util.Map.of("type", type), null);
    }
    List<ObjectNode> matched = new ArrayList<>();
    for (JsonNode r : all) {
      if (!(r instanceof ObjectNode o)) {
        continue;
      }
      if (guestType != null && !guestType.equals(o.path("type").asString(""))) {
        continue;
      }
      if (node != null && !node.equals(o.path("node").asString(""))) {
        continue;
      }
      if (!status.isEmpty() && !status.equals(o.path("status").asString("").toLowerCase(Locale.ROOT))) {
        continue;
      }
      if (!name.isEmpty() && !label(o).toLowerCase(Locale.ROOT).contains(name)) {
        continue;
      }
      if (!tag.isEmpty() && !hasTag(o, tag)) {
        continue;
      }
      matched.add(o);
    }
    matched.sort(order(what));
    int limit = limit(c);
    ArrayNode items = Support.F.arrayNode();
    for (int i = 0; i < matched.size() && i < limit; i++) {
      items.add(matched.get(i));
    }
    ObjectNode result = Support.F.objectNode();
    result.set("items", items);
    result.put("count", items.size());
    result.put("total", matched.size());
    result.put("truncated", matched.size() > items.size());
    connection.worked(host);
    return Outputs.to("out", Support.write(in, c.resultPath(), result));
  }

  /** The name of an entry: a guest's or storage's name, a Proxmox node's node. */
  private static String label(ObjectNode o) {
    String t = o.path("type").asString("");
    if (t.equals("node")) {
      return o.path("node").asString("");
    }
    if (t.equals("storage")) {
      return o.path("storage").asString("");
    }
    return o.path("name").asString("");
  }

  private static boolean hasTag(ObjectNode o, String tag) {
    for (String t : o.path("tags").asString("").split("[;,\\s]+")) {
      if (t.toLowerCase(Locale.ROOT).equals(tag)) {
        return true;
      }
    }
    return false;
  }

  private static Comparator<ObjectNode> order(String what) {
    return switch (what) {
      case NODES -> Comparator.comparing(o -> o.path("node").asString(""));
      case STORAGE ->
          Comparator.<ObjectNode, String>comparing(o -> o.path("node").asString(""))
              .thenComparing(o -> o.path("storage").asString(""));
      default -> Comparator.comparingLong(o -> o.path("vmid").asLong(0));
    };
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String what = Support.blank(c.what()) ? GUESTS : c.what().strip();
    if (!List.of(GUESTS, VMS, CTS, NODES, STORAGE).contains(what)) {
      problems.add(Problem.error("what", "Choose what to list."));
    }
    Support.checkTemplate("node", c.node(), problems);
    Support.checkNodeField("node", c.node(), problems);
    Support.checkTemplate("status", c.status(), problems);
    Support.checkTemplate("name", c.name(), problems);
    Support.checkTemplate("tag", c.tag(), problems);
    if (c.limit() != null && (c.limit() < 1 || c.limit() > MAX_ENTRIES)) {
      problems.add(Problem.error("limit", "From 1 to " + MAX_ENTRIES + "."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
