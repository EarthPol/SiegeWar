package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.persistence.NativeSiegeTerms;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.NativeBattleRules;
import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine.Aggregation;
import com.earthpol.siege.runtime.core.SiegeEngine.Result;
import com.earthpol.siege.runtime.core.SiegeEngine.Rules;
import com.earthpol.siege.runtime.core.SiegeEngine.Side;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.gmail.goosius.siegewar.SiegeController;
import com.gmail.goosius.siegewar.SiegeTypeRegistry;
import com.gmail.goosius.siegewar.TownOccupationController;
import com.gmail.goosius.siegewar.api.RemoteSiegeHudProvider;
import com.gmail.goosius.siegewar.enums.SiegeSide;
import com.gmail.goosius.siegewar.events.RemoteSiegeEndRequestEvent;
import com.gmail.goosius.siegewar.settings.SiegeWarSettings;
import com.gmail.goosius.siegewar.utils.SiegeWarImmunityUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarMoneyUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarNationUtil;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownyEconomyHandler;
import com.palmergames.bukkit.towny.TownySettings;
import com.palmergames.bukkit.towny.object.Nation;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.Translatable;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Native Towny state belongs to SiegeWar. The HUD reads a cached worker projection. */
final class NativeConquests implements RemoteSiegeHudProvider, Listener {
    record BattleScoring(Rules rules, NativeBattleRules nativeRules, double captureRadius, boolean requireWilderness) {}
    record EndRequest(UUID siegeId, Protocol.Actor actor, Protocol.DecideVictory decision) {}

    private final JavaPlugin plugin;
    private final Function<EndRequest, CompletionStage<UUID>> submit;
    private volatile Map<UUID, View> views = Map.of();

    NativeConquests(JavaPlugin plugin, Function<EndRequest, CompletionStage<UUID>> submit) {
        this.plugin = plugin;
        this.submit = submit;
        plugin.getServer().getServicesManager().register(RemoteSiegeHudProvider.class, this, plugin, ServicePriority.Normal);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    @Override public View find(UUID townId) { return views.get(townId); }

    @Override public Collection<String> townNames() {
        return views.values().stream().map(View::townName).toList();
    }

    void publish(List<Protocol.SiegeView> sieges) {
        Map<UUID, View> next = new LinkedHashMap<>();
        for (var siege : sieges) {
            if (siege.lifecycle() == Protocol.Lifecycle.CLOSED
                    || siege.settlement() != null && siege.settlement().status() == Protocol.SettlementStatus.APPLIED) continue;
            var definition = siege.definition();
            var state = siege.runtimeState();
            Result result = terminal(siege);
            Phase phase = phase(siege, result);
            boolean battleActive = result == null && state != null && state.battle() != null
                    && state.phase() == com.earthpol.siege.runtime.core.SiegeEngine.Phase.BATTLE;
            String defender = definition.townName();
            if (siege.context() != null && definition.defendingNationId() != null) {
                defender = siege.context().nations().stream().filter(nation -> nation.id().equals(definition.defendingNationId()))
                        .map(nation -> nation.name()).findFirst().orElse(defender);
            }
            next.put(definition.townId(), new View(definition.siegeId(), definition.townName(), definition.attackerName(), defender,
                    result != null ? result.siegeBalance() : state == null ? 0 : state.siegeBalance(),
                    result != null ? result.battlesCompleted() : state == null ? 0 : state.battlesCompleted(),
                    definition.rules().requiredBattleSessions(), phase, definition.warChestMinor(),
                    state == null ? SiegeSide.NOBODY : nativeSide(state.controllingSide()),
                    state == null ? 0 : state.controllers().size(),
                    state == null ? 0 : state.attackerPoints(), state == null ? 0 : state.defenderPoints(),
                    battleActive ? state.battle().endsAtMillis() : 0,
                    NamespacedKey.fromString(definition.modeId()),
                    new Details(battleActive ? state.pendingBalanceAdjustment() : 0,
                            definition.bannerX(), definition.bannerY(), definition.bannerZ(),
                            state == null ? List.of() : state.controllers().stream().map(controller -> controller.playerId()).toList())));
        }
        views = Map.copyOf(next);
    }

    private static Phase phase(Protocol.SiegeView view, Result result) {
        if (result != null) return switch (result.winner()) {
            case ATTACKERS -> Phase.ATTACKER_WIN;
            case DEFENDERS -> Phase.DEFENDER_WIN;
            case NONE -> Phase.FINISHED;
        };
        if (view.cancellation() != null) return Phase.CANCELED;
        if (view.victoryDecision() != null) {
            if (view.victoryDecision().reason() == Protocol.VictoryReason.ATTACKER_ABANDON) return Phase.ATTACKER_ABANDON_PENDING;
            if (view.victoryDecision().reason() == Protocol.VictoryReason.DEFENDER_SURRENDER) return Phase.DEFENDER_SURRENDER_PENDING;
        }
        var state = view.runtimeState();
        if (state == null) return Phase.PROVISIONING;
        return switch (state.phase()) {
            case PREPARATION -> Phase.PREPARATION;
            case INTERMISSION -> Phase.INTERMISSION;
            case BATTLE -> Phase.BATTLE;
            default -> Phase.PROVISIONING;
        };
    }

    static Result terminal(Protocol.SiegeView siege) {
        return siege.terminalResult();
    }

    @EventHandler public void endRequested(RemoteSiegeEndRequestEvent event) {
        if (event.isHandled()) return;
        event.claim().takeOver(this);
        UUID siegeId = event.getSiege().getUUID();
        var player = event.getPlayer();
        var actor = new Protocol.Actor(player == null ? "siegewar:addon" : player.getUniqueId().toString(), false);
        var reason = Protocol.VictoryReason.valueOf(event.getAction().name());
        Side winner = switch (event.getWinner()) {
            case ATTACKERS -> Side.ATTACKERS;
            case DEFENDERS -> Side.DEFENDERS;
            case NOBODY -> Side.NONE;
        };
        var decision = new Protocol.DecideVictory(reason, winner, event.getVictoryId() == null ? null : event.getVictoryId().toString(),
                event.getVictoryName() == null ? null : event.getVictoryName().defaultLocale());
        submit.apply(new EndRequest(siegeId, actor, decision)).whenComplete((id, failure) -> {
            if (failure != null) plugin.getLogger().warning("Remote siege ending could not be queued: " + failure.getMessage());
            if (player == null) return;
            BackendScheduler.player(plugin, player, () -> player.sendMessage(failure == null
                    ? Component.text("Siege ending request queued. ")
                            .append(BridgeCommandUi.run("Status", "/stb status " + siegeId, "Check the siege's outcome"))
                    : BridgeCommandUi.error("Could not queue the siege ending request.")), () -> {});
        });
    }

    boolean registeredType(String id) {
        NamespacedKey key = NamespacedKey.fromString(id);
        return key != null && SiegeTypeRegistry.isAvailable(key);
    }

    String customTypeName(String id) {
        NamespacedKey key = NamespacedKey.fromString(id);
        var type = key == null ? null : SiegeTypeRegistry.getDefinition(key);
        return type == null ? null : type.getTranslatedName().defaultLocale();
    }

    Optional<Side> sideOverride(Protocol.Definition definition, UUID playerId) {
        if (!NativeSiegeTerms.appliesTo(definition)) return Optional.empty();
        var target = TownyAPI.getInstance().getTown(definition.townId());
        var siege = target == null ? null : SiegeController.getSiege(target);
        if (siege == null || !definition.siegeId().equals(siege.getUUID()) || !siege.isPlayerSideOverridesEnabled())
            return Optional.empty();
        var side = siege.getPlayerSideOverride(playerId);
        return Optional.of(side == SiegeSide.ATTACKERS ? Side.ATTACKERS : side == SiegeSide.DEFENDERS ? Side.DEFENDERS : Side.NONE);
    }

    NativeSiegeTerms terms(UUID id, Town target, String typeId, boolean nativeValidated) {
        requirePlugin();
        NamespacedKey type = NamespacedKey.fromString(typeId);
        SiegeController.validateRemoteSiege(id, target, type);
        var custom = SiegeTypeRegistry.getDefinition(type);
        NativeSiegeTerms.Base base = typeId.equals("siegewar:revolt")
                || custom != null && custom.getBaseType() == com.gmail.goosius.siegewar.enums.SiegeType.REVOLT
                ? NativeSiegeTerms.Base.REVOLT : NativeSiegeTerms.Base.CONQUEST;
        if (!nativeValidated && SiegeWarImmunityUtil.isTownSiegeImmune(target))
            throw new IllegalStateException("Target has native siege immunity");
        if (!TownyEconomyHandler.isActive()) return new NativeSiegeTerms(0, 0, base);
        return new NativeSiegeTerms(minor(SiegeWarMoneyUtil.calculateUpfrontSiegeStartCost(target)),
                base == NativeSiegeTerms.Base.CONQUEST ? minor(SiegeWarMoneyUtil.calculateWarchestCost(target)) : 0, base);
    }

    long immunityMillis(Town target) { return SiegeWarImmunityUtil.siegeImmunityEndTime(target, 0); }

    BattleScoring battleScoring(Nation attacker, int requiredSessions, NativeSiegeTerms.Base base) {
        requirePlugin();
        // Native control is evaluated once per Towny ShortTime event. A zero-duration
        // capture still starts and completes on separate evaluations.
        long captureMillis = Math.max(1, SiegeWarSettings.getWarSiegeBannerControlSessionDurationMinutes() * 60_000L);
        long intervalMillis = Math.multiplyExact(TownySettings.getShortInterval(), 1000L);
        Rules rules = new Rules(captureMillis, intervalMillis,
                SiegeWarSettings.getWarBattlePointsForAttackerOccupation(), SiegeWarSettings.getWarBattlePointsForDefenderOccupation(),
                SiegeWarSettings.getWarBattlePointsForAttackerDeath(), SiegeWarSettings.getWarBattlePointsForDefenderDeath(),
                SiegeWarSettings.isWarSiegeBannerControlReversalBonusEnabled(), SiegeWarSettings.getWarSiegeBannerControlReversalBonusFactor(),
                SiegeWarSettings.areBattlePointsWinnerTakesAll() ? Aggregation.WINNER_TAKES_ALL : Aggregation.NET, requiredSessions);
        var nativeRules = new NativeBattleRules(SiegeWarSettings.getWarSiegeZoneRadiusBlocks(),
                SiegeWarSettings.isWildernessTrapWarfareMitigationEnabled(), SiegeWarSettings.isWarSiegeCounterattackBoosterEnabled(),
                SiegeWarSettings.getWarSiegeCounterattackBoosterExtraDeathPointsPerPlayerPercentage(),
                SiegeWarSettings.getSiegeBalanceCapValue(),
                base == NativeSiegeTerms.Base.CONQUEST ? SiegeWarNationUtil.getDemoralizationAmount(attacker) : 0);
        return new BattleScoring(rules, nativeRules, SiegeWarSettings.getWarSiegeBannerControlSessionRadiusBlocks(),
                SiegeWarSettings.getWarSiegeBannerControlSessionCheckWilderness());
    }

    NativeCombatRules combatRules(World world) {
        requirePlugin();
        return new NativeCombatRules(SiegeWarSettings.isKeepInventoryOnSiegeZoneDeathEnabled(),
                SiegeWarSettings.getKeepInventoryOnSiegeZoneDeathToolsDegradePercentage(),
                SiegeWarSettings.isDefendersDropInventoryWhenLosingEnabled(),
                SiegeWarSettings.getDefendersDropInventoryWhenLosingThreshold(),
                SiegeWarSettings.isStopAllPvpProtection(), SiegeWarSettings.isStopTownyPlotPvpProtection(),
                SiegeWarSettings.isStopTownyFriendlyFireProtection(),
                SiegeWarSettings.getSiegeZoneWildernessForbiddenExplodeEntityTypes().stream().map(Enum::name).collect(Collectors.toSet()),
                SiegeWarSettings.isWildernessTrapWarfareMitigationEnabled(), SiegeWarSettings.getWildernessTrapWarfareMitigationRadiusBlocks(),
                SiegeWarSettings.getWildernessTrapWarfareMitigationLowerHeightLimit(),
                SiegeWarSettings.getWildernessTrapWarfareMitigationUpperHeightLimit(),
                SiegeWarSettings.getBesiegedTownTrapWarfareMitigationRadius(), new NativeCombatRules.TownyInventory(
                        TownySettings.getKeepInventoryInTowns(), TownySettings.getKeepInventoryInOwnTown(),
                        TownySettings.getKeepInventoryInAlliedTowns(), TownySettings.getKeepInventoryInArenas(),
                        Boolean.TRUE.equals(world.getGameRuleValue(GameRule.KEEP_INVENTORY))));
    }

    boolean sideOverridesEnabled(Protocol.Definition definition) {
        var town = TownyAPI.getInstance().getTown(definition.townId());
        var siege = town == null ? null : SiegeController.getSiege(town);
        return siege != null && definition.siegeId().equals(siege.getUUID()) && siege.isPlayerSideOverridesEnabled();
    }

    boolean occupiedTownDisqualified(Town town) {
        requirePlugin();
        return SiegeWarSettings.getWarCommonOccupiedTownBattleParticipationDisabled() && TownOccupationController.isTownOccupied(town);
    }

    void register(Protocol.Definition definition, UUID actor, boolean announce) {
        requirePlugin();
        var api = TownyAPI.getInstance();
        var target = api.getTown(definition.townId());
        var attacker = api.getNation(definition.attackingNationId());
        var world = Bukkit.getWorld(definition.snapshot().bounds().worldId());
        if (target == null || attacker == null || world == null)
            throw new IllegalStateException("Native siege town, nation or source world is unavailable");
        var banner = new Location(world, definition.bannerX(), definition.bannerY(), definition.bannerZ());
        Map<String, String> addonData = new LinkedHashMap<>(definition.customData());
        addonData.keySet().removeIf(key -> key.startsWith("siegebridge:automation/")
                || key.startsWith("siegebridge:native/") || key.startsWith("siegebridge:native-battle/")
                || key.startsWith("siegebridge:native-combat/"));
        SiegeController.registerRemoteSiege(definition.siegeId(), target, attacker, banner,
                definition.snapshot().capturedAtMillis(), definition.rules().requiredBattleSessions(),
                BigDecimal.valueOf(definition.warChestMinor(), 2).doubleValue(),
                actor == null ? null : api.getResident(actor), NamespacedKey.fromString(definition.modeId()), addonData, announce);
    }

    String releaseRevolt(Protocol.Definition definition) {
        requirePlugin();
        var town = TownyAPI.getInstance().getTown(definition.townId());
        if (town == null) throw new IllegalStateException("Native revolt town is unavailable");
        SiegeController.releaseRemoteRevoltOccupation(definition.siegeId(), town);
        return "Native revolt occupation released for " + definition.siegeId();
    }

    void markEnding(Protocol.Definition definition, Protocol.VictoryDecision decision) {
        if (decision.reason() == Protocol.VictoryReason.CUSTOM) return;
        requirePlugin();
        var town = TownyAPI.getInstance().getTown(definition.townId());
        if (town == null) throw new IllegalStateException("Native siege town is unavailable");
        SiegeController.markRemoteEnding(definition.siegeId(), town,
                RemoteSiegeEndRequestEvent.Action.valueOf(decision.reason().name()));
    }

    String complete(Protocol.Definition definition, Result result, Protocol.VictoryDecision decision, boolean announce) {
        return complete(definition, result, decision, announce, false);
    }

    String complete(Protocol.Definition definition, Result result, Protocol.VictoryDecision decision, boolean announce,
                    boolean allowMissingRecord) {
        requirePlugin();
        var town = TownyAPI.getInstance().getTown(definition.townId());
        var siege = town == null ? null : SiegeController.getSiege(town);
        if (allowMissingRecord && (town == null || town.isRuined() || siege == null
                || !siege.isRemoteControlled() || !definition.siegeId().equals(siege.getUUID())))
            return "Accepted outcome recorded by the bridge. The original native SiegeWar record was lost with its Towny identity.";
        if (town == null) throw new IllegalStateException("Native siege town is unavailable");
        UUID outcome = Protocol.outcomeId(definition.siegeId(), result.resultId());
        var action = decision == null ? null : RemoteSiegeEndRequestEvent.Action.valueOf(decision.reason().name());
        var victoryId = decision == null || decision.victoryId() == null ? null : NamespacedKey.fromString(decision.victoryId());
        var victoryName = decision == null || decision.victoryName() == null ? null : Translatable.literal(decision.victoryName());
        SiegeController.completeRemoteSiege(definition.siegeId(), town, outcome, nativeSide(result.winner()),
                result.siegeBalance(), result.battlesCompleted(), result.endedAtMillis(), action, victoryId, victoryName, announce);
        return "Native SiegeWar siege " + definition.siegeId() + "; outcome=" + outcome;
    }

    void restore(Protocol.Definition definition, Result result, Protocol.VictoryDecision decision) {
        requirePlugin();
        var api = TownyAPI.getInstance();
        var town = api.getTown(definition.townId());
        if (town == null || town.isRuined() || api.getNation(definition.attackingNationId()) == null
                || definition.defendingNationId() != null && api.getNation(definition.defendingNationId()) == null) return;
        var siege = SiegeController.getSiege(town);
        if (siege != null && (!siege.isRemoteControlled() || !definition.siegeId().equals(siege.getUUID()))) return;
        if (siege == null) {
            if (System.currentTimeMillis() - result.endedAtMillis() >= definition.immunityMillis()) return;
            register(definition, null, false);
        }
        complete(definition, result, decision, false);
    }

    void cancel(Protocol.Definition definition, Protocol.Cancellation cancellation, boolean announce) {
        requirePlugin();
        var town = TownyAPI.getInstance().getTown(definition.townId());
        if (town == null || town.isRuined()) return;
        var siege = SiegeController.getSiege(town);
        if (siege != null && siege.isRemoteControlled() && definition.siegeId().equals(siege.getUUID()))
            SiegeController.completeRemoteSiege(definition.siegeId(), town, cancellation.outcomeId(), SiegeSide.NOBODY,
                    0, 0, cancellation.requestedAtMillis(), null, null, null, announce);
    }

    private void requirePlugin() {
        if (!plugin.getServer().getPluginManager().isPluginEnabled("SiegeWar"))
            throw new IllegalStateException("Native SiegeWar is unavailable");
    }

    private static long minor(double amount) {
        return BigDecimal.valueOf(amount).movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
    }

    private static SiegeSide nativeSide(Side side) {
        return switch (side) {
            case ATTACKERS -> SiegeSide.ATTACKERS;
            case DEFENDERS -> SiegeSide.DEFENDERS;
            case NONE -> SiegeSide.NOBODY;
        };
    }
}
