package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import java.util.Objects;

/** Only custody operations proven unable to create new world assets may omit a new actor observation. */
final class CustodyWorldObservation {
    private CustodyWorldObservation() { }
    static boolean emptyDefaultView(String type,boolean topEmpty,boolean cursorEmpty) {
        return ("CRAFTING".equals(type) || "PLAYER".equals(type)) && topEmpty && cursorEmpty;
    }
    static boolean playerOnlyMutation(DurabilityAdapter.Boundary boundary,boolean pureImport,boolean pureExport) {
        return boundary==DurabilityAdapter.Boundary.DESTINATION_STAGED&&pureImport
                || (boundary==DurabilityAdapter.Boundary.SOURCE_BEFORE||boundary==DurabilityAdapter.Boundary.SOURCE_DRAINED)&&pureExport;
    }
    static boolean importClose(Custody.View view,Custody.Payload current,boolean frozen,boolean destination,boolean emptyView) {
        if(view==null || view.transfer()==null || !frozen || !destination || !emptyView || !PlayerCodec.emptyCarried(current))return false;
        var transfer=view.transfer();
        return transfer.phase()==Custody.Phase.ESCROWED && transfer.playerId().equals(view.playerId()) && transfer.payload()!=null
                && sourceOwner(view,transfer);
    }
    static boolean drainedSource(Custody.View view,CustodyJournal.Entry entry,Custody.Payload current,boolean frozen,boolean source) {
        if(view==null || view.transfer()==null || entry==null || !frozen || !source
                || entry.stage()!=CustodyJournal.Stage.EXPORTED && entry.stage()!=CustodyJournal.Stage.RELEASED
                || !entry.playerId().equals(view.playerId()) || !entry.transferId().equals(view.transfer().transferId())
                || !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || entry.after()==null || !PlayerCodec.emptyCarried(current) || !Objects.equals(entry.after(),current))return false;
        var transfer=view.transfer();
        if(!transfer.playerId().equals(view.playerId()) || transfer.phase()==Custody.Phase.RECONCILIATION_REQUIRED)return false;
        return transfer.phase().ordinal()<Custody.Phase.OWNERSHIP_COMMITTED.ordinal() ? sourceOwner(view,transfer)
                : transfer.destination().equals(view.owner()) && view.ownershipEpoch()==transfer.destinationEpoch();
    }
    private static boolean sourceOwner(Custody.View view,Custody.Transfer transfer) {
        boolean escrow=transfer.reason()==Custody.Reason.CLOSURE_RETURN && transfer.phase().ordinal()>=Custody.Phase.ESCROWED.ordinal();
        return view.ownershipEpoch()==transfer.sourceEpoch()+(escrow?1:0)
                && (escrow?Custody.Backend.escrow(transfer.source()):transfer.source()).equals(view.owner());
    }
}
