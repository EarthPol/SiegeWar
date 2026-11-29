package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CustodyWorldObservationTest {
    @Test void playerOnlyScopeRequiresAnExplicitPureHookAndOnlyCoversItsOwnOperation() {
        for(var boundary:DurabilityAdapter.Boundary.values())assertFalse(CustodyWorldObservation.playerOnlyMutation(boundary,false,false));
        assertTrue(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.DESTINATION_STAGED,true,false));
        assertFalse(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.DESTINATION_STAGED,false,true));
        assertTrue(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.SOURCE_BEFORE,false,true));
        assertTrue(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.SOURCE_DRAINED,false,true));
        assertFalse(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.DEATH_BEFORE,true,true));
        assertFalse(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.DEATH_AFTER,true,true));
        assertFalse(CustodyWorldObservation.playerOnlyMutation(DurabilityAdapter.Boundary.RECOVERY_OBSERVED,true,true));
    }
    private final UUID player=UUID.randomUUID(),transfer=UUID.randomUUID(),siege=UUID.randomUUID();
    private final Custody.Backend main=Custody.Backend.towny(),worker=new Custody.Backend(Custody.Kind.WORKER,"canvas-dev",siege,1);
    private final Custody.Payload empty=image(false,20),gear=image(true,20);
    private Custody.View view(Custody.Phase phase,Custody.Backend owner,long epoch) {
        return new Custody.View(player,owner,epoch,new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,null,main,worker,3,4,phase,gear,Map.of(),1,null));
    }
    private CustodyJournal.Entry entry(CustodyJournal.Stage stage,boolean drained,Custody.Payload after) {
        return new CustodyJournal.Entry(player,transfer,stage,gear,gear,"fingerprint","receipt",null,
                drained?Map.of(DurabilityAdapter.Boundary.SOURCE_DRAINED,"positive-native-receipt"):Map.of(),after);
    }
    private static Custody.Payload image(boolean occupied,int health) {
        try {
            var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);out.writeInt(42);
            for(int slot=0;slot<42;slot++){out.writeInt(occupied&&slot==0?1:0);if(occupied&&slot==0)out.write(1);}
            return new Custody.Payload(PlayerCodec.CODEC,"26.2",4903,Base64.getEncoder().encodeToString(bytes.toByteArray()),
                    Map.of("adapters",PlayerCodec.STANDARD,PlayerCodec.STANDARD,"{\"level\":0,\"exp\":0,\"totalExp\":0,\"health\":"+health+"}"));
        }catch(IOException error){throw new AssertionError(error);}
    }
    @Test void onlyEmptyDefaultInventoryViewsHaveNoCloseAssets() {
        for(String type:List.of("CRAFTING","PLAYER","CHEST","ENDER_CHEST","SHULKER_BOX","FURNACE","WORKBENCH","ANVIL"))assertEquals(type.equals("CRAFTING") || type.equals("PLAYER"),
                CustodyWorldObservation.emptyDefaultView(type,true,true));
        assertFalse(CustodyWorldObservation.emptyDefaultView("CRAFTING",false,true));
        assertFalse(CustodyWorldObservation.emptyDefaultView("CRAFTING",true,false));
    }
    @Test void importCloseNeedsFrozenEmptyEscrowDestinationAndCurrentSourceOwnership() {
        var arrival=view(Custody.Phase.ESCROWED,main,3);
        assertTrue(CustodyWorldObservation.importClose(arrival,empty,true,true,true));
        assertFalse(CustodyWorldObservation.importClose(arrival,gear,true,true,true));
        assertFalse(CustodyWorldObservation.importClose(arrival,empty,false,true,true));
        assertFalse(CustodyWorldObservation.importClose(arrival,empty,true,false,true));
        assertFalse(CustodyWorldObservation.importClose(arrival,empty,true,true,false));
        assertFalse(CustodyWorldObservation.importClose(view(Custody.Phase.REQUESTED,main,3),empty,true,true,true));
        assertFalse(CustodyWorldObservation.importClose(view(Custody.Phase.ESCROWED,main,2),empty,true,true,true));
        assertFalse(CustodyWorldObservation.importClose(view(Custody.Phase.ESCROWED,worker,3),empty,true,true,true));
    }
    @Test void sourceCloseAndQuitNeedTheExactPositivelyDrainedEmptyFrozenImage() {
        var source=view(Custody.Phase.SOURCE_FROZEN,main,3);var exported=entry(CustodyJournal.Stage.EXPORTED,true,empty);
        assertTrue(CustodyWorldObservation.drainedSource(source,exported,empty,true,true));
        assertTrue(CustodyWorldObservation.drainedSource(view(Custody.Phase.COMPLETE,worker,4),entry(CustodyJournal.Stage.RELEASED,true,empty),empty,true,true));
        assertFalse(CustodyWorldObservation.drainedSource(source,exported,empty,false,true));
        assertFalse(CustodyWorldObservation.drainedSource(source,exported,empty,true,false));
        assertFalse(CustodyWorldObservation.drainedSource(source,entry(CustodyJournal.Stage.EXPORTED,false,empty),empty,true,true));
        assertFalse(CustodyWorldObservation.drainedSource(source,entry(CustodyJournal.Stage.EXPORT_INTENT,true,empty),empty,true,true));
        assertFalse(CustodyWorldObservation.drainedSource(source,exported,gear,true,true));
        assertFalse(CustodyWorldObservation.drainedSource(source,exported,image(false,19),true,true));
        assertFalse(CustodyWorldObservation.drainedSource(source,entry(CustodyJournal.Stage.EXPORTED,true,null),empty,true,true));
        assertFalse(CustodyWorldObservation.drainedSource(view(Custody.Phase.SOURCE_FROZEN,main,2),exported,empty,true,true));
        assertFalse(CustodyWorldObservation.drainedSource(view(Custody.Phase.RECONCILIATION_REQUIRED,main,3),exported,empty,true,true));
        var foreign=new CustodyJournal.Entry(player,UUID.randomUUID(),exported.stage(),gear,gear,"fingerprint","receipt",null,exported.durability(),empty);
        assertFalse(CustodyWorldObservation.drainedSource(source,foreign,empty,true,true));
    }
}
