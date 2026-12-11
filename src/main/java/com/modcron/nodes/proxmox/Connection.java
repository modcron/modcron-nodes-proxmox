// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitHttp;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.time.Duration;
import tools.jackson.databind.JsonNode;

/**
 * A node's client of its Proxmox server, kept between Modcron messages and made again when the
 * service's settings change (a token secret changed in the server's encrypted secrets file restarts no node). A
 * client that is replaced while another worker is still using it is closed when that worker is
 * done, never under it.
 */
final class Connection {
  /** A client in use: close it (try-with-resources) when the Modcron message is done. */
  final class Use implements AutoCloseable {
    private final Held held;

    private Use(Held held) {
      this.held = held;
    }

    ProxmoxApi api() {
      return held.api;
    }

    @Override
    public void close() {
      release(held);
    }
  }

  private static final class Held {
    final ProxmoxApi api;
    int users;
    boolean retired;

    Held(ProxmoxApi api) {
      this.api = api;
    }
  }

  private Held current;
  private boolean alarmRaised;

  /**
   * The client for the service's settings as they are now.
   *
   * @throws NodeError in words if the service is gone or its settings cannot be used
   */
  synchronized Use use(NodeHost<?> host, String service, long answerCap, Duration timeout)
      throws NodeError {
    ProxmoxServer s = ProxmoxApi.settings(host, service);
    if (current == null || !current.api.uses(s)) {
      Held fresh = new Held(ProxmoxApi.of(host, service, s, answerCap, KitHttp.MAX_TRIES, timeout));
      if (current != null) {
        retire(current);
        host.log().info(
            "The Proxmox server service '" + service + "' changed: its new settings are used from now on");
      }
      current = fresh;
    }
    current.users++;
    return new Use(current);
  }

  private synchronized void release(Held h) {
    h.users--;
    if (h.retired && h.users == 0) {
      h.api.close();
    }
  }

  private void retire(Held h) {
    h.retired = true;
    if (h.users == 0) {
      h.api.close();
    }
  }

  synchronized void close() {
    if (current != null) {
      retire(current);
      current = null;
    }
  }

  /**
   * Checks the token with {@code GET /version}, once, as the node starts (also when simulated: it
   * changes nothing), and writes the server's version to the node log. A refused token or a
   * certificate that is not the trusted one raises the node's alarm; a server that cannot be
   * reached now is only logged: each message says so itself. Settings that cannot be used raise the
   * alarm too, and each message then says why.
   */
  void check(NodeHost<?> host, String service) {
    ProxmoxServer s;
    try {
      s = ProxmoxApi.settings(host, service);
    } catch (NodeError e) {
      raise(host, e.getMessage());
      return;
    }
    String problem = ProxmoxApi.problem(service, s);
    if (problem != null) {
      raise(host, problem);
      return;
    }
    try (ProxmoxApi once = ProxmoxApi.of(host, service, s, 64 * 1024, 1, Duration.ofSeconds(15))) {
      JsonNode v = once.get("/version", null, null);
      host.log().info(
          "Connected to Proxmox VE "
              + v.path("version").asString("(version not given)")
              + " at "
              + once.origin());
    } catch (ProxmoxError e) {
      if (e.kind() == CallFailed.Kind.SIGN_IN_REFUSED
          || (e.kind() == CallFailed.Kind.UNREACHABLE && e.getMessage().contains("certificate"))) {
        raise(host, e.getMessage());
      } else {
        host.log().warn("Could not check the Proxmox server now: " + e.getMessage());
      }
    } catch (NodeError e) {
      raise(host, e.getMessage());
    }
  }

  private synchronized void raise(NodeHost<?> host, String text) {
    host.alarm(text);
    alarmRaised = true;
    host.log().error(text);
  }

  /** Clears the alarm {@link #check} raised, once a call has worked. */
  synchronized void worked(NodeHost<?> host) {
    if (alarmRaised) {
      alarmRaised = false;
      host.clearAlarm();
    }
  }
}
