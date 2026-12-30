// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.kit.CallFailed;
import com.modcron.node.NodeError;
import java.time.Duration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Proxmox tasks: a change that takes time (a power action, a snapshot) returns a task id (a UPID)
 * at once and carries on at Proxmox. This reads a task's state, and waits for it to end.
 */
final class Tasks {
  private Tasks() {}

  /** The most seconds a node may be told to wait for a task. */
  static final int MAX_WAIT_SECONDS = 3600;

  /** How a node waits between two looks at a task: {@code host.sleep}, or nothing in a test. */
  @FunctionalInterface
  interface Pause {
    void pause(Duration time) throws Exception;
  }

  /** Whether an answer's data is a task id. */
  static boolean isUpid(JsonNode data) {
    return data.isString() && data.asString().startsWith("UPID:");
  }

  /** The Proxmox node a task runs on: the second part of {@code UPID:node:pid:…}. */
  static String nodeOf(String upid) throws NodeError {
    String[] parts = upid.split(":");
    if (parts.length < 3 || !parts[0].equals("UPID") || !Support.NODE_NAME.matcher(parts[1]).matches()) {
      throw new NodeError("'" + Support.cut(upid, 60) + "' is not a Proxmox task id (UPID:node:…)");
    }
    return parts[1];
  }

  /** How to look at a task by hand, for an error that leaves a task running or unknown. */
  static String howToCheck(String upid) {
    try {
      return "Check it with a Proxmox Call node: GET /nodes/" + nodeOf(upid) + "/tasks/" + upid
          + "/status";
    } catch (NodeError e) {
      return "Check it under the Proxmox node's Tasks";
    }
  }

  /** What an error says when a task was started and how it went could not be asked. */
  static String notKnown(String upid, NodeError why) {
    return "Proxmox started the task "
        + upid
        + ", but asking how it went failed: "
        + why.getMessage()
        + ". The task may still be running or may have ended: "
        + howToCheck(upid)
        + " before sending the command again";
  }

  /** A started task, as a result: its id and Proxmox node, not waited for. */
  static ObjectNode started(String upid) throws NodeError {
    ObjectNode o = Support.F.objectNode();
    o.put("upid", upid);
    o.put("node", nodeOf(upid));
    o.put("waited", false);
    return o;
  }

  /**
   * Waits for a task to end, looking at once and then every 1 to 5 seconds, for at most {@code
   * limitSeconds} (counted in the waits between looks, on from {@code already}). Looks at least
   * once, however long it has waited already.
   *
   * @param already the seconds waited before, for a wait that was cut and goes on
   * @return the task's end: {@code upid}, {@code node}, {@code waited}, {@code finished}, {@code
   *     exitstatus} as Proxmox says it, {@code ok} (OK, or OK with warnings), {@code warnings},
   *     {@code seconds} and {@code summary} in words
   * @throws NodeError in words if the task ended in an error, did not end in time, or could not be
   *     looked at; each says the task's id and how to check it
   */
  static ObjectNode await(ProxmoxApi api, String upid, long already, int limitSeconds, Pause pause)
      throws NodeError {
    String node = nodeOf(upid);
    String path = "/nodes/" + node + "/tasks/" + upid + "/status";
    long waited = already;
    int looks = 0;
    while (true) {
      JsonNode st;
      try {
        st =
            api.get(
                path,
                null,
                "Sys.Audit on /nodes/" + node + ", unless the token's user started the task");
      } catch (ProxmoxError e) {
        if (e.kind() == CallFailed.Kind.STOPPED) {
          throw e;
        }
        throw new ProxmoxError(notKnown(upid, e), e.kind(), e.status(), false);
      }
      if ("stopped".equals(st.path("status").asString(""))) {
        return ended(upid, node, st.path("exitstatus").asString(""), waited);
      }
      if (waited >= limitSeconds) {
        throw new ProxmoxError(
            "The task did not end within the "
                + limitSeconds
                + " s this node waits: it was still running. It keeps running at Proxmox; its id is "
                + upid
                + ". "
                + howToCheck(upid),
            CallFailed.Kind.NO_ANSWER,
            0,
            false);
      }
      long step = Math.min(Math.min(5, 1 + looks / 2), limitSeconds - waited);
      try {
        pause.pause(Duration.ofSeconds(step));
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new NodeError("The wait for the task " + upid + " was ended: " + e.getMessage(), e);
      }
      waited += step;
      looks++;
    }
  }

  private static ObjectNode ended(String upid, String node, String exit, long seconds)
      throws NodeError {
    boolean ok = exit.equals("OK");
    boolean warnings = exit.startsWith("WARNINGS");
    if (!ok && !warnings) {
      throw new ProxmoxError(
          "The Proxmox task "
              + upid
              + " ended with an error: "
              + (exit.isEmpty() ? "Proxmox gave no exit status" : exit)
              + ". "
              + howToLook(upid),
          CallFailed.Kind.REFUSED,
          0,
          false);
    }
    ObjectNode o = Support.F.objectNode();
    o.put("upid", upid);
    o.put("node", node);
    o.put("waited", true);
    o.put("finished", true);
    o.put("exitstatus", exit);
    o.put("ok", true);
    o.put("warnings", warnings);
    o.put("seconds", seconds);
    o.put(
        "summary",
        warnings
            ? "The task ended with warnings (" + exit + ") after about " + seconds + " s."
            : "The task ended OK after about " + seconds + " s.");
    return o;
  }

  private static String howToLook(String upid) {
    try {
      return "Its log: GET /nodes/" + nodeOf(upid) + "/tasks/" + upid + "/log with a Proxmox Call node";
    } catch (NodeError e) {
      return "Its log is under the Proxmox node's Tasks";
    }
  }
}
