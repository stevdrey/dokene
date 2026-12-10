# Runbook: restore incident

The database is lost, damaged, or holds data that cannot be trusted, and the question is whether to restore from a backup. This page is the incident wrapper: when to restore, who decides, what to stop first and what to tell whom. The procedure itself, with every command, is the [backup and restore runbook](backup-and-restore.md), and this page does not repeat it. The design is in [ADR 0043](../adr/0043-backup-and-restore-validation.md). Shared rules, roles and escalation are in [the index](README.md).

A restore is always a SEV1. It gives up everything since the backup was taken: with one backup a night, up to 24 hours of approvals, sends, audit rows and dispositions (the RPO). The target from decision to serving users again is 4 hours (the RTO), with the scheduler and sending still off.

## Detection

- The backend cannot reach the database, or cannot start: requests answer `503`, the health check fails, the log shows connection or migration errors.
- The operations summary reads `UNAVAILABLE` in every section. One section alone is a slow read, not a lost database.
- Data is wrong in a way no application path explains: rows missing, a tenant seeing nothing of its own, row level security state or grants changed.
- The host or its volume is gone.

Before thinking of a restore, rule out the cheap causes: the database container is stopped, the disk is full, a password or network setting changed. A database that can be brought back as it is loses nothing. A restore always loses the window.

## Roles

Two people, never one. This is the two role rule of the [backup and restore runbook](backup-and-restore.md):

- **The decider** decides that a restore is needed, names the backup by its `backupId`, hears the results of the isolated restore, signs off on the leftovers and decides each restart step.
- **The executor** runs the commands and reads the `check` and `reconcile` results back.

Settling what was in flight needs a member of each tenant: `OWNER`, `ADMIN` or `OPERATOR` for follow up work, `OWNER` or `ADMIN` to resolve a message.

## Containment

Do these before the restore, in this order.

1. **Stop sending for everyone.** `DOKENE_MESSAGING_OUTBOUND_ENABLED=false` and restart, see [kill switch](kill-switch.md). If the backend is already down, set the value now so that it holds when anything starts again. It is also the default.
2. **Keep the damaged database.** Do not delete the broken volume or reuse its name until the decider says so. It is evidence, and it may still hold rows from the lost window. `promote` refuses to run while the real project has a database volume or a container, and never deletes anything itself: removing them is a decision for the two of you, by hand.
3. **Note the time of the failure.** The lost window runs from the backup's `createdAt` to this time. Everything later in this runbook depends on it.
4. **Bring the backup files and one private key to the restore host**, and no earlier than needed. The key is removed again at the end.

## Escalation

- Both maintainers from the first minute.
- The owner of every tenant, twice. At the start: the service is down, sending is stopped, nothing needs doing yet. At the end: the service is back as of the backup's time, work done since then is gone and must be done again, and which messages they must check before sending anything, see recovery.
- The lost window may hold personal data that was changed or deleted in the application and is back after the restore (a contact marked do not contact, a consent withdrawn). Tell each owner to check those for the lost window before sending resumes.

## Recovery

Follow the [backup and restore runbook](backup-and-restore.md) from "Restoring", step by step: restore into the isolated project, read back and decide, promote, settle what was in flight, restart in order, clean up. What this page adds is where its steps meet the other runbooks.

| Step there | What it is in incident terms | Runbook |
| --- | --- | --- |
| R1, follow up work a worker had claimed | A stale claim whose holder no longer exists | [Stale claims](stale-claims.md) |
| R2, exhausted follow up work with an unknown outcome | Check for a message, then `RESOLVE` | [Stale claims](stale-claims.md) |
| R3, messages in `SENDING` | Uncertain sends. Dispatch recovery must run first, so recovery stays on | [Uncertain sends](uncertain-sends.md) |
| R4, open messages | May have been approved, sent or cancelled in the lost window. Check the provider's records before anything is sent | [Uncertain sends](uncertain-sends.md), step 2 |
| Restart, scheduler on | Watch one tick, then the backlog drain | [Backlog growth](backlog-growth.md) |
| Restart, sending on last | The decider's list for turning sending on | [Kill switch](kill-switch.md) |

### Sends the restored database does not know

A message that was created and sent inside the lost window is not in the restored database at all, and the reconcile report cannot list it. Two things show that such sends exist:

- **The provider's own record** of messages sent in the lost window, compared with the restored message list. This is the check that counts, and the backup and restore runbook requires it before sending goes on.
- **Delivery reports that match no stored message.** After the restart Meta keeps delivering reports for those sends. Each one finds no message, waits out the park window of 15 minutes and is dropped as unmatched: log line `Webhook event unmatched after the park window; eventId=…, tenantId=…`, meter `dokene.webhook.dropped{reason=UNMATCHED_MESSAGE}` (not readable today). Count these lines per tenant for the day after the restart. A tenant with unmatched reports sent messages in the lost window, and its customers have received something the application no longer remembers. The report's provider id is cleared, so the line tells you that a send happened and for which tenant, never which message or customer.

For each tenant with sends in the lost window, the owner decides before sending resumes there: the contact interval cannot protect a customer whose last message is no longer recorded. Keep that tenant's switch off until the owner has compared the provider's record with the message list.

### If no backup is valid

`verify` and `restore` exit `3` on a backup that is not valid. Take the next older complete backup and start again. Each step back widens the lost window by a day, and the last 14 are kept. If none is valid, the incident is no longer a restore: stop, keep everything as it is, and the two maintainers decide together what can be rebuilt from the damaged database and from the provider's records.

## Evidence

The [backup and restore runbook](backup-and-restore.md) lists the evidence of the restore itself: decider and executor, `backupId`, the nine step results, `check`, `reconcile`, the sign off, `promote`, the restart times and the lost window. Add to it:

| Item | Value |
| --- | --- |
| How the damage was noticed, and what cheap causes were ruled out | |
| Time sending was stopped | with the startup log line |
| What happened to the damaged volume | kept where, or removed when and by whose decision |
| Unmatched delivery reports after the restart | count per tenant id, first and last time |
| Tenants with sends in the lost window | tenant ids, and when each owner finished the comparison |
| Tenant owners told | at the start and at the end, with times |
| Time each tenant's sending went back on | |
