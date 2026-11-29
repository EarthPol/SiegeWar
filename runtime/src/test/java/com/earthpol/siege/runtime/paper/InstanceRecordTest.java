package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.NativeBattleRules;
import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class InstanceRecordTest {
    @TempDir Path temporary;

    private SiegeEngine engine() {
        return new SiegeEngine(new SiegeEngine.Spec(UUID.randomUUID(), UUID.randomUUID(),
                new SiegeEngine.Rules(1000, 1000, 10, 10, 7, 5, true, 2, SiegeEngine.Aggregation.NET, 1)));
    }
    private InstanceRecord record(SiegeEngine engine, InstanceRecord.Provisioning status, UUID outcome, long epoch, String receipt) {
        return new InstanceRecord(engine.snapshot().spec().siegeId(), "structure:snapshot", "snapshot-hash",
                "siege_" + engine.snapshot().spec().siegeId(), 0, 64, 0, 16, -.5, 512, status,
                engine.snapshot(), outcome, epoch, receipt);
    }

    @Test void deletionCannotBeRecordedForPlayableWorldOrWithoutStorageReceipt() {
        SiegeEngine engine = engine();
        assertThrows(IllegalArgumentException.class, () -> record(engine, InstanceRecord.Provisioning.DELETION_PENDING,
                UUID.randomUUID(), 1, null));
        engine.authorize(new SiegeEngine.BattlePlan(UUID.randomUUID(), 1000, 2000), List.of());
        engine.tick(1000, List.of()); engine.tick(2000, List.of());
        assertThrows(IllegalArgumentException.class, () -> record(engine, InstanceRecord.Provisioning.DELETED,
                UUID.randomUUID(), 1, null));
    }

    @Test void deletedTombstoneRetainsOutcomeEpochAndReceiptAcrossRestart() throws Exception {
        SiegeEngine engine = engine();
        engine.authorize(new SiegeEngine.BattlePlan(UUID.randomUUID(), 1000, 2000), List.of());
        engine.tick(1000, List.of()); engine.tick(2000, List.of());
        UUID id = engine.snapshot().spec().siegeId();
        UUID outcome = Protocol.outcomeId(id, engine.snapshot().results().getLast().resultId());
        InstanceRecord tombstone = record(engine, InstanceRecord.Provisioning.DELETED, outcome, 3, "verified-retirement");
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) { store.save(id, tombstone); }
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) {
            assertEquals(tombstone, store.load(id).orElseThrow());
        }
    }
    @Test void cancelledUndeployedInstancePersistsWithoutInventingABattleResult() throws Exception {
        SiegeEngine engine = engine();
        assertThrows(IllegalArgumentException.class, () -> record(engine, InstanceRecord.Provisioning.CANCELLED, null, 0, null));
        UUID cancellation = UUID.randomUUID(); engine.cancel(cancellation);
        InstanceRecord cancelled = record(engine, InstanceRecord.Provisioning.CANCELLED, null, 0, null);
        UUID id = cancelled.instanceId();
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) { store.save(id, cancelled); }
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) {
            InstanceRecord loaded = store.load(id).orElseThrow();
            assertEquals(cancelled, loaded); assertEquals(cancellation, loaded.state().cancellationId());
            assertTrue(loaded.state().results().isEmpty());
        }
        UUID outcome = Protocol.cancellationOutcomeId(id, cancellation);
        assertDoesNotThrow(() -> record(engine, InstanceRecord.Provisioning.DELETED, outcome, 1, "verified-retirement"));
    }

    @Test void frozenNativeScoringSurvivesAWorkerRestart() throws Exception {
        var rules = new NativeBattleRules(200, true, true, 10, 5000, -35);
        var core = new SiegeEngine(engine().snapshot().spec(), rules);
        UUID id = core.snapshot().spec().siegeId();
        var checkpoint = new InstanceRecord(id, "structure:snapshot", "snapshot-hash", "siege_" + id,
                0, 64, 0, 16, -.5, 512, InstanceRecord.Provisioning.READY, core.snapshot(), null, 0, null, rules);
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) { store.save(id, checkpoint); }
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) {
            InstanceRecord loaded = store.load(id).orElseThrow();
            assertEquals(rules, loaded.nativeBattleRules());
            assertEquals(core.snapshot(), SiegeEngine.restore(loaded.state(), loaded.nativeBattleRules()).snapshot());
        }
    }

    @Test void frozenCombatPolicySurvivesStorageAndLeavesOlderDeclarationsReadable() throws Exception {
        var combat = new NativeCombatRules(true, 5, true, 500, false, true, false, Set.of("TNT", "TNT_MINECART"),
                true, 16, -2, 16, 10, new NativeCombatRules.TownyInventory(false, true, true, true, false));
        var metadata = combat.freeze(Map.of("addon:other", "value"));
        assertEquals(combat, NativeCombatRules.read(metadata).orElseThrow());
        assertEquals("value", metadata.get("addon:other"));
        assertTrue(NativeCombatRules.read(Map.of()).isEmpty());
        var rules = new NativeBattleRules(200, true, true, 10, -1, 0);
        var core = new SiegeEngine(engine().snapshot().spec(), rules);
        UUID id = core.snapshot().spec().siegeId();
        var checkpoint = new InstanceRecord(id, "structure:snapshot", "snapshot-hash", "siege_" + id, 0, 64, 0,
                16, -.5, 512, InstanceRecord.Provisioning.READY, core.snapshot(), null, 0, null, rules, null, combat);
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) { store.save(id, checkpoint); }
        try (var store = new AtomicJsonStore<>(temporary, InstanceRecord.class)) {
            assertEquals(combat, store.load(id).orElseThrow().nativeCombatRules());
        }
    }

    @Test void cleanupMatchesTheCoordinatorTicketForCustomVictoryWithoutABattleResult() {
        var custom = engine();
        var decision = new Protocol.VictoryDecision(UUID.randomUUID(), Protocol.VictoryReason.CUSTOM,
                SiegeEngine.Side.ATTACKERS, "test:custom", "Custom victory", Protocol.Actor.system("towny"), 1000);
        custom.decideVictory(decision.winner(), true);
        UUID siegeId = custom.snapshot().spec().siegeId();
        var ticket = new Protocol.CleanupTicket(Protocol.outcomeId(siegeId,
                decision.earlyResult(siegeId, custom.snapshot()).resultId()), 1);
        assertTrue(custom.snapshot().results().isEmpty());
        assertEquals(ticket.outcomeId(), InstanceManager.cleanupOutcome(custom.snapshot(), decision));

        var cancelled = engine();
        UUID cancellation = UUID.randomUUID();
        cancelled.cancel(cancellation);
        assertEquals(Protocol.cancellationOutcomeId(cancelled.snapshot().spec().siegeId(), cancellation),
                InstanceManager.cleanupOutcome(cancelled.snapshot(), null));

        var scheduled = engine();
        var surrender = new Protocol.VictoryDecision(UUID.randomUUID(), Protocol.VictoryReason.DEFENDER_SURRENDER,
                SiegeEngine.Side.ATTACKERS, null, null, Protocol.Actor.system("towny"), 1000);
        scheduled.decideVictory(surrender.winner(), false);
        scheduled.authorize(new SiegeEngine.BattlePlan(UUID.randomUUID(), 1000, 2000), List.of());
        scheduled.tick(1000, List.of());
        scheduled.tick(2000, List.of());
        var state = scheduled.snapshot();
        assertEquals(Protocol.outcomeId(state.spec().siegeId(), state.results().getLast().resultId()),
                InstanceManager.cleanupOutcome(state, surrender));
    }
}
