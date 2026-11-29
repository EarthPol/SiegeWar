package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.persistence.RoleEvidenceJournal;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.palmergames.bukkit.towny.object.TownyPermission;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class MilitaryAuthorizationTest {
    private static final UUID PLAYER = UUID.randomUUID(), TOWN = UUID.randomUUID(), NATION = UUID.randomUUID(), SIEGE = UUID.randomUUID();
    @TempDir Path directory;

    @Test void civiliansDoNotBecomeSoldiersAndOriginalDefenderPrecedenceIsPreserved() {
        assertEquals(SiegeEngine.Side.NONE, MilitaryMembership.resolve(true, false, false, true, true));
        assertEquals(SiegeEngine.Side.DEFENDERS, MilitaryMembership.resolve(true, true, false, false, false));
        assertEquals(SiegeEngine.Side.NONE, MilitaryMembership.resolve(false, true, false, true, true));
        assertEquals(SiegeEngine.Side.DEFENDERS, MilitaryMembership.resolve(false, false, true, true, true));
        assertEquals(SiegeEngine.Side.ATTACKERS, MilitaryMembership.resolve(false, false, true, false, true));
    }

    @Test void originalTypedPermissionMatrixKeepsEveryRelationAndActionIndependent() {
        var nativePermissions = new TownyPermission();
        nativePermissions.set(TownyPermission.PermLevel.RESIDENT, TownyPermission.ActionType.BUILD, true);
        nativePermissions.set(TownyPermission.PermLevel.NATION, TownyPermission.ActionType.DESTROY, true);
        nativePermissions.set(TownyPermission.PermLevel.ALLY, TownyPermission.ActionType.SWITCH, true);
        nativePermissions.set(TownyPermission.PermLevel.OUTSIDER, TownyPermission.ActionType.ITEM_USE, true);
        var captured = TownyContextFactory.permissions(nativePermissions);
        assertEquals(Set.of(com.earthpol.siege.towny.TownyContext.Relation.RESIDENT), captured.build());
        assertEquals(Set.of(com.earthpol.siege.towny.TownyContext.Relation.NATION), captured.destroy());
        assertEquals(Set.of(com.earthpol.siege.towny.TownyContext.Relation.ALLY), captured.switchUse());
        assertEquals(Set.of(com.earthpol.siege.towny.TownyContext.Relation.OUTSIDER), captured.itemUse());
    }

    @Test void mainPermissionEvidenceSurvivesRestartAndRejectsChangedRanksAffiliationAndExpiry() throws Exception {
        var evidence = evidence();
        try (var journal = new RoleEvidenceJournal(directory)) { journal.save(evidence); }
        try (var journal = new RoleEvidenceJournal(directory)) {
            var durable = journal.get(PLAYER);
            assertEquals(evidence, durable);
            assertTrue(durable.matches(PLAYER, TOWN, NATION, Set.of("guard"), Set.of("soldier"), 100));
            assertFalse(durable.matches(PLAYER, TOWN, NATION, Set.of(), Set.of("soldier"), 100));
            assertFalse(durable.matches(PLAYER, TOWN, UUID.randomUUID(), Set.of("guard"), Set.of("soldier"), 100));
            assertFalse(durable.matches(PLAYER, TOWN, NATION, Set.of("guard"), Set.of("soldier"), 1_000));
        }
    }

    @Test void workerRosterRequiresExactSettledCustodyAndUnexpiredPreparationAccess() {
        var siege = siege(1_000);
        var owner = new Custody.View(PLAYER, new Custody.Backend(Custody.Kind.WORKER, "eu-1", SIEGE, 2), 4, null);
        assertDoesNotThrow(() -> check(siege, owner, evidence(), 100));
        assertThrows(IllegalStateException.class, () -> check(siege,
                new Custody.View(PLAYER, Custody.Backend.towny(), 4, null), evidence(), 100));
        assertThrows(IllegalStateException.class, () -> check(siege,
                new Custody.View(PLAYER, new Custody.Backend(Custody.Kind.WORKER, "eu-1", SIEGE, 1), 4, null), evidence(), 100));
        assertThrows(IllegalStateException.class, () -> check(siege,
                new Custody.View(PLAYER, new Custody.Backend(Custody.Kind.WORKER, "eu-1", UUID.randomUUID(), 2), 4, null), evidence(), 100));
        assertThrows(IllegalStateException.class, () -> check(siege(100), owner, evidence(), 100));
        assertThrows(IllegalStateException.class, () -> check(siege, owner, null, 100));
        var pending = new Custody.Transfer(UUID.randomUUID(), PLAYER, SIEGE, Custody.Reason.RETURN, null,
                owner.owner(), Custody.Backend.towny(), 4, 5, Custody.Phase.REQUESTED, null, Map.of(), 90, null);
        assertThrows(IllegalStateException.class, () -> check(siege, new Custody.View(PLAYER, owner.owner(), 4, pending), evidence(), 100));
    }

    private static void check(Protocol.SiegeView siege, Custody.View owner, RoleEvidenceJournal.Evidence evidence, long now) {
        WorkerRosterAuthorization.require(PLAYER, siege, owner, evidence, TOWN, NATION, Set.of("guard"), Set.of("soldier"), now);
    }
    private static RoleEvidenceJournal.Evidence evidence() {
        return new RoleEvidenceJournal.Evidence(PLAYER, "Soldier", TOWN, NATION, Set.of("guard"), Set.of("soldier"),
                false, false, false, false, false, "SURVIVAL", true, true, 1, 1_000);
    }
    private static Protocol.SiegeView siege(long preparationExpiry) {
        var snapshot = new Protocol.Snapshot(UUID.randomUUID(), "0".repeat(64), 1,
                new Protocol.Bounds(UUID.randomUUID(), -32, -64, -32, 64, 384, 64), List.of(), 0);
        var rules = new SiegeEngine.Rules(1000, 1000, 1, 1, 1, 1, false, 0, SiegeEngine.Aggregation.NET, 2);
        var definition = new Protocol.Definition(SIEGE, TOWN, NATION, null, "Town", "Nation", "test:mode", snapshot,
                0, 64, 0, 16, -.5, 512, rules, 0, 1000, false, "test:politics", Map.of());
        var engine = new SiegeEngine(new SiegeEngine.Spec(SIEGE, snapshot.snapshotId(), rules));
        engine.grant(new SiegeEngine.Grant(UUID.randomUUID(), PLAYER, SiegeEngine.Side.ATTACKERS,
                Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE), null, 0, preparationExpiry));
        return new Protocol.SiegeView(definition, "eu", "eu-1", 2, Protocol.Lifecycle.READY, 1,
                engine.snapshot(), List.of(), null, null);
    }
}
