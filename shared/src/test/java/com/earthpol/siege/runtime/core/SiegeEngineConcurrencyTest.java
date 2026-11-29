package com.earthpol.siege.runtime.core;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import static com.earthpol.siege.runtime.core.SiegeEngine.*;
import static org.junit.jupiter.api.Assertions.*;

class SiegeEngineConcurrencyTest {
    @Test void regionDeathsAreDeduplicatedWhileGlobalTicksAndSnapshotsRun() throws Exception {
        var engine = new SiegeEngine(new Spec(UUID.randomUUID(), UUID.randomUUID(),
                new Rules(1_000, 1_000, 10, 10, 7, 5, true, 2, Aggregation.NET, 2)));
        UUID player = UUID.randomUUID(), battle = UUID.randomUUID();
        engine.authorize(new BattlePlan(battle, 1_000, 100_000), List.of(new Grant(UUID.randomUUID(), player,
                Side.ATTACKERS, Set.of(Scope.ENTER, Scope.FIGHT), battle, 0, 100_000)));
        engine.tick(1_000, List.of());
        var deaths = new ArrayList<UUID>();
        for (int i = 0; i < 100; i++) deaths.add(UUID.randomUUID());
        var accepted = new AtomicInteger();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = new ArrayList<java.util.concurrent.Future<?>>();
            for (int region = 0; region < 3; region++) tasks.add(pool.submit(() -> {
                start.await();
                for (UUID death : deaths) {
                    if (engine.recordDeath(death, player, 2_000)) accepted.incrementAndGet();
                    engine.snapshot();
                }
                return null;
            }));
            tasks.add(pool.submit(() -> {
                start.await();
                for (int tick = 1_001; tick < 1_200; tick++) engine.tick(tick, List.of());
                return null;
            }));
            start.countDown();
            for (var task : tasks) task.get(5, TimeUnit.SECONDS);
        }
        assertEquals(100, accepted.get());
        State state = engine.snapshot();
        assertEquals(Set.copyOf(deaths), state.deathIds());
        assertEquals(700, state.defenderPoints());
        assertTrue(state.results().isEmpty());
    }
}
