# 0001 A certificate is trusted by its fingerprint, never "any certificate"

**Status:** Accepted for v1 (nodes lead's brief; confirm when Node API 0.8's trust manager lands)

**Context:** Most Proxmox servers have a self-signed certificate, so the Modcron server cannot verify it against its
authorities, and a plugin that cannot connect is useless on most installations. The usual way out, "don't check the
certificate", lets anyone on the network read the API token and change the server.

**Decision:** The Proxmox server service has an optional *Trusted certificate fingerprint* (SHA-256). When it is set,
exactly the server's own certificate with that fingerprint is trusted, and nothing else: the check ignores who signed it, its name
and its dates, because the fingerprint already says which certificate is meant. A different certificate fails the TLS
handshake, before any request is sent, and the error names both fingerprints and says what to do (renewed certificate, or
someone intercepting). When it is empty the server's authorities decide, and a refusal says how to find and enter the
fingerprint. There is no option to accept any certificate, and `skipsTlsChecks` is never true.
Rejected: "don't check the certificate" (the SSH plugin's escape hatch for host keys); trust on first use (it hides the
very case the fingerprint exists to catch, and a flow has nobody to ask).

**Consequences:** A renewed certificate stops the flows until someone copies the new fingerprint: deliberate. The check
is a trust manager of the plugin's own on the node's HTTP client, so that client is built per service (not the kit's shared
client). Move to the server's trust manager when the Node API offers one.
