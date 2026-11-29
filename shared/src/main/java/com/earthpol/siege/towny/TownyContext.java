package com.earthpol.siege.towny;

import com.earthpol.siege.control.Protocol;
import com.google.gson.annotations.JsonAdapter;

import java.util.Collections;
import java.util.AbstractSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Siege-scoped Towny facts. The main server remains the sole political authority. */
public final class TownyContext {
    private TownyContext() { }

    public enum Relation { RESIDENT, NATION, ALLY, OUTSIDER }
    public enum Action { BUILD, DESTROY, SWITCH, ITEM_USE }

    public record Permissions(Set<Relation> build, Set<Relation> destroy,
                              Set<Relation> switchUse, Set<Relation> itemUse) {
        public Permissions {
            build = ordered(build); destroy = ordered(destroy);
            switchUse = ordered(switchUse); itemUse = ordered(itemUse);
        }
    }

    public record Claim(UUID townId, UUID ownerId, int minX, int minZ, int size,
                        String plotType, Permissions permissions, Set<UUID> trusted,
                        boolean peaceful, boolean pvp, boolean fire, boolean explosions,
                        Map<UUID, Map<Action, Boolean>> overrides, Set<String> allowedBlocks,
                        Set<String> switchMaterials, Set<String> itemUseMaterials) {
        public Claim {
            Objects.requireNonNull(townId); Objects.requireNonNull(permissions);
            plotType = TownyContext.name(plotType); trusted = ordered(trusted);
            if (size <= 0) throw new IllegalArgumentException("Invalid Towny claim size");
            Math.addExact(minX, size); Math.addExact(minZ, size);
            var copied = new TreeMap<UUID, Map<Action, Boolean>>();
            Objects.requireNonNull(overrides).forEach((resident, actions) -> copied.put(Objects.requireNonNull(resident),
                    Collections.unmodifiableMap(new TreeMap<>(Map.copyOf(actions)))));
            overrides = Collections.unmodifiableMap(copied); allowedBlocks = ordered(allowedBlocks);
            switchMaterials = ordered(switchMaterials); itemUseMaterials = ordered(itemUseMaterials);
        }
        public Claim(UUID townId, UUID ownerId, int minX, int minZ, int size, String plotType,
                     Permissions permissions, Set<UUID> trusted, boolean peaceful, boolean pvp,
                     boolean fire, boolean explosions, Map<UUID, Map<Action, Boolean>> overrides,
                     Set<String> allowedBlocks) {
            this(townId, ownerId, minX, minZ, size, plotType, permissions, trusted, peaceful, pvp,
                    fire, explosions, overrides, allowedBlocks, Set.of(), Set.of());
        }
        public Claim(UUID townId, UUID ownerId, int minX, int minZ, int size, String plotType,
                     Permissions permissions, Set<UUID> trusted, boolean peaceful, boolean pvp,
                     boolean fire, boolean explosions) {
            this(townId, ownerId, minX, minZ, size, plotType, permissions, trusted, peaceful, pvp,
                    fire, explosions, Map.of(), Set.of());
        }
        public boolean contains(double x, double z) {
            return x >= minX && x < (long) minX + size && z >= minZ && z < (long) minZ + size;
        }
    }

    public record Town(UUID id, String name, UUID nationId, UUID mayorId, Set<UUID> residentIds,
                       Set<UUID> trusted, boolean peaceful, boolean occupied) {
        public Town {
            Objects.requireNonNull(id); name = TownyContext.name(name);
            residentIds = ordered(residentIds); trusted = ordered(trusted);
        }
    }

    public record Nation(UUID id, String name, Set<UUID> townIds, Set<UUID> allies, Set<UUID> enemies) {
        public Nation {
            Objects.requireNonNull(id); name = TownyContext.name(name);
            townIds = ordered(townIds); allies = ordered(allies); enemies = ordered(enemies);
            if (allies.contains(id) || enemies.contains(id))
                throw new IllegalArgumentException("Nation cannot be its own diplomatic relation");
        }
    }

    public record Resident(UUID id, String name, UUID townId, Set<UUID> friends,
                           Set<String> townRanks, Set<String> nationRanks,
                           boolean townGuard, boolean nationSoldier,
                           boolean bossBars, boolean hud, boolean beacons, boolean notifications) {
        public Resident {
            Objects.requireNonNull(id); name = TownyContext.name(name); friends = ordered(friends);
            townRanks = ordered(townRanks); nationRanks = ordered(nationRanks);
        }
        public Resident(UUID id, String name, UUID townId, Set<UUID> friends,
                        Set<String> townRanks, Set<String> nationRanks, boolean townGuard,
                        boolean nationSoldier, boolean bossBars, boolean hud, boolean beacons) {
            this(id, name, townId, friends, townRanks, nationRanks, townGuard, nationSoldier,
                    bossBars, hud, beacons, true);
        }
    }

    public record Settings(boolean wildernessBuild, boolean wildernessDestroy,
                           boolean wildernessSwitch, boolean wildernessItemUse,
                           boolean wildernessPvp, boolean wildernessFire,
                           boolean wildernessExplosions, boolean friendlyFire, boolean siegePvp,
                           boolean trustedOnOwnedLand, boolean nationPermissions,
                           Set<String> switchMaterials, Set<String> itemUseMaterials) {
        public Settings {
            switchMaterials = ordered(switchMaterials); itemUseMaterials = ordered(itemUseMaterials);
        }
        public Settings(boolean wildernessBuild, boolean wildernessDestroy, boolean wildernessSwitch,
                        boolean wildernessItemUse, boolean wildernessPvp, boolean wildernessFire,
                        boolean wildernessExplosions, boolean friendlyFire, boolean siegePvp,
                        boolean trustedOnOwnedLand, boolean nationPermissions) {
            this(wildernessBuild, wildernessDestroy, wildernessSwitch, wildernessItemUse, wildernessPvp,
                    wildernessFire, wildernessExplosions, friendlyFire, siegePvp, trustedOnOwnedLand,
                    nationPermissions, Set.of(), Set.of());
        }
        public Settings(boolean wildernessBuild, boolean wildernessDestroy, boolean wildernessSwitch,
                        boolean wildernessItemUse, boolean wildernessPvp, boolean wildernessFire,
                        boolean wildernessExplosions, boolean friendlyFire, boolean siegePvp) {
            this(wildernessBuild, wildernessDestroy, wildernessSwitch, wildernessItemUse, wildernessPvp,
                    wildernessFire, wildernessExplosions, friendlyFire, siegePvp, true, true);
        }
    }

    @JsonAdapter(TownyProjectionAdapter.class)
    public record Projection(UUID siegeId, long revision, long capturedAtMillis, List<Claim> claims,
                             List<Town> towns, List<Nation> nations, List<Resident> residents,
                             Settings settings, Map<String, String> messages) {
        public Projection {
            Objects.requireNonNull(siegeId); Objects.requireNonNull(settings);
            if (revision <= 0 || capturedAtMillis < 0)
                throw new IllegalArgumentException("Invalid Towny context revision or capture time");
            claims = List.copyOf(claims).stream().sorted(Comparator.comparingInt(Claim::minX)
                    .thenComparingInt(Claim::minZ).thenComparing(Claim::townId)).toList();
            towns = List.copyOf(towns).stream().sorted(Comparator.comparing(Town::id)).toList();
            nations = List.copyOf(nations).stream().sorted(Comparator.comparing(Nation::id)).toList();
            residents = List.copyOf(residents).stream().sorted(Comparator.comparing(Resident::id)).toList();
            messages = Collections.unmodifiableMap(new TreeMap<>(Map.copyOf(messages)));
            unique(towns.stream().map(Town::id).toList(), "town");
            unique(nations.stream().map(Nation::id).toList(), "nation");
            unique(residents.stream().map(Resident::id).toList(), "resident");
            unique(claims.stream().map(claim -> claim.minX() + ":" + claim.minZ()).toList(), "claim");
            Set<UUID> townIds = new HashSet<>(towns.stream().map(Town::id).toList());
            Set<UUID> nationIds = new HashSet<>(nations.stream().map(Nation::id).toList());
            if (claims.stream().anyMatch(claim -> !townIds.contains(claim.townId()))
                    || towns.stream().anyMatch(town -> town.nationId() != null && !nationIds.contains(town.nationId()))
                    || residents.stream().anyMatch(resident -> resident.townId() != null && !townIds.contains(resident.townId())))
                throw new IllegalArgumentException("Towny context references unavailable town or nation facts");
        }

        /** Identity/land permissions remain the original declaration even as affiliations refresh. */
        public boolean sameProtection(Projection other) {
            return other != null && siegeId.equals(other.siegeId) && settings.equals(other.settings)
                    && claims.equals(other.claims);
        }

        /** Stable external identity; internal comparisons use the typed immutable facts directly. */
        public String protectionFingerprint() {
            return Protocol.fingerprint(new Protection(siegeId, claims, settings));
        }
    }

    private record Protection(UUID siegeId, List<Claim> claims, Settings settings) { }

    private static String name(String name) {
        if (name == null || name.isBlank() || name.length() > 256)
            throw new IllegalArgumentException("Towny context name required");
        return name;
    }

    private static <T extends Comparable<? super T>> Set<T> ordered(Set<T> values) {
        if (values instanceof OrderedSet<?>) return values;
        return new OrderedSet<>(new LinkedHashSet<>(Set.copyOf(values).stream().sorted().toList()));
    }

    /** Recognizable immutable sets let reconstructed claims share their profile without sorting it again. */
    private static final class OrderedSet<T> extends AbstractSet<T> {
        private final Set<T> values;
        private final int hash;
        OrderedSet(Set<T> values) { this.values = Collections.unmodifiableSet(values); this.hash = values.hashCode(); }
        @Override public Iterator<T> iterator() { return values.iterator(); }
        @Override public int size() { return values.size(); }
        @Override public boolean contains(Object value) { return values.contains(value); }
        @Override public int hashCode() { return hash; }
        @Override public void clear() { throw new UnsupportedOperationException(); }
    }

    private static void unique(List<?> identities, String type) {
        if (new HashSet<>(identities).size() != identities.size())
            throw new IllegalArgumentException("Duplicate Towny " + type + " identity");
    }
}
