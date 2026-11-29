# Administrative cancellation and recovery qualification

The administrator workflow was exercised on a fresh isolated localhost network under ignored `.local-network-admin`, with ports offset by 400. Earlier transfer, cleanup and escrow evidence remains preserved. No production server or player account was used.

The configuration uses official Paper 1.21.8 build 55 with its pinned storage startup agent, Velocity 3.4.0 build 566 with modern forwarding, Towny 0.102.0.10 and Java 25 on Windows local storage. The fixture admits only fixed loopback identities and uses peaceful difficulty. Binary hashes remain in `test-harness/binaries.json`.

## Observed results

| Scenario | Result |
| --- | --- |
| Preparation cancellation through `/stb cancel` | Passed; cancellation sealed `RETURN_ONLY` without appending a battle result or winner. The online player's exact current inventory returned, while the offline player's carried state committed to escrow. |
| Cancellation settlement and disposal | Passed; the accepted cancellation outcome matched the settlement and runtime cancellation ID. The instance reached `CLOSED` / `DELETED`, and its world directory disappeared. Towny stored cancellation metadata without immunity; no political or immunity effect was issued. |
| Duplicate cancellation | Passed; a duplicate operation and replay of the same command UUID retained the original cancellation, outcome and applied settlement receipts. |
| Stale recovery preparation | Passed; an outdated ownership epoch was rejected without changing escrow phase or ownership. |
| Missing recovery evidence | Passed; stopping the destination before preparation produced `WAITING`. Committing that correct plan without backend observations returned `UNPROVEN`; an unrelated plan UUID was also rejected. Escrow ownership remained unchanged. |
| Native observations and administrator commit | Passed; with the original world deleted and worker stopped, a restarted main backend provided an exact saved-image observation and positive storage checkpoint. The plan reached `READY`; stale commit epoch was rejected, then the actual administrator prepare/commit commands resumed the same plan as `COMMITTED`. |
| Recovery output and audit | Passed; inspection and administrator console output contained fingerprints and receipts without `itemsBase64` or serialized item bytes. The plan recorded the original requesting actor and committing console actor with command IDs and timestamps. |
| Recovered item delivery | Passed; the offline player received exact current item NBT, nested contents and XP, preserving original main ender storage. Ownership advanced once during normal activation after recovery. |
| Restart and duplicate effect identity | Passed; coordinator/main restart retained the exact first cancellation and applied settlement receipts, while both returned inventories remained unchanged. Another cancellation request did not add settlement effects. |
| Cancellation during an active battle | Passed; the same town accepted another declaration without cancellation immunity. Cancellation of its running battle sealed the cancellation ID without a battle result or winner, returned online gear, escrowed offline gear and deleted the instance. The remaining escrow then delivered exact current items and XP. |

## Evidence and limits

`test-harness/admin.mjs` contains the assertions. Before/after inventory and compact recovery inspections remain in ignored `.local-network-admin/admin.json`; test inventory bytes are retained only as local fixture evidence. `/townState` reads the real Towny cancellation and immunity metadata without modifying it. Commands and operational semantics are described in [the administrator guide](admin-operations.md).

The live configuration has a zero war chest and no external economy provider. It proves cancellation's distinct settlement path and stable effects, but does not establish an actual nonzero balance refund. Focused settlement tests cover confirmed-reservation refund identity, repeat execution and ambiguous external-effect holds. The normal terminal-result versus cancellation race is covered by targeted tests rather than an additional timing-dependent live run.

The active-battle fixture verifies cancellation from the actual `BATTLE` phase with an empty fighter roster. It does not repeat banner capture or combat-scoring qualification.

The platform build reported 110 passing tests and two filesystem-link skips, with no failures or errors. This is qualification of the pinned local configuration, not a test of arbitrary third-party adapters or recovery from every possible storage failure. Recovery never cleared quarantine, replaced entry gear, edited a ledger or fabricated a receipt in these scenarios.

Both Paper backends and Velocity exited cleanly. Their owned coordinator and fixture controllers were stopped afterward, and all eight administrative fixture ports were verified free. The complete namespace remains preserved with both cancellation histories, inventory comparisons, compact recovery proofs, audits and backend journals.
