# Step 5: completion and instance cleanup qualification

Completion is exercised on a fresh disposable localhost network, with the faulted step 4 network preserved separately. No production server or player account is involved.

This report records the initial implementation, which held deletion until offline owners reconnected. The later durable closure-escrow implementation has a [separate qualification report](offline-escrow-validation.md); current behavior is described in [player transfers](player-transfers.md).

The configuration uses official Paper 1.21.8 build 55 with the pinned storage startup agent, Velocity 3.4.0 build 566 with modern forwarding, Towny 0.102.0.10 and Java 25 on a Windows local filesystem. The separate test fixture admits only its fixed loopback identities. Binary hashes remain in `test-harness/binaries.json`.

## Observed results

| Scenario | Result |
| --- | --- |
| Actual Towny declaration, region assignment and snapshot provisioning | Passed; the fresh siege reached `READY` with a one-battle completion requirement. |
| Real carried assets and leftovers | Passed; two players entered with exact normalized inventory NBT. Imported pearls were moved into an instance chest and imported diamonds into real ground drops; the rest remained carried. |
| Final authorized battle during coordinator outage | Passed; the normal scheduled ending boundary sealed `RETURN_ONLY` independently. Current carried gear and the world remained intact while returns could not contact the coordinator. |
| Online completion return | Passed; after coordinator recovery, the remaining online player automatically returned to Towny with the exact current carried inventory and original main ender storage. |
| Offline owner blocks deletion | Passed; settlement reached `APPLIED` but cleanup remained `DRAINING` and the world stayed present while the second player remained offline and worker-owned. |
| Worker restart while draining | Passed; the offline player's saved `.dat` bytes, ownership and epoch remained unchanged. The world stayed `READY`, cleanup stayed `DRAINING`, storage remained healthy and custody was not quarantined. |
| Offline final return | Passed; reconnect routed the remaining worker owner through the closing instance and back to Towny with exact current inventory and original main ender storage. |
| Real deletion failure and retry | Passed; an exclusive Windows handle blocked deletion of one file inside the world. The worker retained `DELETION_PENDING` and its positive retirement receipt, and the coordinator retained the error. Releasing the handle allowed a later cleanup attempt to finish automatically. |
| Permanent battlefield disposal | Passed; after the final carried owner returned, the world directory disappeared, Paper no longer loaded it, runtime retained a `DELETED` tombstone and the coordinator reached `CLOSED` / `DELETED`. The chest and ground items were part of the deleted world. |
| Deleted-instance restart and reentry | Passed; a clean worker restart kept the deleted world absent with healthy storage and no custody quarantine. Historical results and outcome identity stayed unchanged; provisioning retry and player reentry did not recreate discarded state. |

## Reproduction and evidence

Platform packaging and targeted checks completed with 83 tests passing and two filesystem-link tests skipped on Windows. Completion tests cover settlement and offline ownership gates, unfinished transfers, stale acknowledgments, failed cleanup retries, restart persistence, deletion path isolation and tombstone integrity. Legacy SiegeWar tests and production load tests were not run.

The isolated namespace is ignored `.local-network-step5`, with each harness port 100 above the original network. `test-harness/completion.mjs` contains the assertions and retains before/after inventory evidence in that namespace's `completion.json`. The [harness guide](../test-harness/README.md#completion-qualification) describes preparation and separate scenario boundaries. `refresh-pending` cleanly installs current worker artifacts and verifies the offline custody hold before final draining.

`test-harness/cleanup-lock.ps1` owns an exclusive handle to a newly created fixture file inside that one disposable world. It releases the handle only after observing the recorded deletion error, pending tombstone and retirement receipt. Its assertions are retained in ignored `.local-network-step5/cleanup-retry.json`. No region, player-data or receipt file is altered to manufacture recovery proof.

The final worker artifact was installed and passed the healthy deleted-instance restart checks. Both Paper backends and Velocity exited cleanly; the owned coordinator and fixture controllers were stopped afterward. All isolated step 5 listeners were verified absent, and the complete evidence namespace remains preserved.

The timed completion scenario does not repeat banner capture or scoring qualification: its battle has an empty fighter roster, and players retain their preparation admission until the terminal boundary. This exercises normal battle completion and custody cleanup without manufacturing or restoring supplies. Imported loot return was qualified separately in [step 4](step-4-validation.md).

Offline carried inventories are not released into a new escrow owner by this implementation. They remain worker-owned and prevent deletion until successful Towny return. A disconnected player may therefore keep a finished battlefield pending indefinitely. Storage or custody uncertainty also holds cleanup rather than discarding the remaining recoverable copy.
