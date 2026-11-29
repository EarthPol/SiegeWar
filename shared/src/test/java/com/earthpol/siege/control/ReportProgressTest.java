package com.earthpol.siege.control;

import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import org.junit.jupiter.api.Test;

import java.lang.reflect.RecordComponent;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ReportProgressTest {
    private static final Spec SPEC = new Spec(UUID.randomUUID(), UUID.randomUUID(),
            new Rules(100, 1_000, 1, 1, 1, 1, false, 0, Aggregation.NET, 2));

    @Test void initialReportIsRequiredAndIdleTicksAreSuppressed() {
        SiegeEngine engine = new SiegeEngine(SPEC);
        var initial = report(engine.snapshot());
        assertTrue(ReportProgress.requiresReport(null, initial));
        assertFalse(ReportProgress.requiresReport(initial, initial));
        engine.tick(100, List.of());
        assertFalse(ReportProgress.requiresReport(initial, report(engine.snapshot())));
        engine.tick(200, List.of());
        assertFalse(ReportProgress.requiresReport(initial, report(engine.snapshot())));
    }

    @Test void battleClockSchedulingRemainsSemanticEvenWithoutControllers() {
        SiegeEngine engine = new SiegeEngine(SPEC);
        engine.authorize(new BattlePlan(UUID.randomUUID(), 100, 10_000), List.of());
        engine.tick(100, List.of());
        var active = report(engine.snapshot());
        engine.tick(200, List.of());
        assertFalse(ReportProgress.requiresReport(active, report(engine.snapshot())));
        engine.tick(1_100, List.of());
        assertTrue(ReportProgress.requiresReport(active, report(engine.snapshot())));
    }

    @Test void crossingTheEndOfAnUnstartedWindowIsReportedOnce() {
        SiegeEngine engine = new SiegeEngine(SPEC);
        engine.authorize(new BattlePlan(UUID.randomUUID(), 100, 200), List.of());
        var authorized = report(engine.snapshot());
        engine.tick(200, List.of());
        var missed = report(engine.snapshot());
        assertTrue(missed.state().missedBattle());
        assertTrue(ReportProgress.requiresReport(authorized, missed));
        engine.tick(210, List.of());
        assertFalse(ReportProgress.requiresReport(missed, report(engine.snapshot())));
    }

    @Test void epochStatusErrorAndStatePresenceAlwaysRequireReports() {
        State state = new SiegeEngine(SPEC).snapshot();
        var baseline = report(state);
        assertTrue(ReportProgress.requiresReport(baseline,
                new Protocol.WorkerReport(2, baseline.status(), null, state)));
        assertTrue(ReportProgress.requiresReport(baseline,
                new Protocol.WorkerReport(1, Protocol.RuntimeStatus.RECOVERY_REQUIRED, null, state)));
        assertTrue(ReportProgress.requiresReport(baseline,
                new Protocol.WorkerReport(1, baseline.status(), "recovery required", state)));
        assertTrue(ReportProgress.requiresReport(baseline,
                new Protocol.WorkerReport(1, baseline.status(), null, null)));
        var noState = new Protocol.WorkerReport(1, Protocol.RuntimeStatus.PROVISIONING, null, null);
        assertFalse(ReportProgress.requiresReport(noState, noState));
        assertTrue(ReportProgress.requiresReport(noState, baseline));
    }

    @Test void everyOtherStateFieldRemainsSemantic() throws Exception {
        State baseline = new State(SPEC, Phase.RETURN_ONLY, 5, null, List.of(), List.of(), List.of(),
                Side.NONE, 0, 0, 0, 0, 0, List.of(), Set.of(), 0, 100, null);
        UUID player = UUID.randomUUID();
        UUID battle = UUID.randomUUID();
        Map<String, Object> variants = Map.ofEntries(
                Map.entry("spec", new Spec(SPEC.siegeId(), UUID.randomUUID(), SPEC.rules())),
                Map.entry("phase", Phase.INTERMISSION),
                Map.entry("battle", new BattlePlan(battle, 100, 10_000)),
                Map.entry("grants", List.of(new Grant(UUID.randomUUID(), player, Side.ATTACKERS,
                        Set.of(Scope.ENTER), null, 0, 10_000))),
                Map.entry("captures", List.of(new Capture(player, Side.ATTACKERS, 100, 200))),
                Map.entry("controllers", List.of(new Controller(player, Side.ATTACKERS))),
                Map.entry("controllingSide", Side.ATTACKERS),
                Map.entry("reversals", 1),
                Map.entry("attackerPoints", 1),
                Map.entry("defenderPoints", 1),
                Map.entry("siegeBalance", 1),
                Map.entry("battlesCompleted", 1),
                Map.entry("results", List.of(new Result(UUID.randomUUID(), SPEC.siegeId(), battle,
                        1, 0, 1, 1, 1, false, Side.ATTACKERS, 10_000))),
                Map.entry("deathIds", Set.of(UUID.randomUUID())),
                Map.entry("nextControlAtMillis", 1_000L),
                Map.entry("cancellationId", UUID.randomUUID()));
        RecordComponent[] components = State.class.getRecordComponents();
        var constructor = State.class.getDeclaredConstructor(Arrays.stream(components)
                .map(RecordComponent::getType).toArray(Class<?>[]::new));
        for (int changed = 0; changed < components.length; changed++) {
            String name = components[changed].getName();
            if (name.equals("revision") || name.equals("lastTickMillis")) continue;
            assertTrue(variants.containsKey(name), "New state fields need an explicit semantic fixture: " + name);
            Object[] values = new Object[components.length];
            for (int index = 0; index < components.length; index++)
                values[index] = index == changed ? variants.get(name) : components[index].getAccessor().invoke(baseline);
            assertTrue(ReportProgress.requiresReport(report(baseline), report(constructor.newInstance(values))), name);
        }
    }

    private static Protocol.WorkerReport report(State state) {
        return new Protocol.WorkerReport(1, Protocol.RuntimeStatus.READY, null, state);
    }
}
