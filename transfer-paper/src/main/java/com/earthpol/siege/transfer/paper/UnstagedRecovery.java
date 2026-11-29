package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import java.io.IOException;
import java.util.Objects;
import java.util.UUID;

/** A typed administrator recovery may observe a first destination before any import was attempted. */
final class UnstagedRecovery {
    private UnstagedRecovery() { }
    /** New admissions after this boot do not claim membership in the previous boot's native checkpoint. */
    static boolean freshArrival(Custody.View view,Custody.Backend backend,Custody.Payload current,
                                long startedAtMillis,boolean noImportStamp,boolean noDeathStamp) {
        if(view==null || backend==null || startedAtMillis<=0)return false;
        var transfer=view.transfer();
        return transfer!=null && transfer.reason()==Custody.Reason.ENTRY && transfer.phase()==Custody.Phase.ESCROWED
                && transfer.createdAtMillis()>=startedAtMillis && transfer.playerId().equals(view.playerId())
                && transfer.source().kind()==Custody.Kind.TOWNY && transfer.source().equals(view.owner())
                && view.ownershipEpoch()==transfer.sourceEpoch() && backend.kind()==Custody.Kind.WORKER
                && backend.equals(transfer.destination()) && backend.siegeId().equals(transfer.siegeId())
                && transfer.payload()!=null && noImportStamp && noDeathStamp && PlayerCodec.emptyCarried(current);
    }
    static UUID importedTransfer(String stamp)throws IOException {
        if(stamp==null)return null;
        if(!stamp.matches("[0-9a-f-]{36}:[0-9a-f]{64}"))throw new IOException("Previous import stamp is malformed");
        try{return UUID.fromString(stamp.substring(0,36));}
        catch(IllegalArgumentException error){throw new IOException("Previous import transfer is invalid",error);}
    }
    /** A new escrow can reuse only the exact positively drained, cold-verified destination baseline. */
    static void freshReturning(CustodyJournal.Entry previous,CustodyJournal.Entry imported,Custody.View view,
                               Custody.Backend backend,Custody.Payload current,long startedAtMillis,
                               String importStamp,UUID deathStamp,boolean coldCovered)throws IOException {
        if(!freshArrival(view,backend,current,startedAtMillis,true,true))throw new IOException("Returning entry is not a fresh Towny-owned escrow");
        releasedBaseline(previous,imported,view,importStamp,deathStamp,coldCovered);
    }
    /** An explicit held-entry plan can observe an old drained destination without requiring a new post-boot admission. */
    static void returningRecovery(CustodyJournal.Entry previous,CustodyJournal.Entry imported,Custody.RecoveryPlan plan,Custody.View view,
                                  Custody.Backend backend,Custody.Payload current,String importStamp,UUID deathStamp,boolean coldCovered)throws IOException {
        verify(plan,view,backend,current,true,true);
        releasedBaseline(previous,imported,view,importStamp,deathStamp,coldCovered);
    }
    private static void releasedBaseline(CustodyJournal.Entry previous,CustodyJournal.Entry imported,Custody.View view,
                                         String importStamp,UUID deathStamp,boolean coldCovered)throws IOException {
        if(!coldCovered || previous==null || previous.stage()!=CustodyJournal.Stage.RELEASED
                || !previous.playerId().equals(view.playerId()) || previous.transferId().equals(view.transfer().transferId())
                || !previous.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || previous.after()==null || !PlayerCodec.emptyCarried(previous.after()))
            throw new IOException("Returning destination does not match its verified released empty baseline");
        resolvedImport(imported,view,importStamp);
        resolvedDeath(previous,view,deathStamp);
    }
    /** Retry only the new empty IMPORT_READY WAL if a crash preceded clearing its resolved old markers. */
    static void returningReady(CustodyJournal.Entry entry,CustodyJournal.Entry imported,CustodyJournal.Entry death,
                               Custody.RecoveryPlan plan,Custody.View view,Custody.Backend backend,Custody.Payload current,
                               String importStamp,UUID deathStamp,boolean coldCovered)throws IOException {
        verify(plan,view,backend,current,true,true);
        if(!coldCovered || entry==null || !PlayerCodec.emptyCarried(entry.before()))throw new IOException("Returning import baseline lacks its native empty proof");
        baseline(entry,view.transfer(),entry.after());
        resolvedImport(imported,view,importStamp);resolvedDeath(death,view,deathStamp);
    }
    private static void resolvedImport(CustodyJournal.Entry imported,Custody.View view,String importStamp)throws IOException {
        if(importStamp!=null && (imported==null || imported.stage()!=CustodyJournal.Stage.ACTIVATED
                || !imported.playerId().equals(view.playerId())
                || imported.transferId().equals(view.transfer().transferId())
                || !Objects.equals(importStamp,imported.transferId()+":"+imported.fingerprint())
                || !imported.durability().containsKey(DurabilityAdapter.Boundary.DESTINATION_ACTIVATED)))
            throw new IOException("Returning destination import stamp lacks its exact completed history");
    }
    private static void resolvedDeath(CustodyJournal.Entry previous,Custody.View view,UUID deathStamp)throws IOException {
        if(deathStamp!=null && (previous==null || previous.stage()!=CustodyJournal.Stage.RELEASED
                || !previous.playerId().equals(view.playerId()) || previous.transferId().equals(view.transfer().transferId())
                || !Objects.equals(deathStamp,previous.transferId()) || !Objects.equals(deathStamp,previous.deathId())
                || previous.after()==null || !PlayerCodec.emptyCarried(previous.after())
                || !previous.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || !previous.durability().containsKey(DurabilityAdapter.Boundary.DEATH_BEFORE)
                || !previous.durability().containsKey(DurabilityAdapter.Boundary.DEATH_AFTER)))
            throw new IOException("Returning destination death stamp lacks its exact saved death history");
    }
    static void verify(Custody.RecoveryPlan plan,Custody.View view,Custody.Backend backend,
                       Custody.Payload current,boolean noImportStamp,boolean noDeathStamp)throws IOException {
        var transfer=view.transfer();
        if(transfer==null || transfer.reason()!=Custody.Reason.ENTRY || transfer.phase()!=Custody.Phase.RECONCILIATION_REQUIRED
                || plan.resumePhase()!=Custody.Phase.ESCROWED || !plan.playerId().equals(view.playerId())
                || !plan.transferId().equals(transfer.transferId()) || !transfer.playerId().equals(view.playerId()) || plan.ownershipEpoch()!=view.ownershipEpoch()
                || !plan.requiredBackends().contains(backend) || !backend.equals(transfer.destination())
                || backend.kind()!=Custody.Kind.WORKER || transfer.source().kind()!=Custody.Kind.TOWNY
                || !transfer.source().equals(view.owner()) || view.ownershipEpoch()!=transfer.sourceEpoch()
                || transfer.payload()==null || !noImportStamp || !noDeathStamp || !PlayerCodec.emptyCarried(current))
            throw new IOException("Never-imported recovery requires the exact held entry and an unstamped asset-free destination");
    }
    static void baseline(CustodyJournal.Entry entry,Custody.Transfer transfer,Custody.Payload current)throws IOException {
        if(entry.stage()!=CustodyJournal.Stage.IMPORT_READY || !entry.playerId().equals(transfer.playerId()) || !entry.transferId().equals(transfer.transferId())
                || !Objects.equals(entry.fingerprint(),Protocol.fingerprint(transfer.payload())) || entry.after()==null
                || !PlayerCodec.emptyCarried(current) || !Protocol.fingerprint(entry.after()).equals(Protocol.fingerprint(current)) && !observedEmpty(entry,transfer,current))
            throw new IOException("Never-imported destination differs from its recorded empty baseline");
    }
    /** A positive typed empty observation covers carried assets; native login may reset unrelated abilities or tick state. */
    static boolean observedEmpty(CustodyJournal.Entry entry,Custody.Transfer transfer,Custody.Payload current) {
        if(entry==null || transfer==null || entry.stage()!=CustodyJournal.Stage.IMPORT_READY
                || !entry.playerId().equals(transfer.playerId()) || !entry.transferId().equals(transfer.transferId())
                || transfer.reason()!=Custody.Reason.ENTRY || !Objects.equals(entry.fingerprint(),Protocol.fingerprint(transfer.payload())))return false;
        String receipt=entry.durability().get(DurabilityAdapter.Boundary.RECOVERY_OBSERVED);
        return receipt!=null && !receipt.isBlank() && PlayerCodec.emptyCarried(entry.before())
                && PlayerCodec.emptyCarried(entry.after()) && PlayerCodec.emptyCarried(current);
    }
}
