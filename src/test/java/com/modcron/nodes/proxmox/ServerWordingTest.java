// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The reasons given for a certificate that was refused, from the server's own wordings. */
class ServerWordingTest {
  static final String SELF_SIGNED =
      "The connection to Proxmox was lost: IOException (The certificate of pve-standin is signed by"
          + " 'pve-standin', which this server does not trust. Put that authority's certificate in"
          + " modcron.tls.extra-certificates and restart, or turn on this node's option not to check"
          + " the server's certificate, if it has one.)";
  static final String GENERIC =
      "The connection to Proxmox was lost: IOException (The certificate of 127.0.0.1 is not one this"
          + " server trusts. Put its authority's certificate in modcron.tls.extra-certificates.)";

  @Test
  void theServersWordingsGiveOurReasonAndTheKitsKindDecidesNotTheText() {
    assertThat(ProxmoxApi.reasonOf(SELF_SIGNED)).isEqualTo("its certificate is not signed by an authority the Modcron server trusts");
    assertThat(ProxmoxApi.reasonOf(GENERIC)).isEqualTo("its certificate is not signed by an authority the Modcron server trusts");
    assertThat(ProxmoxApi.reasonOf("The certificate of Proxmox is not trusted or does not match its address: SSLHandshakeException (x) (nothing was sent)"))
        .contains("not signed by an authority");
  }
}
