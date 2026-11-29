package com.earthpol.siege.custody;

import com.earthpol.siege.control.Protocol;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CustodyTest {
    @Test void preservesOpaqueNestedItemsAndExactVersionAcrossWire() {
        byte[] items = new byte[] { 0, 1, 127, -1, 0, 34 };
        var payload = new Custody.Payload("paper-items-v1", "1.21.8", 4440,
                Base64.getEncoder().encodeToString(items), Map.of("experience", "42", "effects", "[]"));
        assertEquals(payload, Protocol.JSON.fromJson(Protocol.JSON.toJson(payload), Custody.Payload.class));
        assertArrayEquals(items, Base64.getDecoder().decode(payload.itemsBase64()));
    }
    @Test void rejectsOversizedOrAmbiguousCustodyDescriptors() {
        assertThrows(IllegalArgumentException.class, () -> new Custody.Payload("paper", "1.21.8", 1,
                Base64.getEncoder().encodeToString(new byte[Custody.MAX_ITEMS_BYTES + 1]), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Custody.Payload("paper", "1.21.8", 1, "",
                Map.of("data", "x".repeat(Custody.MAX_STATE_BYTES))));
        assertThrows(IllegalArgumentException.class, () -> new Custody.Backend(Custody.Kind.TOWNY, "worker", null, 0));
        assertThrows(IllegalArgumentException.class, () -> new Custody.Begin(UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID(), Custody.Reason.DEATH, 0, 1, null, false, null));
    }
}
