// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.Overloaded;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The task a node started for a Modcron message and waits for, kept in node context while it waits.
 * A stop, a deploy or a plugin update that falls in the wait puts the message back into the inbox,
 * and the node handles it again from the start: it then finds the task here and goes on waiting for
 * it, instead of sending the change to Proxmox a second time.
 *
 * <p>Kept by message id. A message has a new id each time it is delivered to a node, so a task found
 * here always belongs to the same delivery: a message sent again on purpose never finds one.
 *
 * @param result what the node's result says of the task before it has ended
 * @param at when the task was started, by the engine's clock
 */
record StartedTask(String upid, ObjectNode result, Instant at) {

  /** The node context key, before the message id. */
  static final String KEY = "task:";

  /** How long a task is kept for a message that never came back (a reset, a hard shutdown). */
  static final Duration KEPT = Duration.ofDays(7);

  /** The task started for this message before its wait was cut; null if there is none. */
  static StartedTask of(NodeHost<?> host, Message in) {
    JsonNode kept = host.context(Context.Level.NODE).get(KEY + in.id());
    if (kept == null || !(kept.path("result") instanceof ObjectNode result)) {
      return null;
    }
    Instant at = instant(kept);
    return new StartedTask(kept.path("upid").asString(""), result, at == null ? host.now() : at);
  }

  /**
   * Keeps a task just started. A full context does not fail the message, as the change has been
   * made: the node waits all the same, and only a stop during this wait would send it again.
   */
  static StartedTask keep(NodeHost<?> host, Message in, String upid, ObjectNode result) {
    StartedTask t = new StartedTask(upid, result, host.now());
    if (host.simulating()) {
      return t;
    }
    host.log().info("Proxmox started the task " + upid + "; waiting for it to end");
    forgetOld(host);
    ObjectNode kept = Support.F.objectNode();
    kept.put("at", t.at.toString());
    kept.put("upid", upid);
    kept.set("result", result);
    try {
      host.context(Context.Level.NODE).set(KEY + in.id(), kept);
    } catch (ContextFull e) {
      host.log()
          .warn(
              "Context is full: the task "
                  + upid
                  + " could not be remembered. If this node is stopped or changed while it waits for"
                  + " the task, the command is sent to Proxmox again. Free room in the context or"
                  + " raise modcron.context.memory. "
                  + e.getMessage());
    }
    return t;
  }

  /**
   * The client to go on looking with, for a wait that was cut. The service may have changed or gone
   * meanwhile: the error then names the task, as for a look that fails.
   */
  Connection.Use client(NodeHost<?> host, Message in, Connection connection, String service, long answerCap)
      throws NodeError {
    try {
      return connection.use(host, service, answerCap, null);
    } catch (NodeError e) {
      forget(host, in);
      throw new NodeError(Tasks.notKnown(upid, e), e);
    }
  }

  /**
   * Waits for the task to end and gives the whole result. The time limit counts from the start of
   * the task, so a wait that was cut goes on with what is left of it.
   */
  ObjectNode await(NodeHost<?> host, Message in, ProxmoxApi api, int limitSeconds, Tasks.Pause pause)
      throws NodeError {
    long already = Math.max(0, Duration.between(at, host.now()).toSeconds());
    ObjectNode end;
    try {
      end = Tasks.await(api, upid, already, limitSeconds, pause);
    } catch (NodeError | Overloaded e) {
      forget(host, in); // the message leaves by the error output, with the task id
      throw e;
    }
    // anything else thrown (the engine ending the wait, a crash it may retry) keeps the task
    forget(host, in);
    result.setAll(end);
    return result;
  }

  private static void forget(NodeHost<?> host, Message in) {
    host.context(Context.Level.NODE).delete(KEY + in.id());
  }

  /**
   * Lets go of tasks whose message never came back. Not as the node starts: after a long stop a
   * message that still waits in the inbox would lose its task just before it is handled again.
   */
  private static void forgetOld(NodeHost<?> host) {
    Context node = host.context(Context.Level.NODE);
    Instant before = host.now().minus(KEPT);
    for (String k : node.keys()) {
      if (!k.startsWith(KEY)) {
        continue;
      }
      JsonNode kept = node.get(k);
      Instant at = kept == null ? null : instant(kept);
      if (at == null || at.isBefore(before)) {
        node.delete(k);
      }
    }
  }

  private static Instant instant(JsonNode kept) {
    try {
      return Instant.parse(kept.path("at").asString(""));
    } catch (DateTimeParseException e) {
      return null;
    }
  }
}
