# Offline closure escrow qualification

Durable offline returns were exercised on a fresh localhost Paper/Towny/Velocity network. Earlier transfer and completion evidence remains preserved separately; no production server or player account was used.

The configuration uses official Paper 1.21.8 build 55 with the pinned storage startup agent, Velocity 3.4.0 build 566 with modern forwarding, Towny 0.102.0.10 and Java 25 on Windows local storage. Pinned binary hashes are in `test-harness/binaries.json`. The fixture permits only fixed loopback test identities and disables naturally spawned monsters so staged items cannot be lost to unrelated attacks.

## Observed results

| Scenario | Result |
| --- | --- |
| Actual declaration and inventory admission | Passed; a fresh Towny declaration and region assignment provisioned the instance, and Bob entered carrying his real main inventory. |
| Current offline state differs from entry | Passed; imported pearls were moved into an instance chest and the imported offhand shield into a ground drop. The remaining enchanted damaged gear, nested shulker contents and XP were saved on real player logout. |
| Coordinator outage at terminal boundary | Passed; the scheduled final battle sealed `RETURN_ONLY`, but the offline source `.dat` bytes remained unchanged and the battlefield stayed present while the coordinator was unavailable. |
| Final backend artifacts before export | Passed; clean backend refreshes retained the exact offline source `.dat` bytes and terminal state. |
| Durable offline source drain | Passed; native offline capture and positive checkpoints committed `CLOSURE_RETURN` to `ESCROW`, advancing ownership once. Actual worker player data then had empty carried inventory and zero XP. |
| Deletion before reconnect | Passed; Bob remained disconnected while the coordinator reached `CLOSED` / `DELETED`, the runtime retained its `DELETED` tombstone and the world directory disappeared with its chest and ground items. |
| Persistent escrow across restarts | Passed; restarting the coordinator and both backends retained the exact escrow record. Backend storage stayed healthy and custody was not quarantined. |
| Main delivery without worker | Passed; the source worker was stopped before Bob logged in. He routed directly to Towny, received the exact current carried item NBT and XP, preserved his original main ender chest and returned to his normal departure rather than his bed. Main activation advanced the ownership epoch once and completed the same transfer. |
| Reconnect after delivery | Passed; current inventory, completed transfer identity and ownership epoch stayed unchanged, while discarded world items stayed absent. |
| Native offline write denial before drain | Passed; in an independent fresh network, a shared-read Windows handle allowed offline loading but blocked Paper's real player-file replacement at `SOURCE_BEFORE`. Paper logged failure renaming `.dat` to `.dat_old`; the provider quarantined custody and persisted `FAULT`. The transfer stayed `REQUESTED`, source bytes and worker ownership/epoch stayed unchanged, and the world was retained. |
| File handle released after failure | Passed; removing the write denial did not clear quarantine, change saved source items, release ownership or delete the world. |

## Reproduction and evidence

`test-harness/escrow.mjs` asserts the actual inventory, disk, custody and deletion boundaries. The happy run uses ignored `.local-network-escrow`, with ports offset by 200; before/after data remains in its `escrow.json`. The [harness guide](../test-harness/README.md#offline-closure-escrow-qualification) describes each mode. The source worker was unavailable during delivery; targeted coordinator tests also set its capability unavailable to verify routing independently of any recently cached advertisement.

The final preflight guard was added after the happy run's backend restart. The independent native-failure case used that final artifact: actual preflight reading succeeded before the later checkpoint write was denied. Unsupported third-party adapter capture was not live-qualified; adapters must explicitly support offline capture, and the default API refuses it. This does not claim live qualification of every preflight rejection path.

`test-harness/escrow-file-lock.ps1` runs only in ignored `.local-network-escrow-fault` with ports offset by 300. It verifies a source path inside that disposable worker, holds its actual offline `.dat` file with shared-read access and starts the coordinator at the terminal boundary. `escrow-fault.json` records the resulting hold. `escrow.mjs fault-held` then checks the retained source after the handle is released. This injected failure at the real `SOURCE_BEFORE` save, before clearing carried state; it did not inject `SOURCE_DRAINED` failure or kill the process at every receipt boundary.

An initial fixture attempt encountered a main-world pillager attack before entry. Its inventory assertion correctly rejected comparison with the pre-death entry image. The entire coordinator/backend namespace is preserved as `.local-network-escrow-attempt1`; no custody or items were reset to make it pass. Subsequent disposable preparation uses peaceful difficulty with monster spawning disabled.

The final scoped builds reported 93 passing tests and two platform-dependent filesystem-link skips, with no failures or errors. This is qualification of the pinned local configuration, not a production latency benchmark or exhaustive process-kill test at every receipt boundary. Third-party state adapters need explicit offline support; an unprovable source remains held rather than using the original entry inventory.

Both happy and fault Paper/Velocity networks exited cleanly. Their owned coordinators and fixture controllers were stopped afterward, and all sixteen isolated escrow ports were verified free. The successful escrow, quarantined fault and initial environmental-failure namespaces remain preserved with their coordinator/backend data and receipts together.
