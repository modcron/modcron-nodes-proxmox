# modcron-nodes-proxmox

Nodes for [Modcron](https://github.com/modcron) that manage the virtual machines and containers of a [Proxmox VE](https://www.proxmox.com/en/proxmox-virtual-environment/overview) server through its API: read their status, list them, power them on and off, take and roll back snapshots, and call any other API path. The words these nodes use are in [GLOSSARY.md](GLOSSARY.md); the decisions behind their less obvious rules are in [docs/adr/](docs/adr/).

**Status: beta.** These nodes have **not yet been tried against a real Proxmox server: no Proxmox VE version has been tried for real**; everything was tried on a stand-in only, written from the API documentation of Proxmox VE 8.x. Their tests run against a stand-in that serves Proxmox's API over TLS, written from Proxmox's published API documentation. Not yet checked on a real server: the wording of Proxmox's error answers (this plugin reads the `message` and `errors` of the JSON body and falls back to a hint of its own when there is none), the task and snapshot calls' exact behaviour, and every Proxmox VE version. Try them on a server you can afford to restart, with a token that has only the privileges below, and tell us what you find.

Plugin id `modcron-nodes-proxmox`, palette category **Proxmox**. Needs Node API 0.5 or newer.

## The service: Proxmox server (`proxmox-server`)

Under Services, create a **Proxmox server** service and pick it in each node's *Proxmox server* field. Nodes hold no token.

| Field | Meaning |
|---|---|
| Address | `https://pve.example.com:8006`: https, the host and the port. Any Proxmox node of a cluster will do. `http://` is refused, because the token travels with every call. |
| API token ID | `user@realm!tokenname`, such as `modcron@pve!flows`. Make a token under Datacenter, Permissions, API Tokens. |
| API token secret | The secret Proxmox showed once. A secret field: kept in the server's encrypted secrets file, never shown again, never written to a log line, an error or a Modcron message. |
| Trusted certificate fingerprint | Optional. The SHA-256 fingerprint of the server's certificate, see below. |

User names and passwords (login tickets) are not supported in this version, only API tokens.

Each node checks the token with `GET /version` when it starts and writes the Proxmox VE version to the node log. A refused token or a certificate that is not the trusted one raises the node's alarm.

### The certificate

Most Proxmox servers have a self-signed certificate. Copy its fingerprint from Proxmox (the Proxmox node's *System*, *Certificates*, `pve-ssl.pem`, *Fingerprint*; 64 hex digits, with or without colons, optionally after `SHA256:`) into *Trusted certificate fingerprint*. Then Modcron trusts **that certificate and no other**: it does not look at who signed it, its name or its dates.

- If the server shows another certificate, the call is refused **before anything is sent**, in words that name both fingerprints and say what to do: if the certificate was renewed or replaced, copy the new fingerprint; if you do not know that it was, someone may be intercepting the connection.
- If the field is empty, the certificate must be one the Modcron server trusts (a public authority's, or one added with `modcron.tls.extra-certificates`). A self-signed certificate is then refused, saying where to find its fingerprint.
- **There is no setting that accepts any certificate.** See [ADR 0001](docs/adr/0001-a-certificate-is-trusted-by-fingerprint-never-by-default.md).

### Privileges

A token acts with its user's privileges, or, with privilege separation (the default), with the permissions given to the token. Give it only what the flows need:

| Node | Privilege |
|---|---|
| Proxmox Status | `VM.Audit` on `/vms/<id>` (a guest), `Sys.Audit` on `/nodes/<proxmox node>` (a Proxmox node) |
| Proxmox List | what the token may see: `VM.Audit`, `Sys.Audit`, `Datastore.Audit` (the list holds only those) |
| Proxmox Power | `VM.PowerMgmt` on `/vms/<id>` |
| Proxmox Snapshot | `VM.Snapshot` (create, delete) or `VM.Snapshot.Rollback` (rollback) on `/vms/<id>`; `VM.Audit` to list |
| Waiting for a task | the task's owner (the token's user), or `Sys.Audit` on the Proxmox node |

A refusal (403) says which privilege is missing, from Proxmox's own answer.

## The nodes

All of them find a guest by its **ID** on whichever Proxmox node it runs (one extra read, `GET /cluster/resources`), unless *Proxmox node* is filled in. Proxmox's answer goes to the *Result path* (default `payload.proxmox`), which keeps the rest of the payload. Errors go to the error output.

### Proxmox Status (`proxmox-status`)

The status and resources of a **virtual machine**, a **container** or a **Proxmox node**, as Proxmox gives them (`status`, `cpu`, `mem`, `maxmem`, `uptime`, disks …), with `node` (and `kind` for a guest) added. It only reads.

### Proxmox List (`proxmox-list`)

The **Proxmox nodes**, **virtual machines**, **containers**, both kinds of guest, or **storage** of the cluster, from one `GET /cluster/resources`. Filters: Proxmox node, status, name contains, tag; the list is cut at *Most entries* (default 500, at most 5000). The result is `{items, count, total, truncated}`. It only reads. The answer is read up to 8 MB.

### Proxmox Power (`proxmox-power`)

`start`, `shutdown` (graceful, with a *Time limit* and optionally *Force stop* when it passes), `stop` (hard), `reboot`, `suspend`, `resume`, for a virtual machine or a container. The result is the **task id** (`upid`), the Proxmox node, the guest's kind and ID and the action. With **Wait for the task**, the node waits (for up to *Wait up to* seconds, looking every 1 to 5 s) and the result says how the task ended: `exitstatus`, `ok`, `warnings`, `seconds` and a `summary` in words. A task that ends in an error (`ended with an error: VM quit/powerdown failed - got timeout`) or is still running when the wait is up goes to the error output with its task id and how to look at it. If the server is stopped, or a deploy or a plugin update changes the node, while it waits, the node goes on waiting for the same task when it starts again and does not send the command again. That holds for a stop between two looks at the task: if it falls in a look, the message goes to the error output, the command is not sent again, and the task id is in the node log. After such a stop, *Wait up to*, `seconds` and the `summary` count from the start of the task, the time the server was down included. If the server is killed before the task id is saved, a message that the node keeps on disk (*Keep waiting messages on disk*) is handled again when the server starts, and the command is sent again. Otherwise the message is lost, and nothing is sent again. If the node's context is full, the task id cannot be kept: the node log says so, and a stop, a deploy or a plugin update during that wait sends the command again. A reset of the node ends the wait: the message goes to the error output, and the task goes on at Proxmox.

### Proxmox Snapshot (`proxmox-snapshot`)

`create` (name, description, optionally the virtual machine's memory), `list` (`items` with `name`, `description`, `time`, `parent`, `vmstate`, and `count`; Proxmox's own "current" entry is left out), `rollback` (optionally starting the guest after), `delete` (optionally forced). Create, rollback and delete return the task id and can wait for it as Power does.

### Proxmox Call (`proxmox-call`)

Any API path, with a method (GET, POST, PUT, DELETE) and parameters, for everything else. The path is as in the [API viewer](https://pve.proxmox.com/pve-docs/api-viewer/) without `/api2/json` (`/nodes/pve1/qemu/100/config`). Parameters come from *Parameters* (name and value rows) and/or an object in the payload (*Parameters from*; `true` and `false` are sent as `1` and `0`, a list as comma-separated text). For a GET or DELETE they go in the query, for a POST or PUT in the body. Proxmox's `data` goes to the result path; with **Wait for the task** and a task id as the answer, how the task ended instead. The path must stay under the API (no `..`, no query, no way to another host).

## Changes are sent once

A **change** (any POST, PUT or DELETE) is sent once and **never sent again once it may have reached Proxmox**. If the answer is lost (the connection breaks, Proxmox does not answer in time, the answer cannot be read, a 5xx), the error says it **may or may not have been carried out**, that it was **not repeated**, and what to check before sending it again (the guest's status, the snapshot list, the task list). If Proxmox answered with a task id and only waiting for the task failed, the error gives the id and how to look at the task. A **read** (GET) is tried again after a lost connection or a 502, 503 or 504. See [ADR 0002](docs/adr/0002-a-change-is-sent-once-whatever-its-http-method.md).

## Simulate

When a node is simulated (the editor's simulate), reads run and changes do not:

- Status, List and a Call's GET run as they would.
- Power reads where the guest is and what state it is in, and says what it would send.
- Snapshot lists the snapshots and says what it would do and whether the snapshot is there.
- A Call's POST, PUT or DELETE says the method, the path and the parameters it would send. Nothing that changes anything is sent, and a read is tried once.

## Errors, in words

- **401**: Proxmox does not accept the token; check the ID and secret in the service, that the token exists and has not expired, and that its user is enabled.
- **403**: the missing privilege and where (`VM.PowerMgmt is missing on /vms/100`), read from Proxmox's answer.
- **500, 595 and other errors**: Proxmox's own message (`Configuration file … does not exist`, `snapshot 'x' already exists`, `No route to host`), and the parameters it names in a 400.
- **A certificate that is not the trusted one**: see above.

## Limits

Answers are read up to 4 MB (Call: *Largest answer*, up to 8 MB; List: 8 MB) and counted in the server's working memory, so a flow at the smallest server size (a 128 MB heap) ends in a result or a refusal in words, never an exit. A call that gets no answer in 30 s fails (Call: *Time limit*, up to 300 s). A wait for a task is at most 3600 s. A Call carries at most 100 parameters.

## Build

Needs Java 26 or newer and Maven. **This repository cannot be built from outside yet:** it compiles against the Modcron Node API and the [plugin kit](https://github.com/modcron/modcron-plugin-kit) and its tests run on the Modcron engine and test harness, none of which are published yet. The kit is shaded into the jar and relocated to `com.modcron.nodes.proxmox.kit`; nothing else is bundled (see NOTICE).

```
mvn verify
```

The tests never call a real Proxmox server. They run against a stand-in served over TLS with a certificate made for the test by the JDK's `keytool`. One optional test, `ApiDocCheck`, compares the stand-in's table of Proxmox's API with Proxmox's own documentation: set `PVE_APIDOC` to a copy of `https://pve.proxmox.com/pve-docs/api-viewer/apidoc.js` to run it (it is skipped, saying so, without it; the build never fetches it).
