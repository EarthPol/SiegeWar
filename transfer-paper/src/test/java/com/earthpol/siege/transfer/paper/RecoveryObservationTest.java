package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RecoveryObservationTest {
    @TempDir Path directory;
    private final UUID player=UUID.randomUUID(),transfer=UUID.randomUUID(),siege=UUID.randomUUID();
    private final Custody.Backend main=Custody.Backend.towny(),worker=new Custody.Backend(Custody.Kind.WORKER,"eu-1",siege,1);
    private final Custody.Payload gear=image("surviving gear"),empty=image("recorded empty source");
    private static Custody.Payload image(String value){return new Custody.Payload("codec","1.21.8",4440,Base64.getEncoder().encodeToString(value.getBytes()),Map.of());}
    private Custody.View view(){return new Custody.View(player,Custody.Backend.escrow(worker),2,
            new Custody.Transfer(transfer,player,siege,Custody.Reason.CLOSURE_RETURN,null,worker,main,1,3,Custody.Phase.RECONCILIATION_REQUIRED,gear,Map.of(),1,"Held"));}
    private Custody.RecoveryPlan plan(Custody.Phase phase,Custody.Backend backend){return new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,2,phase,List.of(backend),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);}

    @Test void unstagedEscrowUsesExactPriorDrainedMainImageWithoutWorkerWorld()throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            UUID previous=UUID.randomUUID();journal.record(player,previous,CustodyJournal.Stage.RELEASED,gear,gear,null);
            journal.afterImage(player,previous,empty);var entry=journal.acknowledge(player,previous,DurabilityAdapter.Boundary.SOURCE_DRAINED,"old-main-positive-drain");
            var verified=RecoveryObservation.verify(entry,plan(Custody.Phase.ESCROWED,main),view(),main,empty);
            assertEquals("UNSTAGED",verified.stage());assertFalse(verified.retryExport());
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,plan(Custody.Phase.ESCROWED,main),view(),main,image("unexpected current gear")));
        }
    }
    @Test void unfinishedImportAndDeathCannotBeAcceptedEvenWhenCurrentBytesMatch()throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.IMPORT_INTENT,empty,gear,null);var entry=journal.afterImage(player,transfer,gear);
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,plan(Custody.Phase.ESCROWED,main),view(),main,gear));
            var death=journal.record(player,transfer,CustodyJournal.Stage.DEATH_INTENT,empty,gear,UUID.randomUUID());
            assertThrows(IOException.class,()->RecoveryObservation.verify(death,plan(Custody.Phase.ESCROWED,main),view(),main,gear));
        }
    }
    @Test void exactAcknowledgedSourceBeforeCanRetryWithoutRestoringOrReplacingItsImage()throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,gear,null);journal.afterImage(player,transfer,gear);
            var entry=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.SOURCE_BEFORE,"positive-global-before");
            var verified=RecoveryObservation.verify(entry,plan(Custody.Phase.REQUESTED,worker),view(),worker,gear);
            assertTrue(verified.retryExport());assertEquals("EXPORT_READY",verified.stage());
            assertThrows(IOException.class,()->journal.retryUnstartedExport(player,transfer,empty));
            var ready=journal.retryUnstartedExport(player,transfer,gear);assertEquals(CustodyJournal.Stage.EXPORT_READY,ready.stage());assertEquals(gear,ready.payload());
        }
    }
    @Test void heldDeathRequiresBothDeathReceiptsAndTheExactSavedRespawnBeforeNewSourceCheckpoint()throws Exception {
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.DEATH,transfer,worker,main,1,2,
                Custody.Phase.RECONCILIATION_REQUIRED,null,Map.of(),1,"Held");
        var held=new Custody.View(player,worker,1,operation);
        var recovery=new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,1,Custody.Phase.REQUESTED,
                List.of(worker),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,empty,transfer,empty);
            var before=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_BEFORE,"positive-death-before");
            assertThrows(IOException.class,()->RecoveryObservation.verify(before,recovery,held,worker,empty));
            var entry=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_AFTER,"positive-death-after");
            var verified=RecoveryObservation.verify(entry,recovery,held,worker,empty);
            assertEquals("EXPORT_READY",verified.stage());assertTrue(verified.retryExport());assertTrue(verified.sourceBefore());
            assertEquals(empty,verified.expected());
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,recovery,held,worker,gear));
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,recovery,held,main,empty));
            assertThrows(IOException.class,()->journal.retryUnstartedExport(player,transfer,empty));
            var acknowledged=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.SOURCE_BEFORE,"new-positive-source-before");
            assertFalse(RecoveryObservation.verify(acknowledged,recovery,held,worker,empty).sourceBefore());
            assertEquals(CustodyJournal.Stage.EXPORT_READY,journal.retryUnstartedExport(player,transfer,empty).stage());
        }
    }
    @Test void heldDeathRejectsDifferentDeathIdentityAndAnyAlreadyDrainedSource()throws Exception {
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.DEATH,transfer,worker,main,1,2,
                Custody.Phase.RECONCILIATION_REQUIRED,null,Map.of(),1,"Held");
        var held=new Custody.View(player,worker,1,operation);
        var recovery=new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,1,Custody.Phase.REQUESTED,
                List.of(worker),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,empty,UUID.randomUUID(),empty);
            journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_BEFORE,"before");
            var wrong=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_AFTER,"after");
            assertThrows(IOException.class,()->RecoveryObservation.verify(wrong,recovery,held,worker,empty));
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,empty,transfer,empty);
            var drained=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.SOURCE_DRAINED,"drain");
            assertThrows(IOException.class,()->RecoveryObservation.verify(drained,recovery,held,worker,empty));
        }
    }
    @Test void mismatchIdentifiesOnlyKnownScalarsAndNeverLeaksItemOrAdapterContents() {
        var before=new Custody.Payload("codec","26.2",4903,Base64.getEncoder().encodeToString("secret-before-items".getBytes()),Map.of(PlayerCodec.STANDARD,
                "{\"fire\":-20,\"flying\":false,\"flySpeed\":0.4}","custom:secret","hidden-before"));
        var after=new Custody.Payload("codec","26.2",4903,Base64.getEncoder().encodeToString("secret-after-items".getBytes()),Map.of(PlayerCodec.STANDARD,
                "{\"fire\":0,\"flying\":true,\"flySpeed\":0.2}","custom:secret","hidden-after"));
        String detail=RecoveryObservation.mismatch(before,after);
        assertTrue(detail.contains("itemsMatch=false"));assertTrue(detail.contains("fire=-20/0"));
        assertTrue(detail.contains("flying=false/true"));assertTrue(detail.contains("flySpeed=0.4/0.2"));
        assertFalse(detail.contains("secret-before-items"));assertFalse(detail.contains("secret-after-items"));
        assertFalse(detail.contains("hidden-before"));assertFalse(detail.contains("hidden-after"));assertTrue(detail.length()<=300);
    }
    @Test void heldUnstartedClosureRequiresFreshSourceBeforeWhilePreservingItsExactInventory()throws Exception {
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.CLOSURE_RETURN,null,worker,main,1,3,
                Custody.Phase.RECONCILIATION_REQUIRED,null,Map.of(),1,"Held");
        var held=new Custody.View(player,worker,1,operation);
        var recovery=new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,1,Custody.Phase.REQUESTED,
                List.of(worker),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);
        try(var journal=new CustodyJournal(directory)) {
            var entry=journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,gear,null,gear);
            var verified=RecoveryObservation.verify(entry,recovery,held,worker,gear);
            assertEquals("EXPORT_READY",verified.stage());assertTrue(verified.retryExport());assertTrue(verified.sourceBefore());
            assertEquals(gear,verified.expected());
            assertThrows(IOException.class,()->journal.retryUnstartedExport(player,transfer,gear));
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,recovery,held,worker,empty));
            var stale=new Custody.View(player,worker,2,operation);
            var stalePlan=new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,2,Custody.Phase.REQUESTED,
                    List.of(worker),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,stalePlan,stale,worker,gear));
            var absent=new CustodyJournal.Entry(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,gear,
                    entry.fingerprint(),entry.receipt(),null,Map.of(),null);
            assertThrows(IOException.class,()->RecoveryObservation.verify(absent,recovery,held,worker,gear));
            var changed=new CustodyJournal.Entry(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,empty,gear,
                    entry.fingerprint(),entry.receipt(),null,Map.of(),gear);
            assertThrows(IOException.class,()->RecoveryObservation.verify(changed,recovery,held,worker,gear));
            var drained=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.SOURCE_DRAINED,"already-drained");
            assertThrows(IOException.class,()->RecoveryObservation.verify(drained,recovery,held,worker,gear));
        }
    }
    @Test void ordinaryUnstartedReturnDoesNotAcquireClosureRecoveryException()throws Exception {
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.RETURN,null,worker,main,1,2,
                Custody.Phase.RECONCILIATION_REQUIRED,null,Map.of(),1,"Held");
        var held=new Custody.View(player,worker,1,operation);
        var recovery=new Custody.RecoveryPlan(UUID.randomUUID(),player,transfer,1,Custody.Phase.REQUESTED,
                List.of(worker),List.of(),Custody.RecoveryStatus.WAITING,"Observe",1);
        try(var journal=new CustodyJournal(directory)) {
            var entry=journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,gear,gear,null,gear);
            assertThrows(IOException.class,()->RecoveryObservation.verify(entry,recovery,held,worker,gear));
        }
    }
}
