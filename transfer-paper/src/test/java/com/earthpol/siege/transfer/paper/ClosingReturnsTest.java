package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ClosingReturnsTest {
    private final UUID player=UUID.randomUUID(),siege=UUID.randomUUID();
    private final Custody.Backend main=Custody.Backend.towny();
    private final Custody.Backend worker=new Custody.Backend(Custody.Kind.WORKER,"eu-1",siege,2);

    private Custody.View view(Custody.Reason reason,Custody.Phase phase) {
        boolean entry=reason==Custody.Reason.ENTRY;
        Custody.Backend source=entry?main:worker,destination=entry?worker:main;
        var transfer=new Custody.Transfer(UUID.randomUUID(),player,siege,reason,
                reason==Custody.Reason.DEATH?UUID.randomUUID():null,source,destination,4,5,phase,null,Map.of(),1,null);
        return new Custody.View(player,phase.ordinal()>=Custody.Phase.OWNERSHIP_COMMITTED.ordinal()?destination:source,5,transfer);
    }

    @Test void closingAdmissionFinishesOnlyAlreadyEscrowedEntry() {
        for(var phase:Custody.Phase.values()) {
            boolean expected=switch(phase) {
                case ESCROWED,DESTINATION_STAGED,OWNERSHIP_COMMITTED,ACTIVATED -> true;
                default -> false;
            };
            assertEquals(expected,ClosingReturns.receiving(view(Custody.Reason.ENTRY,phase),"eu-1",siege),phase.name());
        }
    }

    @Test void closingAdmissionCannotCrossWorkersOrSiegesOrReturnDirection() {
        var entry=view(Custody.Reason.ENTRY,Custody.Phase.ESCROWED);
        assertFalse(ClosingReturns.receiving(entry,"us-1",siege));
        assertFalse(ClosingReturns.receiving(entry,"eu-1",UUID.randomUUID()));
        assertFalse(ClosingReturns.receiving(view(Custody.Reason.RETURN,Custody.Phase.ESCROWED),"eu-1",siege));
        assertFalse(ClosingReturns.receiving(view(Custody.Reason.DEATH,Custody.Phase.ESCROWED),"eu-1",siege));
        assertFalse(ClosingReturns.receiving(null,"eu-1",siege));
    }

    @Test void closureFindsBothIncomingAndDepartingFrozenOwners() {
        assertTrue(ClosingReturns.belongs(view(Custody.Reason.ENTRY,Custody.Phase.ESCROWED),"eu-1",siege));
        assertTrue(ClosingReturns.belongs(view(Custody.Reason.RETURN,Custody.Phase.DESTINATION_STAGED),"eu-1",siege));
        assertTrue(ClosingReturns.belongs(new Custody.View(player,worker,5,null),"eu-1",siege));
        assertFalse(ClosingReturns.belongs(new Custody.View(player,main,5,null),"eu-1",siege));
        assertFalse(ClosingReturns.belongs(view(Custody.Reason.ENTRY,Custody.Phase.COMPLETE),"us-1",siege));
    }
}
