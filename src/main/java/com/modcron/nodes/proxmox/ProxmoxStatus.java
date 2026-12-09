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
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Proxmox Status: the status and resources of a Proxmox node, a virtual machine or a container,
 * as Proxmox gives them. It only reads, so a simulated run does the same.
 */
@NodeType(
    id = "proxmox-status",
    name = "Proxmox Status",
    category = "proxmox",
    icon = "server",
    simulateSafe = true,
    description =
        "Reads the status and resources of a Proxmox node (a host of the cluster), a virtual"
            + " machine or a container: whether it is running, its CPU and memory use, its disks,"
            + " its uptime, as Proxmox gives them. A virtual machine or container is found by its"
            + " ID, wherever in the cluster it runs, unless the Proxmox node is named. Proxmox's"
            + " answer is written to the result path with the Proxmox node's name in it. It only"
            + " reads, so a simulated run does the same. Errors go to the error output in words: a"
            + " refused token, the missing privilege, Proxmox's own message."
            + Help.NOT_TRIED)
public class ProxmoxStatus implements ProcessNode<ProxmoxStatus.Config> {

  static final String NODE = "Proxmox node";
  static final String VM = Guest.VM;
  static final String CT = Guest.CT;

  public record Config(
      @Field(
              label = "Proxmox server",
              kind = FieldKind.SERVICE,
              serviceType = "proxmox-server",
              required = true,
              help = Help.SERVER)
          String server,
      @Field(
              label = "What",
              kind = FieldKind.SELECT,
              options = {VM, CT, NODE},
              defaultValue = "\"" + VM + "\"",
              help =
                  "What to read: a virtual machine or a container (status and resource use as"
                      + " Proxmox shows them), or a Proxmox node (a host of the cluster: CPU,"
                      + " memory, load, uptime, versions).")
          String what,
      @Field(
              label = "Proxmox node",
              templates = true,
              help =
                  "The Proxmox node (the host in the cluster), such as pve1. Needed to read a"
                      + " Proxmox node. For a virtual machine or container it is optional: empty,"
                      + " Proxmox is asked where the guest is. May use {{path}}.")
          String node,
      @Field(
              label = "ID",
              templates = true,
              showWhen = "what=" + VM + "|" + CT,
              help = Help.VMID)
          String vmid,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"payload.proxmox\"",
              help =
                  "Where Proxmox's answer is written, with node (the Proxmox node's name) added"
                      + " and, for a guest, kind. "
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

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String what = Support.blank(c.what()) ? VM : c.what().strip();
    try (Connection.Use use = connection.use(host, c.server(), ProxmoxApi.DEFAULT_ANSWER_CAP, null)) {
      ProxmoxApi api = use.api();
      ObjectNode out;
      if (what.equals(NODE)) {
        String node = Support.checkedNode(Support.required(c.node(), in, "Proxmox node"));
        JsonNode data = api.get("/nodes/" + node + "/status", null, "Sys.Audit on /nodes/" + node);
        out = object(data);
        out.put("node", node);
      } else {
        Guest kind = Guest.of(what);
        long id = Support.vmid(c.vmid(), in);
        String node = Support.optionalNode(c.node(), in);
        if (node == null) {
          node = Guests.locate(api, kind, id);
        }
        JsonNode data =
            api.get(kind.path(node, id) + "/status/current", null, "VM.Audit on /vms/" + id);
        out = object(data);
        out.put("node", node);
        out.put("kind", kind.label);
      }
      connection.worked(host);
      return Outputs.to("out", Support.write(in, c.resultPath(), out));
    }
  }

  private static ObjectNode object(JsonNode data) throws NodeError {
    if (!data.isObject()) {
      throw new NodeError("Proxmox's answer was not a status object");
    }
    return ((ObjectNode) data).deepCopy();
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String what = Support.blank(c.what()) ? VM : c.what().strip();
    if (!List.of(VM, CT, NODE).contains(what)) {
      problems.add(Problem.error("what", "Choose a virtual machine, a container or a Proxmox node."));
      return problems;
    }
    Support.checkTemplate("node", c.node(), problems);
    Support.checkNodeField("node", c.node(), problems);
    if (what.equals(NODE)) {
      if (Support.blank(c.node())) {
        problems.add(Problem.error("node", "Give the Proxmox node to read."));
      }
    } else {
      Support.checkTemplate("vmid", c.vmid(), problems);
      Support.checkIdField("vmid", c.vmid(), problems);
    }
    Support.checkResultPath(c.resultPath(), problems);
    return problems;
  }
}
