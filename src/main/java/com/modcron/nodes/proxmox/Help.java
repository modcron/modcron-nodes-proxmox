// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

/** Help texts the Proxmox node types share. */
final class Help {
  private Help() {}

  static final String SERVER =
      "The Proxmox server to use. Create a Proxmox server service under Services: it holds the"
          + " address, the API token and, for a self-signed certificate, the fingerprint to trust."
          + " Nodes hold no token.";

  static final String KIND = "Whether it is a virtual machine (QEMU) or a container (LXC).";

  static final String NODE =
      "Optional. The Proxmox node (the host in the cluster) it runs on, such as pve1. Empty: Proxmox"
          + " is asked where the guest is, which also follows it when it is moved to another"
          + " Proxmox node. May use {{path}}.";

  static final String VMID =
      "The ID of the virtual machine or container, a whole number from 100, such as 100 or"
          + " {{payload.vmid}}. May use {{path}}.";

  static final String RESULT =
      "Where the result is written. Must be under payload. The default, payload.proxmox, keeps the"
          + " rest of the payload.";

  static final String NOT_TRIED =
      " Not yet tried against a real Proxmox server: its tests run against a stand-in.";

  static final String WAIT =
      "Off: the result is the task id (UPID) as soon as Proxmox has started the task, and the"
          + " flow carries on while it runs. On: wait until the task ends and write how it ended"
          + " (its exit status in words); a task that ends in an error, or does not end in time,"
          + " goes to the error output, saying its task id.";

  static final String WAIT_SECONDS =
      "How long to wait for the task, in seconds, 1 to 3600. When it runs longer the error says"
          + " so; the task keeps running at Proxmox and the error gives its id. While waiting,"
          + " this node holds one of its workers.";
}
