package com.earthpol.siege.bridge.automation;

import com.earthpol.siege.bridge.persistence.CommandOutbox;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AutomationDriverTest {
    @TempDir Path temporary;
    private static final long MINUTE = 60_000;

    @Test void capturedSettingsRoundTripWithoutReplacingOtherCustomData() {
        var data = AutomationPlan.freeze(Map.of("custom:purpose", "conquest"), "canvas-dev", 45 * MINUTE, 90 * MINUTE);
        assertEquals("conquest", data.get("custom:purpose"));
        assertEquals(new AutomationPlan("canvas-dev", 45 * MINUTE, 90 * MINUTE), AutomationPlan.read(data).orElseThrow());
        assertTrue(AutomationPlan.read(Map.of()).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> AutomationPlan.freeze(Map.of(), "", 45 * MINUTE, 90 * MINUTE));
        assertThrows(IllegalArgumentException.class, () -> new AutomationPlan("canvas-dev", 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new AutomationPlan("canvas-dev", 1, -1));
    }

    @Test void regionIsPublishedOnceAndRejectedProvisioningDoesNotLoop() throws Exception {
        var definition = definition(true);
        AtomicInteger authorizations = new AtomicInteger();
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"));
             var driver = driver(outbox, (view, plan) -> {
                 authorizations.incrementAndGet();
                 return CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of()));
             })) {
            var declared = view(definition, Protocol.Lifecycle.DECLARED, null);
            driver.advance(List.of(declared), 1_000);
            var region = outbox.all().getFirst();
            assertEquals("REGION", region.request().type());
            assertEquals("canvas-dev", Protocol.body(region.request(), Protocol.RegionChoice.class).regionId());
            outbox.delivered(region.request().commandId(), Protocol.Response.error("BUSY", "Worker unavailable", 1));
            driver.advance(List.of(declared, view(definition, Protocol.Lifecycle.PROVISIONING_FAILED, null)), 2_000);
            assertEquals(1, outbox.all().size());
            assertEquals(0, authorizations.get());
        }
    }

    @Test void runsTwelveWholeWindowsWithNinetyMinuteGapsAndStopsAtTerminalResult() throws Exception {
        var definition = definition(true);
        var engine = new SiegeEngine(new SiegeEngine.Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()));
        AtomicInteger refreshedRosters = new AtomicInteger();
        List<String> warnings = new ArrayList<>();
        long firstStart = 1_000, lastEnd = firstStart;
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"));
             var driver = new AutomationDriver(temporary.resolve("automation"), outbox, (view, plan) -> {
                 refreshedRosters.incrementAndGet();
                 return CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of()));
             }, warnings::add)) {
            for (int ordinal = 1; ordinal <= 12; ordinal++) {
                driver.advance(List.of(view(definition, Protocol.Lifecycle.READY, engine)), lastEnd);
                var entry = outbox.get(AutomationDriver.commandId(definition.siegeId(), "battle:" + ordinal));
                assertNotNull(entry);
                var authorization = Protocol.body(entry.request(), Protocol.BattleAuthorization.class);
                var plan = authorization.plan();
                assertEquals(ordinal == 1 ? firstStart : lastEnd + 90 * MINUTE, plan.startsAtMillis());
                assertEquals(45 * MINUTE, plan.endsAtMillis() - plan.startsAtMillis());
                assertEquals(AutomationDriver.commandId(definition.siegeId(), "window:" + ordinal), plan.battleId());
                outbox.delivered(entry.request().commandId(), Protocol.Response.ok(ordinal, null));
                engine.authorize(plan, authorization.grants());
                driver.advance(List.of(view(definition, Protocol.Lifecycle.READY, engine)), lastEnd);
                assertEquals(ordinal, outbox.all().size(), "An already authorized future window must not spawn another");
                engine.tick(plan.startsAtMillis(), List.of());
                assertEquals(SiegeEngine.Phase.BATTLE, engine.phase());
                engine.tick(plan.endsAtMillis(), List.of());
                lastEnd = plan.endsAtMillis();
            }
            assertEquals(25 * 60 * MINUTE + 30 * MINUTE, lastEnd - firstStart);
            assertEquals(12, refreshedRosters.get());
            assertEquals(12, engine.snapshot().battlesCompleted());
            assertEquals(SiegeEngine.Phase.RETURN_ONLY, engine.phase());
            assertEquals(SiegeEngine.Side.DEFENDERS, engine.snapshot().results().getLast().winner(), "Tie retains native defender victory semantics");
            driver.advance(List.of(view(definition, Protocol.Lifecycle.ACTIVE, engine)), lastEnd + MINUTE);
            assertEquals(12, outbox.all().size());
            assertTrue(warnings.isEmpty());
        }
    }

    @Test void interruptedPreparationRetainsOriginalWindowAndPublishedCommandSurvivesRestart() throws Exception {
        var definition = definition(true);
        var engine = new SiegeEngine(new SiegeEngine.Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()));
        var ready = view(definition, Protocol.Lifecycle.READY, engine);
        CompletableFuture<Protocol.BattleAuthorization> interrupted = new CompletableFuture<>();
        List<SiegeEngine.BattlePlan> observed = new ArrayList<>();
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"))) {
            try (var driver = driver(outbox, (view, plan) -> { observed.add(plan); return interrupted; })) {
                driver.advance(List.of(ready), 1_000);
                driver.advance(List.of(ready), 2_000);
                assertEquals(1, observed.size(), "One factory call may be in flight per siege");
            }
            try (var driver = driver(outbox, (view, plan) -> {
                observed.add(plan);
                return CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of()));
            })) {
                driver.advance(List.of(ready), 30_000);
                assertEquals(observed.getFirst(), observed.getLast());
                assertEquals(1_000, observed.getLast().startsAtMillis());
            }
        }
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"));
             var driver = driver(outbox, (view, plan) -> fail("Published command must reuse its exact payload after restart"))) {
            driver.advance(List.of(ready), 60_000);
            assertEquals(1, outbox.all().size());
            assertEquals(observed.getFirst(), Protocol.body(outbox.all().getFirst().request(), Protocol.BattleAuthorization.class).plan());
        }
    }

    @Test void failedRosterPreparationPausesDurablyInsteadOfRepeatingOnEveryPoll() throws Exception {
        var definition = definition(true);
        var engine = new SiegeEngine(new SiegeEngine.Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()));
        var ready = view(definition, Protocol.Lifecycle.READY, engine);
        List<String> warnings = new ArrayList<>();
        AtomicInteger calls = new AtomicInteger();
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"))) {
            try (var driver = new AutomationDriver(temporary.resolve("automation"), outbox, (view, plan) -> {
                calls.incrementAndGet();
                return CompletableFuture.failedFuture(new IllegalStateException("Towny roster unavailable"));
            }, warnings::add)) {
                driver.advance(List.of(ready), 1_000);
                driver.advance(List.of(ready), 2_000);
            }
            try (var driver = driver(outbox, (view, plan) -> fail("Failed preparation needs manual recovery"))) {
                driver.advance(List.of(ready), 3_000);
            }
            assertEquals(1, calls.get());
            assertEquals(1, warnings.size());
            assertTrue(outbox.all().isEmpty());
        }
    }

    @Test void expiredAuthorizedWindowRetriesTheSameOrdinalOnceAfterWorkerProofAndRestart() throws Exception {
        var definition = definition(true);
        var engine = new SiegeEngine(new SiegeEngine.Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()));
        UUID originalCommand = AutomationDriver.commandId(definition.siegeId(), "battle:1");
        UUID retryCommand = AutomationDriver.commandId(definition.siegeId(), "battle:1:1");
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"))) {
            long restartedAt;
            try (var driver = driver(outbox, (view, plan) -> CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of())))) {
                driver.advance(List.of(view(definition, Protocol.Lifecycle.READY, engine)), 1_000);
                var plan = Protocol.body(outbox.get(originalCommand).request(), Protocol.BattleAuthorization.class).plan();
                outbox.delivered(originalCommand, Protocol.Response.ok(2, null));
                engine.authorize(plan, List.of());
                restartedAt = plan.endsAtMillis() + 60_000;
                driver.advance(List.of(view(definition, Protocol.Lifecycle.READY, engine)), restartedAt);
                assertNull(outbox.get(retryCommand), "The worker must prove that its accepted window never started");
                engine.tick(restartedAt, List.of());
            }
            try (var driver = driver(outbox, (view, plan) -> CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of())))) {
                driver.advance(List.of(view(definition, Protocol.Lifecycle.READY, engine)), restartedAt);
                var plan = Protocol.body(outbox.get(retryCommand).request(), Protocol.BattleAuthorization.class).plan();
                assertNotEquals(engine.snapshot().battle().battleId(), plan.battleId());
                assertEquals(restartedAt, plan.startsAtMillis());
                assertEquals(45 * MINUTE, plan.endsAtMillis() - plan.startsAtMillis());
                assertEquals(0, engine.snapshot().battlesCompleted());
            }
            try (var driver = driver(outbox, (view, plan) -> fail("Reuse the already published retry after restart"))) {
                driver.advance(List.of(view(definition, Protocol.Lifecycle.READY, engine)), restartedAt + 1);
                assertEquals(2, outbox.all().size());
                assertNull(outbox.get(AutomationDriver.commandId(definition.siegeId(), "battle:2")));
            }
        }
    }

    @Test void aNeverPublishedWindowAfterAnOutageUsesAFullFutureRound() throws Exception {
        var definition = definition(true);
        var engine = new SiegeEngine(new SiegeEngine.Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()));
        var first = new SiegeEngine.BattlePlan(UUID.randomUUID(), 100, 200);
        engine.authorize(first, List.of());
        engine.tick(first.startsAtMillis(), List.of());
        engine.tick(first.endsAtMillis(), List.of());
        long starts = first.endsAtMillis() + 140 * MINUTE;
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"));
             var driver = driver(outbox, (view, plan) -> CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of())))) {
            driver.advance(List.of(view(definition, Protocol.Lifecycle.ACTIVE, engine)), starts);
            var next = Protocol.body(outbox.get(AutomationDriver.commandId(definition.siegeId(), "battle:2")).request(),
                    Protocol.BattleAuthorization.class).plan();
            assertEquals(starts, next.startsAtMillis());
            assertEquals(45 * MINUTE, next.endsAtMillis() - next.startsAtMillis());
        }
    }

    @Test void manualDeclarationsStayManualAndRecoveryStateCannotSchedule() throws Exception {
        var manual = definition(false);
        var automatic = definition(true);
        var engine = new SiegeEngine(new SiegeEngine.Spec(automatic.siegeId(), automatic.snapshot().snapshotId(), automatic.rules()));
        try (var outbox = new CommandOutbox(temporary.resolve("outbox"));
             var driver = driver(outbox, (view, plan) -> fail("Ineligible siege must not authorize"))) {
            driver.advance(List.of(view(manual, Protocol.Lifecycle.DECLARED, null),
                    view(automatic, Protocol.Lifecycle.RECOVERY_REQUIRED, engine)), 1_000);
            assertTrue(outbox.all().isEmpty());
        }
    }

    private AutomationDriver driver(CommandOutbox outbox, AutomationDriver.AuthorizationFactory factory) throws Exception {
        return new AutomationDriver(temporary.resolve("automation"), outbox, factory, message -> {});
    }

    private static Protocol.SiegeView view(Protocol.Definition definition, Protocol.Lifecycle lifecycle, SiegeEngine engine) {
        var state = engine == null ? null : engine.snapshot();
        return new Protocol.SiegeView(definition, "canvas-dev", "canvas-dev", 1, lifecycle, 1,
                state, state == null ? List.of() : state.results(), null, "");
    }

    private static Protocol.Definition definition(boolean automatic) {
        UUID siege = UUID.randomUUID();
        var rules = new SiegeEngine.Rules(1_000, 1_000, 1, 1, 1, 1, false, 1, SiegeEngine.Aggregation.NET, 12);
        var bounds = new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 32, 64, 32);
        var snapshot = new Protocol.Snapshot(UUID.randomUUID(), "a".repeat(64), 1, bounds, List.of(), 1);
        return new Protocol.Definition(siege, UUID.randomUUID(), UUID.randomUUID(), null, "Target", "Attacker",
                "siegewar:conquest", snapshot, 16, 32, 16, 2, -.5, 32, rules, 0, MINUTE, false,
                "siegebridge:outcome-only", automatic ? AutomationPlan.freeze(Map.of(), "canvas-dev", 45 * MINUTE, 90 * MINUTE) : Map.of());
    }
}
