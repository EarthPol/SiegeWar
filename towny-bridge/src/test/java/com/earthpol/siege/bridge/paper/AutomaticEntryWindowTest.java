package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.automation.AutomationPlan;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AutomaticEntryWindowTest {
    @Test void manualAndUnavailableSiegesUseNormalEntryValidation() {
        assertFalse(AutomaticEntryWindow.waiting(view(definition(false), Protocol.Lifecycle.READY, null, List.of()), 100));
        for (var lifecycle : List.of(Protocol.Lifecycle.DECLARED, Protocol.Lifecycle.PROVISIONING,
                Protocol.Lifecycle.RECOVERY_REQUIRED, Protocol.Lifecycle.CLOSED))
            assertFalse(AutomaticEntryWindow.waiting(view(definition(true), lifecycle, null, List.of()), 100));
    }

    @Test void automaticEntryWaitsForMissingExpiredOrCompletedAuthorization() {
        var definition = definition(true);
        assertTrue(AutomaticEntryWindow.waiting(view(definition, Protocol.Lifecycle.READY, null, List.of()), 100));
        var engine = engine(definition);
        assertTrue(AutomaticEntryWindow.waiting(view(definition, Protocol.Lifecycle.READY, engine, List.of()), 100));
        var battle = new SiegeEngine.BattlePlan(UUID.randomUUID(), 100, 200);
        engine.authorize(battle, List.of());
        assertTrue(AutomaticEntryWindow.waiting(view(definition, Protocol.Lifecycle.ACTIVE, engine, List.of()), 200));
        var completed = new SiegeEngine.Result(UUID.randomUUID(), definition.siegeId(), battle.battleId(),
                0, 0, 0, 0, 1, false, SiegeEngine.Side.DEFENDERS, 150);
        assertTrue(AutomaticEntryWindow.waiting(view(definition, Protocol.Lifecycle.ACTIVE, engine, List.of(completed)), 150));
    }

    @Test void publishedFutureAndCurrentBattleWindowsAllowEntry() {
        var definition = definition(true);
        var engine = engine(definition);
        engine.authorize(new SiegeEngine.BattlePlan(UUID.randomUUID(), 100, 200), List.of());
        assertFalse(AutomaticEntryWindow.waiting(view(definition, Protocol.Lifecycle.READY, engine, List.of()), 50));
        engine.tick(100, List.of());
        assertEquals(SiegeEngine.Phase.BATTLE, engine.phase());
        assertFalse(AutomaticEntryWindow.waiting(view(definition, Protocol.Lifecycle.ACTIVE, engine, List.of()), 150));
    }

    private static SiegeEngine engine(Protocol.Definition definition) {
        return new SiegeEngine(new SiegeEngine.Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()));
    }

    private static Protocol.SiegeView view(Protocol.Definition definition, Protocol.Lifecycle lifecycle,
                                           SiegeEngine engine, List<SiegeEngine.Result> results) {
        return new Protocol.SiegeView(definition, "canvas-dev", "canvas-dev", 1, lifecycle, 1,
                engine == null ? null : engine.snapshot(), results, null, "");
    }

    private static Protocol.Definition definition(boolean automatic) {
        var rules = new SiegeEngine.Rules(1_000, 1_000, 1, 1, 1, 1, false, 1, SiegeEngine.Aggregation.NET, 12);
        var bounds = new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 32, 64, 32);
        var snapshot = new Protocol.Snapshot(UUID.randomUUID(), "a".repeat(64), 1, bounds, List.of(), 1);
        return new Protocol.Definition(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, "Target", "Attacker",
                "siegewar:conquest", snapshot, 16, 32, 16, 2, -.5, 32, rules, 0, 60_000, false,
                "siegebridge:outcome-only", automatic ? AutomationPlan.freeze(Map.of(), "canvas-dev", 2_700_000, 5_400_000) : Map.of());
    }
}
