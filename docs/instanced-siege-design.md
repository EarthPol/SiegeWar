# Instanced SiegeWar contracts and lifecycle

Status: design specification, version 1. API names and records below describe the proposed contract; they are not implemented Java types.

Sieges run in persistent remote Minecraft instances. Towny authorizes declarations and participation and applies political and economic consequences. The siege runtime owns gameplay against a declaration-time copy of the town and surrounding terrain. The coordinator stores lifecycle records, assigns instances, and reliably exchanges commands and results.

## Agreed gameplay boundaries

| Decision | Contract |
| --- | --- |
| Battlefield | Capture the town and surrounding terrain at declaration, including claim and protection information. |
| Lifetime | Preserve one battlefield throughout preparation, battles, and intermissions. Authorized participants may enter whenever Towny permits. |
| Supplies | Players bring real equipment and supplies. Consumption, losses, storage, crafting, repairs, brewing, and combat loot follow the configured item rules. |
| Initial resources | Copied storage starts empty. Copied terrain and other copied assets cannot become exportable resources through alternate mechanics. |
| World changes | Construction and destruction persist inside the siege. Physical changes never write back to the main world. |
| Travel | Players may leave voluntarily, including during battles. Leaving the instance does not surrender the siege. |
| Death | Apply the siege death rules once, then return the surviving player state to the normal main-server respawn policy. |
| Region | An administrator selects the hosting region. A later agreement workflow may supply the same region-selection contract. |
| Towny outage | Previously authorized participation lasts through its specific battle, allowing that battle to finish independently. |
| Provisioning failure | Keep the original declaration and snapshot. An administrator may retry provisioning using them. |
| Closure | Return or secure carried inventories, including offline players. Permanently delete remaining battlefield storage, drops, and changes. |

Numeric limits such as battlefield bounds, battle windows, and retry intervals are explicit configuration values. This specification does not invent gameplay tuning values.

## Authority and invariants

| Authority | Owns | Other components consume |
| --- | --- | --- |
| Towny integration | Declaration approval, eligibility, sides, action permissions, financial reservations, respawn resolution, political and economic effects | Versioned definitions, grants, and settlement receipts |
| Coordinator | Siege lifecycle revision, administrative region selection, assignment epoch, operation records, accepted results, transfer ownership ledger | Assignments, receipts, immutable projections |
| Assigned runtime | Battlefield changes, local item custody, applied Towny-approved configuration revisions, capture sessions, combat, timers, scores, battle and siege gameplay outcomes | Progress checkpoints and sealed results |
| Proxy integration | Routing and destination admission for the currently authorized player session | Assignment and transfer tickets |

The following invariants govern every implementation:

1. One runtime owns a siege instance at a time. A missed heartbeat never authorizes a second playable copy.
2. One owner controls each player's transferable state. Local playerdata files do not establish ownership.
3. Towny determines participation policy. The runtime enforces issued permissions and physical game rules locally.
4. Accepted declarations identify one immutable snapshot boundary. Provisioning retry never recaptures the live town.
5. Acknowledging a result means it has been durably accepted. Applying Towny consequences is a separate operation.
6. Retries retain their command, transfer, result, or effect identity. A timeout means the outcome may be unknown.
7. An irreversible effect requires a durable receipt or reconciliation. Automatic retry must not duplicate money, items, or occupation changes.
8. Closure cannot delete the only recoverable copy of a carried inventory or pending transfer.

Assignment epochs fence runtime ownership: each new assignment receives a larger epoch. Admission tickets and inventory exports identify that epoch. Before replacement, the previous runtime must be stopped or prevented from continuing authoritative gameplay and item mutations. Rejecting its eventual score report alone is insufficient.

## Identity and data contracts

Use UUIDs for entity and operation identities, namespaced strings for extensible mode and victory IDs, integers for monotonic revisions, UTC timestamps for schedules, and content hashes for immutable artifacts. Display names are historical labels rather than lookup keys. An instance ID identifies the persistent battlefield; its worker ID and assignment epoch can change during controlled recovery.

Network records contain plain immutable data. Towny `Town`, `Nation`, `Resident`, Bukkit `Player`, `World`, and `Location` objects remain local to their owning server.

| Record | Required contents |
| --- | --- |
| `SiegeDefinition` | Siege ID, declaration command ID, town/attacker/defender UUIDs and display labels, declaring actor, mode ID, initial custom string metadata, declared snapshot boundary, ruleset reference, initial battle plan/configuration reference, financial reservation IDs |
| `ReservationReceipt` | Reservation ID, declaration command ID, target town or financial account, currency/amount where applicable, reservation state, stable external effect reference, reconciliation reason |
| `RegionSelection` | Siege ID, region ID, selection method (`ADMINISTRATOR` initially), actor, revision; future agreement records may supply the selection |
| `SnapshotManifest` | Snapshot ID, siege ID, source world/dimension identity, explicit bounds, coordinate mapping, capture boundary, terrain/claim/protection references, sanitization policy version, Minecraft/data format, artifact hashes, completeness marker |
| `Ruleset` | Mode ID/version, content hash, required runtime modules, capture/scoring/victory rules, death rules, phase permissions, item production/provenance policy, player-state transfer policy |
| `SiegeConfiguration` | Siege ID, configuration revision, effective session requirement, custom string metadata, effective boundary, originating command ID |
| `InstanceAssignment` | Siege/instance IDs, worker ID, region, assignment epoch, ruleset/snapshot references, compatible runtime capabilities |
| `BattlePlan` | Battle ID and ordinal, siege ID, ruleset hash, configuration revision, scheduled start/end, timer policy, required authorization set reference |
| `AccessGrant` | Grant ID/revision, issuer, player/siege IDs, optional battle ID, side/role, action scopes, validity, ruleset hash, policy revision and reason code |
| `RuntimeCheckpoint` | Siege/instance/epoch, checkpoint ID, gameplay revision, battle/phase/clocks, scores, capture/control state, world and item-custody references, committed transfer watermark, ruleset hash, configuration revision, completeness marker |
| `BattleResult` | Stable result ID, siege/battle/epoch, ruleset hash, starting configuration revision, final gameplay revision/checkpoint, scores, contribution to siege progress, completion reason |
| `SiegeOutcome` | Stable outcome ID, siege/epoch, final battle-result references, effective terminal configuration revision, winner or no-winner, victory ID/display label, terminal reason, final checkpoint and ruleset references |
| `SettlementPlan` | Outcome ID, approved Towny policy revision, immutable action list with effect IDs, target UUIDs, preconditions, exact amounts or effect parameters |
| `SettlementReceipt` | Outcome/effect IDs, target, state, external transaction/reference if available, resulting revision, reconciliation reason if necessary |
| `PlayerOwnership` | Player ID, state revision, owner (`MAIN`, a specific instance, or transfer escrow), ownership epoch, active transfer ID, latest recoverable state reference |
| `PlayerTransfer` | Transfer ID, player ID, source/destination, expected ownership epoch, reason, payload reference/hash/codec version, return/respawn context, stage and receipts |

Money uses a declared currency and exact minor-unit or decimal representation. Contracts never depend on binary floating-point equality for settlement. Item payloads use a lossless, versioned codec with explicit Minecraft and plugin compatibility requirements.

### Declaration snapshot boundary

Declaration processing is asynchronous. A declaration operation becomes committed `DECLARED` only when the approved definition, recoverable capture boundary, and reservation receipts are secured. The recorded declaration time is that capture boundary. Export, regional upload, and startup may finish later.

The Towny bridge serializes competing declarations for the same target and retains a durable target reservation alongside any financial reservation, keyed by declaration command ID. Version 1 retains one live siege per target town. A lost declaration receipt requires querying that same operation before releasing reservations; it is not evidence that no declaration committed. Release of the target reservation is a receipted Towny consequence of terminal settlement/cancellation, with immunity checks governing later declarations.

The capture mechanism must preserve a consistent view of terrain, claims, and relevant protections at that boundary while later live-world edits continue. Independently reading changing chunks over time does not satisfy this contract. The implementation may use a bounded mutation barrier or a recoverable capture journal; it must demonstrate consistency before declarations are enabled.

An incomplete export remains attached to the same capture artifact and can be resumed from it. If no recoverable capture boundary was secured, the declaration operation fails before `DECLARED`; any reservation is released through its receipt. It cannot later reinterpret a newer live-world capture as the original declaration.

Validate the manifest and sanitize copied inventories, loot tables, loose items, entity-held items, and equivalent storage before admitting anyone. Initial copied assets retain snapshot provenance through movement and transformations. Player-provided materials may be recoverable under the ruleset. Using a copied chest for player supplies does not make the copied chest itself an exportable item.

Resource controls cover harvesting, explosions, pistons, falling blocks, buckets, entity drops, generated loot, crafting inputs, and renewable production. Utility blocks can support legitimate player supplies where configured. Exceptions are explicit ruleset entries; unclassified production is denied. Suppressing ordinary block-break drops alone is insufficient.

## Lifecycle states

Maintain separate state tracks for siege progress, battles, settlement, cleanup, and player transfers. A main-server outage must not turn an active siege into a provisioning failure.

### Siege lifecycle

| State | Meaning and allowed progression |
| --- | --- |
| `DECLARED` | Original definition and capture boundary committed. Proceed to provisioning when a region is selected. |
| `PROVISIONING` | Prepare and verify the original battlefield. Proceed to `READY` or `PROVISIONING_FAILED`. |
| `PROVISIONING_FAILED` | No gameplay has started. Retain declaration, artifacts, and reservations. Only an administrator retry returns to `PROVISIONING`. |
| `READY` | Instance verified; Towny-authorized preparation access is available. First battle moves the siege to `ACTIVE`. |
| `ACTIVE` | At least one battle started. The same world persists through battles and intermissions. |
| `OUTCOME_RECORDED` | Coordinator accepted one immutable terminal outcome. Combat and new preparation stop; returns and settlement continue. |
| `RECOVERY_REQUIRED` | Play suspended because exclusive ownership or recoverable state is uncertain. Retain the prior lifecycle state and reason. |
| `CLOSED` | Settlement or cancellation effects resolved, carried state secured, and instance cleanup acknowledged. Historical record remains. |

```mermaid
stateDiagram-v2
    [*] --> DECLARED
    DECLARED --> PROVISIONING
    PROVISIONING --> READY
    PROVISIONING --> PROVISIONING_FAILED
    PROVISIONING_FAILED --> PROVISIONING: administrator retry
    READY --> ACTIVE: first battle
    ACTIVE --> OUTCOME_RECORDED: accepted outcome
    READY --> OUTCOME_RECORDED: accepted cancellation
    DECLARED --> OUTCOME_RECORDED: accepted cancellation
    PROVISIONING --> OUTCOME_RECORDED: accepted cancellation
    PROVISIONING_FAILED --> OUTCOME_RECORDED: accepted cancellation
    OUTCOME_RECORDED --> CLOSED: settlement and cleanup complete
    READY --> RECOVERY_REQUIRED
    ACTIVE --> RECOVERY_REQUIRED
    RECOVERY_REQUIRED --> READY: recovered before first battle
    RECOVERY_REQUIRED --> ACTIVE: recovered existing gameplay
```

Each authority serializes transitions against its own aggregate revision. The runtime's gameplay revision is distinct from the coordinator's lifecycle revision. During an outage the runtime records local start/progress/finalization events; the coordinator replays those facts in order on reconnection. No capture tick waits for a coordinator revision update. Recovered state retains the same siege, instance, battle identities, and accumulated progress. An active siege never returns to initial provisioning. An administrator may resolve recovery through cancellation once custody and owner fencing are established.

`requestCancellation` records an operation, not an immediate lifecycle change. The coordinator serializes it against outcome acceptance. A running owner must acknowledge a terminal checkpoint or be fenced before cancellation becomes terminal. A result already committed cannot be replaced by a late cancellation; the losing operation returns a conflict.

### Battle lifecycle

| State | Contract |
| --- | --- |
| `SCHEDULED` | Battle identity and explicit schedule exist. |
| `AUTHORIZED` | Runtime durably holds the battle plan, rules, assignment, and initial Towny grants. |
| `RUNNING` | Runtime locally advances combat, capture, timers, and scoring. |
| `FINALIZED` | Runtime sealed one result and associated recoverable checkpoint. Delivery is tracked separately. |
| `CANCELLED` | Battle ended through an acknowledged cancellation, without inventing a completed-session score. |

The runtime starts only under a previously accepted plan. It owns timer evaluation; network latency and message arrival time do not alter score ticks. Version 1 uses declared UTC battle windows. Towny or coordinator outages do not extend a window. A runtime crash enters recovery rather than silently awarding points for unobserved time or starting a replacement battle. Restoring or cancelling that battle requires an explicit recovery decision.

At first battle start the siege becomes `ACTIVE`; between finalized battles its phase is `INTERMISSION`. Before that, its phase is `PREPARATION`. Phase is distinct from lifecycle state. A finalized result increments completed sessions once. An explicit next plan and authorization are required for the next battle. A delayed message cannot resurrect a finalized battle.

Sealing a terminal siege outcome immediately sets the local runtime phase to `RETURN_ONLY`: stop combat, scoring, preparation, and new entry, and permit protected return processing. This takes effect before coordinator acknowledgment, including during an outage. The coordinator can still show a stale `ACTIVE` lifecycle until it accepts the queued outcome; that stale projection cannot reopen play. Result submission is tracked independently as `PENDING` or `ACCEPTED`.

### Settlement and cleanup

Settlement states are `PENDING -> APPLYING -> APPLIED`, with `RECONCILIATION_REQUIRED` for ambiguous effects. A rejected policy or changed target precondition enters reconciliation with a reason; it does not retroactively change the gameplay outcome. Cancellation has its own terminal outcome and release/refund action plan.

Cleanup states are `NOT_READY -> DRAINING -> DELETION_PENDING -> DELETED`. Stop admissions and gameplay, secure every active/offline carried state and pending handoff outside disposable world storage, and persist sealed outcomes/results outside the worker. Every player still owned by the instance must complete a destination handoff or commit a closure-return transfer to durable escrow. Merely backing up inventory bytes does not release instance custody. While the ownership ledger is unavailable or any carried owner still depends on the instance, cleanup remains `DRAINING`. Cleanup may then delete the battlefield while Towny delivery is pending, provided its durable records can complete independently. `CLOSED` waits for both cleanup and settlement.

The deletion command covers the mutable world and its recoverable battlefield checkpoints. A durable tombstone prevents reopening deleted instance state or importing its discarded items. Transfer escrow, player ownership, settlement records, and historical result metadata have independent retention. Incomplete deletion is retried idempotently; it never makes the instance playable again.

## Message delivery and operation semantics

Use an authenticated service channel independent of Minecraft player connections. Authenticate the emitting service and authorize its message type and siege assignment. Clients cannot supply authoritative grants, results, or ownership updates.

Every envelope contains:

```text
schemaVersion, messageId, messageType, producerId,
siegeId, battleId?, instanceId?, assignmentEpoch?,
aggregateId, aggregateRevision?, producerSequence,
commandId?, actor?, correlationId, causationId?, occurredAt, payloadHash, payload
```

`messageId` identifies a delivery fact; `commandId` identifies the logical request across all retries. Commands require an actor containing its identity/type, originating server, and permission/audit context, validated by the authenticated submitting service. Producer sequence is scoped to a declared stream and persists through restarts. Gameplay streams additionally identify the assignment epoch. Per-aggregate revisions and stream sequence establish order; timestamps are descriptive.

Persist an outgoing message with its originating state change. Receivers persist inbox deduplication with the accepted transition and outgoing receipt. Delivery is at least once. An identical duplicate returns its original receipt; reused identity with different content returns `IDENTITY_CONFLICT`. Sequence gaps trigger replay or a verified checkpoint fetch. Independent aggregates do not require a global ordering.

Use compare-and-set on `expectedRevision` for state-dependent commands. A transport retry reuses the same ID and payload. A revised intent after a known revision conflict is a new command. Unknown schema major versions, incompatible codecs, missing required modules, or mismatched hashes fail explicitly before play or import.

| Operation state | Meaning |
| --- | --- |
| `ACCEPTED` | Command is durably recorded and authorized for processing. |
| `IN_PROGRESS` | Work is underway; current stage and revision are queryable. |
| `SUCCEEDED` | Requested effect completed with its durable result reference. |
| `REJECTED` | Known validation, permission, compatibility, or revision failure; no requested effect committed. |
| `FAILED` | Processing failed with a recorded reason and recovery stage. Earlier recorded effects remain visible. |
| `RECONCILIATION_REQUIRED` | Effect or custody is uncertain; automatic re-execution is unsafe. |

A submission receipt contains `commandId`, operation state, resulting/current revision, and reason/result reference. Success is operation-specific: `declare` secures `DECLARED`; `retryProvisioning` succeeds when `READY`; `requestEntry` succeeds when the player is activated at destination. These receipts do not imply that the whole siege has finished. Timeouts are queried by ID before resubmission; elapsed time alone does not fail or roll back an operation.

### Command and event catalogue

| Direction | Commands and minimum payload |
| --- | --- |
| Towny to coordinator | `DeclareSiege(definition, captureRef, reservationReceipts)`, `SelectRegion(selection, expectedRevision)`, `RetryProvisioning(siegeId, expectedRevision)` |
| Towny to coordinator/runtime | `AuthorizeBattle(plan, grants)`, `UpdateAccess(grant, expectedGrantRevision)`, `UpdateSessionRequirement(count, expectedConfigurationRevision, boundary)`, `UpdateCustomData(values, expectedConfigurationRevision, boundary)` |
| Towny to coordinator/runtime | `RequestSurrender(side, reason)`, `RequestAbandon(side, reason)`, `RequestCompletion(winner, victoryId, reason)`, `RequestCancellation(reason)` |
| Player travel through coordinator | `RequestEntry(playerId, siegeId)`, `RequestReturn(playerId, reason)` followed by the recorded transfer stages |
| Coordinator to worker | `ProvisionInstance(assignment, snapshotRef)`, `StartBattle(planRef)`, `StopForRecovery(reason)`, `DeleteInstance(cleanupRef)` |
| Runtime to coordinator | `ReportCheckpoint(checkpointRef)`, `SubmitBattleResult(result)`, `SubmitSiegeOutcome(outcome)` |
| Coordinator to Towny | `SettleOutcome(outcomeRef)`, `ResolveRespawn(deathId, playerId, respawnContext)` |
| Authorized administrator | `RecoverInstance(checkpointRef, fencingReceipt, expectedRevision)`, `ResolveReconciliation(recordId, decision, evidence)` |

Committed event families are `SiegeDeclared`, `RegionSelected`, `ProvisioningFailed`, `InstanceReady`, `AccessUpdated`, `ConfigurationApplied`, `BattleStarted`, `ProgressRecorded`, `BattleFinalized`, `OutcomeAccepted`, `SettlementUpdated`, `TransferUpdated`, `RecoveryRequired`, and `InstanceDeleted`. Events carry IDs, aggregate revision, and operation correlation. Historical projections may be stale and expose their last revision and observation time.

Runtime progress is a replaceable projection; authoritative checkpoints and terminal results require durable acknowledgment. Acceptance validates identity, assignment, ruleset, lifecycle, and duplicate history, then records the result and siege contribution in one coordinator transaction. Conflicting terminal payloads enter reconciliation. A sealed terminal report from an owner fenced after producing it may be accepted only when its final revision is covered by the fencing/recovery evidence; that evidence grants no further mutation authority.

Stable rejection reasons include `ACCESS_DENIED`, `REQUIRED_POLICY_UNAVAILABLE`, `REVISION_CONFLICT`, `IDENTITY_CONFLICT`, `INVALID_STATE`, `INSTANCE_NOT_READY`, `OWNER_UNCERTAIN`, `AUTHORIZATION_REQUIRED`, `INCOMPATIBLE_STATE`, `SNAPSHOT_UNAVAILABLE`, and `RECONCILIATION_REQUIRED`.

## Towny plugin API

The API separates immutable local queries, asynchronous commands, local policy providers, type registration, and committed-event subscriptions. The following surface is illustrative and defines responsibilities rather than a binary-compatible replacement for today's `SiegeWarAPI`:

```java
interface SiegeApi {
    SiegeQueries queries();
    SiegeCommands commands();
    SiegePolicies policies();
    SiegeTypes types();
    SiegeEvents events();
}

interface SiegeCommands {
    CompletionStage<CommandReceipt> submit(SiegeCommand command);
    CompletionStage<OperationView> operation(UUID commandId);
}

interface SiegeQueries {
    Optional<SiegeView> siege(UUID siegeId);
    List<SiegeView> siegesForTown(UUID townId);
    Optional<BattleView> battle(UUID battleId);
    Optional<PlayerCustodyView> custody(UUID playerId);
}

interface SiegePolicies {
    PolicyRegistration register(Plugin owner, PolicyId id, SiegePolicy provider);
}

interface SiegePolicy {
    PolicyDecision evaluate(PolicyContext context);
}

interface SiegeTypes {
    TypeRegistration register(Plugin owner, TypeId id, TypeDescriptor descriptor);
    Optional<TypeDescriptor> find(TypeId id);
}

interface SiegeEvents {
    Subscription subscribe(Plugin owner, EventFilter filter,
                           Consumer<SiegeEvent> listener);
}
```

`SiegeCommand` is the typed command catalogue above, with command ID and appropriate expected revision. Queries expose immutable projection data, including freshness; they do not confer permission or runtime ownership. A command undergoes authoritative validation even when a local view appeared to allow it. Bukkit convenience methods may resolve objects to UUIDs locally.

Queries read thread-safe immutable local projections. Submission performs no blocking remote work on Minecraft threads; its completion stage reports a durable receipt. Network I/O and artifact work run outside the game scheduler. Providers and Bukkit-facing notifications are dispatched through the scheduler owning the affected local state. Listeners must not call `join` or otherwise wait for remote command completion on that scheduler. Subscriptions and registrations are closed on plugin disable. Event delivery can replay after reconnect; consumers deduplicate by event ID and use a fresh query when their projection revision has a gap.

### Local policy execution

The bridge assembles a `PolicyContext` containing actor/player UUID, siege and optional battle, requested action, phase, current affiliation/protection facts, proposed side, and ruleset/policy revisions. Towny state is read on its owning scheduler. Registered providers execute locally on that scheduler using immutable context and return `ALLOW`, `DENY`, or `ABSTAIN`, a reason, and bounded grant parameters. They never block waiting for another server.

Towny's built-in provider is required. Additional required providers are explicitly configured. Every required provider must allow; any explicit denial wins; missing or abstaining required providers deny new authorization. Optional providers may veto but cannot widen the required providers' permissions. Registrations belong to their plugin and are removed on disable. Removal prevents new grants when that provider is required and does not silently invalidate an already committed whole-battle grant.

The scopes are `ENTER`, `PREPARE`, `FIGHT`, and `CAPTURE`. A runtime grant also contains side (`ATTACKERS`, `DEFENDERS`, or `NONE`) and role. `PREPARE` permits only the configured building, supply, and utility interactions. Spectators have entry without fighting, capture, preparation, storage, or item extraction rights. A side override does not independently authorize those actions.

### Battle authorization and updates

Before a battle starts, the runtime durably receives its plan and Towny-issued grants. A battle grant lasts through that battle's terminal state. It covers permitted preparation/entry interactions during that battle where specified. Between battles, a separate preparation grant defines access and validity. Each next battle needs its own grant; future battles are not implicitly authorized.

Towny may authorize late arrivals while connected. During an outage, the runtime honors grants it already holds; newly required policy decisions wait. Reconnection additionally requires valid current assignment credentials and inventory custody. Authorization alone cannot import an inventory from an unavailable main server.

An explicit connected update can revoke or replace an existing grant. The runtime durably applies it and acknowledges the effective gameplay revision. It clears affected capture/control participation before further scoring when eligibility or side changes. Until application is acknowledged, Towny must report the change as pending. Global policy revision changes do not silently revoke independent grants. A late update cannot rewrite completed scoring.

Leaving removes capture/control participation immediately and begins return. Transfer freezes stop item and combat actions, without adding an exit prohibition. Surrender, abandonment, and administrative completion remain explicit commands with their own authority and rules.

### Types and extension compatibility

Carry forward namespaced custom siege types, base conquest/revolt semantics, invade/plunder flags, custom string metadata, per-siege session requirements, player-side overrides, and custom victory IDs. Rulesets are immutable content-addressed artifacts. Mutable session requirements and custom metadata belong to a separately revisioned `SiegeConfiguration`; they do not mutate a ruleset hash or an already authorized battle plan.

Configuration updates specify `BEFORE_BATTLE(battleId)` or `AFTER_BATTLE(battleId)` and the expected configuration revision. During a running battle they target its ending boundary. The runtime records received pending updates, finalizes the battle under its starting configuration, then atomically applies eligible pending updates in revision order before evaluating the siege completion threshold. Only updates durably received before that boundary participate. The resulting outcome identifies the configuration actually used. An update arriving after its boundary or after outcome sealing is rejected; submission acceptance alone does not promise application. Lowering the requirement to the completed count can seal the outcome at that boundary. Increasing it never reopens a terminal siege. Custom metadata used by gameplay follows the same boundary rule.

Towny addons register declaration/access/settlement policies and type descriptors locally. Capture or scoring extensions must be installed as compatible runtime modules and identified in the ruleset. If a required module is absent, provisioning or battle authorization fails explicitly. Disabling a Towny addon blocks new decisions requiring it; current battle execution uses its already pinned runtime rules.

Existing `SiegePrepareEvent` customization becomes local pre-declaration policy. Runtime-local gameplay hooks can change an uncommitted capture or score transition. Existing `PreSiegeEndEvent` behavior splits into a runtime completion decision and a Towny settlement policy. Settlement may wait or enter reconciliation; it cannot undo committed remote combat. Post-transition Bukkit events notify committed facts and cannot cancel them. Source/binary compatibility with existing addons requires a separate adapter design.

## Inventory handoff contract

### Player state and custody

The ownership ledger covers inventory, armor, offhand, cursor contents, nested containers, item components/custom data, XP, and the configured health/food/effects/cooldown/death state. Close interfaces and settle cursor items before capture. `PlayerStatePayload` records its schema, codecs, Minecraft/data version, required item adapters, state revision, serialized state/hash, transfer-policy version, and return context.

Main-world position and normal respawn facts remain main-owned. Voluntary return uses the recorded departure location through main-server safe-location checks. Death return resolves current normal respawn rules, including their fallback behavior, with a unique respawn-resolution ID.

Version 1 leaves the main-server ender chest in main custody and makes it unavailable inside the instance. External plugin inventories require an explicit custody adapter or are unavailable there. No separately copied storage can export the same contents twice. Return readiness must be validated before entry: incompatible item formats or missing required adapters reject entry. Administrative upgrades must preserve the pinned codecs or provide a verified migration for players still in instance custody.

Only the current owner may activate the player's state. Login, reconnect, offline item editing, commands, death handling, and proxy admission must respect this record. Main-side cached inventory remains locked while the instance or escrow owns the state. Operators and compatible plugins must route mutations through the custody boundary.

### Transfer state machine

`REQUESTED -> SOURCE_FROZEN -> ESCROWED -> DESTINATION_STAGED -> OWNERSHIP_COMMITTED -> ACTIVATED -> COMPLETE`

| Stage | Required action and durable evidence |
| --- | --- |
| `REQUESTED` | Create one active transfer for the player using the current ownership epoch. Record entry, voluntary return, death return, or closure return reason. |
| `SOURCE_FROZEN` | Stop combat, pickups, drops, containers, item-changing commands, and save races for that state. Persist a consistent source checkpoint and immutable export payload. |
| `ESCROWED` | Verify durable payload availability, then compare-and-set ownership from the expected source/epoch to escrow for this transfer. Source remains frozen. |
| `DESTINATION_STAGED` | Validate compatibility and persist the exact payload into a frozen destination record. Record an import receipt. Repeated staging replaces that same state rather than adding items. |
| `OWNERSHIP_COMMITTED` | Compare-and-set escrow ownership to the destination with a new ownership epoch and staged-state receipt. |
| `ACTIVATED` | Destination verifies ownership and its matching durable state, then admits the routed player. |
| `COMPLETE` | Record activation acknowledgment and source tombstone. Retain recovery payloads until a destination checkpoint safely covers the handoff. |

The durable transfer record is the recovery authority; proxy routing is a retryable consequence. The proxy ticket binds player, transfer, destination instance, and assignment epoch, with bounded validity. Ticket renewal never creates another transfer or ownership grant.

All stage handlers verify transfer status, ownership epoch, and expected local state revision before writing. Staging can replace only that transfer's frozen destination record. After activation, a repeated stage returns its existing receipt without overwriting gameplay or a later returned inventory. Source tombstones identify the exported epoch/revision and cannot clear state subsequently owned by that server. Delayed acknowledgments never authorize a fresh import.

Before escrow commitment, cancellation can unfreeze the source only after the transfer is conclusively cancelled and the ledger still identifies that source/epoch as owner. After escrow commitment, returning ownership to the source requires an explicit compensating transition and proof that the destination cannot activate stale staged state. Timeouts never trigger an inventory restore. After destination commitment, only that destination can recover or initiate the next transfer.

Ambiguous receipts, missing payloads, or conflicting ownership enter `RECONCILIATION_REQUIRED`. The player remains in a protected waiting/reconnect state with item actions disabled. Reconciliation records the evidence and chosen ownership transition. It never grants both sides access to their local copies.

```mermaid
sequenceDiagram
    participant S as Source server
    participant L as Ownership ledger
    participant D as Destination server
    participant P as Proxy
    S->>S: Freeze and persist current state
    S->>L: Escrow payload using expected ownership epoch
    L->>D: Stage immutable payload while frozen
    D->>L: Record durable import receipt
    L->>L: Commit destination ownership
    L->>P: Route using transfer and assignment ticket
    P->>D: Connect player
    D->>L: Verify ownership and acknowledge activation
```

### Death and item conservation

Each death has a unique `deathId` and recoverable mutation record linking the pre-death custody revision, post-death carried state, generated drops/XP, and return transfer. Apply keep-inventory, degradation, consumption, and drop rules once. Generated drops have stable custody identities. Recovery must not create them again or restore the equipment that became those drops.

Return exports the actual post-death state. Main resolves the ordinary respawn with its normal hooks through a dedicated adapter; it must not apply a second death/drop or charge a respawn side effect twice. A missing main server leaves a protected pending return while the authorized battle continues for others.

The same conservation rule covers deposits, withdrawals, pickups, consumption, crafting, brewing, repairs, and player-placed resources. Item transformations record their legitimate inputs and outputs under the ruleset. Copied blocks or entities retain restricted provenance through conversion. A mixture of playerdata saves, chunk saves, and message receipts does not establish a coherent recovery boundary by itself.

Both the runtime and the main-server custody adapter therefore need a recoverable mutation journal or consistent checkpoint mechanism coupling affected player, container, entity/drop, and gameplay state. A logical mutation records operation ID, ownership/assignment epoch, affected custody references, before/after revisions or state references, provenance, and commit status. Conflicting interactions are serialized. A checkpoint identifies the journal/transfer watermarks it covers.

Before exporting real items, the source checkpoint/journal must durably cover the source removal and all related item custody. This includes a main-world chest withdrawal followed by entry: recovery cannot restore the chest contents while the exported equipment also exists remotely. Recovery may replay committed mutations but cannot roll behind an exported transfer and recreate its items. Uncertain partial application freezes affected custody for reconciliation. This durability boundary must be demonstrated in both directions before enabling real inventories; ordinary state serialization alone is insufficient.

While the ownership service is unavailable, already owning instances may continue their authorized battle and local journaled gameplay. New cross-server ownership transitions wait. Independent local actions still require a working local durability mechanism; failure of that mechanism pauses affected gameplay. No progress or item safety guarantee relies on silently reconstructing entry inventories.

## Settlement and failure handling

After accepting an outcome, the coordinator durably sends `SettleOutcome(outcomeRef)` to Towny. The bridge creates or reuses one immutable settlement plan keyed by that outcome ID, using current target preconditions and the declared consequence rules. It executes the plan through its effect ledger and returns `SettlementUpdated` receipts identifying the plan and individual effects. Repeated requests resume that same plan. The coordinator marks settlement `APPLIED` only after all required effects have applied receipts; a policy/precondition failure instead records reconciliation. The bridge may use a local `applyEffect` operation internally, but it does not require a plan that only the coordinator could have created.

Financial reservations stay attached to the declaration through provisioning failure and retry. A retry neither releases nor charges them again. Explicit cancellation resolves them through uniquely identified release/refund effects.

Each effect has a stable ID and state. Where the economy or Towny adapter supports atomic/idempotent application, apply or query by that ID. When an external call may have succeeded without a recoverable receipt, mark that effect `RECONCILIATION_REQUIRED` and stop automatic execution. Already applied effects remain applied; later steps resume individually. Occupation, immunity, and any battle-level Towny effects use the same receipt discipline.

| Failure | Required behavior |
| --- | --- |
| Capture fails before declaration commit | Fail the declaration operation and resolve reservations. A newer capture requires a new declaration intent. |
| Upload/startup/verification fails | Retain original declaration and snapshot in `PROVISIONING_FAILED`. Administrator retry uses them. |
| Same command delivered repeatedly | Return the original operation/receipt; never repeat its effect. Reject changed payload under the same ID. |
| Towny offline during an authorized battle | Continue the current battle locally. Retain progress/results. New grants, normal respawn resolution, and main-dependent transfers wait. |
| Coordinator unreachable | Current assignment and authorized battle continue with durable local records. Queue reports. Ownership transfers and new assignments requiring the coordinator wait. |
| Worker stops responding | Mark ownership uncertain. No automatic second owner. Establish fencing and recover current world/custody state before resuming. |
| Worker crashes after gameplay began | Enter `RECOVERY_REQUIRED`; recover a coherent current checkpoint plus journals and transfer receipts. Never reload the declaration snapshot as a live reset. |
| Active state is lost or conflicting | Keep recovery pending for administrator resolution. Resolve carried custody before any cancellation/cleanup. |
| Source crashes before escrow | Consult ledger and journal. Resume source only with confirmed ownership and a reconciled source checkpoint. |
| Destination crashes during staging | Keep player frozen; stage the same immutable payload again. |
| Crash after destination ownership commit | Recover at destination; source cannot reactivate its old state. |
| Proxy disconnect or acknowledgment lost | Query transfer/custody and route to the recorded owner; do not issue a second import. |
| Player dies while main is unavailable | Preserve drops and post-death state; protect the pending return until main can resolve respawn. |
| Grant revocation arrives after battle finished | Reject the stale transition; preserve the recorded gameplay result. |
| Cancellation races completion | Serialize terminal acceptance. Return a conflict for the operation that lost. |
| Settlement target changed or external effect is uncertain | Retain accepted outcome; reconcile the specific effect rather than retrying blindly or changing the winner. |
| Cleanup or regional deletion fails | Retain deletion tombstone and retry cleanup; retained world is inaccessible. |

Administrator recovery and reconciliation require actor identity, reason, expected revision, and durable evidence references. A recovery command cannot bypass player custody or fence requirements. Administrators can explicitly cancel a failed declaration; silent timeout cancellation, snapshot replacement, automatic refund, or automatic deletion is outside this contract.

## Verification required by the contracts

These are acceptance scenarios for later implementation, rather than a request to build test infrastructure during design:

1. Edits after the declaration boundary do not appear in the snapshot. Claim/protection data matches that boundary.
2. Provisioning failure and repeated administrator retry retain declaration/snapshot identity and one reservation.
3. Preparation, supply storage, intermission, and multiple battles reuse the accumulated battlefield.
4. Copied containers/loot and transformed snapshot resources cannot become exportable supplies; legitimate player supplies can return.
5. Towny policy denial, required-provider loss, late entry, and acknowledged side changes enforce the intended scopes and clear capture participation.
6. A current battle finishes during Towny outage using existing grants; unauthorized arrivals and unapproved next battles wait.
7. A heartbeat partition cannot create two playable owners, including a stale worker that still has players connected.
8. Every transfer crash point and lost receipt leads to one usable inventory or protected reconciliation, never an entry-inventory restore.
9. Death followed by restart or lost return acknowledgment cannot duplicate drops, surviving equipment, XP, or respawn side effects.
10. A crash around deposits, pickups, crafting, repairs, or an exported inventory recovers a coherent custody boundary on both the main server and runtime. Delayed staging/tombstones cannot overwrite a newer ownership epoch.
11. Repeated results settle once; a timeout after an uncertain economy effect stops for reconciliation.
12. Active recovery preserves changed terrain, supply storage, clocks, scores, and committed transfers instead of resetting the declaration world.
13. Closure secures active/offline carried state and pending returns before deleting disposable world contents. A deleted instance cannot be reopened.
14. Configuration updates received at a battle boundary produce one explicit effective revision; a delayed update cannot reopen an outcome. A locally sealed outcome stops play before coordinator delivery.

Transport/broker, database, artifact storage, process isolation, and exact serialization libraries remain implementation selections. They must satisfy the contracts above. The capture consistency mechanism, item durability mechanism, and adapters for normal respawn and financial effects require focused feasibility validation before production assets are admitted. Operational thresholds for heartbeats, replay retention, backoff, ticket expiry, and alerts must be configured explicitly; none may shorten whole-battle authorization or silently cancel a declaration.
