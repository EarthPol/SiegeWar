package com.earthpol.siege.control;

import com.earthpol.siege.towny.TownyContext;
import com.earthpol.siege.towny.TownyProjectionAdapter;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ProtocolFingerprintTest {
    private final UUID siege = UUID.randomUUID(), town = UUID.randomUUID();

    @Test void compactProjectionMatchesLegacyIdentityWithoutAcceptingChangedPolicy() {
        TownyContext.Projection value = projection();
        String legacy = Protocol.fingerprint(TownyProjectionAdapter.legacyJson(value, Protocol.JSON));
        assertNotEquals(legacy, Protocol.fingerprint(value));
        assertTrue(Protocol.matchesFingerprint(value, legacy));
        assertTrue(Protocol.matchesFingerprint(value, Protocol.fingerprint(value)));
        JsonObject changed = Protocol.JSON.toJsonTree(value).getAsJsonObject();
        changed.getAsJsonArray("claimProfiles").get(0).getAsJsonObject().addProperty("pvp", false);
        assertFalse(Protocol.matchesFingerprint(changed, legacy));
    }

    @Test void nestedRequestJsonPayloadMatchesItsOriginalExpandedReceipt() {
        TownyContext.Projection value = projection();
        JsonObject payload = new JsonObject();
        payload.add("context", Protocol.JSON.toJsonTree(value));
        JsonArray nested = new JsonArray(); nested.add(Protocol.JSON.toJsonTree(value));
        payload.add("nested", nested);
        var request = Protocol.request(UUID.randomUUID(), "GRANT", siege, 10,
                new Protocol.Actor("operator:test", true), payload);
        JsonObject expanded = Protocol.JSON.toJsonTree(request).getAsJsonObject();
        expanded.getAsJsonObject("payload").add("context", TownyProjectionAdapter.legacyJson(value, Protocol.JSON));
        expanded.getAsJsonObject("payload").getAsJsonArray("nested").set(0,
                TownyProjectionAdapter.legacyJson(value, Protocol.JSON));
        String legacy = Protocol.fingerprint(expanded);
        assertTrue(Protocol.matchesFingerprint(request, legacy));
        JsonObject changed = Protocol.JSON.toJsonTree(request).getAsJsonObject();
        changed.getAsJsonObject("payload").getAsJsonObject("context").getAsJsonArray("claimProfiles")
                .get(0).getAsJsonObject().addProperty("ownerId", UUID.randomUUID().toString());
        assertFalse(Protocol.matchesFingerprint(changed, legacy));
    }

    @Test void unrelatedObjectsAndCanonicalObjectOrderingKeepExistingBehavior() {
        JsonObject first = new JsonObject(); first.addProperty("a", 1); first.addProperty("b", 2);
        JsonObject reordered = new JsonObject(); reordered.addProperty("b", 2); reordered.addProperty("a", 1);
        assertTrue(Protocol.matchesFingerprint(reordered, Protocol.fingerprint(first)));
        reordered.addProperty("a", 3);
        assertFalse(Protocol.matchesFingerprint(reordered, Protocol.fingerprint(first)));
    }

    private TownyContext.Projection projection() {
        var permissions = new TownyContext.Permissions(Set.of(TownyContext.Relation.RESIDENT), Set.of(), Set.of(), Set.of());
        return new TownyContext.Projection(siege, 1, 100,
                List.of(new TownyContext.Claim(town, null, 0, 0, 16, "residential", permissions, Set.of(),
                        false, true, false, false, Map.of(), Set.of(), Set.of("CHEST"), Set.of("ENDER_PEARL"))),
                List.of(new TownyContext.Town(town, "Paris", null, null, Set.of(), Set.of(), false, false)),
                List.of(), List.of(), new TownyContext.Settings(true, true, true, true, true, false, false, false, true),
                Map.of("message", "SiegeWar"));
    }
}
