package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class BattlePresentationTest {
    private final UUID player = UUID.randomUUID(), defender = UUID.randomUUID();
    private final SiegeEngine engine = new SiegeEngine(new Spec(UUID.randomUUID(), UUID.randomUUID(),
            new Rules(1000, 1000, 10, 10, 7, 5, true, 2, Aggregation.NET, 1)));
    private Protocol.Definition definition() {
        return new Protocol.Definition(engine.snapshot().spec().siegeId(), UUID.randomUUID(), UUID.randomUUID(), null,
                "Istanbul", "Greece", "siegewar:conquest", new Protocol.Snapshot(engine.snapshot().spec().snapshotId(), "a".repeat(64), 1,
                new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 32, 100, 32), List.of(), 0), 1, 64, 1, 16, -.5, 512,
                engine.snapshot().spec().rules(), 25000, 0, true, "towny:native", Map.of());
    }
    private void authorize() {
        var plan = new BattlePlan(UUID.randomUUID(), 1000, 10000);
        engine.authorize(plan, List.of(new Grant(UUID.randomUUID(), player, Side.ATTACKERS, Set.of(Scope.ENTER, Scope.CAPTURE), plan.battleId(), 0, 10001),
                new Grant(UUID.randomUUID(), defender, Side.DEFENDERS, Set.of(Scope.ENTER, Scope.CAPTURE), plan.battleId(), 0, 10001)));
    }
    private List<String> keys(State before, State after, long now) { return BattlePresentation.notices(player, definition(), before, after, now).stream().map(BattlePresentation.Notice::key).toList(); }
    @Test void reportsBattleStartCaptureRequirementsSuccessAndControlGain() {
        authorize(); State before = engine.snapshot(); engine.tick(1000, List.of(new Presence(player, true, true, true)));
        assertTrue(keys(before, engine.snapshot(), 1000).contains("msg_war_siege_battle_session_started"));
        assertTrue(keys(before, engine.snapshot(), 1000).contains("msg_siege_war_banner_control_session_started"));
        before = engine.snapshot(); engine.tick(2000, List.of(new Presence(player, true, true, true)));
        assertTrue(keys(before, engine.snapshot(), 2000).contains("msg_siege_war_banner_control_session_success"));
        assertTrue(keys(before, engine.snapshot(), 2000).contains("msg_siege_war_banner_control_gained_by_attacker"));
        assertTrue(keys(engine.snapshot(), engine.snapshot(), 2000).isEmpty());
    }
    @Test void captureFailureAndBattleResultHaveOriginalKeys() {
        authorize(); engine.tick(1000, List.of(new Presence(player, true, true, true))); State before = engine.snapshot();
        engine.tick(1500, List.of(new Presence(player, true, true, false)));
        assertTrue(keys(before, engine.snapshot(), 1500).contains("msg_siege_war_banner_control_session_failure"));
        before = engine.snapshot(); engine.tick(10000, List.of());
        assertTrue(keys(before, engine.snapshot(), 10000).contains("msg_war_siege_battle_session_ended_draw_result"));
        assertFalse(keys(before, engine.snapshot(), 10000).contains("msg_siege_war_banner_control_session_failure"));
    }
    @Test void hudRestoresAllOriginalFieldsWithHumanNamesAndBoundedTimers() {
        var rows = BattlePresentation.hudLines(definition(), null, engine.snapshot(), 0).stream().map(PlainTextComponentSerializer.plainText()::serialize).toList();
        assertEquals(11, rows.size());
        assertTrue(rows.stream().anyMatch(row -> row.contains("Greece")));
        assertTrue(rows.stream().anyMatch(row -> row.contains("0/1")));
        assertEquals(1, BattlePresentation.fraction(2000, 1000)); assertEquals(0, BattlePresentation.fraction(-1, 1000));
        assertEquals("1:01", BattlePresentation.time(61000));
    }
}
