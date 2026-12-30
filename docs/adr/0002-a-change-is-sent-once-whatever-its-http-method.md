# 0002 A change is sent once, whatever its HTTP method says

**Status:** Accepted

**Context:** HTTP says GET, HEAD, PUT, DELETE and OPTIONS may be repeated, because repeating them has the same effect.
In Proxmox that is false: a DELETE of a snapshot or a guest, a PUT that changes a configuration, and every POST (power
actions, snapshots, rollbacks) start tasks or change state. A repeat after an answer was lost can delete a second thing,
roll back a guest twice, or hide that the first one worked. (An earlier plugin kit repeated PUT and DELETE; the kit now
repeats only GET and HEAD unless a request says it is safe.)

**Decision:** No call that is not a GET is ever marked safe to repeat, so it is never sent again once it may have
reached Proxmox; only a GET is tried again. A change whose answer is lost (no answer, a broken connection, an
answer that cannot be read, a 5xx) says that it may or may not have been carried out, that it was not repeated, and what to
check (the guest's status, the snapshot list, the task list). If Proxmox returned a task id and only waiting for the task
failed, the error gives the id and how to look at the task.
Rejected: trusting HTTP's idea of idempotent methods.

**Consequences:** A change that fails to connect at all is not tried again either (nothing was sent, and the next Modcron
message can send it).

**Note 30 Dec 2026:** while a node waits for a task it keeps the task id in its node context, by message id: a server
stop, a deploy or a plugin update that falls in the wait puts the message back into the inbox, and the node, handling it
again, goes on waiting for that task whatever the node's settings are by then. This does not hold for a server that is
killed before it saved the context, or for a context that is full: the command may then be sent again.
