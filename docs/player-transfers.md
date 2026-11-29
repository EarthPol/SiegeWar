# Player transfers and inventory custody

The step 4 control protocol, Paper adapters and Velocity router include a concrete storage checkpoint provider for official Paper 1.21.8 build 55. Its startup agent observes actual serializer/write/publication results and persists global storage receipts. The default configurations leave transfers disabled; the agent, matching backend version and compatible adapters must be present before the real-item gate opens. See [provider setup](../storage-provider/README.md) and [local qualification](../test-harness/README.md).

## Ownership and travel

The coordinator owns one player record with an ownership epoch. A transfer has a stable ID, source and destination, pinned assignment epoch, reason, immutable payload and per-phase receipts:

```text
REQUESTED -> SOURCE_FROZEN -> ESCROWED -> DESTINATION_STAGED
          -> OWNERSHIP_COMMITTED -> ACTIVATED -> COMPLETE
```

Source freeze closes inventory interfaces and blocks item actions, damage, commands and movement. A local write-ahead journal retains the before image, exported state, actual after images and checkpoint receipts. The source drains its carried state only under its current ownership; the coordinator escrows that exact image. The destination imports into a frozen player, saves and acknowledges it, then acquires the next ownership epoch. Gameplay starts only when both local and coordinator receipts agree. Replayed imports cannot overwrite an already activated inventory or a later transfer.

Payloads are immutable checksummed records outside the coordinator's lifecycle ledger. Routine polling and proxy routes contain no inventory bytes. Historical images are retained; automatic garbage collection is not part of this step. Back up ownership, payloads and backend journals together; resetting or selectively restoring them can invalidate custody.

Velocity queries a short-lived route on initial login, reconnect and every server switch. It may connect an escrowed player to the destination for frozen staging, but routing alone never activates inventory. It polls for transfers and retries failed connections to the same destination. There is no timeout fallback to a second server. The backend independently queries ownership and its saved receipt before play. See [Velocity setup](../velocity/README.md).

## Items and player state

The built-in `paper:standard-v1` codec uses Paper NBT item bytes, including armor, offhand, cursor contents, nested containers and item custom data. It transfers XP, health/food, potion effects, carried cooldown state and configured player attributes. Ender chests stay main-owned and unavailable in the siege. Arbitrary player PDC is not copied over main-owned respawn/departure metadata.

Both backends must advertise the same codec, exact Minecraft/data version, state adapter set and storage provider compatibility ID. Missing/expired/incompatible capabilities reject a new transfer before export. Payloads have bounded item/state sizes. External inventories or plugin state need an installed `PaperCustody.StateAdapter`; merely adding an ID to configuration does not install it. Required adapters must be present on both sides before the first tick. Other plugins must consult custody before modifying offline or frozen players; direct offline edits bypass this protocol and are unsupported.

On Towny, `/stb enter <siege-uuid>` evaluates the current policies and side, creates preparation/current-battle scopes, waits for the assigned worker's saved grant, then starts entry. There is no inventory reset on return: `/sr leave` captures what the player actually carries after consumption, damage, losses, pickups and supply storage. Items left in chests stay in the persistent instance until completion cleanup permanently discards the battlefield.

A terminal battle stops admissions and gameplay and automatically starts returning online owners through the same inventory handoff. For an offline owner, a closure return reads the actual saved player state, journals its before image, drains that carried state with a positive storage checkpoint and commits ownership to durable coordinator escrow. The worker's ownership epoch advances to `ESCROW`; backing up inventory bytes alone does not release its custody. The return reason is `CLOSURE_RETURN`, and the immutable payload, ownership ledger and receipts remain outside disposable world storage.

Cleanup can proceed once settlement is applied and every carried owner has either returned to Towny or committed verified closure escrow. The offline player later routes directly to Towny for frozen staging and activation, including after the original worker and instance are gone. Towny activation advances the escrow epoch once, preserves the main ender chest and uses the saved departure location rather than death respawn. Reconnect does not replay the original entry image or create another inventory. A coordinator outage, unresolved handoff, incompatible adapter or uncertain source write holds cleanup pending. The durable deleted record prevents a retry or restart from reopening the discarded battlefield. Ground drops, chests and other items left in the world are deleted rather than included in carried escrow.

[Offline escrow qualification](offline-escrow-validation.md) covers actual player-file draining, deletion before reconnect, persistent escrow and main delivery with the worker stopped.

The [administrator workflow](admin-operations.md) provides audited cancellation and evidence-bound custody inspection, preparation and commit. Recovery resumes an exact held phase; it does not override storage quarantine or restore entry equipment.

Network worlds are marked at first snapshot provisioning. Existing disposable sandbox worlds cannot become sources of exportable generated items. Runtime import marks player-provided supplies, including nested contents, while copied storage is emptied and copied-terrain production remains restricted. Network mode disables `/sr supply` and local sandbox admission. Conservative production rules still apply; this step does not add arbitrary production exceptions.

## Death and respawn

The worker writes a unique death ID and before image before its death processing, then records the actual post-respawn carried state and a checkpoint covering the generated drops. It never rebuilds inventory from the entry image or generates another drop set during retry. Siege scoring uses the same stable death ID.

A death return carries that ID to Towny. Main-owned departure and bed/spawn data stay on Towny. Voluntary returns use the saved departure location with bounded safety checks. Death returns resolve the current main respawn point/fallback, consume a valid anchor charge once under the respawn intent, and run normal respawn-plugin hooks with bed/anchor/missing-point flags, followed by `SiegeRespawnResolveEvent`. Addons can use its resolution ID for idempotent side effects. The resolved location is journaled separately; an interrupted hook is held for reconciliation rather than called again. Server-specific respawn effects, including custom spawn charges, must honor this boundary and require live integration verification.

## Storage integration requirement

`World.save(true)` waits for Paper's writer, but the pinned Paper implementation can log and swallow serialization/flush/player-save failures. A normal return from that call or `save-all flush` is insufficient evidence for a cross-server item export.

The bridge/runtime attach the bundled `PaperStorageProvider` when its startup agent and exact implementation pins are verified. Launch each backend with `siege-storage-provider-0.1.0-SNAPSHOT-agent.jar`, passing the correct plugin data directory's `storage-checkpoints` path. An unsupported or missing agent leaves capabilities unavailable; a configuration flag cannot substitute for it. The provider's compatibility ID must match on both backends.

Custom providers can register `DurabilityAdapter` through Bukkit `ServicesManager` before the first tick, or call `PaperCustody.registerDurabilityAdapter` before `start`. The bridge/runtime publish their `PaperCustody` service during enable; addon dependencies must keep the provider available for checkpointing and shutdown. The public interface is bundled in `siege-transfer-paper`.

The provider verifies global backend player, container and entity writes at source-before, source-drained, destination-staged/activated, death-before/after and clean shutdown boundaries. Instrumentation observes swallowed serialization/write failures, verifies player-file publication against its serialized replacement, drains pending serialization/I/O, and fences writers while forcing and hashing managed storage. A content-addressed receipt records that storage image and before/after fingerprints. Missing acknowledgments or uncertain writes throw. Retained world roots include unloaded worlds; copied terrain and inventory payloads retain their separate custody rules.

This provider performs global synchronous saves, flushes, file forcing and hashing. Its cost must be measured against the intended world sizes; the local qualification is not a load benchmark. Supported storage behavior is pinned to one Paper implementation. Changing the agent/backend version or restoring backups requires a coordinated, validated procedure.

For example, a provider addon registers its actual storage integration during enable:

```java
getServer().getServicesManager().register(
    DurabilityAdapter.class, verifiedStorageProvider, this, ServicePriority.Normal);
```

Do not implement this with a constant receipt or an unconditional `save()` call. Qualification must include a chest withdrawal followed by export and crashes around draining, staging, activation, death drops and container mutations in both directions.

## Failure recovery

| Failure | Behavior |
| --- | --- |
| Lost control response or duplicate delivery | Query/retry the same recorded phase; retain immutable local images and receipts. |
| Proxy/backend connection fails | Keep frozen custody and retry the authorized destination. |
| Coordinator/Towny outage | Existing active owners keep locally authorized gameplay; new ownership transitions wait. Death/voluntary returns retain their pending records. |
| Missing payload, conflicting receipt or failed storage checkpoint | Hold the affected transfer; storage uncertainty quarantines the backend. |
| Unclean backend stop | Block the entire backend's admission and gameplay pending player/world reconciliation, since a rolled-back chest can affect another player. |
| Interrupted normal respawn hook | Preserve its ID and unresolved receipt; do not repeat possible side effects. |
| Hot-disable/reload of enabled custody | Stop the backend rather than remove the inventory guard from an active server. |

A clean guard receipt requires the storage provider, settled local journals and an actual server stop. On an interrupted boot, the provider may supply the last complete storage proof only when the entire managed disk image still matches its receipt. Local recovery then checks the exact saved player image, source/destination assignment, ownership epoch and transfer phase before resuming. It never rewrites carried inventory or recreates drops. A missing acknowledgment can be recovered only from matching provider evidence for that exact boundary. Changed files, interrupted mutations and mismatched death identities stay quarantined. There is no automatic entry-inventory restore, timeout refund, `accept-current` reset or generic quarantine bypass. Broader uncertain recovery still requires offline evidence-based reconciliation; backup migration tooling remains outstanding.

## Validation boundary

Focused tests cover phase/CAS fencing, compatible capabilities, role isolation, immutable payloads, restart replay, current-loot return, unique deaths, journal images, checkpoint receipts, unclean guards, provider instrumentation/failure detection and proxy routes. Packaging compiles the Paper/Velocity integrations. Live scenarios use the pinned disposable network and test-only loopback identities; their completed assertions and remaining limits are recorded separately from unit checks. Qualification applies to that implementation and fixture configuration, not arbitrary plugins, Paper versions or storage hardware.
