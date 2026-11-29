package com.earthpol.siege.runtime.core;

import com.earthpol.siege.control.Protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Native combat settings captured once with a new siege declaration. */
public record NativeCombatRules(boolean keepInventory, double gearDegradePercent,
                                boolean defendersDropWhenLosing, int defenderDropThreshold,
                                boolean stopAllPvpProtection, boolean stopPlotPvpProtection,
                                boolean stopFriendlyFireProtection, Set<String> forbiddenWildernessExplosionEntityTypes,
                                boolean wildernessTrapMitigation, int wildernessTrapRadius,
                                int wildernessTrapMinHeight, int wildernessTrapMaxHeight,
                                int besiegedTownTrapRadius, TownyInventory townyInventory) {
    private static final String KEY = "siegebridge:native-combat/v1";

    public record TownyInventory(boolean towns, boolean ownTown, boolean alliedTowns, boolean arenas,
                                 boolean vanillaKeepInventory) {}

    public NativeCombatRules {
        if (!Double.isFinite(gearDegradePercent) || gearDegradePercent < 0)
            throw new IllegalArgumentException("Invalid siege gear degradation percentage");
        forbiddenWildernessExplosionEntityTypes = Collections.unmodifiableSet(new TreeSet<>(forbiddenWildernessExplosionEntityTypes));
        Objects.requireNonNull(townyInventory, "Towny inventory rules");
    }

    public Map<String, String> freeze(Map<String, String> metadata) {
        var frozen = new LinkedHashMap<>(metadata);
        frozen.put(KEY, Protocol.JSON.toJson(this));
        return Map.copyOf(frozen);
    }

    public static Optional<NativeCombatRules> read(Map<String, String> metadata) {
        String json = metadata.get(KEY);
        return json == null ? Optional.empty()
                : Optional.of(Objects.requireNonNull(Protocol.JSON.fromJson(json, NativeCombatRules.class), "Missing native combat rules"));
    }
}
