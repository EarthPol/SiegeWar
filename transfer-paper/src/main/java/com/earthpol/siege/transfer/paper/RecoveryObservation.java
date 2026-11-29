package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/** Recovery observes a recorded image. It never substitutes the current inventory for missing evidence. */
final class RecoveryObservation {
    record Verified(String stage,Custody.Payload expected,boolean retryExport,boolean sourceBefore) {
        Verified(String stage,Custody.Payload expected,boolean retryExport) {this(stage,expected,retryExport,false);}
    }
    private RecoveryObservation() { }

    static Verified verify(CustodyJournal.Entry entry,Custody.RecoveryPlan plan,Custody.View view,
                           Custody.Backend backend,Custody.Payload current)throws IOException {
        var transfer=view.transfer();
        if(entry==null || transfer==null || transfer.phase()!=Custody.Phase.RECONCILIATION_REQUIRED
                || !plan.playerId().equals(view.playerId()) || !plan.transferId().equals(transfer.transferId())
                || plan.ownershipEpoch()!=view.ownershipEpoch() || !plan.requiredBackends().contains(backend)
                || !entry.playerId().equals(view.playerId()) || current==null)
            throw new IOException("Held transfer, plan, local image or ownership epoch does not agree");
        if(transfer.reason()==Custody.Reason.DEATH) {
            if(plan.resumePhase()!=Custody.Phase.REQUESTED)
                throw new IOException("Held respawn can only resume its unstarted source export");
            requireHeldRespawn(entry,view,backend,current);
            return new Verified("EXPORT_READY",entry.payload(),true,
                    !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_BEFORE));
        }
        if(entry.stage()==CustodyJournal.Stage.DEATH_INTENT || entry.stage()==CustodyJournal.Stage.DEATH_SAVED)
            throw new IOException("Ambiguous death requires its existing unique drop and respawn evidence");
        if(transfer.reason()==Custody.Reason.CLOSURE_RETURN && plan.resumePhase()==Custody.Phase.REQUESTED
                && (entry.stage()==CustodyJournal.Stage.EXPORT_INTENT || entry.stage()==CustodyJournal.Stage.EXPORT_READY)
                && !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_BEFORE)) {
            if(backend.kind()!=Custody.Kind.WORKER || !backend.equals(transfer.source()) || !backend.equals(view.owner())
                    || view.ownershipEpoch()!=transfer.sourceEpoch() || !entry.transferId().equals(transfer.transferId())
                    || entry.deathId()!=null || transfer.deathId()!=null || entry.before()==null
                    || entry.payload()==null || entry.after()==null
                    || entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED))
                throw new IOException("Held closure does not identify its unchanged unstarted worker export");
            String expected=Protocol.fingerprint(entry.payload());
            if(!expected.equals(Protocol.fingerprint(entry.before())) || !expected.equals(Protocol.fingerprint(entry.after()))
                    || !expected.equals(Protocol.fingerprint(current)))
                throw new IOException("Held closure differs from its recorded current inventory");
            // This authorizes observation only. The caller must obtain and acknowledge a new SOURCE_BEFORE receipt.
            return new Verified("EXPORT_READY",entry.payload(),true,true);
        }
        boolean source=backend.equals(transfer.source());
        boolean currentEntry=entry.transferId().equals(transfer.transferId());
        Custody.Payload expected;String stage=entry.stage().name();boolean retry=false;
        if(source) {
            if(!currentEntry)throw new IOException("Source journal belongs to a different transfer");
            if(plan.resumePhase()==Custody.Phase.REQUESTED
                    && (entry.stage()==CustodyJournal.Stage.EXPORT_INTENT || entry.stage()==CustodyJournal.Stage.EXPORT_READY)) {
                require(entry,DurabilityAdapter.Boundary.SOURCE_BEFORE);
                if(entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED))throw new IOException("Export intent contradicts a saved drain");
                expected=entry.payload();stage="EXPORT_READY";retry=true;
            } else {
                if(!List.of(CustodyJournal.Stage.EXPORTED,CustodyJournal.Stage.RELEASED).contains(entry.stage()))
                    throw new IOException("Source mutation has no acknowledged drained afterimage");
                require(entry,DurabilityAdapter.Boundary.SOURCE_DRAINED);expected=entry.after();
            }
        } else if(currentEntry) {
            if(entry.stage()==CustodyJournal.Stage.STAGED)require(entry,DurabilityAdapter.Boundary.DESTINATION_STAGED);
            else if(entry.stage()==CustodyJournal.Stage.ACTIVATED)require(entry,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED);
            else throw new IOException("Interrupted import has no completed saved destination image");
            if(transfer.payload()==null || !Objects.equals(entry.fingerprint(),Protocol.fingerprint(transfer.payload())))
                throw new IOException("Destination image differs from immutable coordinator inventory");
            expected=entry.after();
        } else {
            if(plan.resumePhase()!=Custody.Phase.ESCROWED || entry.stage()!=CustodyJournal.Stage.RELEASED)
                throw new IOException("Destination has no recorded empty source image for its previous transfer");
            require(entry,DurabilityAdapter.Boundary.SOURCE_DRAINED);expected=entry.after();stage="UNSTAGED";
        }
        if(expected==null || !Protocol.fingerprint(expected).equals(Protocol.fingerprint(current)))
            throw new IOException(mismatch(expected,current));
        return new Verified(stage,expected,retry);
    }
    /** Only the already saved respawn image can resume; the death and its drops are never executed again. */
    static void requireHeldRespawn(CustodyJournal.Entry entry,Custody.View view,Custody.Backend backend,
                                   Custody.Payload current)throws IOException {
        var transfer=view.transfer();
        if(transfer==null || transfer.reason()!=Custody.Reason.DEATH || transfer.phase()!=Custody.Phase.RECONCILIATION_REQUIRED
                || backend.kind()!=Custody.Kind.WORKER || !backend.equals(transfer.source()) || !backend.equals(view.owner())
                || view.ownershipEpoch()!=transfer.sourceEpoch() || !entry.transferId().equals(transfer.transferId())
                || entry.deathId()==null || !entry.deathId().equals(transfer.deathId()) || !entry.deathId().equals(transfer.transferId())
                || entry.stage()!=CustodyJournal.Stage.EXPORT_INTENT && entry.stage()!=CustodyJournal.Stage.EXPORT_READY
                || entry.payload()==null || entry.after()==null || current==null
                || entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED))
            throw new IOException("Held death does not identify its exact unstarted worker respawn export");
        require(entry,DurabilityAdapter.Boundary.DEATH_BEFORE);
        require(entry,DurabilityAdapter.Boundary.DEATH_AFTER);
        if(!Protocol.fingerprint(entry.payload()).equals(Protocol.fingerprint(entry.after()))
                || !Protocol.fingerprint(entry.after()).equals(Protocol.fingerprint(current)))
            throw new IOException("Held respawn differs from its saved post-death image");
    }
    /** Diagnostic data is limited to booleans, known scalar state and metadata key names. */
    static String mismatch(Custody.Payload expected,Custody.Payload current) {
        StringBuilder detail=new StringBuilder("Current saved image differs: ");
        if(expected==null || current==null)return detail.append("missing image").toString();
        detail.append("itemsMatch=").append(Objects.equals(expected.itemsBase64(),current.itemsBase64()));
        try {
            var before=Protocol.JSON.fromJson(expected.state().get(PlayerCodec.STANDARD),com.google.gson.JsonObject.class);
            var after=Protocol.JSON.fromJson(current.state().get(PlayerCodec.STANDARD),com.google.gson.JsonObject.class);
            if(before==null || after==null)detail.append("; standardMissing=true");
            else for(var component:PlayerCodec.State.class.getRecordComponents()) {
                String key=component.getName();var a=before.get(key);var b=after.get(key);
                if(Objects.equals(a,b))continue;
                if(component.getType().isPrimitive() || key.equals("gameMode")) {
                    detail.append("; ").append(key).append('=').append(scalar(a,key)).append('/').append(scalar(b,key));
                }else detail.append("; ").append(key).append("Match=false");
                if(detail.length()>270)break;
            }
            if(!expected.state().keySet().equals(current.state().keySet()))detail.append("; metadataKeys=")
                    .append(new java.util.TreeSet<>(expected.state().keySet())).append('/')
                    .append(new java.util.TreeSet<>(current.state().keySet()));
            else if(!Objects.equals(expected.state(),current.state()) && detail.indexOf("; ")<0)detail.append("; metadataMatch=false");
        }catch(RuntimeException error){detail.append("; standardUnreadable=true");}
        return detail.substring(0,Math.min(detail.length(),300));
    }
    private static String scalar(com.google.gson.JsonElement value,String key) {
        if(value==null || value.isJsonNull())return "missing";
        if(!value.isJsonPrimitive())return "invalid";
        var primitive=value.getAsJsonPrimitive();
        if(primitive.isNumber() || primitive.isBoolean())return primitive.getAsString();
        if(key.equals("gameMode") && java.util.Set.of("SURVIVAL","ADVENTURE","CREATIVE","SPECTATOR").contains(primitive.getAsString()))return primitive.getAsString();
        return "invalid";
    }
    private static void require(CustodyJournal.Entry entry,DurabilityAdapter.Boundary boundary)throws IOException {
        String receipt=entry.durability().get(boundary);
        if(receipt==null || receipt.isBlank())throw new IOException("Required local positive storage acknowledgment is missing");
    }
}
