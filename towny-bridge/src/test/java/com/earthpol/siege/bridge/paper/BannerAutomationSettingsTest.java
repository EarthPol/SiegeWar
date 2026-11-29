package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class BannerAutomationSettingsTest {
    @Test void defaultsAndConfiguredScheduleUseMinutesAndValidateOverflow() throws Exception {
        var yaml = new YamlConfiguration();
        var defaults = AutomationSettings.from(yaml);
        assertEquals(12, defaults.sessions()); assertEquals(45 * 60_000L, defaults.durationMillis());
        assertEquals(90 * 60_000L, defaults.intermissionMillis()); assertEquals(200, defaults.invitationRadius());
        yaml.loadFromString("automation:\n  enabled: true\n  region: canvas-dev\n  sessions:\n    count: 8\n    duration-minutes: 30\n    intermission-minutes: 15\n");
        var configured = AutomationSettings.from(yaml);
        assertTrue(configured.enabled()); assertEquals(8, configured.sessions()); assertEquals(30 * 60_000L, configured.durationMillis());
        assertEquals(15 * 60_000L, configured.intermissionMillis());
        assertThrows(IllegalArgumentException.class, () -> new AutomationSettings(true, "canvas-dev", 0, 1, 1, 200, 1000));
        assertThrows(IllegalArgumentException.class, () -> new AutomationSettings(true, "canvas-dev", 1, 1, 1, Double.NaN, 1000));
        assertThrows(ArithmeticException.class, () -> new AutomationSettings(true, "canvas-dev", 12, Long.MAX_VALUE, 1, 200, 1000));
    }
    @Test void proximityUsesOnlySameWorldAndHorizontalBannerDistance() {
        UUID id = UUID.randomUUID(), world = UUID.randomUUID();
        var bounds = new Protocol.Bounds(world, -1024, -64, -1024, 2048, 384, 2048);
        var rules = new SiegeEngine.Rules(1000, 1000, 1, 1, 1, 1, false, 0, SiegeEngine.Aggregation.NET, 12);
        var definition = new Protocol.Definition(id, id, id, null, "Town", "Nation", "siegewar:conquest",
                new Protocol.Snapshot(id, "0".repeat(64), 1, bounds, List.of(), 0), 0, 65, 0, 16, -.5, 2048,
                rules, 0, 0, false, "test:politics", Map.of());
        assertTrue(NearbySiegeInvitations.near(world, 200.5, .5, definition, 200));
        assertFalse(NearbySiegeInvitations.near(world, 200.51, .5, definition, 200));
        assertFalse(NearbySiegeInvitations.near(world, 150.5, 150.5, definition, 200));
        assertFalse(NearbySiegeInvitations.near(UUID.randomUUID(), .5, .5, definition, 200));
    }
}
