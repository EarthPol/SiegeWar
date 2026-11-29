# Acknowledged Paper storage checkpoints

This provider supports **official Paper 1.21.8 build 55** (server `49ca2d2`). It rejects a changed complete server implementation, changed hook classes and missing startup instrumentation. The official launcher SHA-256 is `8d2d772fbf77210ede1ea670c262aa7c8f8ef7f31d8e86e14a37c20b4d36fd20`. The complete patched server JAR SHA-256 is `c0289e0c08e83a178b9dc575b04dfc66fdd375e19e4c1d0a51f7d75339e94898`; the provider verifies the actual `CraftServer` code-source JAR against `src/main/resources/paper-1.21.8-55-server.sha256`. This binds queue and flush barriers as well as the individually instrumented classes pinned in `src/main/resources/paper-1.21.8-55.properties`.

Build through the platform reactor. `siege-storage-provider-0.1.0-SNAPSHOT.jar` is a backend library already included in the bridge/runtime artifacts. The separate `siege-storage-provider-0.1.0-SNAPSHOT-agent.jar` must be passed to **each backend JVM at startup**, before `-jar`:

```text
# Towny backend, working directory is that backend's server directory:
java -javaagent:/absolute/path/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar=plugins/SiegeTownyBridge/storage-checkpoints -jar paper-1.21.8-55.jar --nogui

# Siege backend:
java -javaagent:/absolute/path/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar=plugins/SiegeRuntime/storage-checkpoints -jar paper-1.21.8-55.jar --nogui
```

Use absolute paths with quotes where the local shell requires them. The argument after `=` must resolve to the same checkpoint directory as that plugin's data folder. The adapter prefers a registered custom `DurabilityAdapter`; otherwise `StorageProviders.attach` installs this built-in provider. Absence or mismatch leaves real-item admission unavailable.

## Canvas 26.2 build 941 profile

The separate `canvas-26.2-941` profile pins Canvas commit `4a0ed14a386f20d8f7992103dc71130bc2641209`, launcher SHA-256 `3fc95dbfadb8c447035563f09a81951faf90f5e9a66062ca3f513041197a1ad3` and complete resolved-server SHA-256 `5d85043f89a873298f0e5d27770620769d3f8becac6ef1c87dd4d352adabba16`. Its eleven native class pins are independent of the Paper pins. Start both matching Canvas backends with Java 25 and the explicit agent argument:

```text
java -javaagent:/absolute/path/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar=profile=canvas-26.2-941,dir=plugins/SiegeTownyBridge/storage-checkpoints-region-v2 -jar canvas-build.941.jar --nogui
java -javaagent:/absolute/path/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar=profile=canvas-26.2-941,dir=plugins/SiegeRuntime/storage-checkpoints-region-v2 -jar canvas-build.941.jar --nogui
```

The Canvas compatibility identity is `canvas-26.2-941-region-v2`. Custody records affected inventory actors at their owning scheduler, retaining both their interaction locations and their current locations. Each boundary saves only those owner regions, their local players and any exact detached source. It calls native region serialization directly: Canvas's save-all ticket also saves every server player, so that ticket is deliberately excluded. Selected chunk queues drain, then only their cached region handles are flushed. A monotonically increasing native write generation and actor revisions must remain stable across the bounded barrier or the checkpoint fails closed.

Before native player, metadata, chunk, entity or POI writes, instrumentation durably journals the exact affected filenames, including deleted sidecars and native player backups. Schema 2 receipts hash and force only those pending files; unchanged acknowledged file hashes carry forward. There is no world-directory walk, world-wide cache flush, global player save, or whole-world checkpoint scan on Canvas. Native startup verifies only explicit previously watched paths and the pending write journal. Unrelated existing terrain does not enter that proof. These receipts acknowledge custody persistence; ticking terrain is not a simultaneous world snapshot.

The new checkpoint directory is independent of legacy Canvas receipts. Preserve legacy storage/custody records. Switching an existing backend requires an explicit migration proving the coordinator and backend have no owned inventory or unsettled transfer; an active ownership record cannot be waived by choosing the new directory. Legacy Canvas manifests cannot authorize the scoped compatibility identity.

Because a ticking region cannot block while waiting for other regions, native deaths first receive a persisted before-image and positive asynchronous checkpoint while held alive. One permitted native death then creates the actual drops; its native respawn receives the separate post-death checkpoint. No second drop set is generated. Clean shutdown acknowledgments occur at the pinned native final I/O flush, before `onServerExit`, and close the custody guard only when local journals and requests were settled. An interrupted or failed final flush retains quarantine.

The scheduler ownership rules follow [Canvas scheduling documentation](https://docs.canvasmc.io/canvas/developers/api/scheduling/). A changed Canvas build requires reviewing and qualifying its native save paths, not merely replacing hashes. Live qualification is recorded separately from these implementation pins.

## What the receipt proves

The observer instruments the pinned storage implementation before it loads. It records swallowed serialization errors in player, chunk, block-entity and entity save paths, observes asynchronous chunk serialization and region writes, and fences the underlying writers during the final disk checkpoint. The NBT problem collector also marks reported serialization omissions as a failure when a save is active.

For player saves, the observer hashes the prepared NBT before `Util.safeReplaceFile` and verifies that the final published player file contains those exact bytes. Each online player needs a fresh publication acknowledgment during every boundary. A normal return from a swallowed failure is insufficient.

On the main thread the provider first runs every world's save hooks, then performs a final chunk save sweep and saves all online players. It explicitly drains Moonrise's queued chunk/entity/POI writes (including writes scheduled by unloaded chunks), and flushes all loaded region caches. It retains world roots from earlier receipts and observes world load/unload events, so unloading a world does not remove its storage from subsequent proofs. It then forces and hashes all files within `region`, `entities` and `poi` storage directories, including legacy oversized chunk sidecars, plus `.dat` and `.dat_old` files under those roots while writer methods are fenced. The immutable receipt contains the entire file set, global write generation, boundary, player, transfer and canonical before/after payload fingerprints. A SHA-256 content address identifies the receipt; an atomically replaced, forced `HEAD` selects the latest one.

Any observed serialization, publication or storage failure is sticky for that backend process. Custody polls the provider's health before ownership work, so failures from ordinary autosaves or administrator saves also quarantine the backend. Later successful writes cannot erase uncertainty. Missing or rejected provider attachment also quarantines existing custody instead of resuming inventories without a working provider. No inventory is printed in logs or sent in the receipt ID.

The first observed fault also forces a persistent `FAULT` marker. This covers errors during Paper's final world close after a plugin has written its clean custody guard. A later JVM startup refuses that fault unless the complete current storage exactly matches a verified previous checkpoint. Reconciliation never clears a fault by accepting a changed current world.

`PaperStorageProvider.query(receipt)` reads and checksum-verifies a historical manifest. Existing receipt files are immutable. Keep these receipts with the coordinator payloads and backend custody journals.

## Finished instance storage

After terminal settlement and every carried-inventory return finish, the coordinator issues an assignment-fenced cleanup permit. The runtime persists `DELETION_PENDING`, verifies no player remains in the world and unloads it. `DurabilityAdapter.retireWorld` then commits an `INSTANCE_RETIRED` checkpoint excluding only that unloaded `siege_<UUID>` directory. The provider drains retained writer handles before acknowledging retirement and checks that save hooks did not reload the world. Physical deletion starts only after this proof is persisted.

This explicit retirement keeps subsequent global checkpoints valid when a finished world disappears. Unloading a live world by itself still retains its storage in the proof. Other providers must implement acknowledged retirement; the default method refuses deletion. A failed filesystem deletion retains its tombstone and receipt for retry, while copied containers, dropped items and all terrain changes remain sealed. Historical outcomes, custody records and immutable checkpoint manifests are retained outside the disposable world.

An offline survivor can instead move its carried state into coordinator escrow before cleanup. `openOffline(UUID)` leases the final native player `.dat` on the Paper thread and loads a detached player without logging in or inserting an entity into its world. UUID, exact data version, loaded world, native decoding and the unchanged source file must agree. Missing or corrupt saves never fall back to `.dat_old`. Equipment modifiers and saved health are reconstructed without running gameplay or equipment events. Custody captures the normal item/state codec, clears the detached source, refreshes equipment and checkpoints it while the lease remains open. That checkpoint requires the same fresh native publication acknowledgment and global storage proof as an online handoff. Other providers refuse this operation unless they implement the offline lease explicitly; custom player-state integrations must also support offline capture explicitly.

## Recovery

The startup agent verifies the prior `HEAD` against every managed storage file before Paper starts. Before exposing recovery evidence, the provider verifies the exact file set and hashes again without saving. Missing, additional or changed storage files deny recovery. Startup world writes can therefore require an operator to reconcile a backend even when they are harmless; the provider does not waive that proof.

A matching receipt supplies `DurabilityAdapter.Recovery` with its exact boundary and payload identities. Custody still checks the local journal and coordinator ownership before activation. This provider does not restore an older world or player inventory, and does not accept an arbitrary current state after a crash.

## Operating limits

Checkpoints pause the Paper scheduler and hash all managed world storage. This initial implementation prioritizes item conservation; large worlds need measured checkpoint costs before deployment. Async/offline inventory edits by unrelated plugins remain unsupported. This provider assumes a local filesystem honoring forced file writes and atomic moves; it is not a distributed storage acknowledgment protocol. Receipts cover server file persistence, not failures of storage hardware that ignores flushes.

The pinned implementation paths are visible in [Paper's player-data patch](https://github.com/PaperMC/Paper/blob/ver/1.21.8/paper-server/patches/sources/net/minecraft/world/level/storage/PlayerDataStorage.java.patch) and [Moonrise implementation patch](https://github.com/PaperMC/Paper/blob/ver/1.21.8/paper-server/patches/features/0016-Moonrise-optimisation-patches.patch). Updating Paper requires reviewing its save paths, regenerating pins and repeating real transfer/failure qualification.

For upgrades, close new transfer admission, finish outstanding custody transitions, and stop both backends cleanly. Preserve their receipts, worlds, player files and custody journals together. Replace the agent and backend artifacts as one qualified set, then restart and verify compatible capabilities before admitting transfers. There is no rolling upgrade guarantee between storage provider versions or Paper builds; a changed provider identity must not be substituted while custody is in flight.
