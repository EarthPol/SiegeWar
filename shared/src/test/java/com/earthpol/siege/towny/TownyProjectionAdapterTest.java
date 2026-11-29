package com.earthpol.siege.towny;

import com.earthpol.siege.control.Protocol;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class TownyProjectionAdapterTest {
    private final UUID siege = UUID.randomUUID(), town = UUID.randomUUID(), player = UUID.randomUUID();

    @Test void largeRepeatedProfilesStayLosslessAndSmallAcrossProtocolAndPlainGson() {
        var materials = new LinkedHashSet<String>();
        IntStream.range(0, 400).forEach(i -> materials.add("MATERIAL_" + i));
        var claims = new ArrayList<TownyContext.Claim>();
        for (int i = 0; i < 1263; i++) claims.add(claim(i * 16, materials, i == 0 ? player : null));
        var value = projection(claims);
        byte[] expanded = TownyProjectionAdapter.legacyJson(value, Protocol.JSON).toString().getBytes(StandardCharsets.UTF_8);
        String encoded = Protocol.JSON.toJson(value);
        byte[] compact = encoded.getBytes(StandardCharsets.UTF_8);
        assertTrue(compact.length < expanded.length / 30, compact.length + " vs " + expanded.length);
        assertEquals(2, Protocol.JSON.toJsonTree(value).getAsJsonObject().getAsJsonArray("claimProfiles").size());
        var decoded = new Gson().fromJson(encoded, TownyContext.Projection.class);
        assertEquals(value, decoded);
        assertEquals(value, Protocol.JSON.fromJson(encoded, TownyContext.Projection.class));
        assertSame(decoded.claims().get(1).switchMaterials(), decoded.claims().get(2).switchMaterials());
        assertThrows(UnsupportedOperationException.class, () -> decoded.claims().get(1).switchMaterials().clear());
    }

    @Test void expandedLegacyRecordsRemainReadableWithIdenticalProtectionAndLegacyShape() {
        var value = projection(List.of(claim(-16, Set.of("CHEST"), player), claim(16, Set.of("LEVER"), null)));
        var legacy = TownyProjectionAdapter.legacyJson(value, Protocol.JSON).getAsJsonObject();
        assertFalse(legacy.has("claimFormat"));
        assertTrue(legacy.getAsJsonArray("claims").get(0).getAsJsonObject().has("permissions"));
        var decoded = Protocol.JSON.fromJson(legacy, TownyContext.Projection.class);
        assertEquals(value, decoded);
        assertEquals(value.protectionFingerprint(), decoded.protectionFingerprint());
        assertEquals(legacy, TownyProjectionAdapter.legacyJson(decoded, Protocol.JSON));
    }

    @Test void referencedClaimsCanPrecedeTheirProfileTable() {
        var value = projection(List.of(claim(0, Set.of("CHEST"), null)));
        JsonObject encoded = Protocol.JSON.toJsonTree(value).getAsJsonObject();
        JsonObject reordered = new JsonObject();
        reordered.add("claims", encoded.remove("claims"));
        encoded.entrySet().forEach(entry -> reordered.add(entry.getKey(), entry.getValue()));
        assertEquals(value, Protocol.JSON.fromJson(reordered, TownyContext.Projection.class));
    }

    @Test void incompleteUnknownAndInvalidProfileReferencesFailClosed() {
        var value = projection(List.of(claim(0, Set.of("CHEST"), null)));
        JsonObject encoded = Protocol.JSON.toJsonTree(value).getAsJsonObject();
        for (int invalid : new int[]{-1, 1, Integer.MAX_VALUE}) {
            JsonObject changed = encoded.deepCopy();
            changed.getAsJsonArray("claims").get(0).getAsJsonObject().addProperty("profile", invalid);
            assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(changed, TownyContext.Projection.class));
        }
        JsonObject noTable = encoded.deepCopy(); noTable.remove("claimProfiles");
        assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(noTable, TownyContext.Projection.class));
        JsonObject fractional = encoded.deepCopy();
        fractional.getAsJsonArray("claims").get(0).getAsJsonObject().addProperty("profile", 0.5);
        assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(fractional, TownyContext.Projection.class));
        JsonObject future = encoded.deepCopy(); future.addProperty("claimFormat", 2);
        assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(future, TownyContext.Projection.class));
        JsonObject mixed = encoded.deepCopy();
        mixed.getAsJsonArray("claims").set(0, TownyProjectionAdapter.legacyJson(value, Protocol.JSON)
                .getAsJsonObject().getAsJsonArray("claims").get(0));
        assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(mixed, TownyContext.Projection.class));
    }

    @Test void duplicateClaimCoordinatesAndMissingTownFactsStillFail() {
        JsonObject encoded = Protocol.JSON.toJsonTree(projection(List.of(claim(0, Set.of("CHEST"), null)))).getAsJsonObject();
        JsonObject duplicate = encoded.deepCopy();
        duplicate.getAsJsonArray("claims").add(duplicate.getAsJsonArray("claims").get(0).deepCopy());
        assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(duplicate, TownyContext.Projection.class));
        encoded.getAsJsonArray("towns").remove(0);
        assertThrows(RuntimeException.class, () -> Protocol.JSON.fromJson(encoded, TownyContext.Projection.class));
    }

    private TownyContext.Claim claim(int x, Set<String> materials, UUID owner) {
        return new TownyContext.Claim(town, owner, x, -16, 16, "residential",
                new TownyContext.Permissions(Set.of(TownyContext.Relation.RESIDENT), Set.of(TownyContext.Relation.NATION),
                        Set.of(TownyContext.Relation.ALLY), Set.of(TownyContext.Relation.OUTSIDER)), Set.of(player),
                false, true, false, true, Map.of(player, Map.of(TownyContext.Action.BUILD, false)),
                Set.of("STONE"), materials, Set.of("ENDER_PEARL"));
    }

    private TownyContext.Projection projection(List<TownyContext.Claim> claims) {
        return new TownyContext.Projection(siege, 2, 10, claims,
                List.of(new TownyContext.Town(town, "Paris", null, player, Set.of(player), Set.of(), false, false)),
                List.of(), List.of(new TownyContext.Resident(player, "Player", town, Set.of(), Set.of(), Set.of(),
                true, false, true, false, true)),
                new TownyContext.Settings(true, true, true, true, true, false, false, false, true),
                Map.of("message", "SiegeWar"));
    }
}
