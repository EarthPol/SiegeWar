package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;

import java.io.IOException;
import java.util.Objects;

/** Recovery verifies existing images and ownership; it never imports or recreates inventory. */
final class CheckpointRecovery {
    record Verified(DurabilityAdapter.Boundary boundary, String receipt) { }

    private CheckpointRecovery() { }

    static Verified verify(CustodyJournal.Entry entry, Custody.View view, Custody.Backend backend,
                           Custody.Payload current, DurabilityAdapter.Recovery proof) throws IOException {
        return verify(entry,view,backend,current,proof,false,false);
    }
    static Verified verify(CustodyJournal.Entry entry,Custody.View view,Custody.Backend backend,
                           Custody.Payload current,DurabilityAdapter.Recovery proof,boolean noImportStamp,boolean noDeathStamp)throws IOException {
        if (view.transfer() != null && view.transfer().discard() != null) {
            String receipt = EscrowDiscard.verifyTerminal(entry, view, backend);
            if (proof != null && proof.boundary() == DurabilityAdapter.Boundary.CLEAN_SHUTDOWN)
                return new Verified(DurabilityAdapter.Boundary.RECOVERY_OBSERVED, receipt);
            if (proof != null && proof.boundary() == DurabilityAdapter.Boundary.RECOVERY_OBSERVED
                    && entry.playerId().equals(proof.playerId()) && entry.transferId().equals(proof.transferId())
                    && Objects.equals(current, entry.after())
                    && Protocol.fingerprint(current).equals(proof.afterFingerprint()))
                return new Verified(DurabilityAdapter.Boundary.RECOVERY_OBSERVED, receipt);
            throw new IOException("Discarded ownership lacks current boot storage evidence");
        }
        if(proof!=null && proof.boundary()==DurabilityAdapter.Boundary.CLEAN_SHUTDOWN
                && proof.receipt()!=null && !proof.receipt().isBlank() && current!=null
                && entry.playerId().equals(view.playerId()) && backend.kind()==Custody.Kind.WORKER) {
            Custody.Transfer transfer=view.transfer();
            if(transfer!=null && entry.stage()==CustodyJournal.Stage.ACTIVATED
                    && entry.transferId().equals(transfer.transferId()) && transfer.phase()==Custody.Phase.COMPLETE
                    && backend.equals(view.owner()) && backend.equals(transfer.destination())
                    && view.ownershipEpoch()==transfer.destinationEpoch()
                    && entry.durability().containsKey(DurabilityAdapter.Boundary.DESTINATION_ACTIVATED)) {
                // The verified final native file image includes later carried loot. Never re-import its old arrival image.
                return new Verified(DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,proof.receipt());
            }
            if(transfer!=null && transfer.reason()==Custody.Reason.DEATH
                    && transfer.phase()==Custody.Phase.RECONCILIATION_REQUIRED) {
                RecoveryObservation.requireHeldRespawn(entry,view,backend,current);
                return new Verified(DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,proof.receipt());
            }
        }
        if (proof == null || !entry.playerId().equals(view.playerId()) || current == null || entry.after() == null
                || !Protocol.fingerprint(current).equals(Protocol.fingerprint(entry.after())) && !UnstagedRecovery.observedEmpty(entry,view.transfer(),current))
            throw new IOException("Recovered player image differs from the acknowledged checkpoint");
        var boundary = switch (entry.stage()) {
            case EXPORT_READY -> DurabilityAdapter.Boundary.SOURCE_BEFORE;
            case IMPORT_READY -> DurabilityAdapter.Boundary.RECOVERY_OBSERVED;
            case EXPORTED, RELEASED -> DurabilityAdapter.Boundary.SOURCE_DRAINED;
            case STAGED -> DurabilityAdapter.Boundary.DESTINATION_STAGED;
            case ACTIVATED -> DurabilityAdapter.Boundary.DESTINATION_ACTIVATED;
            case DEATH_SAVED -> DurabilityAdapter.Boundary.DEATH_AFTER;
            default -> throw new IOException("Interrupted mutation has no completed storage boundary");
        };
        Custody.Transfer transfer = view.transfer();
        if (entry.stage() == CustodyJournal.Stage.DEATH_SAVED) {
            if (backend.kind() != Custody.Kind.WORKER || !backend.equals(view.owner()) || entry.deathId() == null
                    || transfer == null || transfer.phase() != Custody.Phase.COMPLETE)
                throw new IOException("Death recovery does not match the current worker ownership");
        } else {
            if (transfer == null || !entry.transferId().equals(transfer.transferId())
                    || transfer.phase() == Custody.Phase.RECONCILIATION_REQUIRED)
                throw new IOException("Recovered journal does not identify the current custody transfer");
            if(entry.stage()==CustodyJournal.Stage.IMPORT_READY) {
                if(transfer.reason()!=Custody.Reason.ENTRY || transfer.phase()!=Custody.Phase.ESCROWED
                        || transfer.source().kind()!=Custody.Kind.TOWNY || backend.kind()!=Custody.Kind.WORKER
                        || !backend.equals(transfer.destination()) || !noImportStamp || !noDeathStamp
                        || proof.receipt()==null || proof.receipt().isBlank())
                    throw new IOException("Unstaged destination restart does not identify an unstamped escrowed entry");
                UnstagedRecovery.baseline(entry,transfer,current);
            }
            boolean committed = transfer.phase().ordinal() >= Custody.Phase.OWNERSHIP_COMMITTED.ordinal();
            boolean escrow = transfer.reason() == Custody.Reason.CLOSURE_RETURN
                    && transfer.phase().ordinal() >= Custody.Phase.ESCROWED.ordinal() && !committed;
            Custody.Backend owner = committed ? transfer.destination()
                    : escrow ? Custody.Backend.escrow(transfer.source()) : transfer.source();
            long epoch = committed ? transfer.destinationEpoch() : transfer.sourceEpoch() + (escrow ? 1 : 0);
            if (!owner.equals(view.owner()) || epoch != view.ownershipEpoch())
                throw new IOException("Recovered coordinator ownership epoch does not match the transfer");
            boolean source = boundary == DurabilityAdapter.Boundary.SOURCE_DRAINED || boundary == DurabilityAdapter.Boundary.SOURCE_BEFORE;
            if (!backend.equals(source ? transfer.source() : transfer.destination()))
                throw new IOException("Recovered image belongs to another custody backend");
            if (entry.stage() == CustodyJournal.Stage.RELEASED
                    && transfer.phase().ordinal() < Custody.Phase.ESCROWED.ordinal()
                    || entry.stage() == CustodyJournal.Stage.STAGED
                    && (transfer.phase().ordinal() < Custody.Phase.ESCROWED.ordinal()
                    || transfer.phase().ordinal() > Custody.Phase.OWNERSHIP_COMMITTED.ordinal())
                    || entry.stage() == CustodyJournal.Stage.ACTIVATED && !committed)
                throw new IOException("Recovered local stage contradicts the coordinator phase");
            if(entry.stage()==CustodyJournal.Stage.EXPORT_READY && transfer.phase()!=Custody.Phase.REQUESTED)
                throw new IOException("Unstarted export retry no longer belongs to its original requested phase");
        }
        String receipt = entry.durability().get(boundary);
        if (receipt == null) {
            Custody.Payload before = boundary == DurabilityAdapter.Boundary.SOURCE_DRAINED ? entry.payload() : entry.before();
            if (proof.boundary() != boundary || !Objects.equals(proof.playerId(), entry.playerId())
                    || !Objects.equals(proof.transferId(), entry.transferId()) || before == null
                    || !Objects.equals(proof.beforeFingerprint(), Protocol.fingerprint(before))
                    || !Objects.equals(proof.afterFingerprint(), Protocol.fingerprint(entry.after())))
                throw new IOException("The missing storage acknowledgment is not supplied by the verified latest receipt");
            receipt = proof.receipt();
        }
        return new Verified(boundary, receipt);
    }
}
