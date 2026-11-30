# Administrative cancellation and custody recovery

These operations require `siegebridge.admin`. The Towny bridge queues durable coordinator commands; a queued message is not confirmation that returns, settlement or deletion have finished. Query `/stb status <siege-or-command-uuid>` for the resulting lifecycle.

## Find and control a siege

`/stb` opens the active siege list. Use **Status**, **Select**, **Enter** and **Copy UUID** in chat; `/stb list all` also includes finished sieges. Lists have six entries per page with clickable navigation. Administrator controls fill in the siege UUID and suggest a command for review before you send it. **Start battle** suggests an immediate 300-second battle; edit the duration and eligible online roster before sending.

Tab completes permitted commands, unambiguous town names, siege UUIDs, configured regions, online players and battle arguments. Siege arguments also accept a unique UUID prefix or `current`. Selecting a siege lets `/stb status`, `/stb enter`, `/stb retry` and `/stb recover` omit its ID; `/stb region canvas-dev` assigns the selected siege. Without a selection, these commands use the sole eligible active siege and refuse ambiguous matches. An unavailable selection never silently switches to another siege. Selection lasts until disconnect.

`/stb help` shows clickable examples. On the worker, `/sr list`, `/sr status` and `/sr leave` provide instance controls and a safe return to Towny. Worker commands preserve coordinator ownership: use Towny `/stb` for network battle authorization and participation.

## Retry or recover a stuck siege

`/stb retry <siege-uuid>` retries failed provisioning with the original declaration snapshot and region assignment; it does not replace a changed battlefield. For a reported `RECOVERY_REQUIRED` instance, inspect the durable state and use `/stb recover <siege-uuid>` to resume its recorded battle boundary or explicitly accept an already retained terminal outcome. Downtime does not generate capture points. Administrative cancellation is available when abandoning the siege is the intended action, with the same custody and settlement requirements described below. None of these commands overrides backend storage quarantine or resets ownership evidence.

## Cancel a siege

```text
/stb cancel <siege-uuid> <reason...>
```

Cancellation records a stable cancellation ID, outcome ID, reason and administrator. `CANCEL_REQUESTED` stops new admissions. The assigned worker seals `RETURN_ONLY`, stops gameplay and returns current online inventories; offline carried state follows the same verified closure-escrow protocol as normal completion. Cancellation does not append a winning battle result or manufacture a winner.

Cancellation settlement records cancellation metadata and refunds a confirmed reservation to the original payer under one stable refund effect. A conquest's original payer is its attacking nation. A revolt's original payer is its town. Cancellation does not award winner payouts, apply political outcomes or grant siege immunity. Missing or ambiguous reservation/refund evidence stays held for reconciliation rather than repeating an uncertain external economy call. A zero reservation requires no monetary operation.

Towny ruin or deletion of the target town, or deletion of a nation recorded in the declaration, automatically cancels an undecided siege through the same custody path. Accepted white-banner decisions and recorded results retain their winner. When an original refund or payout account has been deleted before a payment was attempted, settlement records an `UNCLAIMED_PAYMENT` with the original UUID and exact amount. This creates a durable accounting obligation without depositing to a successor. `/stb effects` shows that obligation and any earlier ambiguous payment that still requires reconciliation.

The world can be deleted only after settlement and carried custody are secured. A worker outage, incomplete escrow or storage uncertainty keeps cleanup pending. Duplicate cancellation and restart retain the accepted identities and applied effects. A cancellation racing an already sealed normal outcome cannot replace that outcome.

If a genuine terminal battle checkpoint beats a pending cancellation, the coordinator retains that exact checkpoint and the cancellation request audit in `RECOVERY_REQUIRED`. `/stb recover <siege-uuid>` explicitly accepts the immutable normal outcome; its winner settlement then proceeds without a cancellation refund. The cancellation request remains an audit record, while status identifies the accepted outcome. A cancellation request alone is insufficient evidence to refund the reservation.

## Inspect a held player

```text
/stb custody inspect <online-player-or-uuid> [raw]
```

Inspection shows ownership, transfer phase and recovery proof status, with prefilled **Prepare recovery** and **Commit verified recovery** commands. Commit appears only for a ready plan and still requires the coordinator's existing checks. Add `raw` for the full audit JSON including fingerprints and receipts. Neither form prints serialized item bytes. The existing `/stb custody [player-uuid]` status command remains available.

## Prepare and commit exact recovery

```text
/stb custody prepare <player-uuid> <transfer-uuid> <ownership-epoch>
/stb custody inspect <player-uuid>
/stb custody commit <player-uuid> <transfer-uuid> <ownership-epoch> <plan-uuid>
```

Preparation fences that incomplete transfer into a held state and requests fresh observations from the required backends. The plan stays `WAITING` until native storage checkpoints, local journals and saved image fingerprints agree with the immutable coordinator payload. Unavailable or quarantined backends cannot supply a substitute acknowledgment.

The plan retains the requesting and committing administrator, command UUID and timestamp. Repeating preparation for its current valid plan preserves that audit identity.

A verified closure escrow can be inspected and resumed after its disposable world has been deleted and its original worker stopped. Its committed source evidence remains in the coordinator; the destination still supplies the fresh observation required by the plan. Offline inspection uses the supported storage provider and offline state adapters.

Commit accepts only the current `READY` plan, exact transfer and unchanged ownership epoch with fresh matching proofs. It resumes the recorded phase without changing ownership or writing another inventory itself. The ordinary handoff then continues once the player reaches its authorized destination. A stale epoch, missing plan or incomplete observation is rejected. Reinspect after any intervening transfer rather than reusing old command arguments.

These tools do not clear storage quarantine, rebuild entry equipment, reset a ledger, accept an arbitrary current inventory or discard conflicting proof. If the required evidence cannot be established, the transfer remains held for investigation.

## Discard an offline closure escrow

```text
/stb custody inspect <player-uuid> raw
/stb custody discard-prepare <player-uuid> <transfer-uuid> <ownership-epoch> <payload-sha256> <reason...>
/stb custody inspect <player-uuid>
/stb custody discard-commit <player-uuid> <transfer-uuid> <ownership-epoch> <plan-uuid>
```

Discard requires an unstaged closure escrow from its original closed and retired siege assignment. Use the exact fingerprint from inspection. Preparation freezes routing while the Towny backend verifies the offline native save and its prior drained-inventory journal. It never imports the escrow or clears a current Towny inventory. Commit requires the current READY plan, a healthy Towny storage provider, and fresh native proof. Both commands require `siegebridge.admin`.

A completed discard advances ownership to Towny once, keeps the transfer, source receipts and administrator audit, and removes the exact immutable image from the coordinator's live escrow store. Backups and historical source evidence are retained under their existing retention policies. If the coordinator stops between the durable commit and file removal, startup or resending the same discard-commit completes removal. Expired proof can be refreshed with the same discard-prepare parameters. Before commit, `/stb custody discard-abort <player-uuid> <transfer-uuid> <ownership-epoch> <plan-uuid>` restores ordinary delivery of the same escrow at the same epoch. A missing, nonempty, online, or inconsistent Towny save leaves the escrow held for inspection.

Keep discard-aware coordinator and Towny artifacts in any later rollback. Restoring a pre-discard ledger or payload may make the discarded items deliverable again.

## Plugin API and wire requests

`TownySiegeApi` exposes `cancelSiege`, `inspectCustody`, `prepareCustodyRecovery` and `commitCustodyRecovery`, each taking the administrator sender and the identities shown above. Recovery methods return a compact `RecoveryInspection`; cancellation returns a durable command ID.

Authenticated Towny control requests use `CANCEL` with `Protocol.Cancel(reason)`, `CUSTODY_INSPECT` with `Custody.Player`, `CUSTODY_RECOVERY_PREPARE` with `Custody.RecoveryRequest` and `CUSTODY_RECOVERY_COMMIT` with `Custody.RecoveryCommit`. Preserve a command UUID when retrying an unknown transport outcome, and query accepted state before starting another operation. Backend recovery observations are authenticated to their specific backend and contain fingerprints and receipts rather than item payloads.
