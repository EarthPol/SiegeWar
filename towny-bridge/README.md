# Towny context and military authorization

## Automatic native sieges

With the matching SiegeWar plugin installed, enable `automation.enabled` and `transfers.enabled` in the bridge configuration and `war.siege.instanced_sieges.required` in SiegeWar's configuration. A validated conquest or revolt banner creates one remote declaration and a native SiegeWar record on Towny. The required flag blocks banner starts if the bridge is unavailable.

`snapshot.area-size: 2048` selects a full-height square at the banner. Native region files may extend beyond it; the border and gameplay bounds follow the exact square. Copied storage and terrain-drop restrictions remain in force. Failed provisioning retains the original declaration and snapshot; `/stb retry <siege>` retries that snapshot.

```yaml
automation:
  enabled: true
  region: canvas-dev
  sessions:
    count: 12
    duration-minutes: 45
    intermission-minutes: 90
  invitations:
    radius-blocks: 200
    cooldown-seconds: 60
```

The first battle is authorized once provisioning is ready. Each subsequent start uses the previous accepted battle's end plus the intermission. Windows and command identities persist across restarts; settings are frozen per declaration, so changes affect new sieges. Twelve default sessions take 25 hours 30 minutes. The development configuration retains preparation and military-role evidence for two days; each session rechecks Towny affiliation, ranks and required policies. Players already on the worker retain preparation access between sessions.

If an authorized window expires without the worker ever starting it, the worker records that it was missed. That window earns no result and consumes no session. Towny publishes a fresh automatic window for the same session number. Manually scheduled sieges can receive a new authorization after the worker reports the missed window.

Eligible nearby attackers and defenders receive a clickable join button during active battles. It uses the existing inventory custody transfer. Proximity checks inspect online players on their owning schedulers without loading terrain. Inventory return, terminal settlement and finished-instance deletion retain their existing lifecycle.

`/sw hud <town>` on Towny shows live scores and session progress from the worker. Native SiegeWar keeps the result, history and immunity on Towny and emits its end and completion events for the accepted winner. Invasion and plunder use the existing native actions when configured. Place a plain white banner at the siege's town border and confirm it through Towny to surrender or abandon. The action uses native permissions and gives victory to the other side after the required sessions. Scoring stops while that decision is pending.

New native conquests freeze the configured SiegeWar upfront fee and warchest at declaration. Towny reserves their combined amount from the attacking nation. The winner receives the warchest in the attacking nation's or defending town's account. An administrative cancellation refunds the confirmed reservation. Each economy effect uses one durable identity. An interrupted economy call with an uncertain outcome is held for reconciliation. Existing declarations retain their original settlement rules.

Native sieges also freeze SiegeWar's banner capture duration, radius and restrictions, Towny's banner evaluation interval, and SiegeWar's control, reversal and death scoring settings at declaration. Death points apply within the configured native siege zone. Workers use the recorded rules throughout the siege, including after a restart. The bridge battle schedule controls when those rules run.

New native sieges freeze the source Towny and SiegeWar combat settings as well. The worker applies Towny's keep-inventory rules and SiegeWar's active-zone exception, including the losing-defender threshold and configured wear when SiegeWar enables keeping. Plot PvP, friendly-fire overrides, restricted wilderness explosives and blast filtering use the captured rules. Worker custody still limits combat to admitted players in an active battle. Protected snapshot resources stay inside the instance.

In a native revolt, the former occupier fights on the attacking side and the revolting town on the defending side. A confirmed declaration frees the town before it can admit combatants. The town pays the configured upfront fee. Revolts have no warchest.

Native addons can register custom types through SiegeWar's existing API and select them in `SiegePrepareEvent` or start them through `SiegeWarAPI.startSiege`. The remote record preserves the registered type, custom data and per-siege session limit. Calling `SiegeWarAPI.completeSiege` on an active remote record submits an immediate decision to the worker and retains the supplied victory ID and name in Towny history.

## Declaration context

Declarations capture typed Towny claim permissions, ownership, trust, resident overrides and allowed materials from the declaration footprint. These claims and world protection settings stay fixed with the original terrain snapshot. Context refreshes export the involved towns, nations, rosters, ranks, friends, mutual alliances and resident UI preferences; they never rescan the world or replace the declaration's land permissions.

The bridge restores the original `siegewar.town.siege.battle.points` town-guard and `siegewar.nation.siege.battle.points` nation-soldier checks. Defenders take precedence, and nation allies must be mutual. The generic `siegebridge.participate` permission does not confer a military role. Required addon policies still run on Towny for every new authorization.

Military permission evidence is captured on the player's owning scheduler and committed to `role-evidence/` on the bridge I/O executor before departure. A player already on the worker can join a new battle roster only with settled coordinator custody for that exact siege/worker/assignment, an unexpired preparation grant, and unexpired main-captured evidence whose town, nation and ranks still match Towny. `role-evidence-millis` bounds reuse; it defaults to one day. Changes made solely in an external permission provider while that player is absent require renewal on Towny or expiry; a worker cannot renew evidence. Existing authorized battles continue under their whole-battle grants during outages.

`TownySiegeApi.registerSideProvider(owner, id, provider)` supplies explicit overrides, including `NONE`, with `Optional.empty()` meaning not applicable. Multiple applicable providers deny the new authorization. Overrides can authorize nomads but still pass the required policy framework and protection checks. List mandatory provider IDs in `required-side-providers`; disabling a required provider blocks new authorizations. Legacy SiegeWar override maps are not imported automatically.

`TownySiegeApi.refreshContext(siegeId)` queues a revision-checked refresh without granting access. Grants and battle authorizations embed a newly captured context durably. Older declarations that lack typed declaration-time claim data are retained; the bridge does not invent historical land permissions from the current world.

The original bundled language catalog and actual in-memory Towny translation overrides are projected, including locale-specific overrides and prefix styling. Boss-bar, beacon and notification opt-outs use the original SiegeWar resident metadata. A running legacy SiegeWar supplies its PvP override and capture-color settings; otherwise the bridge uses the documented original defaults in its configuration. War-chest text uses Towny's economy formatter.

Only positively captured military roles appear in the read-only projection. A resident without current evidence has no asserted military role; this does not claim that their offline permission-provider state has been checked.

Town, nation and resident cards reuse `TownyFormatter` and native status-screen events, preserving Towny's layout, colors, translations and hover text. They are public/default-locale views from a non-op reader with no permissions: hidden town balances and administrator hover data are not exported, and player-only private/visibility-dependent details are omitted. Formatting uses Towny's economy executor before declarations or refreshed context are published; it never blocks a scheduler by joining a future. Cards have a five-second cache and bounded control-message size. Addon formatting failures or oversized cards retain the typed-information fallback rather than rejecting a declaration or inventory handoff. The runtime still controls which read-only commands a copied click can execute.
