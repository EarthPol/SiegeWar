package com.earthpol.siege.bridge.paper;

import org.bukkit.configuration.ConfigurationSection;

/** Settings for new declarations; running sieges keep their captured schedule. */
record AutomationSettings(boolean enabled, String region, int sessions, long durationMillis,
                          long intermissionMillis, double invitationRadius, long invitationCooldownMillis) {
    AutomationSettings {
        if (region == null || region.isBlank() || sessions < 1 || durationMillis <= 0 || intermissionMillis < 0
                || !Double.isFinite(invitationRadius) || invitationRadius <= 0 || invitationCooldownMillis < 1)
            throw new IllegalArgumentException("Invalid automatic siege schedule or invitation settings");
        Math.addExact(Math.multiplyExact((long) sessions, durationMillis), Math.multiplyExact(sessions - 1L, intermissionMillis));
    }
    static AutomationSettings from(ConfigurationSection config) {
        return new AutomationSettings(config.getBoolean("automation.enabled", false), config.getString("automation.region", "canvas-dev"),
                config.getInt("automation.sessions.count", 12), Math.multiplyExact(config.getLong("automation.sessions.duration-minutes", 45), 60_000),
                Math.multiplyExact(config.getLong("automation.sessions.intermission-minutes", 90), 60_000),
                config.getDouble("automation.invitations.radius-blocks", 200),
                Math.multiplyExact(config.getLong("automation.invitations.cooldown-seconds", 60), 1_000));
    }
}
