// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.proxmox;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/**
 * A Proxmox server: its address, an API token and, for a server with a self-signed certificate, the
 * fingerprint of the certificate to trust. Every Proxmox node names one; nodes hold no token.
 */
@ServiceType(
    id = "proxmox-server",
    name = "Proxmox server",
    description =
        "A Proxmox VE server (one Proxmox node, or any node of a cluster), reached through its API"
            + " with an API token. The Proxmox nodes of Modcron act as the token's user: they see"
            + " and do what its privileges allow, so give the token only the privileges the flows"
            + " need. Most Proxmox servers have a self-signed certificate: put its SHA-256"
            + " fingerprint in Trusted certificate fingerprint and Modcron trusts that certificate"
            + " and no other.",
    icon = "server")
public record ProxmoxServer(
    @Field(
            label = "Address",
            required = true,
            help =
                "Where the Proxmox web interface and API are, with https and the port, such as"
                    + " https://pve.example.com:8006. Any node of a cluster will do. Only https is"
                    + " accepted, because the token travels with every call.")
        String address,
    @Field(
            label = "API token ID",
            required = true,
            help =
                "The token's full ID: the user, the realm and the token name, such as"
                    + " modcron@pve!flows. Make one in Proxmox under Datacenter, Permissions, API"
                    + " Tokens.")
        String tokenId,
    @Field(
            label = "API token secret",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "The secret Proxmox showed once when the token was made (a UUID). Kept in the"
                    + " server's encrypted secrets file; never shown again, never written to a log line, an error or"
                    + " a Modcron message.")
        String tokenSecret,
    @Field(
            label = "Trusted certificate fingerprint",
            help =
                "Optional. The SHA-256 fingerprint of the server's certificate, 64 hex digits with"
                    + " or without colons, as Proxmox shows it under the node's System,"
                    + " Certificates (pve-ssl.pem). When set, Modcron trusts exactly that"
                    + " certificate and no other, and does not check who signed it, its name or"
                    + " its dates; a different certificate is refused, saying both fingerprints."
                    + " Empty: the certificate must be one the Modcron server trusts (signed by an"
                    + " authority it knows, for the address's name). There is no way to accept any"
                    + " certificate.")
        String certificateFingerprint) {

  /** Without the secret: for anything printed. */
  @Override
  public String toString() {
    return "ProxmoxServer[address=" + address + ", tokenId=" + tokenId + "]";
  }
}
