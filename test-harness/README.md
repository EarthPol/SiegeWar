# Local transfer qualification

These fixtures are excluded from the platform reactor and every production artifact. Run them only against disposable worlds. The Paper fixture exposes authenticated inventory setup and inspection, and the proxy fixture admits three fixed offline test identities from loopback when `SIEGE_FIXTURE_MODE=LOCALHOST_DISPOSABLE_ONLY`. Production Velocity online authentication remains enabled and unchanged.

Disposable servers use peaceful difficulty with monster spawning disabled so idle protocol clients retain their staged inventory until a scenario deliberately triggers death or transfer.

Build the platform first. Then run `./test-harness/prepare.ps1`, which downloads the official pinned binary hashes from `binaries.json`, builds the separate fixture plugins and installs the pinned protocol client in ignored `.local-network`. The cached Maven Towny 0.102.0.10 plugin must be present. Preparation writes `eula=true` for the two disposable Paper servers.

Set `SIEGE_TEST_JAVA_AGENT` to the absolute storage provider agent JAR, then run `node test-harness/network.mjs serve`. The harness starts the coordinator, two Paper servers and Velocity. It supplies the storage agent's receipt directory for each backend. `SIEGE_TEST_STORAGE_PLUGIN` optionally installs a separate storage plugin; the built-in integration does not require that option. Start `node test-harness/bots.cjs` separately.

All services bind to loopback:

| Service | Port |
| --- | --- |
| Velocity | 25590 |
| Towny Paper | 25591 |
| Siege Paper | 25592 |
| Coordinator | 28081 |
| Harness controller | 28082 |
| Towny fixture API | 28083 |
| Siege fixture API | 28084 |
| Bot controller | 28085 |

Secrets and process IDs are retained only in ignored `.local-network`. Read `secrets.json` locally and supply `Authorization: Bearer <fixture>` for harness, fixture and bot requests. Never copy the fixture token or test fixture plugins to a public network.

The harness controller accepts POST `/status`, `/console` with `{target,command}`, `/kill` and `/start` with `{target}`. Targets are `coordinator`, `main`, `worker` and `proxy`. `/shutdown` asks Paper and Velocity to stop cleanly; stop the coordinator and controller processes afterward. Kill operations affect only child processes launched by this harness.

The bot controller accepts `/connect`, `/disconnect` and `/respawn` with `{player}`. Allowed names are `SiegeAlice`, `SiegeBob` and `SiegeDefender`.

Paper fixture actions use `{player}`: `/seed`, `/inspect`, `/chest`, `/chestState`, `/withdraw`, `/bed`, `/kill`, `/respawn` and `/drops`. `/command` runs a console command or the named player's command. `/teleport` also requires `{x,y,z}` and optionally a world name. Inspection includes exact serialized item bytes, fixture PDC identities, nested shulker contents, armor/offhand, XP, ender storage and location. Normalized bytes remove only the runtime's `sandbox_item` and `custody_death_drop` PDC keys recursively; comparisons preserve every other component. `/status` also reports storage monitor health/instrumentation and global custody quarantine. Seed only before a scenario's first export. Loot must come from another imported player's drops, rather than generated worker supplies.

`/stash` and `/drop` also require an inventory `slot`. They move that actual carried item into the fixture chest or a ground item; neither creates supplies. The dropped item has a long pickup delay so the returning player does not immediately collect it.

Run `node test-harness/qualify.mjs setup`, followed by `happy` and `outage`, or use `all` on a fresh network. Setup creates the actual Towny towns/nation, performs a main chest withdrawal, declares through the bridge and selects the worker region. The happy scenario asserts nested gear entry, imported-player death/drop/pickup, main bed respawn, loot return and reconnect. The outage scenario stops/restarts the coordinator and verifies custody preservation. Results are retained under ignored `.local-network/qualification.json`. Do not rerun setup over its existing towns or declaration. Resetting test data requires stopping the entire disposable network first.

After the happy/outage scenarios, `stage-crash` moves Bob's existing main ender supplies into his carried inventory, clears their main storage slot and enters the worker. `refresh.mjs` cleanly stops both backends, installs current product/fixture JARs and restarts them while retaining all world, custody and coordinator data; pass `main` or `worker` to refresh only that backend. It refuses replacement if the process has not stopped. `verify-refresh` checks both current inventories after reconnect; `verify-main` checks only Towny's current loot/storage and provider health. `crash` kills/restarts only the worker, verifies unchanged coordinator ownership/epoch and actual source/destination player-file inventories, then requires either exact-proof recovery or backend quarantine. Quarantine is an asserted safe hold pending reconciliation, not restored gameplay.

Run native storage fault injection only after coordinating its target with other scenarios. A quarantined destination can reject entry before source export, so an independently triggered native save failure must be distinguished from a failure inside a transfer checkpoint. Keep prior failed scenario evidence and all backend/coordinator data together; never clear a guard or reseed active assets to make a retry pass.

A client merely connecting or an HTTP-only ownership test does not establish item conservation. Record completed scenarios separately from remaining qualification; backend process crashes and every interrupted transfer boundary require their own explicit evidence.

Run `./test-harness/storage-fault.ps1` last while Alice still owns her main inventory. It locks her actual player file, invokes the native save command, attempts entry and checks automatic quarantine, unchanged items/ownership and persistent `FAULT`. Then `node test-harness/verify-storage-fault.mjs` verifies sticky failure after releasing the lock and the expected refusal to restart changed storage. This stops the disposable main backend; retain all its state for reconciliation. See [the recorded qualification](../docs/step-4-validation.md) for observed results and limits.

## Completion qualification

Preserve the step 4 faulted network. For step 5, set `SIEGE_TEST_HOME` to the absolute repository-local `.local-network-step5` directory and `SIEGE_TEST_PORT_OFFSET=100` for **every** network, bot and qualification command. `network.mjs`, `bots.cjs`, `qualify.mjs`, `refresh.mjs` and `completion.mjs` honor those settings. Their defaults retain the original network paths and ports. Pinned server binaries and protocol modules are read from `.local-network/downloads` and `.local-network/npm`; mutable servers, secrets and evidence use the new namespace. Do not run `prepare.ps1` against preserved fault evidence; with cached dependencies, build the fixture and use `node test-harness/network.mjs prepare` directly.

Set `SIEGE_TEST_REQUIRED_BATTLES=1` during preparation, retain the storage agent setting, start `network.mjs serve` and `bots.cjs`, then run `qualify.mjs setup` once followed by `completion.mjs all`. The completion scenario imports real main gear, leaves part in a chest and on the ground, disconnects one worker owner and runs an authorized final battle. It stops the coordinator over the ending boundary, requires the world to stay intact while custody is pending, then checks automatic current-inventory returns, the offline-owner drain hold, deletion after the final return and tombstone persistence after a clean worker restart with healthy storage. Historical outcomes must stay unchanged and a retry/reentry must not recreate the deleted world. Modes `stage`, `finish` (stop while the offline owner blocks deletion), `drain` (reconnect that owner) and `verify` allow inspection between boundaries; never reseed an active scenario.

Completion evidence is retained in `.local-network-step5/completion.json`. The new ports are each 100 above the table above. Native storage fault scripts remain scoped to the original network and are separate from completion qualification.

`completion.mjs refresh-pending` verifies a clean worker refresh while the offline owner still blocks deletion. `verify-final` cleanly installs the current worker JAR during its tombstone restart check. For the observed deletion-failure scenario, run `cleanup-lock.ps1` after `finish` and before `drain`; it holds a new fixture file inside the one declared siege world, waits for the durable pending deletion/error/retirement receipt, then releases the handle for automatic retry. It preserves its result in the new namespace's `cleanup-retry.json`.

## Offline closure escrow qualification

The earlier completion scenario records the initial reconnect-before-delete behavior. For current closure escrow, preserve that evidence and use a new `.local-network-escrow` namespace with `SIEGE_TEST_PORT_OFFSET=200` and `SIEGE_TEST_REQUIRED_BATTLES=1`. Prepare/start the network as above, run `qualify.mjs setup` once, then run `escrow.mjs all`. Modes `stage`, `finish`, `escrow`, `restart` and `deliver` expose individual durable boundaries. Never reseed after `stage`.

The scenario enters Bob's real nested gear and XP, moves different current items into instance storage and ground drops, and disconnects him. A normal final battle runs across a coordinator outage; offline source state must remain unchanged while the coordinator is unavailable. Recovery must commit `CLOSURE_RETURN` into `ESCROW`, drain actual saved worker inventory/XP and delete the world while Bob stays offline. The coordinator and both backends are restarted; the worker is then stopped before Bob logs in. Direct Towny delivery must preserve exact current carried gear and XP, the original main ender chest and normal departure location. Reconnect must keep the completed transfer and ownership epoch stable. Evidence remains in ignored `.local-network-escrow/escrow.json`.

Run `escrow.mjs discard` instead of `deliver` on a separate closed-escrow fixture after `restart`. It executes both real administrator commands with exact IDs and the fingerprint from inspection. The check confirms the Towny save preserves ender items and unrelated native metadata, the source is unavailable, one escrow file is removed after a durable audit, and two subsequent logins do not replay anything.

`escrow.mjs refresh` optionally cleanly installs current main/worker artifacts at the terminal boundary while the coordinator remains stopped, then requires byte-identical offline source data before escrow resumes. Observed results and limits are in [the offline escrow report](../docs/offline-escrow-validation.md).

An independent `.local-network-escrow-fault` namespace with offset 300 is reserved for destructive offline file-failure qualification. It must not reuse or reset active custody from any previous namespace.

In that fault namespace, run `setup`, escrow `stage` and `finish`, leaving the coordinator stopped at the terminal boundary. Then run `escrow-file-lock.ps1`. Its shared-read Windows handle permits the actual offline player-file read while denying native file replacement, starts the coordinator and requires persistent quarantine, unchanged saved source bytes/worker ownership and a retained world. Evidence remains in `escrow-fault.json`; do not reset that backend to make delivery pass. Run `escrow.mjs fault-held` after the handle releases to verify the hold remains. The observed denial was at `SOURCE_BEFORE`, before inventory clearing, rather than a simulated `SOURCE_DRAINED` receipt.

## Administrator qualification

Use a fresh ignored `.local-network-admin` namespace, `SIEGE_TEST_PORT_OFFSET=400`, the pinned storage agent and `SIEGE_TEST_REQUIRED_BATTLES=1`. Build the separate fixture, prepare/start the network and bots, then run `qualify.mjs setup` once and `admin.mjs all`. Individual modes are `stage`, `prep-cancel`, `recover`, `restart`, `second-stage`, `battle-cancel` and `deliver`. Evidence stays in `admin.json`; no previous namespace is reset.

The first case cancels preparation with one online current inventory and one offline owner. It requires returns, durable escrow, deletion and cancellation settlement without winner, immunity or political effects. With the original worker stopped, the recovery case rejects stale epochs and commits with missing proof, then uses native main observations and the real administrator prepare/commit commands to resume escrow. A destination outage makes the incomplete-proof rejection deterministic. Recovered gear and XP must match the current state exactly, and administrator inspection/log output must exclude serialized inventory bytes. Restart and duplicate cancellation preserve the original outcome/effects. A second declaration against the same town verifies no cancellation immunity and cancels an actual running battle.

The fixture's war chest is zero and no external economy provider is installed. This live run cannot establish a nonzero monetary refund; focused settlement tests must cover confirmed-reservation refund identity and ambiguous external effects separately. `/townState` is a read-only fixture endpoint taking `{town}` and reports relevant Towny outcome/cancellation/immunity metadata.

Observed administrator results and limits are recorded in [the qualification report](../docs/admin-validation.md); operational commands are in [the administrator guide](../docs/admin-operations.md).

## Canvas 26.3 qualification

Build the platform for Java 25, then run `./test-harness/canvas.ps1 -CanvasVersion 26.3 -Action prepare -AssetDirectory @($releaseArtifacts, $townyFixtureArtifacts)`. Stage the exact launcher, proxy and deployed Towny JAR named in `canvas-pins.json` in those input directories. Preparation checks those hashes and verifies the patched Canvas server produced by the launcher. It keeps disposable worlds, tokens and evidence in the ignored `.local-network-canvas-26-3` namespace.

Pass `-CanvasVersion 26.3` to every Canvas harness action. Run `network` and `bots` in separate shells. Run `setup` once, then `bind` and `happy`. The full qualification also requires `outage`, `stage-supplies`, `finish`, `escrow`, `restart`, `deliver` and finally `storage-fault` before creating a `receipt`. On a failed check, retain the namespace and record the observed boundary.

The fixture uses loopback-only offline test identities and the pinned Towny fixture JAR. A passing receipt covers the exact SiegeWar role artifacts on native Canvas storage. A separate stage with the deployed Main plugin bundle is required for network-wide compatibility.
