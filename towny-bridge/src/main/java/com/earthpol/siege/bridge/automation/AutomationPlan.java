package com.earthpol.siege.bridge.automation;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Declaration-time settings travel with the immutable coordinator definition. */
public record AutomationPlan(String region, long durationMillis, long intermissionMillis) {
    private static final String PREFIX = "siegebridge:automation/";

    public AutomationPlan {
        if (region == null || region.isBlank() || durationMillis <= 0 || intermissionMillis < 0)
            throw new IllegalArgumentException("Automatic sessions require a region, positive duration and nonnegative intermission");
    }

    public static Map<String, String> freeze(Map<String, String> customData, String region,
                                             long durationMillis, long intermissionMillis) {
        AutomationPlan plan = new AutomationPlan(region, durationMillis, intermissionMillis);
        Map<String, String> frozen = new LinkedHashMap<>(customData);
        frozen.put(PREFIX + "version", "1");
        frozen.put(PREFIX + "region", plan.region());
        frozen.put(PREFIX + "duration-millis", Long.toString(plan.durationMillis()));
        frozen.put(PREFIX + "intermission-millis", Long.toString(plan.intermissionMillis()));
        return Map.copyOf(frozen);
    }

    public static Optional<AutomationPlan> read(Map<String, String> customData) {
        String version = customData.get(PREFIX + "version");
        if (version == null) return Optional.empty();
        if (!"1".equals(version)) throw new IllegalArgumentException("Unsupported automatic session plan version");
        return Optional.of(new AutomationPlan(customData.get(PREFIX + "region"),
                Long.parseLong(customData.get(PREFIX + "duration-millis")),
                Long.parseLong(customData.get(PREFIX + "intermission-millis"))));
    }
}
