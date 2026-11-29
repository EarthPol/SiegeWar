package com.earthpol.siege.runtime.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** A native scoring profile frozen in the declaration's custom data. */
public record NativeBattleRules(double deathRadius, boolean restrictCaptureAltitude,
                                boolean counterattackEnabled, double extraDeathPointsPerControllerPercent,
                                int siegeBalanceCap, int initialSiegeBalance) {
    private static final String PREFIX = "siegebridge:native-battle/";

    public NativeBattleRules {
        if (!Double.isFinite(deathRadius) || deathRadius < 0 || !Double.isFinite(extraDeathPointsPerControllerPercent))
            throw new IllegalArgumentException("Invalid native battle rules");
    }

    public Map<String, String> freeze(Map<String, String> metadata) {
        var frozen = new LinkedHashMap<>(metadata);
        frozen.put(PREFIX + "version", "1");
        frozen.put(PREFIX + "death-radius", Double.toString(deathRadius));
        frozen.put(PREFIX + "restrict-capture-altitude", Boolean.toString(restrictCaptureAltitude));
        frozen.put(PREFIX + "counterattack-enabled", Boolean.toString(counterattackEnabled));
        frozen.put(PREFIX + "counterattack-percent", Double.toString(extraDeathPointsPerControllerPercent));
        frozen.put(PREFIX + "balance-cap", Integer.toString(siegeBalanceCap));
        frozen.put(PREFIX + "initial-balance", Integer.toString(initialSiegeBalance));
        return Map.copyOf(frozen);
    }

    public static Optional<NativeBattleRules> read(Map<String, String> metadata) {
        String version = metadata.get(PREFIX + "version");
        if (version == null) return Optional.empty();
        if (!version.equals("1")) throw new IllegalArgumentException("Unsupported native battle rules version: " + version);
        return Optional.of(new NativeBattleRules(Double.parseDouble(required(metadata, "death-radius")),
                flag(metadata, "restrict-capture-altitude"), flag(metadata, "counterattack-enabled"),
                Double.parseDouble(required(metadata, "counterattack-percent")), Integer.parseInt(required(metadata, "balance-cap")),
                Integer.parseInt(required(metadata, "initial-balance"))));
    }

    private static String required(Map<String, String> metadata, String key) {
        String value = metadata.get(PREFIX + key);
        if (value == null) throw new IllegalArgumentException("Missing native battle rule: " + key);
        return value;
    }

    private static boolean flag(Map<String, String> metadata, String key) {
        return switch (required(metadata, key)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid native battle flag: " + key);
        };
    }
}
