package com.earthpol.siege.bridge;

import com.earthpol.siege.bridge.api.PolicyRegistry;
import com.earthpol.siege.bridge.api.TownySiegeApi;
import com.earthpol.siege.bridge.persistence.CommandOutbox;
import com.earthpol.siege.bridge.persistence.DeclarationJournal;
import com.earthpol.siege.bridge.persistence.EffectJournal;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BridgeDurabilityTest {
    @TempDir Path temporary;

    @Test void requiredPoliciesDenyWhenMissingThrowingOrUnregistered() {
        PolicyRegistry registry = new PolicyRegistry(); Object owner = new Object();
        assertFalse(registry.evaluate(Set.of("test:required"), null).allowed());
        registry.register(owner, "test:required", context -> PolicyRegistry.Decision.allow());
        assertTrue(registry.evaluate(Set.of("test:required"), null).allowed());
        assertThrows(IllegalArgumentException.class, () -> registry.register(new Object(), "test:required", context -> PolicyRegistry.Decision.allow()));
        registry.register(owner, "test:required", context -> { throw new IllegalStateException("unavailable"); });
        assertFalse(registry.evaluate(Set.of("test:required"), null).allowed());
        registry.unregisterOwner(owner);
        assertFalse(registry.evaluate(Set.of("test:required"), null).allowed());
    }

    @Test void interruptedEconomyCallRequiresReconciliationWithoutAnotherInvocation() throws Exception {
        UUID id = UUID.randomUUID(), siege = UUID.randomUUID(), account = UUID.randomUUID();
        Path path = temporary.resolve("effects");
        try (EffectJournal journal = new EffectJournal(path)) {
            journal.ensure(id, siege, EffectJournal.Kind.PAYOUT, account, 12_345);
            assertEquals(EffectJournal.Status.CALLING, journal.begin(id).status());
        }
        try (EffectJournal journal = new EffectJournal(path)) {
            assertEquals(EffectJournal.Status.RECONCILIATION_REQUIRED, journal.get(id).status());
            assertEquals(EffectJournal.Status.RECONCILIATION_REQUIRED, journal.begin(id).status());
            assertEquals(12_345, journal.get(id).minorUnits());
            assertThrows(IllegalStateException.class, () -> journal.complete(id, "unproven"));
        }
    }

    @Test void completedEffectsSurviveRestartAndRejectConflictingIdentity() throws Exception {
        UUID id = UUID.randomUUID(), siege = UUID.randomUUID(), account = UUID.randomUUID();
        Path path = temporary.resolve("effects");
        try (EffectJournal journal = new EffectJournal(path)) {
            journal.ensure(id, siege, EffectJournal.Kind.RESERVATION, account, 101);
            journal.begin(id); journal.complete(id, "transaction confirmed");
        }
        try (EffectJournal journal = new EffectJournal(path)) {
            assertEquals(EffectJournal.Status.APPLIED, journal.begin(id).status());
            assertThrows(IllegalArgumentException.class, () -> journal.ensure(id, siege, EffectJournal.Kind.RESERVATION, account, 102));
        }
    }

    @Test void idempotentMetadataCanResumeAfterInterruption() throws Exception {
        UUID id = UUID.randomUUID(), siege = UUID.randomUUID(); Path path = temporary.resolve("effects");
        try (EffectJournal journal = new EffectJournal(path)) {
            journal.ensure(id, siege, EffectJournal.Kind.METADATA, null, 0); journal.begin(id);
        }
        try (EffectJournal journal = new EffectJournal(path)) { assertEquals(EffectJournal.Status.PENDING, journal.get(id).status()); }
    }

    @Test void outboxRetainsExactCommandAndActorAcrossRestartAndAcknowledgement() throws Exception {
        UUID id = UUID.randomUUID(), siege = UUID.randomUUID(); Path path = temporary.resolve("outbox");
        Protocol.Request request = Protocol.request(id, "REGION", siege, -1,
                new Protocol.Actor("administrator", true), new Protocol.RegionChoice("us-west"));
        try (CommandOutbox outbox = new CommandOutbox(path)) { outbox.enqueue(request, null, null); }
        try (CommandOutbox outbox = new CommandOutbox(path)) {
            assertEquals(Protocol.fingerprint(request), Protocol.fingerprint(outbox.get(id).request()));
            assertEquals(CommandOutbox.Status.PENDING, outbox.get(id).status());
            outbox.delivered(id, Protocol.Response.ok(7, null));
            assertEquals(CommandOutbox.Status.ACCEPTED, outbox.enqueue(request, null, null).status());
            assertThrows(IllegalArgumentException.class, () -> outbox.enqueue(Protocol.request(id, "RETRY", siege, -1,
                    request.actor(), null), null, null));
        }
    }

    @Test void canonicalOutboxIdentityIgnoresMapSerializationOrder() throws Exception {
        UUID id = UUID.randomUUID();
        Map<String, String> first = new java.util.LinkedHashMap<>(); first.put("a", "1"); first.put("b", "2");
        Map<String, String> second = new java.util.LinkedHashMap<>(); second.put("b", "2"); second.put("a", "1");
        Protocol.Actor actor = Protocol.Actor.system("bridge");
        try (CommandOutbox outbox = new CommandOutbox(temporary.resolve("outbox"))) {
            outbox.enqueue(Protocol.request(id, "TEST", null, -1, actor, first), null, null);
            assertDoesNotThrow(() -> outbox.enqueue(Protocol.request(id, "TEST", null, -1, actor, second), null, null));
        }
    }

    @Test void outboxReplayKeepsOriginalPerSiegeCommandOrder() throws Exception {
        Path path = temporary.resolve("outbox"); UUID siege = UUID.randomUUID();
        try (CommandOutbox outbox = new CommandOutbox(path)) {
            for (String type : java.util.List.of("DECLARE", "REGION", "RETRY"))
                outbox.enqueue(Protocol.request(UUID.randomUUID(), type, siege, -1, Protocol.Actor.system("bridge"), null), null, null);
        }
        try (CommandOutbox outbox = new CommandOutbox(path)) {
            assertEquals(java.util.List.of("DECLARE", "REGION", "RETRY"), outbox.all().stream().map(entry -> entry.request().type()).toList());
        }
    }

    private TownySiegeApi.TypeDefinition type(long chest) {
        return new TownySiegeApi.TypeDefinition(new SiegeEngine.Rules(1_000, 1_000, 1, 1, 1, 1,
                false, 0, SiegeEngine.Aggregation.NET, 1), Set.of(), "test:political", chest, 1_000);
    }
    private TownySiegeApi.Declaration intent(UUID id, UUID town, String type) {
        return new TownySiegeApi.Declaration(id, UUID.randomUUID(), town, UUID.randomUUID(), type,
                UUID.randomUUID(), 0, 64, 0, null, Map.of("purpose", "test"));
    }

    @Test void declarationIdentityRejectsChangedIntentButDoesNotCompareNewLiveConfiguration() throws Exception {
        TownySiegeApi.Declaration intent = intent(UUID.randomUUID(), UUID.randomUUID(), "test:siege");
        try (DeclarationJournal journal = new DeclarationJournal(temporary.resolve("declarations"))) {
            journal.reserve(intent, type(123), Protocol.Actor.system("actor"));
            assertEquals(123, journal.reserve(intent, type(456), Protocol.Actor.system("actor")).type().warChestMinor());
            TownySiegeApi.Declaration changed = new TownySiegeApi.Declaration(intent.declarationId(), intent.actorId(), intent.townId(),
                    intent.attackingNationId(), intent.typeId(), intent.worldId(), 1, 64, 0, null, intent.customData());
            assertThrows(IllegalArgumentException.class, () -> journal.reserve(changed, type(123), Protocol.Actor.system("actor")));
        }
    }

    @Test void targetReservationSurvivesInterruptedCaptureAndBlocksAnotherDeclaration() throws Exception {
        UUID town = UUID.randomUUID(); Path path = temporary.resolve("declarations");
        TownySiegeApi.Declaration first = intent(UUID.randomUUID(), town, "test:siege");
        try (DeclarationJournal journal = new DeclarationJournal(path)) {
            journal.reserve(first, type(0), Protocol.Actor.system("actor"));
            assertThrows(IllegalStateException.class, () -> journal.reserve(intent(UUID.randomUUID(), town, "test:siege"), type(0), Protocol.Actor.system("actor")));
        }
        try (DeclarationJournal journal = new DeclarationJournal(path)) {
            assertEquals(DeclarationJournal.Status.RECONCILIATION_REQUIRED, journal.get(first.declarationId()).status());
            assertThrows(IllegalStateException.class, () -> journal.reserve(intent(UUID.randomUUID(), town, "test:siege"), type(0), Protocol.Actor.system("actor")));
        }
    }
}
