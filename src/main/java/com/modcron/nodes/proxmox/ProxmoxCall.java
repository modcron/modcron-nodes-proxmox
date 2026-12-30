// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.kit.BaseAddress;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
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
 * Proxmox Call: any path of Proxmox's API with a method and parameters, for everything the other
 * Proxmox nodes do not do. A read (GET) is tried again after a lost connection; anything else is
 * made once and never sent again once it may have reached Proxmox.
 */
@NodeType(
    id = "proxmox-call",
    name = "Proxmox Call",
    category = "proxmox",
    icon = "api",
    simulateSafe = true,
    description =
        "Calls any path of the Proxmox VE API (the paths of pve.proxmox.com/pve-docs/api-viewer,"
            + " without the /api2/json), such as GET /nodes/pve1/qemu/100/config, with a method and"
            + " parameters, and writes Proxmox's answer (its data) to the result path. For"
            + " everything the other Proxmox nodes do not. A GET is tried again after a lost"
            + " connection; a POST, PUT or DELETE is made once and never repeated once it may have"
            + " reached Proxmox: if the answer is lost, the error says it may or may not have been"
            + " carried out. With Wait for the task on and a task id (UPID) as the answer, the node"
            + " waits for the task and says how it ended. When simulated, a GET is made and"
            + " anything else says what it would do and sends nothing."
            + Help.NOT_TRIED)
public class ProxmoxCall implements ProcessNode<ProxmoxCall.Config> {

  static final List<String> METHODS = List.of("GET", "POST", "PUT", "DELETE");

  static final int DEFAULT_WAIT = 120;
  static final int DEFAULT_TIMEOUT = 30;
  static final int MAX_TIMEOUT = 300;
  static final int DEFAULT_ANSWER_MIB = 4;
  static final int MAX_ANSWER_MIB = 8;

  /** The most parameters, and the largest parameter text, one call carries. */
  static final int MAX_PARAMETERS = 100;

  static final int MAX_VALUE_CHARS = 64 * 1024;

  public record Config(
      @Field(
              label = "Proxmox server",
              kind = FieldKind.SERVICE,
              serviceType = "proxmox-server",
              required = true,
              help = Help.SERVER)
          String server,
      @Field(
              label = "Method",
              kind = FieldKind.SELECT,
              required = true,
              options = {"GET", "POST", "PUT", "DELETE"},
              defaultValue = "\"GET\"",
              help =
                  "GET reads; POST, PUT and DELETE change things (as the API documentation says for"
                      + " the path). GET is tried again after a lost connection; the others are"
                      + " made once.")
          String method,
      @Field(
              label = "Path",
              templates = true,
              required = true,
              help =
                  "The API path, starting with a /, without /api2/json and without a query, such"
                      + " as /nodes/pve1/qemu/100/config or /cluster/resources. Parameters go in"
                      + " Parameters. May use {{path}}.")
          String path,
      @Field(
              label = "Parameters",
              kind = FieldKind.ROWS,
              help =
                  "Optional. Parameters of the call by name, as the API documentation lists them."
                      + " For a GET or DELETE they go in the query, for a POST or PUT in the body."
                      + " Values are text; a true or false is sent as 1 or 0 where it comes from"
                      + " Parameters from.")
          List<Parameter> parameters,
      @Field(
              label = "Parameters from",
              kind = FieldKind.PATH,
              help =
                  "Optional. A path to an object in the Modcron message, such as payload.params,"
                      + " whose members become parameters (text, numbers and true or false; a list"
                      + " of those is joined with commas). The Parameters above win when both name"
                      + " one.")
          String parametersFrom,
      @Field(
              label = "Wait for the task",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help =
                  Help.WAIT
                      + " Only for a call whose answer is a task id (UPID); any other answer is"
                      + " the result as it is.")
          Boolean waitForTask,
      @Field(
              label = "Wait up to (s)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_WAIT,
              showWhen = "waitForTask=true",
              help = Help.WAIT_SECONDS)
          Integer waitSeconds,
      @Field(
              label = "Time limit (s)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_TIMEOUT,
              help =
                  "How long to wait for Proxmox's answer to the call itself, in seconds, 1 to 300."
                      + " After that the call fails (a change is then not repeated: it may or may"
                      + " not have been carried out).")
          Integer timeoutSeconds,
      @Field(
              label = "Largest answer (MB)",
              kind = FieldKind.NUMBER,
              defaultValue = "" + DEFAULT_ANSWER_MIB,
              help =
                  "The largest answer read, 1 to 8 MB. A larger one is refused in words. The answer"
                      + " is held in the server's working memory while the Modcron message goes"
                      + " on.")
          Integer answerMib,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload.proxmox\"",
              help =
                  "Where Proxmox's answer (its data) is written; with Wait for the task and a task"
                      + " id, how the task ended instead. "
                      + Help.RESULT
                      + " When simulated, a GET's answer or what would be sent.")
          String resultPath) {}

  /** One parameter of a call. */
  public record Parameter(
      @Field(label = "Name", help = "The parameter's name, as the API documentation has it.")
          String name,
      @Field(
              label = "Value",
              templates = true,
              help = "The parameter's value, as text. May use {{path}}.")
          String value) {}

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

  static long answerCap(Config c) {
    int mib = c.answerMib() == null ? DEFAULT_ANSWER_MIB : c.answerMib();
    return (long) Math.max(1, Math.min(MAX_ANSWER_MIB, mib)) * 1024 * 1024;
  }

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    StartedTask left = StartedTask.of(host, in);
    if (left != null) {
      // before any field is read: whatever a deploy has changed since, the change has been made
      try (Connection.Use use = left.client(host, in, connection, c.server(), answerCap(c))) {
        return finish(in, host, use.api(), left);
      }
    }
    String method = Support.blank(c.method()) ? "GET" : c.method().strip().toUpperCase(java.util.Locale.ROOT);
    if (!METHODS.contains(method)) {
      throw new NodeError("Unknown method '" + method + "': " + String.join(", ", METHODS));
    }
    String path = path(Support.required(c.path(), in, "path"));
    Map<String, String> params = parameters(c, in);
    int timeout = ProxmoxPower.seconds(c.timeoutSeconds(), DEFAULT_TIMEOUT);
    timeout = Math.min(timeout, MAX_TIMEOUT);
    boolean wait = Boolean.TRUE.equals(c.waitForTask());
    int waitSeconds = ProxmoxPower.seconds(c.waitSeconds(), DEFAULT_WAIT);

    try (Connection.Use use = connection.use(host, c.server(), answerCap(c), null)) {
      ProxmoxApi api = use.api();
      if (api.simulating() && !method.equals("GET")) {
        ObjectNode p = Support.F.objectNode();
        p.put("simulated", true);
        p.put("method", method);
        p.put("path", path);
        ObjectNode shown = p.putObject("parameters");
        params.forEach(shown::put);
        String said =
            "Simulated: would call "
                + method
                + " "
                + path
                + (params.isEmpty() ? "" : " with the parameters " + String.join(", ", params.keySet()))
                + (wait ? " and wait up to " + waitSeconds + " s if it returns a task" : "")
                + "; nothing was sent";
        p.put("summary", said);
        host.log().info(said);
        connection.worked(host);
        return Outputs.to("out", Support.write(in, c.resultPath(), p));
      }
      JsonNode data;
      try {
        data =
            api.send(
                method, path, params, null, Duration.ofSeconds(timeout));
      } catch (ProxmoxError e) {
        if (e.mayHaveBeenCarriedOut()) {
          throw e.and("Check the result at Proxmox (a GET of what it changed) before sending it again.");
        }
        throw e;
      }
      if (wait && Tasks.isUpid(data)) {
        String upid = data.asString();
        return finish(in, host, api, StartedTask.keep(host, in, upid, Tasks.started(upid)));
      }
      connection.worked(host);
      return Outputs.to("out", Support.write(in, c.resultPath(), data));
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

  /** The rendered path, checked: under /api2/json, no query, no way out of it. */
  static String path(String rendered) throws NodeError {
    String p = rendered.strip();
    if (!p.startsWith("/") || p.startsWith("//")) {
      throw new NodeError("The path must start with a single /, such as /nodes/pve1/status");
    }
    if (p.startsWith(ProxmoxApi.API)) {
      p = p.substring(ProxmoxApi.API.length());
    }
    if (p.indexOf('?') >= 0 || p.indexOf('#') >= 0) {
      throw new NodeError("The path has no place for a ? or # : give parameters in Parameters");
    }
    if (p.chars().anyMatch(ch -> ch <= 32 || ch == 127)) {
      throw new NodeError("The path has a space or control character in it");
    }
    if (!BaseAddress.staysUnder(p)) {
      throw new NodeError(
          "The path must stay under the API: no '..', no scheme, no %2f, %5c or backslash");
    }
    return p;
  }

  private static Map<String, String> parameters(Config c, Message in) throws NodeError {
    Map<String, String> params = new LinkedHashMap<>();
    if (!Support.blank(c.parametersFrom())) {
      JsonNode from;
      try {
        from = Path.parse(c.parametersFrom().strip()).read(in);
      } catch (IllegalArgumentException e) {
        throw new NodeError("Parameters from: " + e.getMessage(), e);
      }
      if (from != null && !from.isMissingNode() && !from.isNull()) {
        if (!from.isObject()) {
          throw new NodeError(
              "Parameters from (" + c.parametersFrom().strip() + ") is not an object");
        }
        for (var e : from.properties()) {
          String v = scalar(e.getKey(), e.getValue());
          if (v != null) {
            params.put(e.getKey(), v);
          }
        }
      }
    }
    if (c.parameters() != null) {
      for (Parameter p : c.parameters()) {
        if (p == null || Support.blank(p.name())) {
          continue;
        }
        params.put(p.name().strip(), Support.text(p.value(), in));
      }
    }
    if (params.size() > MAX_PARAMETERS) {
      throw new NodeError("A call carries at most " + MAX_PARAMETERS + " parameters, not " + params.size());
    }
    for (var e : params.entrySet()) {
      if (e.getKey().length() > 100 || e.getValue().length() > MAX_VALUE_CHARS) {
        throw new NodeError(
            "The parameter '"
                + Support.cut(e.getKey(), 40)
                + "' is too large: names up to 100 characters, values up to "
                + MAX_VALUE_CHARS
                + " characters");
      }
    }
    return params;
  }

  /** A parameter's text from a JSON value: Proxmox takes text, numbers and 1 or 0. */
  private static String scalar(String name, JsonNode v) throws NodeError {
    if (v.isNull() || v.isMissingNode()) {
      return null;
    }
    if (v.isBoolean()) {
      return v.asBoolean() ? "1" : "0";
    }
    if (v.isValueNode()) {
      return v.asString();
    }
    if (v.isArray()) {
      List<String> parts = new ArrayList<>();
      for (JsonNode item : v) {
        if (!item.isValueNode() || item.isNull()) {
          throw new NodeError("The parameter '" + Support.cut(name, 40) + "' is a list of more than plain values");
        }
        parts.add(item.isBoolean() ? (item.asBoolean() ? "1" : "0") : item.asString());
      }
      return String.join(",", parts);
    }
    throw new NodeError(
        "The parameter '"
            + Support.cut(name, 40)
            + "' is an object: Proxmox takes text, numbers, true or false, or a list of those");
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String method = Support.blank(c.method()) ? "GET" : c.method().strip().toUpperCase(java.util.Locale.ROOT);
    if (!METHODS.contains(method)) {
      problems.add(Problem.error("method", "Choose one of " + String.join(", ", METHODS) + "."));
    }
    if (Support.blank(c.path())) {
      problems.add(Problem.error("path", "Give the API path, such as /nodes/pve1/status."));
    } else {
      Support.checkTemplate("path", c.path(), problems);
      String p = c.path().strip();
      if (!p.startsWith("/") && !p.startsWith("{{")) {
        problems.add(Problem.error("path", "The path starts with a /, such as /nodes/pve1/status."));
      } else if (!p.contains("{{")) {
        try {
          path(p);
        } catch (NodeError e) {
          problems.add(Problem.error("path", e.getMessage() + "."));
        }
      }
    }
    if (!Support.blank(c.parametersFrom()) && !Path.isValid(c.parametersFrom().strip())) {
      problems.add(Problem.error("parametersFrom", "Not a valid path."));
    }
    if (c.parameters() != null) {
      int n = 0;
      java.util.Set<String> seen = new java.util.HashSet<>();
      for (Parameter p : c.parameters()) {
        n++;
        if (p == null || Support.blank(p.name())) {
          problems.add(Problem.error("parameters", "Parameter " + n + " has no name."));
          continue;
        }
        Support.checkTemplate("parameters", p.value(), problems);
        if (!seen.add(p.name().strip())) {
          problems.add(Problem.error("parameters", "The parameter '" + p.name().strip() + "' is given twice."));
        }
      }
      if (n > MAX_PARAMETERS) {
        problems.add(Problem.error("parameters", "At most " + MAX_PARAMETERS + " parameters."));
      }
    }
    if (c.timeoutSeconds() != null && (c.timeoutSeconds() < 1 || c.timeoutSeconds() > MAX_TIMEOUT)) {
      problems.add(Problem.error("timeoutSeconds", "From 1 to " + MAX_TIMEOUT + "."));
    }
    if (c.answerMib() != null && (c.answerMib() < 1 || c.answerMib() > MAX_ANSWER_MIB)) {
      problems.add(Problem.error("answerMib", "From 1 to " + MAX_ANSWER_MIB + " MB."));
    }
    if (c.waitSeconds() != null
        && (c.waitSeconds() < 1 || c.waitSeconds() > Tasks.MAX_WAIT_SECONDS)) {
      problems.add(Problem.error("waitSeconds", "From 1 to " + Tasks.MAX_WAIT_SECONDS + "."));
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
