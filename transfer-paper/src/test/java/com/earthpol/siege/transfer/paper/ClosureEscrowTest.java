package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ClosureEscrowTest {
    private final UUID siege=UUID.randomUUID(), player=UUID.randomUUID(), transfer=UUID.randomUUID();
    private final Custody.Backend worker=new Custody.Backend(Custody.Kind.WORKER,"eu",siege,1);
    private Custody.View view(Custody.Kind owner,Custody.Phase phase,long epoch,Map<Custody.Phase,String> receipts) {
        var backend=owner==Custody.Kind.ESCROW?Custody.Backend.escrow(worker):owner==Custody.Kind.TOWNY?Custody.Backend.towny():worker;
        return new Custody.View(player,backend,epoch,new Custody.Transfer(transfer,player,siege,Custody.Reason.CLOSURE_RETURN,
                null,worker,Custody.Backend.towny(),1,3,phase,null,receipts,1,null));
    }
    private Map<Custody.Phase,String> receipts() {
        return Map.of(Custody.Phase.SOURCE_FROZEN,"frozen-with-payload",Custody.Phase.ESCROWED,"positive-drain");
    }
    @Test void escrowReleasesInstanceOnlyAfterBothReceiptsAndItsOwnOwnershipEpoch() {
        assertFalse(ClosureEscrow.secured(view(Custody.Kind.WORKER,Custody.Phase.SOURCE_FROZEN,1,receipts())));
        assertFalse(ClosureEscrow.secured(view(Custody.Kind.WORKER,Custody.Phase.ESCROWED,1,receipts())));
        assertFalse(ClosureEscrow.secured(view(Custody.Kind.ESCROW,Custody.Phase.ESCROWED,2,Map.of())));
        assertFalse(ClosureEscrow.secured(view(Custody.Kind.ESCROW,Custody.Phase.ESCROWED,1,receipts())));
        assertTrue(ClosureEscrow.secured(view(Custody.Kind.ESCROW,Custody.Phase.ESCROWED,2,receipts())));
    }
    @Test void stagedDeliveryRetainsEscrowUntilMainCommitAndReconciliationRemainsBlocked() {
        assertTrue(ClosureEscrow.secured(view(Custody.Kind.ESCROW,Custody.Phase.DESTINATION_STAGED,2,receipts())));
        assertFalse(ClosureEscrow.secured(view(Custody.Kind.ESCROW,Custody.Phase.OWNERSHIP_COMMITTED,2,receipts())));
        assertTrue(ClosureEscrow.secured(view(Custody.Kind.TOWNY,Custody.Phase.OWNERSHIP_COMMITTED,3,receipts())));
        assertTrue(ClosureEscrow.secured(view(Custody.Kind.TOWNY,Custody.Phase.COMPLETE,3,receipts())));
        assertFalse(ClosureEscrow.secured(view(Custody.Kind.ESCROW,Custody.Phase.RECONCILIATION_REQUIRED,2,receipts())));
    }
}
