# Siege runtime worker

A Paper plugin for persistent siege worlds, preparation, banner capture, battle scoring, and restart recovery. It uses the shared control/engine library and has no Towny dependency.

Step 3 of the [instanced siege design](../docs/instanced-siege-design.md) adds coordinator polling, declaration artifacts, Towny grants/battle plans and durable results. Step 4 adds custody handoffs and Velocity routing through the bundled Paper transfer library and [pinned storage startup agent](../storage-provider/README.md). Real inventories require that acknowledged provider. See [player transfers](../docs/player-transfers.md). Local development commands remain available for isolated sandbox instances.

## Build and install

Build with JDK 21 or newer:

```powershell
mvn -f platform/pom.xml -pl :siege-runtime -am package
```

Run the command from the repository root; the platform reactor builds the required shared module first. Install `runtime/target/siege-runtime-0.1.0-SNAPSHOT.jar` on an isolated Paper 1.21.8 development server. Start once to create `plugins/SiegeRuntime/config.yml`. An optional `lobby-world` setting selects the unmanaged return world; otherwise a safe unmanaged world is selected.

## Coordinator worker setup

Configure a worker identity and region that exactly match the coordinator's worker credential configuration:

```yaml
worker:
  enabled: true
  id: eu-1
  region: eu
  coordinator-url: http://127.0.0.1:8081/
  token-environment: SIEGE_WORKER_TOKEN
  poll-millis: 250
  maximum-artifact-bytes: 67108864
  maximum-snapshot-blocks: 4000000
```

Set the configured worker credential in the Paper process environment, then start Paper from that environment. For example, in PowerShell:

```powershell
$env:SIEGE_WORKER_TOKEN = '<worker credential configured on the coordinator>'
```

Do not put the credential in YAML or command arguments. `SIEGE_WORKER_ID` and `SIEGE_WORKER_REGION` optionally override the configured identity and region. The worker makes outbound authenticated requests; no inbound worker HTTP listener is required.

The coordinator assigns one immutable declaration snapshot and epoch. The worker downloads the exact-length, SHA-256-verified compressed Structure NBT, imports its blocks at their source coordinates into an isolated void world, and sanitizes copied storage and loot. Copied entities are excluded. Source biomes are not copied by this Structure-based import. The captured claim mask restricts wilderness capture, and players remain inside the captured bounds.

Snapshot capture on the Towny server and structure placement on the worker run synchronously on their owning Paper schedulers. Imports are bounded by the configured volume and artifact limits; larger areas are refused. Tune capture bounds and matching bridge/worker limits for development rather than treating this path as an unrestricted large-world copier.

Assignments and processed-command receipts persist separately from existing local instance records. Commands run on Paper's scheduler and are acknowledged only after their state is saved. Reports follow checkpoint completion. An authorized battle continues during a Towny/coordinator outage; results remain in durable state for later reporting. New commands and main-dependent work wait.

With worker mode enabled, `/sr create` is disabled. `/sr grant`, `/sr battle`, `/sr retry`, and `/sr resume` cannot override coordinator-managed instances. Issue authorization, provisioning retry, and recovery through the Towny bridge; after inspecting an interrupted battlefield, an administrator uses `/stb recover <siege-uuid>`. Recovery retains the assignment epoch, world, original battle window, and accumulated score.

Network custody additionally uses `transfers.enabled: true` with `development-mode: false`, matching installed state/checkpoint adapters, and the Velocity plugin. Players enter through `/stb enter` on Towny and return with `/sr leave`. Generated `/sr supply` items are disabled. Only worlds first provisioned in network mode admit network inventories; sandbox worlds cannot be converted by changing a setting. Network worlds reject disposable sandbox admission. Coordinator-owned current battles can continue during a control outage, while new handoffs wait. An unclean custody stop blocks the entire backend pending evidence-based player/world recovery.

To exercise player entry, separately enable `development-mode: true` and restart. Coordinator-issued grants authorize `/sr join`; `/sr supply` still requires administrator permission and preparation access. This remains the disposable local sandbox described below.

Entry requires empty inventory, armor, offhand, cursor, and XP. Only administrator-issued sandbox supplies are introduced through `/sr supply`. Sandbox equipment is disposable: leaving clears carried test inventory and XP, while supplies stored or dropped in the instance remain there. Ender chests, external commands, and ordinary resource extraction are disabled. This mode does not admit or export real equipment and must not be used as a production inventory bridge.

## Prepare a local snapshot

For standalone local testing, keep `worker.enabled: false` and enable `development-mode: true`.

With the source server stopped, copy a saved world into:

```text
plugins/SiegeRuntime/snapshots/town-test/
  level.dat
  region/
  ... other saved world files ...
  siege-snapshot.json
```

Add this manifest, choosing a stable snapshot identity:

```json
{"schemaVersion":1,"snapshotId":"town-test-v1","prepared":true}
```

`prepared` asserts that the directory is an offline, immutable template. It is not a live Towny declaration capture. Playerdata, player statistics, advancements, world UID, and session locks are excluded from the cloned world. Template paths and file links are checked, and the copied content is verified before publishing the target directory. Never edit a template after creating its instance; retry uses the original saved content hash.

Copied block storage and future loot are cleared once per instance/chunk, including chunks loaded later. Copied entities are removed separately; marked player supplies survive reloads. The initial objective replaces the block at the chosen banner coordinates and requires solid support beneath it. Use a source with a safe arrival area nearby.

## Run an instance

An operator or console with `siegeruntime.admin` creates the instance:

```text
/sr create town-test 100 65 100
/sr list
/sr grant <instance> <online-player-or-uuid> attackers
/sr grant <instance> <online-player-or-uuid> defenders
```

Each participant uses `/sr join <instance>`. The instance argument accepts an unambiguous UUID prefix. Preparation allows building and supply storage while damage and capture scoring are disabled. A spectator grant allows read-only entry.

Inside the instance, an administrator can supply test items, for example:

```text
/sr supply chest 8
/sr supply cobblestone 64
/sr supply iron_sword
/sr supply cooked_beef 32
```

Authorize a battle with a delay and duration in seconds:

```text
/sr battle <instance> 10 300
/sr status <instance>
```

Current preparation participants receive grants for that specific battle. Later participants need an explicit administrator grant; joining does not create authorization. Battle grants remain valid through the battle even if their preparation grant would expire. Each subsequent battle is separately authorized.

Eligible players stand within the configured horizontal banner radius and minimum height for the capture duration. Flying, gliding, dead, and unauthorized players cannot capture. Successful controllers contribute periodic points. Reversing control replaces the controller list and applies the configured reversal multiplier. Leaving, dying, or changing allegiance removes participation. Opposing sides may fight during battle; friendly fire and sandbox environmental damage are disabled. Eligible battle deaths award configured points to the opposite side.

The action bar shows capture countdowns, controlling side, and battle score. `NET` aggregation adds attackers' points minus defenders' points to the siege balance. `WINNER_TAKES_ALL` adds the winning side's points with its sign. After the required number of battles, positive balance wins for attackers and a tie favors defenders. The terminal phase disables further gameplay immediately. `/sr leave` requests return. Sandbox deaths use the local lobby/recorded return area; network custody instead journals the unique death and returns actual post-death state to Towny's normal respawn resolver.

The first runtime uses conservative resource rules: even player-placed blocks produce no mined drops, and unsupported recipe/production paths remain restricted. Marked supply crafting and brewing are supported, and anvil results retain their sandbox identity; XP gain remains disabled in this development slice. Configurable production exceptions and full provenance remain separate work; this sandbox makes no production item-conservation claim.

## Persistence and recovery

World directories are `siege_<instance-uuid>` in the server world container. The same directory persists across preparation, battles, intermissions, and server restarts. Engine checkpoints are checksummed, atomically replaced records in `plugins/SiegeRuntime/instances`. Writes run on one storage executor; world access stays on Paper's main scheduler. The store holds an exclusive process lock, rejects corruption, and never silently regenerates missing instance worlds.

For a local template instance, initial provisioning failure can be retried with `/sr retry <instance>`. Coordinator-managed instances use `/stb retry <siege-uuid>` instead. Their records and original snapshot identities are retained. Retry reuses a completely provisioned directory and never overwrites a changed battlefield. Structure imports have separate durable completion receipts in `plugins/SiegeRuntime/structure-receipts`; assignment epochs and command receipts are in `plugins/SiegeRuntime/worker-control`. Failed staging directories are retained for operator inspection.

## Completion and deletion

For a coordinator-managed siege, the final battle seals `RETURN_ONLY`, stops new admissions and gameplay, and starts returning current carried inventories through the existing custody handoff. Offline owners use `CLOSURE_RETURN`: the actual saved player file is captured and drained under verified storage boundaries, then custody commits to durable coordinator `ESCROW`. This permits cleanup without waiting for reconnect. An outage, incompatible offline adapter, unresolved handoff or uncertain source write keeps cleanup `DRAINING`; settlement must also be `APPLIED`.

Once the coordinator authorizes the accepted outcome and assignment epoch, the worker saves `DELETION_PENDING`, unloads the world and permanently deletes its disposable battlefield files. A saved `DELETED` instance tombstone remains outside the world; worker command receipts and historical results also remain. Retries finish incomplete deletion without making the world playable again. The coordinator records cleanup `DELETED` and lifecycle `CLOSED` after acknowledgment. Chests, dropped items and world modifications left behind are permanently discarded. Closure escrow is retained independently: a later login routes to Towny and completes the current-inventory handoff without the original worker. Successful main activation advances ownership once; it uses the normal departure location and preserves main-owned ender storage.

Administrative cancellation uses the same return, escrow and deletion boundaries with a distinct cancellation outcome and settlement. See [administrator cancellation and recovery](../docs/admin-operations.md) for commands, confirmed-reservation refunds and exact custody recovery plans.

An interrupted running battle loads as `RECOVERY_REQUIRED`. Inspect its stored state and world, then use `/sr resume <instance>` for a local instance or the Towny administrator's `/stb recover <siege-uuid>` for a coordinator-managed one. Pending capture timers restart, and no points are awarded for downtime. If the scheduled end has passed, recovery finalizes the saved scores once. Completed results have stable IDs and remain in the checkpoint. A storage failure freezes that instance's interactions rather than continuing with unpersisted authority. Missing or corrupt active world state requires investigation; provisioning retry never reconstructs it from the declaration artifact.

Paper world saves and engine checkpoints alone cannot acknowledge successful player/container/entity persistence. The bundled [storage provider](../storage-provider/README.md) requires its startup agent and exact Paper build. It supplies positive receipts and propagates observed native write failures through custody health checks. Missing or failed providers quarantine custody; uncertain writes require exact evidence for recovery.

## Towny context and presentation

New network declarations carry declaration-time claims and permission rules, plus a refreshable projection of towns, nations, members, friends and mutual alliances. The worker persists this context separately from terrain. Each authorized battle pins its context so it can finish independently during a Towny outage; later refreshes cannot change that battle's protection or diplomatic decisions. Existing declarations without typed claim data require a new declaration to use these features; their historical snapshots are not recaptured.

Participants can use read-only `/town` (`/t`), `/nation` (`/n`), `/resident` (`/res`) and `/plot` commands, including claim maps and permission information. The `TownyInstanceApi` Bukkit service exposes immutable context, claim lookup and permission queries to worker plugins. This is a siege-scoped query API; it does not implement native Towny API or events for arbitrary addons.

Town, nation and resident status screens use components captured from Towny's own formatter, retaining configured fields, layout, colors, hover text and status-screen additions. Capture runs on Towny's economy executor. These are public screens in the main server's default locale; hidden balances and administrative information are not exported. Native read-only links open the corresponding worker screens and lists. Mutation and unsupported command links are disabled. Older contexts without captured screens retain their typed-information fallback until refreshed.

Battle and banner boss bars, the original SiegeWar HUD and battle/capture/death notices use the original language catalogs and projected customization and player preferences. Scoreboard mutations run on Canvas's global scheduler and scoreboard installation runs on the player's owner scheduler. Client-side beacon blocks are not currently rendered.

## Focused validation

The shared module's tests cover capture and reversal, departure, authorization, death/result deduplication, aggregation, restart without offline scoring, checkpoint integrity and locking, and immutable-template retry. The reactor command above includes those tests, compiles the Paper adapter, and packages the required shared code and JSON dependency. [Local Paper/Towny/Velocity qualification](../docs/step-4-validation.md) exercised declaration, snapshot import, actual inventory/death/loot transfers, restarts and failure holds. A complete live battle cycle and production sizing remain separate verification.
