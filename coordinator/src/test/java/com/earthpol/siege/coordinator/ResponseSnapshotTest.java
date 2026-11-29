package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ResponseSnapshotTest {
    @Test
    void repeatedLegacyGraphsCompressWithoutChangingReplayJson() throws Exception {
        String repeated = "claim-permissions-and-material-list-".repeat(30_000);
        Protocol.Response original = Protocol.Response.ok(41, java.util.Map.of("frozen", repeated, "current", repeated));
        ResponseSnapshot snapshot = ResponseSnapshot.capture(original);
        assertFalse(snapshot.legacy());
        String stored = Protocol.JSON.toJson(snapshot);
        assertTrue(stored.length() < repeated.length() / 50, "Cold replay history should not store expanded graphs");
        assertEquals(original, Protocol.JSON.fromJson(stored, ResponseSnapshot.class).response());
    }

    @Test
    void streamsLegacyResponseAndRetainsNullNumbersUnicodeAndNestedFields() throws Exception {
        String legacy = "{\"accepted\":true,\"code\":\"OK\",\"message\":\"\",\"revision\":42,"
                + "\"data\":{\"unicode\":\"İstanbul <>&='\",\"numbers\":[1,1.00,1e12],\"nullable\":null,\"nested\":[{\"x\":true}]}}";
        ResponseSnapshot snapshot = Protocol.JSON.fromJson(legacy, ResponseSnapshot.class);
        assertTrue(snapshot.legacy());
        Protocol.Response expected = Protocol.JSON.fromJson(legacy, Protocol.Response.class);
        assertEquals(expected, snapshot.response());
        String stored = Protocol.JSON.toJson(snapshot);
        assertEquals(java.util.Set.of("gzip"), JsonParser.parseString(stored).getAsJsonObject().keySet());
        assertEquals(expected, Protocol.JSON.fromJson(stored, ResponseSnapshot.class).response());
        assertFalse(Protocol.JSON.fromJson(stored, ResponseSnapshot.class).legacy());
    }

    @Test
    void rejectsMalformedCompressedHistoryRatherThanInventingAReceipt() {
        assertThrows(com.google.gson.JsonParseException.class,
                () -> Protocol.JSON.fromJson("{\"gzip\":\"not-base64\"}", ResponseSnapshot.class));
        assertThrows(com.google.gson.JsonParseException.class,
                () -> Protocol.JSON.fromJson("{\"gzip\":\"e30=\"}", ResponseSnapshot.class));
    }
}
