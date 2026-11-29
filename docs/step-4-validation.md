# Step 4: storage and player transfer qualification

The built-in storage checkpoint provider and recovery integration were exercised on an isolated localhost network. No production server or player account was used.

## Qualified configuration

- Official Paper 1.21.8 build 55 (`49ca2d2`) on both backends, with the startup storage agent.
- Official Velocity 3.4.0 build 566 with modern forwarding.
- Towny 0.102.0.10; Java 25 running Java 21-targeted plugin artifacts; Windows local filesystem.
- One Towny backend, one siege backend, coordinator, proxy and three protocol clients. The separate fixture permits only fixed loopback test identities; production proxy authentication remains enabled.

Official binary hashes and fixture setup are in [the local harness](../test-harness/README.md) and `test-harness/binaries.json`. Backend startup requirements and checkpoint guarantees are in [the provider guide](../storage-provider/README.md).

## Observed results

| Scenario | Result |
| --- | --- |
| Actual Towny declaration, administrator region assignment and snapshot provisioning | Passed; runtime reached READY. |
| Inventory entry through Velocity | Passed; normalized serialized NBT matched for enchanted damaged gear, nested shulker contents, potions, custom item data, armor and offhand. XP matched. Only internal siege provenance/death tags were removed for comparison. |
| Copied storage | Passed; snapshot chest was empty while the original main chest retained its exact contents. |
| Imported player death | Passed; real inventory drops appeared in the instance and the deceased returned with empty carried inventory at the main-server bed. Main ender storage remained intact. |
| Loot and voluntary return | Passed; another player picked up the imported death drops and returned with the exact current inventory, including loot. |
| Reconnect | Passed; current inventory and sole main ownership were retained. |
| Coordinator hard outage during return | Passed; source inventory remained intact. Restarting the coordinator allowed return without restoring entry gear or duplicating items. |
| Clean backend restart | Passed; the main player's loot and the worker player's existing supplies retained exact NBT and ownership. |
| Worker hard crash with owned items | Passed; ownership/epoch stayed on the worker. Its saved inventory contained the original seven netherite ingots and the main saved inventory stayed drained. Restart quarantined the backend because an exact current global proof was unavailable. |
| Real player-file write denial | Passed; an exclusive Windows file handle caused Paper's native save to fail. Health polling quarantined the backend, current items and ownership epoch stayed unchanged, and no new transfer payload was published. |
| Later successful save and faulted restart | Passed; releasing the file handle and saving did not clear quarantine, change `FAULT` or advance `HEAD`. Restart refused the changed storage before Paper started, reporting missing exact checkpoint evidence. |

## Reproduction and evidence

`test-harness/qualify.mjs` runs the declaration, entry, death, loot, reconnect and coordinator-outage checks. The harness also retains crash qualification and normalized before/after comparisons in ignored `.local-network/qualification.json`.

`test-harness/storage-fault.ps1` exclusively locks the current main player `.dat` file, invokes the native save command and attempts entry. This denies Paper's real file replacement; it does not substitute a fake receipt. The script checks unchanged source items and ownership epoch, no new exported payload, quarantine and a persistent fault marker. Its result is retained in ignored `.local-network/storage-fault.json`. Run destructive cases last and preserve the entire coordinator/backend state together. With the worker already quarantined, this verifies native save failure propagation; it does not claim failure injection inside a source transfer checkpoint.

`node test-harness/verify-storage-fault.mjs` then verifies that a later successful save cannot clear the fault, cleanly stops the disposable main backend and checks its expected storage-proof refusal on restart. Failed test worlds, receipts and journals are retained rather than reset.

The platform package and final affected-module builds passed 72 tests with one platform-dependent symbolic-link test skipped. Targeted tests cover immutable manifests, changed/additional files, corrupted receipts, sticky storage faults, swallowed writer errors, complete implementation pins, health failure propagation, custody journals and exact-image recovery at transfer boundaries.

## Limits

This is qualification of the pinned local configuration. It does not establish production latency, hardware power-loss guarantees, or compatibility with arbitrary inventory plugins or other Paper builds. Checkpoints synchronously flush and hash global managed world storage; production-sized worlds need measured costs before deployment. Main anchor and fallback respawn paths were not exercised by the live bed-respawn scenario.

Recovery requires exact recorded storage and ownership evidence. A quarantined backend deliberately stays unavailable when that proof is missing; restarting it must not restore entry equipment or accept an arbitrary current world. The live hard-crash case demonstrates this protected hold. The boundary-specific unit tests cover proof-driven continuation; exhaustive process kills at every boundary were not run.
