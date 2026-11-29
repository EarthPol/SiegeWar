package com.earthpol.siege.bridge.api;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/** Obtain through Bukkit ServicesManager. Async methods schedule Towny and player work on their owning schedulers. */
public interface TownySiegeApi {
    record TypeDefinition(SiegeEngine.Rules rules, Set<String> requiredPolicies,
                          String politicalProviderId, long warChestMinor, long immunityMillis) {
        public TypeDefinition {
            java.util.Objects.requireNonNull(rules);
            requiredPolicies = Set.copyOf(requiredPolicies);
            requiredPolicies.forEach(PolicyRegistry::requireId);
            PolicyRegistry.requireId(politicalProviderId);
            if (warChestMinor < 0 || immunityMillis < 0) throw new IllegalArgumentException("Invalid settlement amounts");
        }
    }
    record Declaration(UUID declarationId, UUID actorId, UUID townId, UUID attackingNationId,
                       String typeId, UUID worldId, int bannerX, int bannerY, int bannerZ,
                       Integer requiredBattleSessions, Map<String, String> customData) {
        public Declaration {
            java.util.Objects.requireNonNull(declarationId); java.util.Objects.requireNonNull(actorId);
            java.util.Objects.requireNonNull(townId); java.util.Objects.requireNonNull(attackingNationId);
            java.util.Objects.requireNonNull(worldId); PolicyRegistry.requireId(typeId);
            customData = Map.copyOf(customData);
            if (requiredBattleSessions != null && requiredBattleSessions <= 0)
                throw new IllegalArgumentException("Battle sessions must be positive");
        }
    }
    /** Must implement its own effect-ID idempotency. Never alter politics using a best-guess nation flip. */
    @FunctionalInterface interface PoliticalProvider {
        String apply(UUID effectId, Protocol.Definition declaration, SiegeEngine.Result terminalResult) throws Exception;
    }
    /** Resolve an explicit side override, including NONE. Empty means this provider does not apply. */
    @FunctionalInterface interface SideProvider {
        java.util.Optional<SiegeEngine.Side> resolve(UUID playerId, Protocol.Definition declaration);
    }

    void registerPolicy(Plugin owner, String id, PolicyRegistry.Policy policy);
    void registerType(Plugin owner, String id, TypeDefinition definition);
    void registerPoliticalProvider(Plugin owner, String id, PoliticalProvider provider);
    void registerSideProvider(Plugin owner, String id, SideProvider provider);
    CompletionStage<UUID> declare(Declaration declaration);
    CompletionStage<Protocol.SiegeView> query(UUID siegeId);
    /** Refresh current affiliations and presentation; the declaration-time claim permissions remain fixed. */
    CompletionStage<UUID> refreshContext(UUID siegeId);
    CompletionStage<UUID> grantPreparation(UUID siegeId, UUID playerId, boolean spectator);
    CompletionStage<UUID> grantParticipation(UUID siegeId, UUID playerId, boolean spectator);
    CompletionStage<UUID> authorizeBattle(CommandSender administrator, UUID siegeId,
                                          SiegeEngine.BattlePlan plan, Collection<UUID> players);
    CompletionStage<UUID> chooseRegion(CommandSender administrator, UUID siegeId, String region);
    CompletionStage<UUID> retryProvisioning(CommandSender administrator, UUID siegeId);
    CompletionStage<UUID> recoverInstance(CommandSender administrator, UUID siegeId);
    CompletionStage<UUID> cancelSiege(CommandSender administrator, UUID siegeId, String reason);
    CompletionStage<com.earthpol.siege.custody.Custody.RecoveryInspection> inspectCustody(CommandSender administrator, UUID playerId);
    CompletionStage<com.earthpol.siege.custody.Custody.RecoveryInspection> prepareCustodyRecovery(CommandSender administrator,
            UUID playerId, UUID transferId, long ownershipEpoch);
    CompletionStage<com.earthpol.siege.custody.Custody.RecoveryInspection> commitCustodyRecovery(CommandSender administrator,
            UUID playerId, UUID transferId, long ownershipEpoch, UUID planId);
    CompletionStage<Void> enterSiege(UUID playerId, UUID siegeId);
    CompletionStage<com.earthpol.siege.custody.Custody.View> custody(UUID playerId);
}
