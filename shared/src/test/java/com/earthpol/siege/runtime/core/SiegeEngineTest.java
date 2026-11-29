package com.earthpol.siege.runtime.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static com.earthpol.siege.runtime.core.SiegeEngine.*;
import static org.junit.jupiter.api.Assertions.*;

class SiegeEngineTest {
    private static final UUID ATTACKER = UUID.randomUUID();
    private static final UUID ATTACKER_TWO = UUID.randomUUID();
    private static final UUID DEFENDER = UUID.randomUUID();
    private static final UUID BATTLE = UUID.randomUUID();
    private static final BattlePlan PLAN = new BattlePlan(BATTLE, 1_000, 10_000);

    private SiegeEngine engine(Aggregation aggregation, int sessions) {
        Rules rules = new Rules(1_000, 1_000, 10, 10, 7, 5,
                true, 2, aggregation, sessions);
        return new SiegeEngine(new Spec(UUID.randomUUID(), UUID.randomUUID(), rules));
    }

    private Grant battleGrant(UUID player, Side side) {
        return new Grant(UUID.randomUUID(), player, side, Set.of(Scope.ENTER, Scope.FIGHT, Scope.CAPTURE),
                BATTLE, 0, 1_100);
    }

    private Presence present(UUID player) { return new Presence(player, true, true, true); }

    @Test void surrenderFreezesScoresAndPersistsWinnerThroughTheRequiredSessions() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS)));
        engine.tick(1_000, List.of(present(ATTACKER)));
        assertTrue(engine.recordDeath(UUID.randomUUID(), ATTACKER, 1_001));
        engine.decideVictory(Side.ATTACKERS, false);
        assertFalse(engine.recordDeath(UUID.randomUUID(), ATTACKER, 1_002));
        engine.tick(10_000, List.of());
        assertEquals(0, engine.snapshot().results().getFirst().defenderPoints());
        assertEquals(Phase.INTERMISSION, engine.phase());
        engine = SiegeEngine.restore(engine.snapshot(), null, Side.ATTACKERS);
        engine.authorize(new BattlePlan(UUID.randomUUID(), 20_000, 30_000), List.of());
        engine.tick(20_000, List.of());
        engine.tick(30_000, List.of());
        assertEquals(2, engine.snapshot().battlesCompleted());
        assertEquals(Phase.RETURN_ONLY, engine.phase());
        assertEquals(Side.ATTACKERS, engine.snapshot().results().getLast().winner());
    }

    @Test void customVictoryCanSealBeforeAnyBattleWithoutInventingSessionHistory() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        engine.decideVictory(Side.NONE, true);
        assertEquals(Phase.RETURN_ONLY, engine.phase());
        assertEquals(0, engine.snapshot().battlesCompleted());
        assertTrue(engine.snapshot().results().isEmpty());
        assertThrows(IllegalStateException.class, () -> engine.decideVictory(Side.DEFENDERS, true));
    }

    @Test void admissionValidatesAllGrantsBeforeChangingParticipation() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        Grant combat = battleGrant(ATTACKER, Side.ATTACKERS);
        engine.grant(combat);
        State before = engine.snapshot();
        Grant preparation = new Grant(UUID.randomUUID(), ATTACKER, Side.ATTACKERS,
                Set.of(Scope.ENTER, Scope.PREPARE), null, 0, 20_000);
        Grant conflicting = new Grant(combat.grantId(), ATTACKER, Side.DEFENDERS, combat.scopes(), BATTLE, 0, 1_100);
        assertThrows(IllegalArgumentException.class, () -> engine.grantAll(List.of(preparation, conflicting)));
        assertEquals(before, engine.snapshot());
        engine.grantAll(List.of(preparation, combat));
        assertEquals(2, engine.snapshot().grants().size());
        State admitted = engine.snapshot();
        engine.grantAll(List.of(preparation, combat));
        assertEquals(admitted, engine.snapshot());
    }

    @Test void authorizationPreflightIsReadOnlyAndMatchesMutationValidation() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        State before = engine.snapshot();
        Grant grant = battleGrant(ATTACKER, Side.ATTACKERS);
        engine.validateAuthorization(PLAN, List.of(grant));
        assertEquals(before, engine.snapshot());
        assertThrows(IllegalArgumentException.class, () -> engine.validateAuthorization(PLAN, List.of(grant, grant)));
        assertEquals(before, engine.snapshot());
        engine.authorize(PLAN, List.of(grant));
        State authorized = engine.snapshot();
        var competing = new BattlePlan(UUID.randomUUID(), 2_000, 3_000);
        assertThrows(IllegalStateException.class, () -> engine.validateAuthorization(competing, List.of()));
        assertThrows(IllegalStateException.class, () -> engine.authorize(competing, List.of()));
        assertEquals(authorized, engine.snapshot());
    }

    @Test void upcomingBattleGrantAllowsPreparationFromItsValidityStartWithoutEarlyCombat() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(new Grant(UUID.randomUUID(), ATTACKER, Side.ATTACKERS,
                Set.of(Scope.ENTER, Scope.PREPARE, Scope.FIGHT, Scope.CAPTURE), BATTLE, 100, 1_100)));
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 99));
        assertFalse(engine.allowed(ATTACKER, Scope.PREPARE, 99));
        assertTrue(engine.allowed(ATTACKER, Scope.ENTER, 100));
        assertTrue(engine.allowed(ATTACKER, Scope.PREPARE, 999));
        assertEquals(Side.ATTACKERS, engine.side(ATTACKER, 999));
        assertFalse(engine.allowed(ATTACKER, Scope.FIGHT, 999));
        assertFalse(engine.allowed(ATTACKER, Scope.CAPTURE, 999));
        engine.tick(1_000, List.of(present(ATTACKER)));
        assertTrue(engine.allowed(ATTACKER, Scope.FIGHT, 1_000));
        SiegeEngine restored = SiegeEngine.restore(engine.snapshot());
        assertFalse(restored.allowed(ATTACKER, Scope.ENTER, 1_001));
        assertFalse(restored.allowed(ATTACKER, Scope.PREPARE, 1_001));
        engine.tick(10_000, List.of());
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 10_000));
    }

    @Test void upcomingBattleGrantHonorsExpirationAndExplicitPreparationGrantPriority() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of());
        engine.grant(new Grant(UUID.randomUUID(), ATTACKER, Side.ATTACKERS,
                Set.of(Scope.ENTER, Scope.PREPARE), BATTLE, 100, 500));
        assertTrue(engine.allowed(ATTACKER, Scope.PREPARE, 499));
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 500));
        engine.grant(new Grant(UUID.randomUUID(), ATTACKER, Side.NONE,
                Set.of(Scope.ENTER), null, 100, 400));
        assertEquals(Side.NONE, engine.side(ATTACKER, 200));
        assertTrue(engine.allowed(ATTACKER, Scope.ENTER, 200));
        assertFalse(engine.allowed(ATTACKER, Scope.PREPARE, 200));
        assertEquals(Side.ATTACKERS, engine.side(ATTACKER, 400));
    }

    @Test void completedOrDifferentBattleGrantCannotAuthorizePreparation() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        engine.authorize(PLAN, List.of(new Grant(UUID.randomUUID(), ATTACKER, Side.ATTACKERS,
                Set.of(Scope.ENTER, Scope.PREPARE), BATTLE, 0, 30_000)));
        engine.tick(1_000, List.of());
        engine.tick(10_000, List.of());
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 10_001));
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 500));
        BattlePlan next = new BattlePlan(UUID.randomUUID(), 20_000, 30_000);
        engine.authorize(next, List.of());
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 15_000));
        engine.grant(new Grant(UUID.randomUUID(), ATTACKER, Side.ATTACKERS,
                Set.of(Scope.ENTER, Scope.PREPARE), next.battleId(), 15_000, 25_000));
        assertTrue(engine.allowed(ATTACKER, Scope.ENTER, 15_000));
        engine.cancel(UUID.randomUUID());
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 15_001));
        assertFalse(engine.allowed(ATTACKER, Scope.PREPARE, 15_001));
    }

    @Test void cancellationSealsCurrentScoresWithoutCreatingResultOrWinnerAndSurvivesRestore() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS)));
        engine.tick(1_000, List.of(present(ATTACKER))); engine.tick(2_000, List.of(present(ATTACKER)));
        State before = engine.snapshot(); UUID cancellation = UUID.randomUUID();
        engine.cancel(cancellation);
        State sealed = engine.snapshot();
        assertEquals(Phase.RETURN_ONLY, sealed.phase()); assertEquals(cancellation, sealed.cancellationId());
        assertEquals(before.attackerPoints(), sealed.attackerPoints()); assertEquals(before.siegeBalance(), sealed.siegeBalance());
        assertEquals(before.results(), sealed.results()); assertEquals(before.battlesCompleted(), sealed.battlesCompleted());
        assertTrue(sealed.controllers().isEmpty()); assertTrue(sealed.captures().isEmpty());
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 2_001));
        engine.cancel(cancellation); assertEquals(sealed, engine.snapshot());
        SiegeEngine restored = SiegeEngine.restore(sealed); restored.tick(99_999, List.of(present(ATTACKER)));
        assertEquals(sealed, restored.snapshot());
        assertThrows(IllegalStateException.class, () -> restored.cancel(UUID.randomUUID()));
        assertThrows(IllegalStateException.class, () -> restored.recover(99_999));
    }

    @Test void completedBattleOutcomeCannotBecomeCancellation() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of()); engine.tick(1_000, List.of()); engine.tick(10_000, List.of());
        State completed = engine.snapshot();
        assertThrows(IllegalStateException.class, () -> engine.cancel(UUID.randomUUID()));
        assertEquals(completed, engine.snapshot());
    }

    @Test
    void grantsUseHalfOpenPreparationValidityAndLastTheWholeAuthorizedBattle() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.grant(new Grant(UUID.randomUUID(), ATTACKER, Side.ATTACKERS,
                Set.of(Scope.ENTER, Scope.PREPARE), null, 100, 500));
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 99));
        assertTrue(engine.allowed(ATTACKER, Scope.PREPARE, 100));
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, 500));
        assertFalse(engine.allowed(ATTACKER, Scope.FIGHT, 200));
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS)));
        assertFalse(engine.allowed(ATTACKER, Scope.CAPTURE, 999));
        engine.tick(1_000, List.of(present(ATTACKER)));
        assertTrue(engine.allowed(ATTACKER, Scope.CAPTURE, 9_999));
        assertFalse(engine.allowed(ATTACKER, Scope.FIGHT, 10_000));
        assertThrows(IllegalArgumentException.class, () -> battleGrant(ATTACKER, Side.NONE));
    }

    @Test
    void timedCapturesAccumulateControllersAndReversalPoints() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS),
                battleGrant(ATTACKER_TWO, Side.ATTACKERS), battleGrant(DEFENDER, Side.DEFENDERS)));
        engine.tick(1_000, List.of(present(ATTACKER), present(ATTACKER_TWO)));
        assertEquals(0, engine.snapshot().attackerPoints());
        engine.tick(2_000, List.of(present(ATTACKER), present(ATTACKER_TWO)));
        assertEquals(2, engine.snapshot().controllers().size());
        assertEquals(20, engine.snapshot().attackerPoints());
        engine.tick(3_000, List.of(present(ATTACKER), present(ATTACKER_TWO), present(DEFENDER)));
        engine.tick(4_000, List.of(present(ATTACKER), present(ATTACKER_TWO), present(DEFENDER)));
        assertEquals(Side.DEFENDERS, engine.snapshot().controllingSide());
        assertEquals(1, engine.snapshot().reversals());
        assertEquals(1, engine.snapshot().controllers().size());
        assertEquals(20, engine.snapshot().defenderPoints());
    }

    @Test
    void departureAndDeathImmediatelyRemoveControlButLeavingCaptureRadiusDoesNot() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS)));
        engine.tick(1_000, List.of(present(ATTACKER)));
        engine.tick(2_000, List.of(present(ATTACKER)));
        engine.tick(3_000, List.of(new Presence(ATTACKER, true, true, false)));
        assertEquals(20, engine.snapshot().attackerPoints());
        engine.removePlayer(ATTACKER);
        engine.tick(4_000, List.of());
        assertEquals(20, engine.snapshot().attackerPoints());
        assertTrue(engine.snapshot().controllers().isEmpty());

        engine.tick(5_000, List.of(present(ATTACKER)));
        engine.tick(6_000, List.of(present(ATTACKER)));
        engine.tick(7_000, List.of(new Presence(ATTACKER, true, false, false)));
        assertEquals(30, engine.snapshot().attackerPoints());
        assertTrue(engine.snapshot().controllers().isEmpty());
    }

    @Test
    void interruptedCaptureRestartsAndGrantUpdatesClearParticipation() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS)));
        engine.tick(1_000, List.of(present(ATTACKER)));
        engine.tick(1_500, List.of(new Presence(ATTACKER, true, true, false)));
        engine.tick(2_000, List.of(present(ATTACKER)));
        engine.tick(2_500, List.of(present(ATTACKER)));
        assertTrue(engine.snapshot().controllers().isEmpty());
        engine.tick(3_000, List.of(present(ATTACKER)));
        assertEquals(1, engine.snapshot().controllers().size());
        engine.grant(battleGrant(ATTACKER, Side.DEFENDERS));
        assertTrue(engine.snapshot().controllers().isEmpty());
        assertEquals(Side.DEFENDERS, engine.side(ATTACKER, 3_000));
    }

    @Test
    void deathsAreScoredOnceForTheOpposingSideAndPersistTheirDedupeIds() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS), battleGrant(DEFENDER, Side.DEFENDERS)));
        engine.tick(1_000, List.of());
        UUID deathId = UUID.randomUUID();
        assertTrue(engine.recordDeath(deathId, ATTACKER, 1_100));
        assertFalse(engine.recordDeath(deathId, ATTACKER, 1_200));
        assertTrue(engine.recordDeath(UUID.randomUUID(), DEFENDER, 1_300));
        assertEquals(7, engine.snapshot().defenderPoints());
        assertEquals(5, engine.snapshot().attackerPoints());
        SiegeEngine restored = SiegeEngine.restore(engine.snapshot());
        restored.recover(1_400);
        assertFalse(restored.recordDeath(deathId, ATTACKER, 1_500));
    }

    @Test
    void aggregationUsesNetOrTheWholeWinningScore() {
        for (Aggregation aggregation : Aggregation.values()) {
            SiegeEngine engine = engine(aggregation, 1);
            engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS), battleGrant(DEFENDER, Side.DEFENDERS)));
            engine.tick(1_000, List.of());
            engine.recordDeath(UUID.randomUUID(), ATTACKER, 1_100);
            engine.recordDeath(UUID.randomUUID(), DEFENDER, 1_200);
            engine.tick(10_000, List.of());
            Result result = engine.snapshot().results().getFirst();
            assertEquals(aggregation == Aggregation.NET ? -2 : -7, result.balanceAdjustment());
            assertTrue(result.terminal());
            assertEquals(Side.DEFENDERS, result.winner());
        }
    }

    @Test
    void requiredSessionsCompleteOnceAndTiesGoToDefenders() {
        SiegeEngine engine = engine(Aggregation.NET, 2);
        engine.authorize(PLAN, List.of());
        engine.tick(PLAN.startsAtMillis(), List.of());
        engine.tick(10_000, List.of());
        assertEquals(Phase.INTERMISSION, engine.phase());
        BattlePlan next = new BattlePlan(UUID.randomUUID(), 20_000, 30_000);
        engine.authorize(next, List.of());
        engine.tick(next.startsAtMillis(), List.of());
        engine.tick(30_000, List.of());
        assertEquals(Phase.RETURN_ONLY, engine.phase());
        State state = engine.snapshot();
        assertEquals(2, state.results().size());
        assertEquals(Side.DEFENDERS, state.results().getLast().winner());
        SiegeEngine restored = SiegeEngine.restore(state);
        restored.tick(100_000, List.of());
        assertEquals(state.results(), restored.snapshot().results());
        assertFalse(restored.recordDeath(UUID.randomUUID(), ATTACKER, 100_000));
        assertThrows(IllegalStateException.class, () -> restored.authorize(next, List.of()));
    }

    @Test
    void neverStartedWindowSurvivesRestartAsMissedAndDoesNotConsumeTheRound() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS)));
        engine = SiegeEngine.restore(engine.snapshot());
        engine.tick(PLAN.endsAtMillis(), List.of(present(ATTACKER)));
        assertEquals(Phase.INTERMISSION, engine.phase());
        assertTrue(engine.snapshot().missedBattle());
        assertEquals(0, engine.snapshot().battlesCompleted());
        assertTrue(engine.snapshot().results().isEmpty());
        assertFalse(engine.allowed(ATTACKER, Scope.ENTER, PLAN.startsAtMillis() - 1));

        SiegeEngine restored = SiegeEngine.restore(engine.snapshot());
        assertThrows(IllegalStateException.class, () -> restored.authorize(
                new BattlePlan(PLAN.battleId(), 20_000, 30_000), List.of()));
        BattlePlan replacement = new BattlePlan(UUID.randomUUID(), 20_000, 30_000);
        restored.authorize(replacement, List.of());
        assertFalse(restored.snapshot().missedBattle());
        assertTrue(restored.snapshot().grants().isEmpty());
        restored.tick(replacement.startsAtMillis(), List.of());
        restored.tick(replacement.endsAtMillis(), List.of());
        assertEquals(List.of(replacement.battleId()), restored.snapshot().results().stream().map(Result::battleId).toList());
        assertEquals(1, restored.snapshot().battlesCompleted());
    }

    @Test
    void restartRequiresRecoveryAndNeverBackfillsControlOrCaptureTime() {
        SiegeEngine engine = engine(Aggregation.NET, 1);
        engine.authorize(PLAN, List.of(battleGrant(ATTACKER, Side.ATTACKERS), battleGrant(DEFENDER, Side.DEFENDERS)));
        engine.tick(1_000, List.of(present(ATTACKER)));
        engine.tick(2_000, List.of(present(ATTACKER), present(DEFENDER)));
        SiegeEngine restored = SiegeEngine.restore(engine.snapshot());
        assertEquals(Phase.RECOVERY_REQUIRED, restored.phase());
        restored.tick(5_000, List.of(present(ATTACKER), present(DEFENDER)));
        assertEquals(10, restored.snapshot().attackerPoints());
        restored.recover(5_000);
        restored.tick(5_000, List.of(present(ATTACKER), present(DEFENDER)));
        assertEquals(10, restored.snapshot().attackerPoints());
        assertEquals(Side.ATTACKERS, restored.snapshot().controllingSide());
        assertEquals(6_000, restored.snapshot().captures().getFirst().completesAtMillis());

        SiegeEngine expired = SiegeEngine.restore(engine.snapshot());
        expired.recover(20_000);
        assertEquals(10, expired.snapshot().results().getFirst().attackerPoints());
        expired.tick(30_000, List.of());
        assertEquals(1, expired.snapshot().results().size());
    }
}
