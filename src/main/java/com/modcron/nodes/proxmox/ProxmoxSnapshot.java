// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Proxmox Snapshot: create, list, roll back to or delete the snapshots of a virtual machine or
 * container. Creating, rolling back and deleting are each made once: once the request may have
 * reached Proxmox it is never sent again. Proxmox answers with a task id (UPID); the node can wait
 * for the task to end.
 */
@NodeType(
    id = "proxmox-snapshot",
    name = "Proxmox Snapshot",
    category = "proxmox",
    icon = "camera",
    simulateSafe = true,
    description =
        "Creates, lists, rolls back to or deletes the snapshots of a virtual machine or a"
            + " container. Create takes a name and a description (and, for a virtual machine,"
            + " can include its memory); rollback returns the guest to a snapshot and discards"
            + " what changed since; delete removes a snapshot. List reads the snapshots (items,"
            + " count). Creating, rolling back and deleting return the task id (UPID), and with"
            + " Wait for the task on the node waits until the task ends and says how it ended."
            + " Nothing is repeated once it may have reached Proxmox: if the answer is lost, the"
            + " error says it may or may not have been carried out and how to check. When"
            + " simulated nothing is changed: the node reads the snapshots and says what it would"
            + " do."
            + Help.NOT_TRIED)
public class ProxmoxSnapshot implements ProcessNode<ProxmoxSnapshot.Config> {

  static final String CREATE = "create";
  static final String LIST = "list";
  static final String ROLLBACK = "rollback";
  static final String DELETE = "delete";

  static final List<String> OPERATIONS = List.of(CREATE, LIST, ROLLBACK, DELETE);

  static final int DEFAULT_WAIT = 300;

  /** Proxmox's rule for a snapshot's name: a letter, then letters, digits, _ or -; at most 40. */
  static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{1,39}");

  public record Config(
      @Field(
              label = "Proxmox server",
              kind = FieldKind.SERVICE,
              serviceType = "proxmox-server",
              required = true,
              help = Help.SERVER)
          String server,
      @Field(
              label = "Kind",
              kind = FieldKind.SELECT,
              options = {Guest.VM, Guest.CT},
              defaultValue = "\"" + Guest.VM + "\"",
              help = Help.KIND)
          String kind,
      @Field(label = "Proxmox node", templates = true, help = Help.NODE) String node,
      @Field(label = "ID", templates = true, required = true, help = Help.VMID) String vmid,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {CREATE, LIST, ROLLBACK, DELETE},
              defaultValue = "\"" + LIST + "\"",
              help =
                  "create: take a snapshot. list: read the snapshots. rollback: return the guest to"
                      + " a snapshot; everything changed since is lost. delete: remove a"
                      + " snapshot.")
          String operation,
      @Field(
              label = "Snapshot name",
              templates = true,
              showWhen = "operation=" + CREATE + "|" + ROLLBACK + "|" + DELETE,
              help =
                  "The snapshot's name: a letter, then letters, digits, _ or -, 2 to 40"
                      + " characters, such as before-upgrade. Proxmox accepts no spaces or dots."
                      + " May use {{path}}.")
          String snapshot,
      @Field(
              label = "Description",
              templates = true,
              showWhen = "operation=" + CREATE,
              help = "Optional. A note kept with the snapshot. May use {{path}}.")
          String description,
      @Field(
              label = "Include memory",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + CREATE,
              help =
                  "On: a virtual machine's memory is saved too, so a rollback brings it back"
                      + " running as it was. Slower and larger. A container has no memory state.")
          Boolean includeMemory,
      @Field(
              label = "Start after rollback",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + ROLLBACK,
              help = "On: start the guest once it is rolled back.")
          Boolean startAfterRollback,
      @Field(
              label = "Force delete",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + DELETE,
              help =
                  "On: remove the snapshot from the guest's configuration even if removing its disk"
                      + " snapshots fails (they may be left behind on the storage).")
          Boolean forceDelete,
      @Field(
              label = "Wait for the task",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + CREATE + "|" + ROLLBACK + "|" + DELETE,
              help = Help.WAIT)
          Boolean waitForTask,
      @Field(
              label = "Wait up to (s)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_WAIT,
              showWhen = "waitForTask=true",
              help = Help.WAIT_SECONDS)
          Integer waitSeconds,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload.proxmox\"",
              help =
                  "Where the result is written: for list, items (name, description, time, parent,"
                      + " vmstate) and count; for the others the task id (upid) and, with Wait for"
                      + " the task, how it ended. "
                      + Help.RESULT
                      + " When simulated, what would be done.")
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

  /** How the node waits between two looks at a task; a test makes it quick. */
  protected void pause(NodeHost<Config> host, Duration time) {
    host.sleep(time);
  }

  static String nameOf(String name) throws NodeError {
    if (!NAME.matcher(name).matches()) {
      throw new NodeError(
          "'"
              + Support.cut(name, 50)
              + "' is not a snapshot name Proxmox takes: a letter, then letters, digits, _ or -,"
              + " 2 to 40 characters in all");
    }
    if (name.equals("current")) {
      throw new NodeError("'current' is Proxmox's name for the guest itself, not a snapshot");
    }
    return name;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    StartedTask left = StartedTask.of(host, in);
    if (left != null) {
      // before any field is read: whatever a deploy has changed since, the change has been made
      try (Connection.Use use = left.client(host, in, connection, c.server(), ProxmoxApi.DEFAULT_ANSWER_CAP)) {
        return finish(in, host, use.api(), left);
      }
    }
    String op = Support.blank(c.operation()) ? LIST : c.operation().strip();
    if (!OPERATIONS.contains(op)) {
      throw new NodeError("Unknown operation '" + op + "': " + String.join(", ", OPERATIONS));
    }
    Guest kind = Guest.of(c.kind());
    long id = Support.vmid(c.vmid(), in);
    String named = Support.optionalNode(c.node(), in);
    String snap = op.equals(LIST) ? null : nameOf(Support.required(c.snapshot(), in, "snapshot name"));
    String description = op.equals(CREATE) ? Support.text(c.description(), in) : "";
    boolean memory = op.equals(CREATE) && Boolean.TRUE.equals(c.includeMemory());
    if (memory && kind == Guest.CONTAINER) {
      throw new NodeError("A container has no memory state to include: turn Include memory off");
    }
    boolean wait = Boolean.TRUE.equals(c.waitForTask());
    int waitSeconds = ProxmoxPower.seconds(c.waitSeconds(), DEFAULT_WAIT);

    try (Connection.Use use = connection.use(host, c.server(), ProxmoxApi.DEFAULT_ANSWER_CAP, null)) {
      ProxmoxApi api = use.api();
      String node = named != null ? named : Guests.locate(api, kind, id);
      String base = kind.path(node, id) + "/snapshot";
      String audit = "VM.Audit on /vms/" + id;
      String change = "VM.Snapshot on /vms/" + id;
      if (op.equals(LIST)) {
        ObjectNode result = Support.F.objectNode();
        ArrayNode items = snapshots(api.get(base, null, audit));
        result.set("items", items);
        result.put("count", items.size());
        connection.worked(host);
        return Outputs.to("out", Support.write(in, c.resultPath(), result));
      }
      Map<String, String> params = new LinkedHashMap<>();
      String method;
      String path;
      switch (op) {
        case CREATE -> {
          method = "POST";
          path = base;
          params.put("snapname", snap);
          if (!description.isEmpty()) {
            params.put("description", description);
          }
          if (memory) {
            params.put("vmstate", "1");
          }
        }
        case ROLLBACK -> {
          method = "POST";
          path = base + "/" + snap + "/rollback";
          if (Boolean.TRUE.equals(c.startAfterRollback())) {
            params.put("start", "1");
          }
        }
        default -> {
          method = "DELETE";
          path = base + "/" + snap;
          if (Boolean.TRUE.equals(c.forceDelete())) {
            params.put("force", "1");
          }
        }
      }
      ObjectNode result = Support.F.objectNode();
      if (api.simulating()) {
        ArrayNode items = snapshots(api.get(base, null, audit));
        JsonNode found = null;
        for (JsonNode s : items) {
          if (snap.equals(s.path("name").asString(""))) {
            found = s;
          }
        }
        boolean exists = found != null;
        String said =
            "Simulated: would "
                + switch (op) {
                  case CREATE -> "create the snapshot " + snap;
                  case ROLLBACK -> "roll back to the snapshot " + snap;
                  default -> "delete the snapshot " + snap;
                }
                + " of the "
                + kind.label
                + " "
                + id
                + " on the Proxmox node "
                + node
                + " with "
                + method
                + " "
                + path
                + (wait ? ", then wait up to " + waitSeconds + " s for the task" : "")
                + "; "
                + (op.equals(CREATE)
                    ? (exists ? "it exists already, so Proxmox would refuse" : "it does not exist yet")
                    : (exists ? "it exists" : "it does not exist, so Proxmox would refuse"))
                + "; nothing was sent";
        result.put("simulated", true);
        result.put("node", node);
        result.put("kind", kind.label);
        result.put("vmid", id);
        result.put("operation", op);
        result.put("snapshot", snap);
        result.put("exists", exists);
        result.put(
            "request",
            method + " " + path + (params.isEmpty() ? "" : " " + ProxmoxApi.form(params)));
        result.put("summary", said);
        host.log().info(said);
        connection.worked(host);
        return Outputs.to("out", Support.write(in, c.resultPath(), result));
      }
      JsonNode data;
      try {
        data = api.send(method, path, params, change, null);
      } catch (ProxmoxError e) {
        if (e.mayHaveBeenCarriedOut()) {
          throw e.and(
              "Check the snapshots of the "
                  + kind.label
                  + " "
                  + id
                  + " with a Proxmox Snapshot node (list) before sending it again.");
        }
        throw e;
      }
      if (!Tasks.isUpid(data)) {
        throw new NodeError(
            "Proxmox answered without a task id, so it is not known whether the "
                + op
                + " was carried out (it was not repeated): check the snapshots of the "
                + kind.label
                + " "
                + id
                + " with a Proxmox Snapshot node (list) before sending it again. Proxmox"
                + " answered: "
                + Support.cut(api.scrub(data.toString()), 200));
      }
      String upid = data.asString();
      result.put("upid", upid);
      result.put("node", node);
      result.put("kind", kind.label);
      result.put("vmid", id);
      result.put("operation", op);
      result.put("snapshot", snap);
      result.put("waited", false);
      if (wait) {
        return finish(in, host, api, StartedTask.keep(host, in, upid, result));
      }
      connection.worked(host);
      return Outputs.to("out", Support.write(in, c.resultPath(), result));
    }
  }

  /** Waits for the task and gives its end as the result. */
  private Outputs finish(Message in, NodeHost<Config> host, ProxmoxApi api, StartedTask task)
      throws NodeError {
    Config c = host.config();
    int waitSeconds = ProxmoxPower.seconds(c.waitSeconds(), DEFAULT_WAIT);
    ObjectNode result = task.await(host, in, api, waitSeconds, time -> pause(host, time));
    connection.worked(host);
    return Outputs.to("out", Support.write(in, c.resultPath(), result));
  }

  /** The snapshots of a list answer without Proxmox's "current" (the guest itself), with a time. */
  static ArrayNode snapshots(JsonNode data) {
    ArrayNode items = Support.F.arrayNode();
    for (JsonNode s : data) {
      if (!(s instanceof ObjectNode o) || o.path("name").asString("").equals("current")) {
        continue;
      }
      ObjectNode copy = o.deepCopy();
      if (o.path("snaptime").canConvertToLong()) {
        copy.put("time", Instant.ofEpochSecond(o.path("snaptime").asLong()).toString());
      }
      items.add(copy);
    }
    return items;
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String op = Support.blank(c.operation()) ? LIST : c.operation().strip();
    if (!OPERATIONS.contains(op)) {
      problems.add(Problem.error("operation", "Choose one of " + String.join(", ", OPERATIONS) + "."));
      return problems;
    }
    if (!Support.blank(c.kind()) && !List.of(Guest.VM, Guest.CT).contains(c.kind().strip())) {
      problems.add(Problem.error("kind", "Choose virtual machine or container."));
    }
    Support.checkTemplate("node", c.node(), problems);
    Support.checkNodeField("node", c.node(), problems);
    Support.checkTemplate("vmid", c.vmid(), problems);
    Support.checkIdField("vmid", c.vmid(), problems);
    Support.checkTemplate("snapshot", c.snapshot(), problems);
    Support.checkTemplate("description", c.description(), problems);
    if (!op.equals(LIST)) {
      if (Support.blank(c.snapshot())) {
        problems.add(Problem.error("snapshot", "Give the snapshot's name."));
      } else if (!c.snapshot().contains("{{") && !NAME.matcher(c.snapshot().strip()).matches()) {
        problems.add(
            Problem.error(
                "snapshot",
                "Proxmox takes a letter, then letters, digits, _ or -, 2 to 40 characters in all."));
      }
    }
    if (op.equals(CREATE)
        && Boolean.TRUE.equals(c.includeMemory())
        && Guest.CONTAINER.label.equals(Support.blank(c.kind()) ? "" : c.kind().strip())) {
      problems.add(Problem.error("includeMemory", "A container has no memory state to include."));
    }
    if (c.waitSeconds() != null
        && (c.waitSeconds() < 1 || c.waitSeconds() > Tasks.MAX_WAIT_SECONDS)) {
      problems.add(Problem.error("waitSeconds", "From 1 to " + Tasks.MAX_WAIT_SECONDS + "."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
