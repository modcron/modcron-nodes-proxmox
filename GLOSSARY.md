# Glossary

The words the Proxmox plugin uses in its code, help texts, errors and docs. Modcron's own words (node, flow, service,
alarm, simulated, working memory, error output) mean what the Modcron Node API says they mean. The plugin kit's words
(no resend once sent, answer cap, try, outage) mean what the [plugin kit's glossary](https://github.com/modcron/modcron-plugin-kit/blob/main/GLOSSARY.md) says.

**API token** — A Proxmox credential made for one user under Datacenter, Permissions, API Tokens: an ID
(`user@realm!tokenname`) and a secret shown once. The Proxmox server service holds both. A token acts with its user's
privileges, or, if it was made with privilege separation, only with the permissions given to the token itself.
_Avoid_: key, password, ticket (a Proxmox login ticket is a different thing and not supported).

**Change** — A call that changes something at Proxmox: any POST, PUT or DELETE. A change is sent once and never sent
again once it may have reached Proxmox, whatever its HTTP method says about repeating (see ADR 0002). A **read** is a GET.
_Avoid_: write (for the call), action (for the call; "action" is the Power node's field).

**Guest** — A virtual machine or a container: what Proxmox runs. Named by its **ID** (a whole number from 100) and found
on whichever Proxmox node it is. _Avoid_: VM (alone), CT, instance, machine.

**ID** — A guest's number (Proxmox's `vmid`). Unique across a cluster, for virtual machines and containers together.

**Kind** — Whether a guest is a **virtual machine** (QEMU, `qemu` in Proxmox's paths) or a **container** (LXC, `lxc` in
its paths). _Avoid_: type (Proxmox's resource lists use "type" for more than that).

**Proxmox node** — A host of a Proxmox cluster, such as `pve1` (a lone server is a cluster of one). Always said in full:
a bare "node" in these texts is a Modcron node. _Avoid_: host, server (for a Proxmox node), PVE node.

**Proxmox server** — What a Modcron flow talks to: a Proxmox VE address, an API token and a trusted certificate
fingerprint, held by a Proxmox server service (`proxmox-server`). Any Proxmox node of a cluster will do as its address.
Nodes name the service and hold no token.

**Task** — What Proxmox starts for a change that takes time (a power action, a snapshot): it answers at once with the
**task id** and carries on. A task ends with an **exit status**: `OK`, `WARNINGS: n` (counted as OK, with the warnings
said) or an error text. _Avoid_: job, operation (the Snapshot node's field is its Operation).

**Task id (UPID)** — Proxmox's name for a task, `UPID:<proxmox node>:…`. Results and errors give it so the task can be
looked at later (`GET /nodes/<proxmox node>/tasks/<upid>/status`).

**Trusted certificate fingerprint** — The SHA-256 fingerprint of the one certificate Modcron trusts for a Proxmox server
that has a self-signed certificate. When set, that certificate and no other is trusted, and who signed it, its name and
its dates are not looked at; a different one is refused, in words naming both fingerprints. When empty, the certificate
must be one the Modcron server trusts. There is no setting that accepts any certificate (ADR 0001).
_Avoid_: pinned certificate (in texts for people), thumbprint, "ignore TLS errors", "insecure".

**Wait for the task** — A setting of the Power, Snapshot and Call nodes. Off: the result is the task id. On: the node
waits until the task ends, for at most **Wait up to** seconds, and writes how it ended. A task that ends in an error, or
that is still running when the wait is up, goes to the error output with its task id. The wait holds one worker of the
node. A wait cut by a server stop, a deploy or a plugin update goes on with the same task afterwards.
