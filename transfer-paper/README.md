# Paper custody library

This library is shaded into the Towny bridge and siege runtime. It exchanges opaque, version-pinned Paper item NBT with the coordinator. Velocity only routes connections; destination players remain frozen until saved local receipts and committed coordinator ownership agree.

`PaperCustody` accepts `Settings`, an authenticated `ControlClient`, and server-specific `Hooks`. Register state adapters and a `DurabilityAdapter` **before** `start()`. The built-in state adapter ID is `paper:standard-v1`; every configured additional state adapter must actually be installed. Exact Minecraft version, data version, state adapter IDs, and durability provider compatibility identity must match both backends.

The codec carries storage slots, armor, offhand, cursor, selected slot, XP, health, absorption, food, saturation, exhaustion, potion effects, fire/freeze/air state, gamemode, movement flags, and material/carried-item cooldown groups. It closes open GUIs before capture. It leaves arbitrary backend player PDC, bed/anchor respawn settings, and the main-owned ender chest untouched. Custom inventory/stat plugins must supply matching state adapters; offline player-data editing is unsupported.

## Required storage integration

The [pinned Paper storage provider](../storage-provider/README.md) supplies concrete receipts when its startup agent is present. Real-item transfers advertise `ready=false` without a supported acknowledged provider. A configuration switch or acknowledging current files cannot replace it.

Paper's `World.save(true)` waits for queued chunk writes, but parts of the pinned Paper save implementation catch and log failures. The library therefore treats save/force operations as preparation, rather than proof of a transaction. The provider must positively verify global player, container, item entity, chunk, and other relevant storage writes and return a durable, queryable receipt for each boundary:

- `SOURCE_BEFORE`: original inventory and recent item movements are durable.
- `SOURCE_DRAINED`: source tombstone and related world/player state are durable.
- `DESTINATION_STAGED`: the imported actual state, including integration hooks, is durable.
- `DESTINATION_ACTIVATED`: activation is durable before gameplay is released.
- `DEATH_BEFORE` / `DEATH_AFTER`: unique death intent, vanilla drops, and actual post-respawn state are durable.
- `CLEAN_SHUTDOWN`: every relevant write has completed and can be verified.

The provider runs synchronously on the Paper main thread. It receives the boundary, live player when relevant, transfer ID, and before/after images. Receipt loss or uncertainty must throw. Custody polls `checkHealth()` on the main thread even while a coordinator request is pending, allowing observed native save failures to quarantine the backend promptly. The backend globally quarantines after a checkpoint failure or an unclean stop. The guard cannot be cleared by an in-game acknowledgement; recovery requires a verified complete storage proof plus matching ownership and player images. Missing proof requires offline evidence-based reconciliation.

## Replay and death behavior

The source freezes and saves its before image before draining carried items. The destination journals import intent before any integration side effects, applies the payload once, resolves a safe arrival, and persists the player plus positive storage receipt before ownership commits. A completed activation never reapplies an old payload over a player's newer loot or losses.

Worker deaths keep vanilla configured loss/keep-inventory behavior. A unique death ID is journaled before vanilla creates drops, and drop stacks receive that ID as provenance. After vanilla respawn and other listeners, the actual resulting inventory and XP are exported to Towny. Return hooks resolve the player's main-server respawn after importing that resulting state. Recovery never recreates death drops from the before image.

HTTP and coordinator polling run on an I/O executor; player/world operations run on the Paper scheduler. Frozen players cannot move, interact, change inventory, attack, take damage, consume, pick up/drop items, or run commands. A backend recovering an unclean custody boot blocks all admissions and gameplay because rolled-back world storage may contain items legitimately exported elsewhere.
## Offline closure escrow

For a terminal worker owner, custody probes `DurabilityAdapter.openOffline(UUID)` and `StateAdapter.captureOffline(Player)` before opening a closure transfer. The detached player comes from its final saved data without a connection or join events; capture must serialize the same addon state consumed by normal `apply`. The default methods refuse unsupported offline access, leaving the normal reconnect return available. Pending deaths and other unresolved transfers keep their existing recovery path.

Export journals the current image, saves it under `SOURCE_BEFORE`, clears carried items and XP, refreshes detached equipment and requires `SOURCE_DRAINED`. Only then does the coordinator commit `CLOSURE_RETURN` to `ESCROW`. A matching local `RELEASED` journal is required before retiring the world. Towny later imports through the ordinary saved staging and activation receipts; closure uses the main departure location and preserves the main ender chest. An exact checkpoint can recover staging against escrow epoch `e+1`; activation commits the main epoch `e+2`.
