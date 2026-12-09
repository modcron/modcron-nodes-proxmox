// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.NodeError;

/** The two kinds of guest a Proxmox server runs: a virtual machine (QEMU) or a container (LXC). */
enum Guest {
  VIRTUAL_MACHINE(Guest.VM, "qemu"),
  CONTAINER(Guest.CT, "lxc");

  /** The labels, as constants for field options. */
  static final String VM = "virtual machine";

  static final String CT = "container";

  /** The words of the Kind field and of the texts. */
  final String label;

  /** The name in Proxmox's API paths: qemu or lxc. */
  final String api;

  Guest(String label, String api) {
    this.label = label;
    this.api = api;
  }

  static Guest of(String label) throws NodeError {
    if (label == null || label.isBlank() || label.strip().equals(VIRTUAL_MACHINE.label)) {
      return VIRTUAL_MACHINE;
    }
    if (label.strip().equals(CONTAINER.label)) {
      return CONTAINER;
    }
    throw new NodeError("Kind must be 'virtual machine' or 'container', not '" + label + "'");
  }

  /** The path of this guest on a Proxmox node: {@code /nodes/pve/qemu/100}. */
  String path(String node, long vmid) {
    return "/nodes/" + node + "/" + api + "/" + vmid;
  }
}
