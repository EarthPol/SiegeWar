# Instanced siege platform

The Towny bridge, coordinator, persistent runtime and Velocity router implement instanced sieges and inventory handoffs. The root SiegeWar plugin supplies the native Towny integration. Real-item activation requires the storage startup agent qualified for the backend build. See [player transfers](../docs/player-transfers.md) and [provider setup](../storage-provider/README.md).

## Build

Use JDK 21 or newer to build. Canvas Development runs on JDK 25. In the repository root, install the native SiegeWar artifact before building the platform reactor. Maven resolves the released EPMCChat API from the EarthPol releases repository.

```powershell
mvn install
mvn -f platform/pom.xml verify
```

The GitHub Actions Compile workflow runs both builds and uploads `SiegeWar-Platform` with the native plugin, all platform module JARs, the storage startup agent, and a `SHA256SUMS` manifest. The `SiegeWar` artifact contains the native plugin by itself.

| Artifact | Runs on |
| --- | --- |
| `towny-bridge/target/siege-towny-bridge-0.1.0-SNAPSHOT.jar` | Paper 1.21.8 with Towny 0.102.0.10 |
| `coordinator/target/siege-coordinator-0.1.0-SNAPSHOT.jar` | Separate Java process |
| `runtime/target/siege-runtime-0.1.0-SNAPSHOT.jar` | Separate Paper 1.21.8 development server |
| `velocity/target/siege-velocity-0.1.0-SNAPSHOT.jar` | Velocity 3.4 with Java 21 |
| `storage-provider/target/siege-storage-provider-0.1.0-SNAPSHOT-agent.jar` | Startup agent on each supported Paper backend |

The shared module supplies the engine, durable storage and wire records. The transfer-paper library supplies codecs, admission guards and handoff journals; both are bundled in the Paper applications. The reactor runs the affected engine/storage, HTTP control, bridge journal and routing tests. It does not run legacy SiegeWar tests.

## Connect the services

1. Copy [coordinator/config.example.json](../coordinator/config.example.json) outside the checkout. Set `SIEGE_COORDINATOR_CONFIG` to that file. Supply distinct, randomly generated Towny and worker credentials through its environment/file references, each at least 32 non-whitespace characters. Start `java -jar coordinator/target/siege-coordinator-0.1.0-SNAPSHOT.jar`. Details: [coordinator README](../coordinator/README.md).
2. Install the Towny bridge JAR on the Towny development server. Set `SIEGE_TOWNY_TOKEN` to the configured Towny credential before starting Paper. Its generated configuration uses `http://127.0.0.1:8081`; change the address if the coordinator runs elsewhere.
3. Install the runtime JAR on the separate development server. Set `SIEGE_WORKER_TOKEN` to the credential for the configured worker. Enable `worker.enabled: true`, set its identity/region to the coordinator mapping (example `eu-1` / `eu`), and set the coordinator URL. Enable `development-mode: true` only for isolated sandbox entry. Details: [runtime README](../runtime/README.md).
4. For network transfers, use `development-mode: false`, launch both supported Paper backends with the [storage startup agent](../storage-provider/README.md), configure any additional state adapters, and enable `transfers.enabled`. Install/configure the [Velocity router](../velocity/README.md), with a distinct `SIEGE_PROXY_TOKEN` and backend names matching the coordinator. Its example worker route is `siege-eu`. Configure modern forwarding and private backend access. No real-item route is advertised until compatible checkpoint providers are available.

Remote transport needs a private encrypted connection or TLS reverse proxy. The coordinator authenticates service roles from credentials; the Towny bridge checks administrator permissions locally before asserting an administrator actor. Workers can access only their own assignments and artifacts. Worker polling does not require inbound access to Paper.

## Exercise a siege

Grant appropriate Towny players `siegebridge.declare`, `siegebridge.declare.nation`, and `siegebridge.participate`; spectators use `siegebridge.spectate`. Administrator commands require `siegebridge.admin` (default operator). Declaration also checks the actor's attacking nation leadership, target membership, peaceful status, immunity and banner position. Required registered policies may deny any new authorization.

Stand at the proposed banner on the Towny server, then run:

```text
/stb declare <target-town> <attacking-nation> [type]
/stb status <siege-uuid>
/stb region <siege-uuid> eu
/stb grant <siege-uuid> <online-player> [spectator]
/stb battle <siege-uuid> <delay-seconds> <duration-seconds> [online-players...]
```

Command replies identify durable queued operations. `/stb status` accepts either a siege or command UUID and shows delivery status; queued is distinct from accepted and provisioned. Choose a region after declaration acceptance. Grant preparation access after provisioning reaches `READY`. Battle authorization pins the entire scheduled window and initial roster; `/stb grant` also issues battle scopes to eligible late arrivals during a current battle. Towny grants new access, while the worker finishes an already authorized battle during a Towny/coordinator outage.

With network custody configured, `/stb enter <siege-uuid>` checks Towny policies, waits for the worker's grant receipt, and begins a durable handoff. Velocity routes the frozen player automatically. `/sr leave` exports the actual remaining gear and loot to Towny. `/stb custody [player-uuid]` shows ownership/transfer status (another player's UUID requires administrator permission). Death exports the actual post-death state and resolves normal main-server respawn hooks with a stable death receipt. See the [transfer guide](../docs/player-transfers.md) before enabling this mode.

The separate local sandbox still uses `/sr join`, `/sr supply`, `/sr leave` with empty entry and disposable equipment. Network mode disables generated supplies, and worlds provisioned for sandbox use cannot admit real inventories. Network worlds also reject sandbox entry. Coordinator-owned instances reject local changes to grants, battles, provisioning and recovery authority.

## Declaration and persistence

A durable local target reservation prevents competing declarations before capture. The bridge preloads the bounded chunks, then captures the full-height rectangle containing the town's claims in the selected world plus configured surroundings, with claim facts and blocks observed in one main-thread task. Entities are excluded. Exported compressed Structure NBT is immutable and addressed by SHA-256; coordinator and worker verify its length and hash. Snapshot limits reject oversized declarations without silently omitting claims. Capture/placement currently run synchronously and require development-server sizing checks; the default four-million-block limit supports small areas, not large scattered towns. Minecraft versions/world height must match. Structure capture does not preserve biomes.

The worker places the original snapshot at its original coordinates in an isolated void world, empties copied storage/loot, and applies the conservative sandbox production restrictions. Saved terrain and supplies persist between battles. Snapshot bounds and captured claims govern entry/capture; Towny live terrain is never overwritten. Initial provisioning has an import receipt, preventing a successful placement from being replayed over a changed battlefield.

Failed initial provisioning retains the declaration, artifact, owner and assignment epoch. An administrator uses `/stb retry <siege-uuid>` to retry that original snapshot. There is no automatic region reassignment. An interrupted active battle requires `/stb recover <siege-uuid>` on the existing worker and preserves its current world/checkpoint. Downtime earns no points. Missing/corrupt state remains blocked instead of regenerating the battlefield. Interrupted declaration capture retains evidence for inspection and cannot recapture newer terrain under the same declaration identity.

## Towny extension API and settlement

Obtain `TownySiegeApi` from Bukkit `ServicesManager`, compiling against the bridge/shared artifacts as provided dependencies. Register namespaced siege types, required policy callbacks and political providers on the Towny main thread. The API exposes declaration/query, region selection, retry/recovery, preparation/current-battle grants and battle authorization. Mutations return `CompletionStage` results; transport/storage run on the bridge executor. Missing required policies/providers deny new authorization; disabling an owning plugin unregisters its callbacks. See [TownySiegeApi.java](../towny-bridge/src/main/java/com/earthpol/siege/bridge/api/TownySiegeApi.java).

The terminal worker result closes gameplay before reporting. The coordinator accepts immutable authorized results and creates one stable outcome. Towny journals each reservation, metadata update, payout and political effect individually. Its default `siegebridge:outcome-only` provider records the outcome and immunity; an optional warchest withdraws from the attacking nation and pays the winning attacker nation or defending town. Amounts use integer minor units with two decimal places. Occupation/plunder needs a registered provider with its own durable effect-ID idempotency; the default does not transfer a town's nation.

With the matching native SiegeWar plugin, conquests, revolts and registered custom types use native Towny history and immunity, and the native HUD displays worker progress. The bridge journals the native upfront fee and applicable warchest reservation and payout. Invasion and plunder retain their native follow-up permissions and settings. See [native siege setup](../towny-bridge/README.md#automatic-native-sieges).

The political provider and financial amounts are pinned in the original declaration. Confirmed declaration denial triggers a separately journaled refund; an HTTP timeout does not establish denial. Uncertain financial/political effects enter `RECONCILIATION_REQUIRED` and stop automatic repetition. `/stb effects` exposes their IDs and references for investigation. Automated operator reconciliation and cancellation remain later work.

Terminal completion automatically returns online owners with their current carried inventory. Offline owners use `CLOSURE_RETURN` to capture and positively drain the final saved player state into durable coordinator `ESCROW`. Their instance can then be deleted before reconnect. On the next join, Towny stages and activates the immutable carried payload without the worker or battlefield; main ender storage and the ordinary departure location remain main-owned. Cleanup progresses through `DRAINING`, `DELETION_PENDING` and `DELETED`; applied settlement and no remaining instance-dependent owner or handoff are required before deletion. Unsupported offline adapters and uncertain saves retain worker ownership. The worker persists its tombstone, unloads the empty world and obtains a storage retirement receipt before deleting it. Failed deletion retries without reopening the battlefield. Cleanup acknowledgment records lifecycle `CLOSED`, preserving the historical outcome and custody records. `/stb status` includes cleanup progress. See [completion qualification](../docs/step-5-validation.md) and [offline escrow qualification](../docs/offline-escrow-validation.md).

## Validation boundary

Focused tests exercise the shared engine/persistence and real local HTTP control with role isolation, immutable artifact transfer, retries, ordered delivery, restart recovery, results, settlement receipts and custody-gated deletion. Bridge tests exercise policy and durable journal/outbox behavior without initializing Towny. Packaging compiles both Paper adapters. Local qualification exercised [inventory/death/loot transfers](../docs/step-4-validation.md) and [terminal completion, safe returns and cleanup retries](../docs/step-5-validation.md). Custom economy/political-provider integration and production sizing remain separate verification; no production server was changed.
