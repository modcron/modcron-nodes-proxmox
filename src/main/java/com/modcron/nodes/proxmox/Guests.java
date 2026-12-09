// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.NodeError;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Finding guests on a Proxmox server. */
final class Guests {
  private Guests() {}

  /**
   * The Proxmox node a guest runs on, from the server's resource list: a guest can be moved
   * between the nodes of a cluster, so a flow need not know where it is.
   *
   * @throws NodeError in words if no guest of this kind has this ID (or the token cannot see it)
   */
  static String locate(ProxmoxApi api, Guest kind, long vmid) throws NodeError {
    JsonNode list = api.get("/cluster/resources", Map.of("type", "vm"), null);
    String otherKind = null;
    int seen = 0;
    for (JsonNode r : list) {
      seen++;
      if (r.path("vmid").asLong(-1) != vmid) {
        continue;
      }
      String type = r.path("type").asString("");
      if (type.equals(kind.api)) {
        String node = r.path("node").asString("");
        if (!node.isEmpty()) {
          return Support.checkedNode(node);
        }
      } else {
        otherKind = type.equals("lxc") ? Guest.CONTAINER.label : Guest.VIRTUAL_MACHINE.label;
      }
    }
    throw new NodeError(
        "Proxmox has no "
            + kind.label
            + " with the ID "
            + vmid
            + (otherKind == null
                ? " that this token can see (it sees " + seen + " guests): check the ID, and that"
                    + " the token has VM.Audit on /vms/" + vmid
                : ", but it has a " + otherKind + " with that ID: set Kind to " + otherKind));
  }
}
