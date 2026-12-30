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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Proxmox Power: start, shut down, stop, reboot, suspend or resume a virtual machine or container.
 * Each is made once: once the request may have reached Proxmox it is never sent again, so an answer
 * that is lost is an error saying the action may or may not have been carried out. Proxmox answers
 * with a task id (UPID); the node can wait for the task to end.
 */
@NodeType(
    id = "proxmox-power",
    name = "Proxmox Power",
    category = "proxmox",
    icon = "power",
    simulateSafe = true,
    description =
        "Starts, shuts down, stops, reboots, suspends or resumes a virtual machine or a"
            + " container. Shutdown is the graceful one (the guest is asked to power off) with a"
            + " time limit, and can force a stop when the limit passes; stop is the hard one, like"
            + " pulling the plug. Proxmox answers with a task id (UPID), which is the result; with"
            + " Wait for the task on, the node waits until the task ends (for up to the wait time)"
            + " and says how it ended, in words. The guest is found by its ID wherever in the"
            + " cluster it runs, unless the Proxmox node is named. An action is never repeated once"
            + " it may have reached Proxmox: if the answer is lost, the error says it may or may not"
            + " have been carried out and how to check. When simulated nothing is changed: the node"
            + " reads where the guest is and what state it is in, and says what it would do."
            + Help.NOT_TRIED)
public class ProxmoxPower implements ProcessNode<ProxmoxPower.Config> {

  static final String START = "start";
  static final String SHUTDOWN = "shutdown";
  static final String STOP = "stop";
  static final String REBOOT = "reboot";
  static final String SUSPEND = "suspend";
  static final String RESUME = "resume";

  static final List<String> ACTIONS = List.of(START, SHUTDOWN, STOP, REBOOT, SUSPEND, RESUME);

  static final int DEFAULT_TIMEOUT = 60;
  static final int DEFAULT_WAIT = 120;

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
              label = "Action",
              kind = FieldKind.SELECT,
              required = true,
              options = {START, SHUTDOWN, STOP, REBOOT, SUSPEND, RESUME},
              defaultValue = "\"" + START + "\"",
              help =
                  "start: power it on. shutdown: ask the guest to power off cleanly (like pressing"
                      + " the power button), within the time limit. stop: cut it off at once, like"
                      + " pulling the plug; the guest's data may be damaged. reboot: shut down"
                      + " cleanly and start again. suspend, resume: pause it in memory (for a"
                      + " container this is experimental in Proxmox) and carry on.")
          String action,
      @Field(
              label = "Time limit (s)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_TIMEOUT,
              showWhen = "action=" + SHUTDOWN + "|" + REBOOT,
              help =
                  "How long Proxmox waits for the guest to shut down by itself, in seconds, 1 to"
                      + " 3600. After that the task fails, unless Force stop is on.")
          Integer timeoutSeconds,
      @Field(
              label = "Force stop",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "action=" + SHUTDOWN,
              help =
                  "On: if the guest has not shut down within the time limit, Proxmox stops it"
                      + " (like pulling the plug). Off: the shutdown task fails after the time"
                      + " limit and the guest keeps running.")
          Boolean forceStop,
      @Field(
              label = "Wait for the task",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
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
                  "Where the result is written: the task id (upid), the Proxmox node, the guest's"
                      + " kind, ID and the action, and with Wait for the task how the task ended"
                      + " (exitstatus, ok, summary). "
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

  static int seconds(Integer value, int otherwise) {
    return value == null ? otherwise : Math.max(1, Math.min(Tasks.MAX_WAIT_SECONDS, value));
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
    String action = Support.blank(c.action()) ? START : c.action().strip();
    if (!ACTIONS.contains(action)) {
      throw new NodeError("Unknown action '" + action + "': " + String.join(", ", ACTIONS));
    }
    Guest kind = Guest.of(c.kind());
    long id = Support.vmid(c.vmid(), in);
    String named = Support.optionalNode(c.node(), in);
    boolean wait = Boolean.TRUE.equals(c.waitForTask());
    int waitSeconds = seconds(c.waitSeconds(), DEFAULT_WAIT);
    Map<String, String> params = new LinkedHashMap<>();
    if (action.equals(SHUTDOWN) || action.equals(REBOOT)) {
      params.put("timeout", Integer.toString(seconds(c.timeoutSeconds(), DEFAULT_TIMEOUT)));
    }
    if (action.equals(SHUTDOWN) && Boolean.TRUE.equals(c.forceStop())) {
      params.put("forceStop", "1");
    }
    try (Connection.Use use = connection.use(host, c.server(), ProxmoxApi.DEFAULT_ANSWER_CAP, null)) {
      ProxmoxApi api = use.api();
      String node = named != null ? named : Guests.locate(api, kind, id);
      String path = kind.path(node, id) + "/status/" + action;
      ObjectNode result = Support.F.objectNode();
      if (api.simulating()) {
        JsonNode now =
            api.get(kind.path(node, id) + "/status/current", null, "VM.Audit on /vms/" + id);
        String state = now.path("status").asString("unknown");
        result.put("simulated", true);
        result.put("node", node);
        result.put("kind", kind.label);
        result.put("vmid", id);
        result.put("action", action);
        result.put("currentStatus", state);
        result.put("request", "POST " + path + (params.isEmpty() ? "" : " " + ProxmoxApi.form(params)));
        result.put("wouldWait", wait);
        String said =
            "Simulated: would "
                + phrase(action)
                + " the "
                + kind.label
                + " "
                + id
                + " on the Proxmox node "
                + node
                + " (it is "
                + state
                + " now) with POST "
                + path
                + (wait ? ", then wait up to " + waitSeconds + " s for the task" : "")
                + "; nothing was sent";
        result.put("summary", said);
        host.log().info(said);
        connection.worked(host);
        return Outputs.to("out", Support.write(in, c.resultPath(), result));
      }
      JsonNode data;
      try {
        data = api.send("POST", path, params, "VM.PowerMgmt on /vms/" + id, null);
      } catch (ProxmoxError e) {
        if (e.mayHaveBeenCarriedOut()) {
          throw e.and(
              "Check what the "
                  + kind.label
                  + " "
                  + id
                  + " is doing now with a Proxmox Status node, or the Proxmox node's task list,"
                  + " before sending it again.");
        }
        throw e;
      }
      if (!Tasks.isUpid(data)) {
        throw new NodeError(
            "Proxmox answered without a task id, so it is not known whether the "
                + action
                + " was carried out (it was not repeated): check what the "
                + kind.label
                + " "
                + id
                + " is doing now with a Proxmox Status node before sending it again. Proxmox"
                + " answered: "
                + Support.cut(api.scrub(data.toString()), 200));
      }
      String upid = data.asString();
      result.put("upid", upid);
      result.put("node", node);
      result.put("kind", kind.label);
      result.put("vmid", id);
      result.put("action", action);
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
    int waitSeconds = seconds(c.waitSeconds(), DEFAULT_WAIT);
    ObjectNode result = task.await(host, in, api, waitSeconds, time -> pause(host, time));
    connection.worked(host);
    return Outputs.to("out", Support.write(in, c.resultPath(), result));
  }

  static String phrase(String action) {
    return switch (action) {
      case SHUTDOWN -> "shut down";
      case REBOOT -> "reboot";
      default -> action;
    };
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String action = Support.blank(c.action()) ? START : c.action().strip();
    if (!ACTIONS.contains(action)) {
      problems.add(Problem.error("action", "Choose one of " + String.join(", ", ACTIONS) + "."));
    }
    if (!Support.blank(c.kind())
        && !List.of(Guest.VM, Guest.CT).contains(c.kind().strip())) {
      problems.add(Problem.error("kind", "Choose virtual machine or container."));
    }
    Support.checkTemplate("node", c.node(), problems);
    Support.checkNodeField("node", c.node(), problems);
    Support.checkTemplate("vmid", c.vmid(), problems);
    Support.checkIdField("vmid", c.vmid(), problems);
    if (c.timeoutSeconds() != null
        && (c.timeoutSeconds() < 1 || c.timeoutSeconds() > Tasks.MAX_WAIT_SECONDS)) {
      problems.add(Problem.error("timeoutSeconds", "From 1 to " + Tasks.MAX_WAIT_SECONDS + "."));
    }
    if (c.waitSeconds() != null
        && (c.waitSeconds() < 1 || c.waitSeconds() > Tasks.MAX_WAIT_SECONDS)) {
      problems.add(Problem.error("waitSeconds", "From 1 to " + Tasks.MAX_WAIT_SECONDS + "."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
