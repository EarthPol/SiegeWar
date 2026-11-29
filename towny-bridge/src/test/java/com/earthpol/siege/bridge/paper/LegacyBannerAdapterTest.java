package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.api.TownySiegeApi.Declaration;
import com.gmail.goosius.siegewar.events.SiegeInstanceTakeoverEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LegacyBannerAdapterTest {
    @TempDir Path directory;
    private final UUID town = UUID.randomUUID();

    private Declaration declaration() {
        return new Declaration(UUID.randomUUID(), UUID.randomUUID(), town, UUID.randomUUID(),
                "siegewar:conquest", UUID.randomUUID(), 1, 64, 2, null, Map.of());
    }

    @Test void handledTakeoverCannotBeReassignedOrReleased() {
        var claim = new SiegeInstanceTakeoverEvent.Claim();
        Object owner = new Object();
        assertFalse(claim.isHandled());
        claim.takeOver(owner);
        assertTrue(claim.isHandled());
        assertDoesNotThrow(() -> claim.takeOver(owner));
        assertThrows(IllegalStateException.class, () -> claim.takeOver(new Object()));
        assertTrue(claim.isHandled());
    }

    @Test void repeatedAndRestartedBannersKeepTheOriginalDeclarationIdentity() throws Exception {
        Declaration first = declaration();
        try (var reservations = new LegacyBannerAdapter.Reservations(directory)) {
            assertTrue(reservations.reserve(first).created());
            var repeated = reservations.reserve(declaration());
            assertFalse(repeated.created());
            assertEquals(first, repeated.reservation().declaration());
        }
        try (var reservations = new LegacyBannerAdapter.Reservations(directory)) {
            var repeated = reservations.reserve(declaration());
            assertFalse(repeated.created());
            assertEquals(first, repeated.reservation().declaration());
        }
    }

    @Test void failedCaptureStaysReservedUntilExplicitSettledCompletion() throws Exception {
        Declaration first = declaration();
        try (var reservations = new LegacyBannerAdapter.Reservations(directory)) {
            reservations.reserve(first);
            reservations.failed(first.declarationId(), "capture failed");
            var blocked = reservations.reserve(declaration());
            assertFalse(blocked.created());
            assertEquals("capture failed", blocked.reservation().error());
            reservations.complete(UUID.randomUUID());
            assertFalse(reservations.reserve(declaration()).created());
            reservations.complete(first.declarationId());
            Declaration next = declaration();
            assertTrue(reservations.reserve(next).created());
            assertEquals(next, reservations.reserve(declaration()).reservation().declaration());
        }
    }
}
