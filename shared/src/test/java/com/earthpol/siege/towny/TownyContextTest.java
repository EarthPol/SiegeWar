package com.earthpol.siege.towny;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TownyContextTest {
    private final UUID siege = UUID.randomUUID(), town = UUID.randomUUID(), nation = UUID.randomUUID(), player = UUID.randomUUID();

    @Test void contextRoundTripsTypedProtectionAndMakesEveryCollectionImmutable() {
        var relations = new HashSet<>(Set.of(TownyContext.Relation.RESIDENT));
        var actions = new HashMap<TownyContext.Action, Boolean>(); actions.put(TownyContext.Action.BUILD, false);
        var overrides = new HashMap<UUID, Map<TownyContext.Action, Boolean>>(); overrides.put(player, actions);
        var switches = new HashSet<>(Set.of("CHEST"));
        var items = new HashSet<>(Set.of("FLINT_AND_STEEL"));
        var claim = new TownyContext.Claim(town, player, -16, 0, 16, "residential",
                new TownyContext.Permissions(relations, relations, relations, relations), Set.of(player),
                false, true, false, false, overrides, Set.of("STONE"), switches, items);
        var claims = new ArrayList<>(List.of(claim));
        var base = projection(1, claims);
        var settings = new TownyContext.Settings(true, true, true, true, true, false, false, false, true,
                true, true, switches, items);
        var projection = new TownyContext.Projection(siege, 1, 1, base.claims(), base.towns(), base.nations(),
                base.residents(), settings, base.messages());
        relations.clear(); actions.clear(); overrides.clear(); claims.clear(); switches.clear(); items.clear();
        assertEquals(projection, Protocol.JSON.fromJson(Protocol.JSON.toJson(projection), TownyContext.Projection.class));
        assertEquals(Set.of(TownyContext.Relation.RESIDENT), claim.permissions().build());
        assertEquals(false, claim.overrides().get(player).get(TownyContext.Action.BUILD));
        assertEquals(Set.of("CHEST"), claim.switchMaterials());
        assertEquals(Set.of("FLINT_AND_STEEL"), claim.itemUseMaterials());
        assertEquals(Set.of("CHEST"), projection.settings().switchMaterials());
        assertEquals(Set.of("FLINT_AND_STEEL"), projection.settings().itemUseMaterials());
        assertThrows(UnsupportedOperationException.class, () -> claim.permissions().build().clear());
        assertThrows(UnsupportedOperationException.class, () -> claim.overrides().get(player).clear());
        assertThrows(UnsupportedOperationException.class, () -> projection.claims().clear());
        assertThrows(UnsupportedOperationException.class, () -> projection.messages().clear());
        assertThrows(UnsupportedOperationException.class, () -> claim.switchMaterials().clear());
        assertThrows(UnsupportedOperationException.class, () -> projection.settings().itemUseMaterials().clear());
        assertTrue(claim.contains(-16, 0)); assertFalse(claim.contains(0, 0));
    }

    @Test void protectionFingerprintIgnoresAffiliationRevisionAndRejectsDuplicateOrMissingReferences() {
        var original = projection(1, List.of(claim()));
        var refreshed = projection(2, List.of(claim()));
        assertEquals(original.protectionFingerprint(), refreshed.protectionFingerprint());
        assertTrue(original.sameProtection(refreshed));
        assertFalse(original.sameProtection(null));
        var changed = new TownyContext.Claim(town, null, 0, 0, 16, "residential",
                new TownyContext.Permissions(Set.of(), Set.of(), Set.of(), Set.of()), Set.of(), false, false, false, false);
        assertNotEquals(original.protectionFingerprint(), projection(2, List.of(changed)).protectionFingerprint());
        assertFalse(original.sameProtection(projection(2, List.of(changed))));
        assertThrows(IllegalArgumentException.class, () -> projection(1, List.of(claim(), claim())));
        assertThrows(IllegalArgumentException.class, () -> new TownyContext.Projection(siege, 1, 1, List.of(claim()),
                List.of(), List.of(), List.of(), settings(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> projection(0, List.of()));
    }

    @Test void protectionComparisonUsesCanonicalClaimsAndRejectsSettingsOrIdentityChanges() {
        var first = claim();
        var second = new TownyContext.Claim(town, null, 16, 0, 16, "residential", first.permissions(),
                Set.of(), false, true, false, false);
        var original = projection(1, List.of(first, second));
        var reordered = projection(2, List.of(second, first));
        assertTrue(original.sameProtection(reordered));
        var differentIdentity = new TownyContext.Projection(UUID.randomUUID(), 2, 2, original.claims(),
                original.towns(), original.nations(), original.residents(), original.settings(), original.messages());
        assertFalse(original.sameProtection(differentIdentity));
        var changedSettings = new TownyContext.Projection(siege, 2, 2, original.claims(), original.towns(),
                original.nations(), original.residents(),
                new TownyContext.Settings(true, true, true, true, true, false, false, true, true), original.messages());
        assertFalse(original.sameProtection(changedSettings));
        var changedIdentity = new TownyContext.Claim(town, player, 16, 0, 16, "residential", first.permissions(),
                Set.of(), false, true, false, false);
        assertFalse(original.sameProtection(projection(2, List.of(first, changedIdentity))));
    }

    @Test void oldProtocolConstructorsAndAbsentContextJsonRemainReadable() {
        var definition = definition(null);
        assertNull(definition.context());
        var json = Protocol.JSON.toJsonTree(definition).getAsJsonObject(); json.remove("context");
        assertEquals(definition, Protocol.JSON.fromJson(json, Protocol.Definition.class));
        var assignment = new Protocol.Assignment(definition, "eu", "eu-1", 1);
        assertNull(assignment.context());
        var plan = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1, 2);
        assertNull(new Protocol.BattleAuthorization(plan, List.of()).context());
        assertNull(new Protocol.SiegeView(definition, null, null, 0, Protocol.Lifecycle.DECLARED,
                1, null, List.of(), null, null).context());
    }

    @Test void definitionCarriesContextButRejectsAnotherSiegeOrChangedClaimMask() {
        var projection = projection(1, List.of(claim()));
        var definition = definition(projection);
        assertEquals(projection, new Protocol.Assignment(definition, "eu", "eu-1", 1).context());
        assertEquals(definition, Protocol.JSON.fromJson(Protocol.JSON.toJson(definition), Protocol.Definition.class));
        assertThrows(IllegalArgumentException.class, () -> definition(new TownyContext.Projection(UUID.randomUUID(),
                1, 1, projection.claims(), projection.towns(), projection.nations(), projection.residents(), settings(), Map.of())));
        assertThrows(IllegalArgumentException.class, () -> definition(projection(1, List.of())));
    }

    private TownyContext.Claim claim() {
        var permissions = new TownyContext.Permissions(Set.of(TownyContext.Relation.RESIDENT), Set.of(), Set.of(), Set.of());
        return new TownyContext.Claim(town, null, 0, 0, 16, "residential", permissions, Set.of(), false, true, false, false);
    }

    private TownyContext.Settings settings() { return new TownyContext.Settings(true, true, true, true, true, false, false, false, true); }

    private TownyContext.Projection projection(long revision, List<TownyContext.Claim> claims) {
        return new TownyContext.Projection(siege, revision, revision, claims,
                List.of(new TownyContext.Town(town, "Town", nation, player, Set.of(player), Set.of(), false, false)),
                List.of(new TownyContext.Nation(nation, "Nation", Set.of(town), Set.of(), Set.of())),
                List.of(new TownyContext.Resident(player, "Player", town, Set.of(), Set.of(), Set.of(), true, true, true, true, true)),
                settings(), Map.of("message", "SiegeWar"));
    }

    private Protocol.Definition definition(TownyContext.Projection context) {
        var snapshot = new Protocol.Snapshot(UUID.randomUUID(), "a".repeat(64), 1,
                new Protocol.Bounds(UUID.randomUUID(), 0, 0, 0, 64, 64, 64),
                List.of(new Protocol.Claim(town, 0, 0, 16, false, true)), 1);
        var rules = new SiegeEngine.Rules(100, 100, 1, 1, 1, 1, false, 1, SiegeEngine.Aggregation.NET, 1);
        return new Protocol.Definition(siege, town, nation, null, "Town", "Nation", "test:normal", snapshot,
                20, 20, 20, 5, -4, 60, rules, 0, 0, true, "test:outcome", Map.of(), context);
    }
}
