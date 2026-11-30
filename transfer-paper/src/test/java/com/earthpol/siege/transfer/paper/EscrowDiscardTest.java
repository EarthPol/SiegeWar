package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class EscrowDiscardTest {
    private final UUID player = UUID.randomUUID();
    private final UUID prior = UUID.randomUUID();
    private final UUID closure = UUID.randomUUID();
    private final UUID siege = UUID.randomUUID();
    private final Custody.Backend towny = Custody.Backend.towny();
    private final Custody.Backend worker = new Custody.Backend(Custody.Kind.WORKER, "worker", siege, 1);
    private final Custody.Payload empty = image(false);
    private final Custody.Payload loot = image(true);

    @TempDir Path directory;

    private static Custody.Payload image(boolean occupied) {
        var bytes = ByteBuffer.allocate(4 * 43).putInt(42).putInt(occupied ? 1 : 0).array();
        return new Custody.Payload("paper-item-nbt-v1", "26.2", 4903, Base64.getEncoder().encodeToString(bytes),
                Map.of("adapters", PlayerCodec.STANDARD, PlayerCodec.STANDARD, "{}"));
    }

    private Custody.Transfer transfer(Custody.Phase phase, Custody.Payload payload, Custody.DiscardAudit discard) {
        return new Custody.Transfer(closure, player, siege, Custody.Reason.CLOSURE_RETURN, null,
                worker, towny, 3, 5, phase, payload, Map.of(), 1, null, discard);
    }

    @Test void checksNativeBaselineAndKeepsDiscardReceiptStableEvenAfterRestart() throws Exception {
        var plan = new Custody.RecoveryPlan(UUID.randomUUID(), player, closure, 4, Custody.Phase.ESCROWED,
                List.of(towny), List.of(), Custody.RecoveryStatus.WAITING, "Pending checkpoint", 1, null, null, "Requested");
        var held = new Custody.View(player, Custody.Backend.escrow(worker), 4,
                transfer(Custody.Phase.RECONCILIATION_REQUIRED, loot, null));

        CustodyJournal.Entry released;
        CustodyJournal.Entry ready;
        try (var journal = new CustodyJournal(directory)) {
            journal.record(player, prior, CustodyJournal.Stage.RELEASED, loot, loot, null, empty);
            released = journal.acknowledge(player, prior, DurabilityAdapter.Boundary.SOURCE_DRAINED, "previous-source-drain");
            EscrowDiscard.verifyObservation(plan, held, towny, released, empty, true);
            assertThrows(IOException.class, () -> EscrowDiscard.verifyObservation(plan, held, towny, released, loot, true));
            assertThrows(IOException.class, () -> EscrowDiscard.verifyObservation(plan, held, towny, released, empty, false));
            assertThrows(IOException.class, () -> journal.observeDiscard(player, closure, released, empty, ""));
            ready = journal.observeDiscard(player, closure, released, empty, "genuine-native-observation");
            assertNull(ready.payload(), "Discard may not write original escrow to the destination journal");
            assertEquals(released, journal.history(prior).orElseThrow(), "Retain prior source history");
            assertEquals(released, journal.get(player).orElseThrow(), "Prepare cannot replace the canonical player journal");
        }

        try (var journal = new CustodyJournal(directory)) {
            assertEquals(released, journal.get(player).orElseThrow());
            assertEquals(ready, journal.history(closure).orElseThrow());
            EscrowDiscard.verifyObservation(plan, held, towny, released, empty, true);
            assertEquals(ready, journal.observeDiscard(player, closure, released, empty, "fresh-observation"));
            String fingerprint = Protocol.fingerprint(empty);
            var proof = new Custody.RecoveryProof(plan.planId(), player, closure, 4, towny, true, "DISCARD_READY",
                    ready.receipt(), "fresh-observation", fingerprint, fingerprint, Protocol.fingerprint(loot), "Verified", 1);
            var audit = new Custody.DiscardAudit(plan.planId(), Protocol.fingerprint(loot), "Requested", proof,
                    new Custody.RecoveryAudit("admin", UUID.randomUUID(), 1),
                    new Custody.RecoveryAudit("admin", UUID.randomUUID(), 2));
            var terminal = new Custody.View(player, towny, 5, transfer(Custody.Phase.COMPLETE, null, audit));
            assertEquals("genuine-native-observation", EscrowDiscard.verifyTerminal(ready, terminal, towny));
            assertEquals(ready, journal.publishDiscard(released, ready));
            var current = journal.get(player).orElseThrow();
            assertEquals(ready, current);
            assertThrows(IOException.class, () -> journal.observeDiscard(player, closure, released, empty, "stale"));
            assertThrows(IOException.class, () -> EscrowDiscard.verifyTerminal(released, terminal, towny));
            assertThrows(IOException.class, () -> EscrowDiscard.verifyTerminal(current,
                    new Custody.View(player, towny, 4, terminal.transfer()), towny));
            var clean = new DurabilityAdapter.Recovery("positive-global", DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,
                    null, null, null, null);
            assertNotNull(CheckpointRecovery.verify(current, terminal, towny, loot, clean),
                    "Normal later Towny inventory survives a clean restart");
            assertThrows(IOException.class, () -> CheckpointRecovery.verify(current, terminal, towny, empty, null));
        }
    }
}
