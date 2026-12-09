// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.kit.CallFailed;
import com.modcron.node.NodeError;

/**
 * A Proxmox call that failed, in words. It says what the kit said of the failure (its kind and
 * whether a change that was sent may have been carried out), so a node can add what to check.
 */
final class ProxmoxError extends NodeError {
  private static final long serialVersionUID = 1L;

  private final CallFailed.Kind kind;
  private final int status;
  private final boolean mayHaveBeenCarriedOut;

  ProxmoxError(String what, CallFailed.Kind kind, int status, boolean mayHaveBeenCarriedOut) {
    super(what);
    this.kind = kind;
    this.status = status;
    this.mayHaveBeenCarriedOut = mayHaveBeenCarriedOut;
  }

  CallFailed.Kind kind() {
    return kind;
  }

  int status() {
    return status;
  }

  /** A change was sent and no clear answer came: it was not repeated, and may have happened. */
  boolean mayHaveBeenCarriedOut() {
    return mayHaveBeenCarriedOut;
  }

  /** The same failure with more words after its own. */
  ProxmoxError and(String more) {
    return new ProxmoxError(getMessage() + " " + more, kind, status, mayHaveBeenCarriedOut);
  }
}
