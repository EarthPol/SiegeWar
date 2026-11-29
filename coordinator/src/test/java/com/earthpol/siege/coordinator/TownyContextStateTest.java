package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.towny.TownyContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TownyContextStateTest {
    private static final Protocol.Actor ADMIN = new Protocol.Actor("towny-context-test", true);
    private static final ControlAuth.Principal TOWNY = new ControlAuth.Principal(ControlAuth.Role.TOWNY, null, null);
    private static final ControlAuth.Principal WORKER = new ControlAuth.Principal(ControlAuth.Role.WORKER, "eu-1", "eu");
    @TempDir Path directory;
    private final UUID siege = UUID.randomUUID(), town = UUID.randomUUID(), nation = UUID.randomUUID(), player = UUID.randomUUID();

    @Test void latestContextSurvivesRestartWithoutRewritingDeclarationOrAuthorizedBattle() throws Exception {
        var second = context(2, "Updated Nation", claim(), settings());
        var third = context(3, "Later Nation", claim(), settings());
        Protocol.BattleAuthorization authorization;
        try (Fixture fixture = new Fixture(false, true)) {
            assertEquals(1, fixture.view().context().revision());
            var updated = fixture.call(TOWNY, "CONTEXT", fixture.view().revision(), second);
            assertTrue(updated.accepted(), updated.message());
            assertEquals(second, fixture.view().context());
            assertEquals(1, fixture.view().definition().context().revision());
            assertEquals("CONTEXT", fixture.commands().getFirst().type());
            assertTrue(fixture.commands().stream().noneMatch(command -> command.type().equals("GRANT")),
                    "Context refresh must not authorize gameplay");
            var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
            var grant = new SiegeEngine.Grant(UUID.randomUUID(), player, SiegeEngine.Side.ATTACKERS,
                    Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.FIGHT), plan.battleId(), 1, 2_000);
            authorization = new Protocol.BattleAuthorization(plan, List.of(grant), second);
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", -1, authorization).accepted());
            assertTrue(fixture.call(TOWNY, "CONTEXT", fixture.view().revision(), third).accepted());
            assertEquals(List.of("CONTEXT", "AUTHORIZE", "CONTEXT"),
                    fixture.commands().stream().map(Protocol.WorkerCommand::type).toList());
        }
        try (Fixture restarted = new Fixture(true, true)) {
            assertEquals(third, restarted.view().context());
            assertEquals(1, restarted.view().definition().context().revision());
            var pinned = restarted.commands().stream().filter(command -> command.type().equals("AUTHORIZE"))
                    .findFirst().orElseThrow().body(Protocol.BattleAuthorization.class);
            assertEquals(authorization, pinned); assertEquals(second, pinned.context());
            assertTrue(restarted.call(TOWNY, "AUTHORIZE", -1, authorization).accepted(),
                    "Exact battle retry remains valid after later affiliation refresh");
        }
    }

    @Test void contextRequiresTownyCasAndCannotChangeProtectedLandOrReuseRevision() throws Exception {
        try (Fixture fixture = new Fixture(false, true)) {
            var second = context(2, "Updated Nation", claim(), settings());
            long revision = fixture.view().revision();
            assertEquals("FORBIDDEN", fixture.call(WORKER, "CONTEXT", revision, second).code());
            assertEquals("REVISION_CONFLICT", fixture.call(TOWNY, "CONTEXT", -1, second).code());
            assertEquals("REVISION_CONFLICT", fixture.call(TOWNY, "CONTEXT", revision - 1, second).code());
            assertTrue(fixture.call(TOWNY, "CONTEXT", revision, second).accepted());
            assertEquals("REVISION_CONFLICT", fixture.call(TOWNY, "CONTEXT", fixture.view().revision(),
                    context(1, "Nation", claim(), settings())).code());
            assertEquals("CONFLICT", fixture.call(TOWNY, "CONTEXT", fixture.view().revision(),
                    context(2, "Different facts", claim(), settings())).code());
            var changedPermissions = new TownyContext.Claim(town, null, 0, 0, 16, "residential",
                    new TownyContext.Permissions(Set.of(), Set.of(), Set.of(), Set.of()), Set.of(), false, true, false, false);
            assertEquals("CONFLICT", fixture.call(TOWNY, "CONTEXT", fixture.view().revision(),
                    context(3, "Nation", changedPermissions, settings())).code());
            var changedMask = new TownyContext.Claim(town, null, 16, 0, 16, "residential", claim().permissions(),
                    Set.of(), false, true, false, false);
            assertEquals("CONFLICT", fixture.call(TOWNY, "CONTEXT", fixture.view().revision(),
                    context(3, "Nation", changedMask, settings())).code());
            var changedSettings = new TownyContext.Settings(false, true, true, true, true, false, false, false, true);
            assertEquals("CONFLICT", fixture.call(TOWNY, "CONTEXT", fixture.view().revision(),
                    context(3, "Nation", claim(), changedSettings)).code());
            assertEquals(second, fixture.view().context());
        }
    }

    @Test void oldNullContextCanBeBackfilledAndGrantContextNeverChangesPriorBattleAuthorization() throws Exception {
        try (Fixture fixture = new Fixture(false, false)) {
            assertNull(fixture.view().context());
            var first = context(1, "Nation", claim(), settings());
            assertTrue(fixture.call(TOWNY, "CONTEXT", fixture.view().revision(), first).accepted());
            var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
            var authorization = new Protocol.BattleAuthorization(plan, List.of(), first);
            assertTrue(fixture.call(TOWNY, "AUTHORIZE", -1, authorization).accepted());
            var grant = new SiegeEngine.Grant(UUID.randomUUID(), player, SiegeEngine.Side.ATTACKERS,
                    Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE), null, 1, 2_000);
            var second = context(2, "Changed Nation", claim(), settings());
            assertTrue(fixture.call(TOWNY, "GRANT", -1, new Protocol.GrantUpdate(grant, second)).accepted());
            assertEquals(second, fixture.view().context()); assertNull(fixture.view().definition().context());
            assertEquals(authorization, fixture.commands().stream().filter(command -> command.type().equals("AUTHORIZE"))
                    .findFirst().orElseThrow().body(Protocol.BattleAuthorization.class));
            assertEquals(second, fixture.commands().getLast().body(Protocol.GrantUpdate.class).context());
        }
    }

    @Test void identicalContextRetriesOnlyAnExplicitlyFailedDeliveryAndRetainsItsRevision() throws Exception {
        var second = context(2, "Nation", claim(), settings());
        UUID original;
        try (Fixture fixture = new Fixture(false, true)) {
            assertTrue(fixture.call(TOWNY, "CONTEXT", fixture.view().revision(), second).accepted());
            var command = fixture.commands().getFirst(); original = command.commandId();
            long pendingRevision = fixture.view().revision();
            assertTrue(fixture.call(TOWNY, "CONTEXT", pendingRevision, second).accepted());
            assertEquals(pendingRevision, fixture.view().revision());
            assertEquals(List.of(command), fixture.commands(), "Pending delivery is not duplicated");
            assertTrue(fixture.call(WORKER, "ACK", -1,
                    new Protocol.WorkerAck(command.commandId(), 1, false, "Temporary storage failure")).accepted());
            assertTrue(fixture.commands().isEmpty());
        }
        try (Fixture restarted = new Fixture(true, true)) {
            assertTrue(restarted.call(TOWNY, "CONTEXT", restarted.view().revision(), second).accepted());
            var retry = restarted.commands().getFirst();
            assertNotEquals(original, retry.commandId()); assertEquals(1, retry.epoch());
            assertEquals(second, retry.body(TownyContext.Projection.class));
            assertEquals(second, restarted.view().context()); assertEquals(1, restarted.view().definition().context().revision());
            assertTrue(restarted.call(WORKER, "ACK", -1,
                    new Protocol.WorkerAck(retry.commandId(), 1, true, null)).accepted());
            long acknowledgedRevision = restarted.view().revision();
            assertTrue(restarted.call(TOWNY, "CONTEXT", acknowledgedRevision, second).accepted());
            assertEquals(acknowledgedRevision, restarted.view().revision());
            assertTrue(restarted.commands().isEmpty(), "Successful delivery is not duplicated");
        }
    }

    private TownyContext.Claim claim() {
        var permissions = new TownyContext.Permissions(Set.of(TownyContext.Relation.RESIDENT), Set.of(), Set.of(), Set.of());
        return new TownyContext.Claim(town, null, 0, 0, 16, "residential", permissions, Set.of(), false, true, false, false);
    }
    private TownyContext.Settings settings() { return new TownyContext.Settings(true, true, true, true, true, false, false, false, true); }
    private TownyContext.Projection context(long revision, String nationName, TownyContext.Claim claim, TownyContext.Settings settings) {
        return new TownyContext.Projection(siege, revision, revision, List.of(claim),
                List.of(new TownyContext.Town(town, "Town", nation, player, Set.of(player), Set.of(), false, false)),
                List.of(new TownyContext.Nation(nation, nationName, Set.of(town), Set.of(), Set.of())),
                List.of(new TownyContext.Resident(player, "Player", town, Set.of(), Set.of(), Set.of(), true, true, true, true, true)),
                settings, Map.of());
    }

    private final class Fixture implements AutoCloseable {
        final CoordinatorState state;
        Fixture(boolean restart, boolean withContext) throws Exception {
            var token = new CoordinatorConfig.TokenReference("UNUSED_TEST_TOKEN", null);
            var config = new CoordinatorConfig("127.0.0.1", 0, directory.resolve("data"), 1_000_000,
                    token, List.of(new CoordinatorConfig.Worker("eu-1", "eu", token)));
            var artifacts = new ArtifactStore(directory.resolve("artifacts"), 1_000_000);
            state = new CoordinatorState(config, artifacts);
            if (restart) return;
            byte[] bytes = "snapshot".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Path artifact = Files.write(directory.resolve("snapshot.nbt"), bytes);
            String hash = ArtifactStore.hash(artifact); artifacts.put(hash, new ByteArrayInputStream(bytes));
            var snapshot = new Protocol.Snapshot(UUID.randomUUID(), hash, bytes.length,
                    new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 64, 64, 64),
                    List.of(new Protocol.Claim(town, 0, 0, 16, false, true)), 1);
            var rules = new SiegeEngine.Rules(100, 100, 1, 1, 1, 1, false, 1, SiegeEngine.Aggregation.NET, 2);
            var definition = new Protocol.Definition(siege, town, nation, null, "Town", "Nation", "test:normal", snapshot,
                    20, 20, 20, 5, -4, 60, rules, 0, 0, true, "test:outcome", Map.of(),
                    withContext ? context(1, "Nation", claim(), settings()) : null);
            assertTrue(call(TOWNY, "DECLARE", -1, definition).accepted());
            assertTrue(call(TOWNY, "REGION", -1, new Protocol.RegionChoice("eu")).accepted());
            var command = commands().getFirst();
            assertEquals(definition.context(), command.body(Protocol.Assignment.class).context());
            assertTrue(call(WORKER, "ACK", -1, new Protocol.WorkerAck(command.commandId(), 1, true, null)).accepted());
        }
        Protocol.Response call(ControlAuth.Principal principal, String type, long revision, Object body) throws Exception {
            return state.handle(principal, Protocol.request(UUID.randomUUID(), type, siege, revision, ADMIN, body));
        }
        Protocol.SiegeView view() throws Exception { return Protocol.read(call(TOWNY, "GET", -1, null), Protocol.SiegeView.class); }
        List<Protocol.WorkerCommand> commands() throws Exception {
            return Protocol.read(call(WORKER, "POLL", -1, null), Protocol.WorkerCommands.class).commands();
        }
        public void close() throws Exception { state.close(); }
    }
}
