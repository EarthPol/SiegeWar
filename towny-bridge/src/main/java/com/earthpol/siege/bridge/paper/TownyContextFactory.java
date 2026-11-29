package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.persistence.RoleEvidenceJournal;
import com.earthpol.siege.towny.TownyContext;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownySettings;
import com.palmergames.bukkit.towny.object.Nation;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.TownBlock;
import com.palmergames.bukkit.towny.object.TownyPermission;
import com.palmergames.bukkit.towny.object.Translation;
import com.palmergames.bukkit.towny.object.metadata.BooleanDataField;
import org.bukkit.World;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Reads only the declaration footprint and its involved political graph on Towny's global scheduler. */
final class TownyContextFactory {
    private TownyContextFactory() { }

    static TownyContext.Claim claim(TownBlock block, int blockSize) {
        BackendScheduler.requireGlobal();
        Town town = Objects.requireNonNull(block.getTownOrNull());
        var permissions = block.getPermissions();
        Map<UUID, Map<TownyContext.Action, Boolean>> overrides = new LinkedHashMap<>();
        block.getPermissionOverrides().forEach((resident, data) -> {
            Map<TownyContext.Action, Boolean> actions = new EnumMap<>(TownyContext.Action.class);
            var types = data.getPermissionTypes();
            for (var action : TownyPermission.ActionType.values()) {
                var value = types[action.getIndex()];
                if (value != null && !value.name().equals("UNSET"))
                    actions.put(TownyContext.Action.valueOf(action.name()), value.name().equals("SET"));
            }
            if (!actions.isEmpty()) overrides.put(resident.getUUID(), actions);
        });
        return new TownyContext.Claim(town.getUUID(), block.hasResident() ? block.getResidentOrNull().getUUID() : null,
                Math.multiplyExact(block.getX(), blockSize), Math.multiplyExact(block.getZ(), blockSize), blockSize,
                block.getTypeName(), permissions(permissions), ids(block.getTrustedResidents()),
                peaceful(town), permissions.pvp, permissions.fire, permissions.explosion, overrides,
                block.getData().getAllowedBlocks().stream().map(Enum::name).collect(Collectors.toSet()),
                block.getData().getSwitchIds().stream().map(Enum::name).collect(Collectors.toSet()),
                block.getData().getItemUseIds().stream().map(Enum::name).collect(Collectors.toSet()));
    }

    static TownyContext.Permissions permissions(TownyPermission source) {
        return new TownyContext.Permissions(allowed(source, TownyPermission.ActionType.BUILD),
                allowed(source, TownyPermission.ActionType.DESTROY), allowed(source, TownyPermission.ActionType.SWITCH),
                allowed(source, TownyPermission.ActionType.ITEM_USE));
    }

    private static Set<TownyContext.Relation> allowed(TownyPermission source, TownyPermission.ActionType action) {
        var result = EnumSet.noneOf(TownyContext.Relation.class);
        for (var level : TownyPermission.PermLevel.values())
            if (source.getPerm(level, action)) result.add(TownyContext.Relation.valueOf(level.name()));
        return result;
    }

    static TownyContext.Settings settings(World source, boolean siegePvp, boolean stopFriendlyFireProtection, boolean nativeCombat) {
        BackendScheduler.requireGlobal();
        var world = Objects.requireNonNull(TownyAPI.getInstance().getTownyWorld(source), "Towny world is unavailable");
        return new TownyContext.Settings(world.getUnclaimedZoneBuild(), world.getUnclaimedZoneDestroy(),
                world.getUnclaimedZoneSwitch(), world.getUnclaimedZoneItemUse(),
                world.isPVP() || nativeCombat && world.isForcePVP(), world.isFire(),
                world.isExpl(), world.isFriendlyFireEnabled() || !nativeCombat && stopFriendlyFireProtection, siegePvp,
                TownySettings.doTrustedPlayersGetPermsOnPersonallyOwnedLand(), TownySettings.areConqueredTownsGivenNationPlotPerms(),
                TownySettings.getSwitchMaterials().stream().map(Enum::name).collect(Collectors.toSet()),
                TownySettings.getItemUseMaterials().stream().map(Enum::name).collect(Collectors.toSet()));
    }

    static TownyContext.Projection combatContext(TownyContext.Projection context, World source,
                                                 TownyContext.Projection previous, boolean sideOverrides) {
        BackendScheduler.requireGlobal();
        final String prefix = "towny.combat.";
        final String plotPvp = prefix + "plot-pvp-overrides";
        final String forcedExplosions = prefix + "force-explosions";
        final String conqueredAllies = prefix + "conquered-towns-allied";
        var api = TownyAPI.getInstance();
        var messages = new LinkedHashMap<>(context.messages());
        if (source != null) {
            var world = Objects.requireNonNull(api.getTownyWorld(source), "Towny world is unavailable");
            var overrides = new java.util.StringJoiner(",");
            boolean force = world.isForcePVP();
            boolean protectForcedHomeblocks = force && TownySettings.isForcePvpNotAffectingHomeblocks();
            for (var claim : context.claims()) {
                var block = api.getTownBlock(new org.bukkit.Location(source, claim.minX(), source.getMinHeight(), claim.minZ()));
                Town town = block == null ? null : block.getTownOrNull();
                if (town == null || !claim.townId().equals(town.getUUID()))
                    throw new IllegalStateException("Towny plot changed while capturing combat rules");
                boolean effective = !town.isAdminDisabledPVP() && (claim.pvp() || town.isPVP() || force)
                        && !(protectForcedHomeblocks && block.isHomeBlock());
                if (effective != claim.pvp()) overrides.add(claim.minX() + ":" + claim.minZ());
            }
            messages.put(plotPvp, overrides.toString());
            messages.put(forcedExplosions, Boolean.toString(world.isForceExpl()));
            messages.put(conqueredAllies, Boolean.toString(TownySettings.areConqueredTownsConsideredAllied()));
        } else {
            for (String key : List.of(plotPvp, forcedExplosions, conqueredAllies)) {
                String value = previous.messages().get(key);
                if (value != null) messages.put(key, value);
            }
        }
        messages.put(prefix + "side-overrides", Boolean.toString(sideOverrides));
        for (var projected : context.towns()) {
            Town town = api.getTown(projected.id());
            if (town != null && !town.getAlliesUUIDs().isEmpty())
                messages.put(prefix + "town-allies." + projected.id(), joinedIds(town.getAlliesUUIDs()));
        }
        for (var projected : context.nations()) {
            Nation nation = api.getNation(projected.id());
            if (nation != null && !nation.getAllies().isEmpty())
                messages.put(prefix + "nation-allies." + projected.id(), joinedIds(nation.getAllies().stream().map(Nation::getUUID).toList()));
        }
        return new TownyContext.Projection(context.siegeId(), context.revision(), context.capturedAtMillis(), context.claims(),
                context.towns(), context.nations(), context.residents(), context.settings(), messages);
    }

    private static String joinedIds(Collection<UUID> ids) {
        return ids.stream().map(UUID::toString).sorted().collect(Collectors.joining(","));
    }

    static TownyContext.Projection capture(UUID siegeId, long revision, UUID targetId, UUID attackerId,
            List<TownyContext.Claim> claims, TownyContext.Settings settings, Collection<UUID> extraPlayers,
            Function<UUID, RoleEvidenceJournal.Evidence> evidence, TownyContext.Projection previous) {
        BackendScheduler.requireGlobal();
        var api = TownyAPI.getInstance();
        Map<UUID, Town> towns = new LinkedHashMap<>();
        Map<UUID, Nation> nations = new LinkedHashMap<>();
        Map<UUID, Resident> residents = new LinkedHashMap<>();
        addTown(towns, api.getTown(targetId));
        for (var claim : claims) addTown(towns, api.getTown(claim.townId()));
        addNation(nations, api.getNation(attackerId));
        for (var town : List.copyOf(towns.values())) addNation(nations, town.getNationOrNull());
        // One hop of mutual allies is sufficient for original SiegeSide affiliation; never walk all nations.
        for (var nation : List.copyOf(nations.values()))
            for (var ally : nation.getAllies()) if (nation.hasMutualAlly(ally)) addNation(nations, ally);
        nations.values().forEach(nation -> nation.getTowns().forEach(town -> addTown(towns, town)));
        towns.values().forEach(town -> town.getResidents().forEach(resident -> residents.put(resident.getUUID(), resident)));
        Set<UUID> referenced = new LinkedHashSet<>(extraPlayers);
        for (var claim : claims) { if (claim.ownerId() != null) referenced.add(claim.ownerId()); referenced.addAll(claim.trusted()); }
        for (var town : towns.values()) referenced.addAll(ids(town.getTrustedResidents()));
        for (var id : referenced) {
            Resident resident = api.getResident(id);
            if (resident != null) { residents.put(id, resident); addTown(towns, resident.getTownOrNull()); }
        }
        towns.values().forEach(town -> addNation(nations, town.getNationOrNull()));
        // Owners/trusted players/participants can introduce a home nation after the initial graph pass.
        // Close that known graph once so every scoped town roster has resident records; do not expand allies again.
        nations.values().forEach(nation -> nation.getTowns().forEach(town -> addTown(towns, town)));
        towns.values().forEach(town -> town.getResidents().forEach(resident -> residents.put(resident.getUUID(), resident)));

        Map<UUID, TownyContext.Town> projectedTowns = new LinkedHashMap<>();
        Map<UUID, TownyContext.Nation> projectedNations = new LinkedHashMap<>();
        // Preserve facts for frozen claims whose live owner was deleted; new authorizations still require live entities.
        if (previous != null) {
            Set<UUID> frozenOwners = claims.stream().map(TownyContext.Claim::townId).collect(Collectors.toSet());
            previous.towns().stream().filter(town -> frozenOwners.contains(town.id()) && !towns.containsKey(town.id()))
                    .forEach(town -> projectedTowns.put(town.id(), town));
            Set<UUID> historicNations = projectedTowns.values().stream().map(TownyContext.Town::nationId).filter(Objects::nonNull).collect(Collectors.toSet());
            previous.nations().stream().filter(nation -> historicNations.contains(nation.id()))
                    .forEach(nation -> projectedNations.put(nation.id(), nation));
        }
        towns.values().forEach(town -> projectedTowns.put(town.getUUID(), new TownyContext.Town(town.getUUID(), town.getName(),
                town.hasNation() ? town.getNationOrNull().getUUID() : null, town.hasMayor() ? town.getMayor().getUUID() : null,
                ids(town.getResidents()), ids(town.getTrustedResidents()), peaceful(town), town.isConquered())));
        nations.values().forEach(nation -> projectedNations.put(nation.getUUID(), new TownyContext.Nation(nation.getUUID(), nation.getName(),
                nation.getTowns().stream().map(Town::getUUID).collect(Collectors.toSet()),
                nation.getAllies().stream().filter(nation::hasMutualAlly).map(Nation::getUUID).collect(Collectors.toSet()),
                nation.getEnemies().stream().map(Nation::getUUID).collect(Collectors.toSet()))));
        long now = System.currentTimeMillis();
        var projectedResidents = new ArrayList<>(residents.values().stream().map(resident -> {
            var role = evidence.apply(resident.getUUID());
            boolean current = valid(role, resident, now);
            return new TownyContext.Resident(resident.getUUID(), resident.getName(), resident.hasTown() ? resident.getTownOrNull().getUUID() : null,
                    ids(resident.getFriends()), Set.copyOf(resident.getTownRanks()), Set.copyOf(resident.getNationRanks()),
                    current && role.townGuard(), current && role.nationSoldier(),
                    !flag(resident, "siegewar_bossBarsdisabled"), !flag(resident, "siegewar_bossBarsdisabled"),
                    !flag(resident, "siegewar_beaconsdisabled"), !flag(resident, "siegewar_notificationsdisabled"));
        }).toList());
        for (UUID player : extraPlayers) if (!residents.containsKey(player)) {
            var role = evidence.apply(player);
            if (role != null && role.matches(player, null, null, Set.of(), Set.of(), now))
                projectedResidents.add(new TownyContext.Resident(player, role.playerName(), null, Set.of(), Set.of(), Set.of(),
                        role.townGuard(), role.nationSoldier(), true, true, true, true));
        }
        return new TownyContext.Projection(siegeId, revision, now, claims, List.copyOf(projectedTowns.values()),
                List.copyOf(projectedNations.values()), projectedResidents, settings, messages());
    }

    private static Map<String, String> messages() {
        Map<String, String> result = new LinkedHashMap<>(SiegeMessages.catalog());
        for (String language : SiegeMessages.locales()) {
            Locale locale = Locale.forLanguageTag(language);
            for (String key : SiegeMessages.catalog(language).keySet()) if (Translation.hasTranslation(key, locale)) {
                String translated = Translation.of(key, locale);
                if (!translated.replace('\u00a7', '&').equals(SiegeMessages.catalog(language).get(key).replace('\u00a7', '&')))
                    result.put(language.toLowerCase(Locale.ROOT) + ":" + key, translated);
            }
        }
        Locale defaultLocale = Translation.getDefaultLocale();
        for (String key : SiegeMessages.catalog().keySet())
            if (Translation.hasTranslation(key, defaultLocale)) result.put(key, Translation.of(key, defaultLocale));
        return result;
    }

    static boolean valid(RoleEvidenceJournal.Evidence evidence, Resident resident, long now) {
        if (evidence == null || resident == null) return false;
        Town town = resident.getTownOrNull();
        return evidence.matches(resident.getUUID(), town == null ? null : town.getUUID(),
                town == null || !town.hasNation() ? null : town.getNationOrNull().getUUID(),
                Set.copyOf(resident.getTownRanks()), Set.copyOf(resident.getNationRanks()), now);
    }

    static boolean peaceful(Town town) { return flag(town, "siegewar_peaceSetting"); }
    private static boolean flag(com.palmergames.bukkit.towny.object.TownyObject object, String key) {
        BooleanDataField field = object.getMetadata(key, BooleanDataField.class);
        return field != null && field.getValue();
    }
    private static Set<UUID> ids(Collection<Resident> residents) { return residents.stream().map(Resident::getUUID).collect(Collectors.toSet()); }
    private static void addTown(Map<UUID, Town> towns, Town town) { if (town != null) towns.put(town.getUUID(), town); }
    private static void addNation(Map<UUID, Nation> nations, Nation nation) { if (nation != null) nations.put(nation.getUUID(), nation); }
}
