package com.earthpol.siege.runtime.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.earthpol.siege.runtime.core.SiegeEngine.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeSiegeScoringTest {
    private final UUID attacker = UUID.randomUUID();
    private final UUID defender = UUID.randomUUID();
    private final UUID secondDefender = UUID.randomUUID();
    private final BattlePlan first = new BattlePlan(UUID.randomUUID(), 1_750, 12_000);

    private SiegeEngine engine(int sessions, Aggregation aggregation, NativeBattleRules nativeRules) {
        Rules rules = new Rules(1_200, 1_000, 10, 14, 150, 100, true, 1.5, aggregation, sessions);
        var engine = new SiegeEngine(new Spec(UUID.randomUUID(), UUID.randomUUID(), rules), nativeRules);
        authorize(engine, first);
        return engine;
    }

    private void authorize(SiegeEngine engine, BattlePlan battle) {
        engine.authorize(battle, List.of(
                battleGrant(battle, attacker, Side.ATTACKERS),
                battleGrant(battle, defender, Side.DEFENDERS),
                battleGrant(battle, secondDefender, Side.DEFENDERS)));
    }

    private Grant battleGrant(BattlePlan battle, UUID playerId, Side side) {
        return new Grant(UUID.randomUUID(), playerId, side, Set.of(Scope.FIGHT, Scope.CAPTURE),
                battle.battleId(), battle.startsAtMillis(), battle.endsAtMillis());
    }

    private Presence present(UUID playerId) {
        return new Presence(playerId, true, true, true);
    }

    @Test void nativeTimerAwardsOldControllersBeforeReversalAndUsesWholeSecondCaptureExpiry() {
        var engine = engine(1, Aggregation.NET, new NativeBattleRules(200, true, true, 12.5, -1, 0));
        engine.tick(1_750, List.of(present(attacker)));
        engine.tick(2_500, List.of(present(attacker), present(defender)));
        assertEquals(1, engine.snapshot().captures().size());
        assertEquals(Side.NONE, engine.snapshot().controllingSide());
        engine.tick(2_750, List.of(present(attacker), present(defender)));
        assertEquals(Side.ATTACKERS, engine.snapshot().controllingSide());
        assertEquals(0, engine.snapshot().attackerPoints());
        engine.tick(3_750, List.of(present(defender)));
        assertEquals(10, engine.snapshot().attackerPoints());
        assertEquals(0, engine.snapshot().defenderPoints());
        assertEquals(Side.DEFENDERS, engine.snapshot().controllingSide());
        assertEquals(1, engine.snapshot().reversals());

        engine.tick(4_750, List.of(present(attacker)));
        engine.tick(5_750, List.of(present(attacker)));
        assertEquals(42, engine.snapshot().defenderPoints());
        assertEquals(10, engine.snapshot().attackerPoints());
        assertEquals(2, engine.snapshot().reversals());
        assertEquals(Side.ATTACKERS, engine.snapshot().controllingSide());
        engine.tick(6_750, List.of());
        assertEquals(40, engine.snapshot().attackerPoints());
    }

    @Test void nativeDeathUsesZoneAndControllingSideBonusAndKeepsCompletedCaptures() {
        var engine = engine(1, Aggregation.NET, new NativeBattleRules(200, true, true, 12.5, -1, 0));
        engine.tick(1_750, List.of(present(attacker), present(defender)));
        // Attacker leaves during capture, while both defenders retain their completed captures.
        engine.tick(2_750, List.of(present(defender), present(secondDefender)));
        engine.tick(3_750, List.of(present(defender), present(secondDefender)));
        engine.removePlayer(secondDefender);
        assertEquals(2, engine.snapshot().controllers().size());
        assertFalse(engine.recordDeath(UUID.randomUUID(), attacker, 3_800, false));
        assertFalse(engine.recordDeath(UUID.randomUUID(), attacker, 3_800));
        assertEquals(0, engine.snapshot().attackerPoints());
        assertEquals(14, engine.snapshot().defenderPoints());
        var death = UUID.randomUUID();
        assertTrue(engine.recordDeath(death, defender, 3_900, true));
        assertFalse(engine.recordDeath(death, defender, 3_901, true));
        assertTrue(engine.recordDeath(UUID.randomUUID(), attacker, 3_950, true));
        assertEquals(125, engine.snapshot().attackerPoints());
        assertEquals(164, engine.snapshot().defenderPoints());
        assertEquals(2, engine.snapshot().controllers().size());
    }

    @Test void nativeBalanceAppliesDemoralizationAndCapsOnlyTheUpperEndAcrossRestore() {
        var nativeRules = new NativeBattleRules(200, false, false, 0, 40, -5);
        var engine = engine(2, Aggregation.WINNER_TAKES_ALL, nativeRules);
        assertEquals(-5, engine.snapshot().siegeBalance());
        engine.tick(1_750, List.of());
        assertTrue(engine.recordDeath(UUID.randomUUID(), defender, 2_000, true));
        engine.tick(first.endsAtMillis(), List.of());
        assertEquals(100, engine.snapshot().results().getFirst().balanceAdjustment());
        assertEquals(40, engine.snapshot().siegeBalance());

        engine = SiegeEngine.restore(engine.snapshot(), nativeRules);
        var second = new BattlePlan(UUID.randomUUID(), 13_000, 17_000);
        authorize(engine, second);
        engine.tick(second.startsAtMillis(), List.of());
        assertTrue(engine.recordDeath(UUID.randomUUID(), attacker, 13_250, true));
        engine.tick(second.endsAtMillis(), List.of());
        assertEquals(-110, engine.snapshot().siegeBalance());
        assertEquals(Side.DEFENDERS, engine.snapshot().results().getLast().winner());
    }

    @Test void profileRoundTripsAlongsideUnrelatedMetadataAndOldDeclarationsRemainLegacy() {
        var nativeRules = new NativeBattleRules(175, false, true, 11.25, 250, -100);
        var metadata = nativeRules.freeze(Map.of("addon:other", "value"));
        assertEquals("value", metadata.get("addon:other"));
        assertEquals(nativeRules, NativeBattleRules.read(metadata).orElseThrow());
        assertTrue(NativeBattleRules.read(Map.of("addon:other", "value")).isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> NativeBattleRules.read(Map.of("siegebridge:native-battle/version", "1")));
    }
}
