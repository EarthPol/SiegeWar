package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;

import java.io.IOException;
import java.util.Objects;

/** Verifies one closure discard without importing equipment or modifying the saved Towny player. */
final class EscrowDiscard {
    private EscrowDiscard() { }

    static void verifyObservation(Custody.RecoveryPlan plan, Custody.View view, Custody.Backend backend,
                                  CustodyJournal.Entry entry, Custody.Payload current, boolean offline) throws IOException {
        var transfer = view.transfer();
        if (!offline || plan.discardReason() == null || !backend.equals(Custody.Backend.towny())
                || transfer == null || transfer.reason() != Custody.Reason.CLOSURE_RETURN
                || transfer.phase() != Custody.Phase.RECONCILIATION_REQUIRED
                || plan.resumePhase() != Custody.Phase.ESCROWED || !plan.requiredBackends().contains(backend)
                || !backend.equals(transfer.destination()) || transfer.source().kind() != Custody.Kind.WORKER
                || !view.owner().equals(Custody.Backend.escrow(transfer.source()))
                || view.ownershipEpoch() != transfer.sourceEpoch() + 1 || view.ownershipEpoch() != plan.ownershipEpoch()
                || !plan.playerId().equals(view.playerId()) || !plan.transferId().equals(transfer.transferId())
                || transfer.payload() == null || entry == null || !entry.playerId().equals(view.playerId())
                || !PlayerCodec.emptyCarried(current))
            throw new IOException("Discard requires the held closure escrow and its drained offline Towny inventory");
        if (entry.transferId().equals(transfer.transferId())) {
            if (entry.stage() != CustodyJournal.Stage.DISCARD_READY || !Objects.equals(entry.after(), current))
                throw new IOException("The closure already has different local inventory evidence");
        } else if (entry.stage() != CustodyJournal.Stage.RELEASED
                || !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || !PlayerCodec.emptyCarried(entry.after())) {
            throw new IOException("Discard requires the prior durable Towny source drain");
        }
    }

    static void verifyOldImport(Custody.View view, String stamp, CustodyJournal.Entry imported) throws IOException {
        if (stamp == null) return;
        if (imported == null || imported.stage() != CustodyJournal.Stage.ACTIVATED
                || !imported.playerId().equals(view.playerId()) || imported.transferId().equals(view.transfer().transferId())
                || !Objects.equals(stamp, imported.transferId() + ":" + imported.fingerprint())
                || !imported.durability().containsKey(DurabilityAdapter.Boundary.DESTINATION_ACTIVATED))
            throw new IOException("Towny import marker lacks a prior completed transfer receipt");
    }

    static String verifyTerminal(CustodyJournal.Entry entry, Custody.View view,
                                 Custody.Backend backend) throws IOException {
        var transfer = view.transfer();
        var discard = transfer == null ? null : transfer.discard();
        if (discard == null || transfer.phase() != Custody.Phase.COMPLETE
                || transfer.reason() != Custody.Reason.CLOSURE_RETURN || transfer.payload() != null
                || !backend.equals(Custody.Backend.towny()) || !backend.equals(view.owner())
                || !backend.equals(transfer.destination()) || view.ownershipEpoch() != transfer.destinationEpoch()
                || entry == null || !entry.playerId().equals(view.playerId()) || !entry.transferId().equals(transfer.transferId())
                || entry.stage() != CustodyJournal.Stage.DISCARD_READY || entry.payload() != null
                || !PlayerCodec.emptyCarried(entry.after()))
            throw new IOException("Discarded ownership has no matching local escrow settlement");
        var proof = discard.observation();
        String receipt = entry.durability().get(DurabilityAdapter.Boundary.RECOVERY_OBSERVED);
        String fingerprint = Protocol.fingerprint(entry.after());
        if (receipt == null || receipt.isBlank() || proof == null || !proof.ready()
                || !discard.planId().equals(proof.planId()) || !proof.playerId().equals(view.playerId())
                || !proof.transferId().equals(transfer.transferId()) || !proof.backend().equals(backend)
                || proof.ownershipEpoch() != transfer.sourceEpoch() + 1 || !"DISCARD_READY".equals(proof.journalStage())
                || !entry.receipt().equals(proof.journalReceipt()) || !fingerprint.equals(proof.expectedFingerprint())
                || !fingerprint.equals(proof.observedFingerprint())
                || !discard.payloadFingerprint().equals(proof.payloadFingerprint()))
            throw new IOException("Discard audit and native Towny inventory receipts differ");
        return receipt;
    }
}
