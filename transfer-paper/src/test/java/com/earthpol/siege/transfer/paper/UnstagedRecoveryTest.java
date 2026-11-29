package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class UnstagedRecoveryTest {
    @TempDir Path directory;
    private final UUID player=UUID.randomUUID(),transfer=UUID.randomUUID(),siege=UUID.randomUUID();
    private final Custody.Backend main=Custody.Backend.towny(),worker=new Custody.Backend(Custody.Kind.WORKER,"canvas-dev-1",siege,1);
    private final Custody.Payload empty=image(-1,0),gear=image(0,0);
    private static Custody.Payload image(int occupied,int xp) {
        try {
            var bytes=new ByteArrayOutputStream();var out=new DataOutputStream(bytes);out.writeInt(42);
            for(int i=0;i<42;i++){out.writeInt(i==occupied?1:0);if(i==occupied)out.write(1);}
            return new Custody.Payload(PlayerCodec.CODEC,"26.2",4903,Base64.getEncoder().encodeToString(bytes.toByteArray()),
                    Map.of("adapters",PlayerCodec.STANDARD,PlayerCodec.STANDARD,"{\"level\":0,\"exp\":0,\"totalExp\":"+xp+"}"));
        }catch(IOException error){throw new AssertionError(error);}
    }
    private Custody.View view() {return new Custody.View(player,main,0,new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,UUID.randomUUID(),main,worker,0,1,Custody.Phase.RECONCILIATION_REQUIRED,gear,Map.of(),1,"Held"));}
    private Custody.RecoveryPlan plan(Custody.Phase phase){return new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,0,phase,List.of(main,worker),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);}
    @Test void freshArrivalAfterBootNeedsOnlyItsOwnUnstampedEmptyBaseline() {
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,null,main,worker,0,1,
                Custody.Phase.ESCROWED,gear,Map.of(),100,null);
        var arrival=new Custody.View(player,main,0,operation);
        assertTrue(UnstagedRecovery.freshArrival(arrival,worker,empty,100,true,true));
        assertFalse(UnstagedRecovery.freshArrival(arrival,worker,empty,101,true,true));
        assertFalse(UnstagedRecovery.freshArrival(arrival,worker,empty,0,true,true));
        assertFalse(UnstagedRecovery.freshArrival(new Custody.View(player,main,1,operation),worker,empty,100,true,true));
        assertFalse(UnstagedRecovery.freshArrival(new Custody.View(player,worker,0,operation),worker,empty,100,true,true));
        assertFalse(UnstagedRecovery.freshArrival(arrival,main,empty,100,true,true));
        assertFalse(UnstagedRecovery.freshArrival(arrival,worker,gear,100,true,true));
        assertFalse(UnstagedRecovery.freshArrival(arrival,worker,empty,100,false,true));
        assertFalse(UnstagedRecovery.freshArrival(arrival,worker,empty,100,true,false));
        assertFalse(UnstagedRecovery.freshArrival(arrival,worker,image(-1,1),100,true,true));
        for(Custody.Reason reason:Custody.Reason.values())if(reason!=Custody.Reason.ENTRY) {
            var other=new Custody.Transfer(transfer,player,siege,reason,null,main,worker,0,1,
                    Custody.Phase.ESCROWED,gear,Map.of(),100,null);
            assertFalse(UnstagedRecovery.freshArrival(new Custody.View(player,main,0,other),worker,empty,100,true,true));
        }
        var missing=new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,null,main,worker,0,1,
                Custody.Phase.ESCROWED,null,Map.of(),100,null);
        assertFalse(UnstagedRecovery.freshArrival(new Custody.View(player,main,0,missing),worker,empty,100,true,true));
    }
    @Test void exactEmptyNeverImportedDestinationGetsExplicitBaselineWithoutOwningOrImportingAssets()throws Exception {
        var view=view();UnstagedRecovery.verify(plan(Custody.Phase.ESCROWED),view,worker,empty,true,true);
        try(var journal=new CustodyJournal(directory)) {
            assertTrue(journal.hasNoPlayerHistory(player));
            var entry=journal.record(player,transfer,CustodyJournal.Stage.IMPORT_READY,empty,gear,null);
            entry=journal.afterImage(player,transfer,empty);
            UnstagedRecovery.baseline(entry,view.transfer(),empty);
            assertEquals(CustodyJournal.Stage.IMPORT_READY,entry.stage());assertTrue(entry.durability().isEmpty());
            var saved=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.RECOVERY_OBSERVED,"positive-native-empty-image");
            assertEquals(empty,saved.after());assertEquals(gear,saved.payload());assertFalse(journal.settled());
            assertEquals(main,view.owner());assertEquals(0,view.ownershipEpoch());
        }
    }
    @Test void coldRestartBeforeImportRecoversOnlyTheRecordedUnstampedEscrowBaseline()throws Exception {
        var held=view();var operation=held.transfer();
        var escrowed=new Custody.View(player,main,0,new Custody.Transfer(operation.transferId(),player,siege,operation.reason(),null,
                main,worker,0,1,Custody.Phase.ESCROWED,gear,Map.of(),1,null));
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.IMPORT_READY,empty,gear,null);
            var entry=journal.afterImage(player,transfer,empty);
            var proof=new DurabilityAdapter.Recovery("native:empty-checkpoint",DurabilityAdapter.Boundary.RECOVERY_OBSERVED,
                    player,transfer,Protocol.fingerprint(empty),Protocol.fingerprint(empty));
            var recovered=CheckpointRecovery.verify(entry,escrowed,worker,empty,proof,true,true);
            assertEquals(DurabilityAdapter.Boundary.RECOVERY_OBSERVED,recovered.boundary());
            journal.acknowledge(player,transfer,recovered.boundary(),recovered.receipt());
        }
        try(var journal=new CustodyJournal(directory)) {
            var entry=journal.get(player).orElseThrow();
            var proof=new DurabilityAdapter.Recovery("native:verified-cold-head",DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,null,null,null,null);
            assertDoesNotThrow(()->CheckpointRecovery.verify(entry,escrowed,worker,empty,proof,true,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,escrowed,worker,empty,proof,false,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,escrowed,worker,empty,proof,true,false));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,escrowed,worker,gear,proof,true,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,held,worker,empty,proof,true,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,new Custody.View(player,worker,1,escrowed.transfer()),worker,empty,proof,true,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,escrowed,main,empty,proof,true,true));
            var staged=new Custody.View(player,main,0,new Custody.Transfer(operation.transferId(),player,siege,operation.reason(),null,
                    main,worker,0,1,Custody.Phase.DESTINATION_STAGED,gear,Map.of(),1,null));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,staged,worker,empty,proof,true,true));
        }
    }
    @Test void everyCarriedSlotAndXpAreRejected() {
        for(int slot=0;slot<42;slot++) {
            var occupied=image(slot,0);assertFalse(PlayerCodec.emptyCarried(occupied));
            assertThrows(IOException.class,()->UnstagedRecovery.verify(plan(Custody.Phase.ESCROWED),view(),worker,occupied,true,true));
        }
        assertThrows(IOException.class,()->UnstagedRecovery.verify(plan(Custody.Phase.ESCROWED),view(),worker,image(-1,1),true,true));
    }
    @Test void stampsDeathsDifferentPhaseAndCustomAdapterAreRejected() {
        assertThrows(IOException.class,()->UnstagedRecovery.verify(plan(Custody.Phase.ESCROWED),view(),worker,empty,false,true));
        assertThrows(IOException.class,()->UnstagedRecovery.verify(plan(Custody.Phase.ESCROWED),view(),worker,empty,true,false));
        assertThrows(IOException.class,()->UnstagedRecovery.verify(plan(Custody.Phase.DESTINATION_STAGED),view(),worker,empty,true,true));
        assertThrows(IOException.class,()->UnstagedRecovery.verify(plan(Custody.Phase.ESCROWED),view(),main,empty,true,true));
        var metadata=new HashMap<>(empty.state());metadata.put("custom:money","unproven");
        assertFalse(PlayerCodec.emptyCarried(new Custody.Payload(empty.codec(),empty.minecraftVersion(),empty.dataVersion(),empty.itemsBase64(),metadata)));
    }
    @Test void priorHistoryUncertainWriteAndInterruptedImportCannotBeCalledNeverImported()throws Exception {
        UUID previous=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory)) {journal.record(player,previous,CustodyJournal.Stage.RELEASED,empty,gear,null);}
        Files.delete(directory.resolve(player+".json"));
        try(var journal=new CustodyJournal(directory)) {assertFalse(journal.hasNoPlayerHistory(player));}
        Path uncertain=directory.resolve("uncertain");
        try(var journal=new CustodyJournal(uncertain)) {
            Files.writeString(uncertain.resolve("history/.uncommitted.tmp"),"uncertain");assertFalse(journal.hasNoPlayerHistory(player));
        }
        Path interrupted=directory.resolve("interrupted");
        try(var journal=new CustodyJournal(interrupted)) {
            var intent=journal.record(player,transfer,CustodyJournal.Stage.IMPORT_INTENT,empty,gear,null);journal.afterImage(player,transfer,empty);
            assertFalse(journal.hasNoPlayerHistory(player));
            assertThrows(IOException.class,()->UnstagedRecovery.baseline(intent,view().transfer(),empty));
        }
    }
    @Test void freshReturningEntryUsesOnlyItsColdVerifiedDrainedBaselineAndResolvedOldStamps()throws Exception {
        UUID importedTransfer=UUID.randomUUID(),oldReturn=UUID.randomUUID();
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,null,main,worker,2,3,
                Custody.Phase.ESCROWED,gear,Map.of(),100,null);
        var arrival=new Custody.View(player,main,2,operation);
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,importedTransfer,CustodyJournal.Stage.ACTIVATED,empty,gear,null,gear);
            var imported=journal.acknowledge(player,importedTransfer,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED,"positive-import");
            String stamp=importedTransfer+":"+imported.fingerprint();
            journal.record(player,oldReturn,CustodyJournal.Stage.RELEASED,gear,gear,null,empty);
            journal.acknowledge(player,oldReturn,DurabilityAdapter.Boundary.SOURCE_BEFORE,"positive-old-source");
            var previous=journal.acknowledge(player,oldReturn,DurabilityAdapter.Boundary.SOURCE_DRAINED,"positive-old-drain");
            assertEquals(imported,journal.history(importedTransfer).orElseThrow());
            assertDoesNotThrow(()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,empty,100,stamp,null,true));
            var nativeLogin=Protocol.JSON.fromJson(empty.state().get(PlayerCodec.STANDARD),com.google.gson.JsonObject.class);
            nativeLogin.addProperty("allowFlight",false);nativeLogin.addProperty("food",17);nativeLogin.addProperty("exhaustion",0.2);
            var freshEmpty=new Custody.Payload(empty.codec(),empty.minecraftVersion(),empty.dataVersion(),empty.itemsBase64(),
                    Map.of("adapters",PlayerCodec.STANDARD,PlayerCodec.STANDARD,nativeLogin.toString()));
            assertDoesNotThrow(()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,freshEmpty,100,stamp,null,true));
            assertDoesNotThrow(()->UnstagedRecovery.freshReturning(previous,null,arrival,worker,empty,100,null,null,true));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,empty,100,stamp,null,false));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,empty,101,stamp,null,true));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,imported,new Custody.View(player,main,3,operation),worker,empty,100,stamp,null,true));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,gear,100,stamp,null,true));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,null,arrival,worker,empty,100,stamp,null,true));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,empty,100,UUID.randomUUID()+":"+imported.fingerprint(),null,true));
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(previous,imported,arrival,worker,empty,100,stamp,UUID.randomUUID(),true));
            var unproven=new CustodyJournal.Entry(player,oldReturn,CustodyJournal.Stage.RELEASED,gear,gear,previous.fingerprint(),previous.receipt(),null,Map.of(),empty);
            assertThrows(IOException.class,()->UnstagedRecovery.freshReturning(unproven,imported,arrival,worker,empty,100,stamp,null,true));
            journal.record(player,oldReturn,CustodyJournal.Stage.RELEASED,gear,gear,oldReturn,empty);
            journal.acknowledge(player,oldReturn,DurabilityAdapter.Boundary.DEATH_BEFORE,"positive-death-before");
            var death=journal.acknowledge(player,oldReturn,DurabilityAdapter.Boundary.DEATH_AFTER,"positive-death-after");
            assertDoesNotThrow(()->UnstagedRecovery.freshReturning(death,imported,arrival,worker,empty,100,stamp,oldReturn,true));
            assertEquals(importedTransfer,UnstagedRecovery.importedTransfer(stamp));
            assertThrows(IOException.class,()->UnstagedRecovery.importedTransfer("unknown-stamp"));
        }
    }
    @Test void typedReturningRecoveryRecordsNewEmptyBaselineAndValidatesOldMarkersAcrossRetries()throws Exception {
        UUID oldImport=UUID.randomUUID(),oldDeath=UUID.randomUUID();var held=view();var plan=plan(Custody.Phase.ESCROWED);
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,oldImport,CustodyJournal.Stage.ACTIVATED,empty,gear,null,gear);
            var imported=journal.acknowledge(player,oldImport,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED,"old-positive-import");
            String stamp=oldImport+":"+imported.fingerprint();
            journal.record(player,oldDeath,CustodyJournal.Stage.RELEASED,gear,empty,oldDeath,empty);
            journal.acknowledge(player,oldDeath,DurabilityAdapter.Boundary.SOURCE_DRAINED,"old-positive-drain");
            journal.acknowledge(player,oldDeath,DurabilityAdapter.Boundary.DEATH_BEFORE,"old-positive-death-before");
            var previous=journal.acknowledge(player,oldDeath,DurabilityAdapter.Boundary.DEATH_AFTER,"old-positive-death-after");
            assertDoesNotThrow(()->UnstagedRecovery.returningRecovery(previous,imported,plan,held,worker,empty,stamp,oldDeath,true));
            assertThrows(IOException.class,()->UnstagedRecovery.returningRecovery(previous,imported,plan,held,worker,empty,stamp,oldDeath,false));
            assertThrows(IOException.class,()->UnstagedRecovery.returningRecovery(previous,imported,plan(Custody.Phase.REQUESTED),held,worker,empty,stamp,oldDeath,true));
            assertThrows(IOException.class,()->UnstagedRecovery.returningRecovery(previous,imported,plan,held,worker,gear,stamp,oldDeath,true));
            // Persist the incoming transfer's empty WAL before clearing either old marker or observing storage.
            var ready=journal.record(player,transfer,CustodyJournal.Stage.IMPORT_READY,empty,gear,null,empty);
            assertTrue(ready.durability().isEmpty());assertEquals(previous,journal.history(oldDeath).orElseThrow());
            assertDoesNotThrow(()->UnstagedRecovery.returningReady(ready,imported,previous,plan,held,worker,empty,stamp,oldDeath,true));
            assertThrows(IOException.class,()->UnstagedRecovery.returningReady(ready,null,previous,plan,held,worker,empty,stamp,oldDeath,true));
            assertThrows(IOException.class,()->UnstagedRecovery.returningReady(ready,imported,null,plan,held,worker,empty,stamp,oldDeath,true));
            assertThrows(IOException.class,()->UnstagedRecovery.returningReady(ready,imported,previous,plan,held,worker,image(-1,1),stamp,oldDeath,true));
            var changed=new CustodyJournal.Entry(player,transfer,CustodyJournal.Stage.IMPORT_READY,gear,gear,ready.fingerprint(),ready.receipt(),null,Map.of(),empty);
            assertThrows(IOException.class,()->UnstagedRecovery.returningReady(changed,imported,previous,plan,held,worker,empty,stamp,oldDeath,true));
            // A completed incoming import can never be mislabeled as a resolved old import.
            var incoming=new CustodyJournal.Entry(player,transfer,CustodyJournal.Stage.ACTIVATED,empty,gear,imported.fingerprint(),"receipt",null,imported.durability(),gear);
            assertThrows(IOException.class,()->UnstagedRecovery.returningReady(ready,incoming,previous,plan,held,worker,empty,transfer+":"+incoming.fingerprint(),oldDeath,true));
            UnstagedRecovery.verify(plan,held,worker,empty,true,true);UnstagedRecovery.baseline(ready,held.transfer(),empty);
            var loginState=Protocol.JSON.fromJson(empty.state().get(PlayerCodec.STANDARD),com.google.gson.JsonObject.class);loginState.addProperty("allowFlight",false);
            var loginEmpty=new Custody.Payload(empty.codec(),empty.minecraftVersion(),empty.dataVersion(),empty.itemsBase64(),
                    Map.of("adapters",PlayerCodec.STANDARD,PlayerCodec.STANDARD,loginState.toString()));
            assertThrows(IOException.class,()->UnstagedRecovery.baseline(ready,held.transfer(),loginEmpty));
            var observed=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.RECOVERY_OBSERVED,"new-positive-empty-native-observation");
            assertDoesNotThrow(()->UnstagedRecovery.baseline(observed,held.transfer(),loginEmpty));
            var t=held.transfer();var escrowed=new Custody.View(player,main,0,new Custody.Transfer(t.transferId(),player,siege,t.reason(),null,main,worker,0,1,
                    Custody.Phase.ESCROWED,gear,Map.of(),1,null));
            var cold=new DurabilityAdapter.Recovery("verified-native-cold",DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,null,null,"","");
            assertEquals(DurabilityAdapter.Boundary.RECOVERY_OBSERVED,CheckpointRecovery.verify(observed,escrowed,worker,loginEmpty,cold,true,true).boundary());
            assertThrows(IOException.class,()->CheckpointRecovery.verify(observed,escrowed,worker,gear,cold,true,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(observed,escrowed,worker,loginEmpty,cold,false,true));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(observed,new Custody.View(player,main,2,escrowed.transfer()),worker,loginEmpty,cold,true,true));
        }
    }
}
