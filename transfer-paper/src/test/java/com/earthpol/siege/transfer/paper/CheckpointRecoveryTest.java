package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CheckpointRecoveryTest {
    @TempDir Path directory;
    private final UUID player=UUID.randomUUID(), transfer=UUID.randomUUID(), siege=UUID.randomUUID();
    private final Custody.Backend main=Custody.Backend.towny();
    private final Custody.Backend worker=new Custody.Backend(Custody.Kind.WORKER,"eu-1",siege,3);

    private static Custody.Payload image(String value) {
        return new Custody.Payload("paper-item-nbt-v1","1.21.8",4440,
                Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)),Map.of());
    }
    private CustodyJournal.Entry entry(CustodyJournal journal,CustodyJournal.Stage stage,String after,UUID death) throws IOException {
        journal.record(player,transfer,stage,image("before"),image("payload"),death);
        return journal.afterImage(player,transfer,image(after));
    }
    private Custody.View view(Custody.Phase phase) {
        var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.ENTRY,null,main,worker,7,8,phase,
                image("payload"),Map.of(),1,null);
        boolean committed=phase.ordinal()>=Custody.Phase.OWNERSHIP_COMMITTED.ordinal();
        return new Custody.View(player,committed?worker:main,committed?8:7,operation);
    }
    private DurabilityAdapter.Recovery proof(CustodyJournal.Entry entry,DurabilityAdapter.Boundary boundary) {
        var before=boundary==DurabilityAdapter.Boundary.SOURCE_DRAINED?entry.payload():entry.before();
        return new DurabilityAdapter.Recovery("verified:checkpoint",boundary,player,transfer,
                Protocol.fingerprint(before),Protocol.fingerprint(entry.after()));
    }

    @Test void exportedSourceResumesWithoutRestoringItsPayload() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.EXPORTED,"empty",null);
            var result=CheckpointRecovery.verify(entry,view(Custody.Phase.REQUESTED),main,image("empty"),
                    proof(entry,DurabilityAdapter.Boundary.SOURCE_DRAINED));
            assertEquals(DurabilityAdapter.Boundary.SOURCE_DRAINED,result.boundary());
            assertEquals("verified:checkpoint",result.receipt());
            assertEquals(image("payload"),journal.get(player).orElseThrow().payload());
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,view(Custody.Phase.REQUESTED),main,
                    image("payload"),proof(entry,DurabilityAdapter.Boundary.SOURCE_DRAINED)));
        }
    }
    @Test void closureDestinationRecoversAgainstEscrowEpochBeforeMainCommit() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.STAGED,"incoming",null);
            var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.CLOSURE_RETURN,null,worker,main,
                    7,9,Custody.Phase.DESTINATION_STAGED,image("payload"),Map.of(),1,null);
            var escrow=new Custody.View(player,Custody.Backend.escrow(worker),8,operation);
            assertDoesNotThrow(() -> CheckpointRecovery.verify(entry,escrow,main,image("incoming"),
                    proof(entry,DurabilityAdapter.Boundary.DESTINATION_STAGED)));
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,new Custody.View(player,worker,7,operation),
                    main,image("incoming"),proof(entry,DurabilityAdapter.Boundary.DESTINATION_STAGED)));
        }
    }
    @Test void stagedDestinationCanRecoverAStorageAckLostBeforeJournalWrite() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.STAGED,"incoming-after-hooks",null);
            var result=CheckpointRecovery.verify(entry,view(Custody.Phase.ESCROWED),worker,image("incoming-after-hooks"),
                    proof(entry,DurabilityAdapter.Boundary.DESTINATION_STAGED));
            journal.acknowledge(player,transfer,result.boundary(),result.receipt());
            assertEquals("verified:checkpoint",journal.get(player).orElseThrow().durability().get(result.boundary()));
        }
    }
    @Test void recoveredOwnershipMustUseTheExactDestinationEpoch() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.ACTIVATED,"incoming",null);
            var good=view(Custody.Phase.COMPLETE);
            var stale=new Custody.View(player,worker,7,good.transfer());
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,stale,worker,image("incoming"),
                    proof(entry,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED)));
            assertDoesNotThrow(() -> CheckpointRecovery.verify(entry,good,worker,image("incoming"),
                    proof(entry,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED)));
        }
    }
    @Test void aGlobalProofDoesNotAuthorizeAnotherTransferOrBackend() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.STAGED,"incoming",null);
            var proof=proof(entry,DurabilityAdapter.Boundary.DESTINATION_STAGED);
            var unrelated=new DurabilityAdapter.Recovery(proof.receipt(),proof.boundary(),player,UUID.randomUUID(),
                    proof.beforeFingerprint(),proof.afterFingerprint());
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,view(Custody.Phase.ESCROWED),worker,image("incoming"),unrelated));
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,view(Custody.Phase.ESCROWED),main,image("incoming"),proof));
        }
    }
    @Test void partialExportImportAndDeathIntentsStayHeld() throws Exception {
        for(var stage:new CustodyJournal.Stage[]{CustodyJournal.Stage.EXPORT_INTENT,CustodyJournal.Stage.IMPORT_INTENT,CustodyJournal.Stage.DEATH_INTENT}) {
            try(var journal=new CustodyJournal(directory.resolve(stage.name()))) {
                var entry=entry(journal,stage,"current",stage==CustodyJournal.Stage.DEATH_INTENT?transfer:null);
                assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,view(Custody.Phase.REQUESTED),main,
                        image("current"),proof(entry,DurabilityAdapter.Boundary.SOURCE_DRAINED)));
            }
        }
    }
    @Test void staleStagingCannotReopenAnAlreadyActivatedTransfer() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.STAGED,"incoming",null);
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,view(Custody.Phase.COMPLETE),worker,
                    image("incoming"),proof(entry,DurabilityAdapter.Boundary.DESTINATION_STAGED)));
        }
    }
    @Test void recoveredDeathKeepsPostRespawnStateInsteadOfLostEquipment() throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var entry=entry(journal,CustodyJournal.Stage.DEATH_SAVED,"postdeath",transfer);
            var result=CheckpointRecovery.verify(entry,view(Custody.Phase.COMPLETE),worker,image("postdeath"),
                    proof(entry,DurabilityAdapter.Boundary.DEATH_AFTER));
            assertEquals(DurabilityAdapter.Boundary.DEATH_AFTER,result.boundary());
            assertThrows(IOException.class,() -> CheckpointRecovery.verify(entry,view(Custody.Phase.COMPLETE),worker,
                    image("before"),proof(entry,DurabilityAdapter.Boundary.DEATH_AFTER)));
        }
    }
    @Test void finalNativeCheckpointPreservesLaterLootForTheExactCompletedWorkerOwner()throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            var original=entry(journal,CustodyJournal.Stage.ACTIVATED,"arrival",null);
            var entry=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED,"positive-arrival");
            var finalProof=new DurabilityAdapter.Recovery("verified:final-native",DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,null,null,"","");
            var result=CheckpointRecovery.verify(entry,view(Custody.Phase.COMPLETE),worker,image("later loot"),finalProof);
            assertEquals(DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,result.boundary());
            assertEquals(image("arrival"),journal.get(player).orElseThrow().after());
            assertEquals(original.payload(),journal.get(player).orElseThrow().payload());
            assertThrows(IOException.class,()->CheckpointRecovery.verify(original,view(Custody.Phase.COMPLETE),worker,image("later loot"),finalProof));
            var stale=new Custody.View(player,worker,7,view(Custody.Phase.COMPLETE).transfer());
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,stale,worker,image("later loot"),finalProof));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,view(Custody.Phase.COMPLETE),main,image("later loot"),finalProof));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,view(Custody.Phase.OWNERSHIP_COMMITTED),worker,image("later loot"),finalProof));
        }
    }
    @Test void finalNativeCheckpointCanObserveHeldSavedDeathWithoutRepeatingItsDrops()throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,image("predeath"),image("respawn"),transfer,image("respawn"));
            journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_BEFORE,"positive-death-before");
            var entry=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_AFTER,"positive-death-after");
            var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.DEATH,transfer,worker,main,9,10,
                    Custody.Phase.RECONCILIATION_REQUIRED,null,Map.of(),1,"Held");
            var held=new Custody.View(player,worker,9,operation);
            var finalProof=new DurabilityAdapter.Recovery("verified:final-native",DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,null,null,"","");
            assertEquals(DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,
                    CheckpointRecovery.verify(entry,held,worker,image("respawn"),finalProof).boundary());
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,held,worker,image("predeath"),finalProof));
            assertEquals(CustodyJournal.Stage.EXPORT_INTENT,journal.get(player).orElseThrow().stage());
            assertFalse(journal.get(player).orElseThrow().durability().containsKey(DurabilityAdapter.Boundary.SOURCE_BEFORE));
        }
    }
    @Test void committedDeathRecoverySurvivesAnotherRestartBeforeItsRequestedExportRuns()throws Exception {
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,image("predeath"),image("respawn"),transfer,image("respawn"));
            journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_BEFORE,"positive-death-before");
            journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DEATH_AFTER,"positive-death-after");
            journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.SOURCE_BEFORE,"positive-resume-before");
            var entry=journal.retryUnstartedExport(player,transfer,image("respawn"));
            var operation=new Custody.Transfer(transfer,player,siege,Custody.Reason.DEATH,transfer,worker,main,9,10,
                    Custody.Phase.REQUESTED,null,Map.of(),1,null);
            var current=new Custody.View(player,worker,9,operation);
            var finalProof=new DurabilityAdapter.Recovery("verified:final-native",DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,null,null,"","");
            var result=CheckpointRecovery.verify(entry,current,worker,image("respawn"),finalProof);
            assertEquals(DurabilityAdapter.Boundary.SOURCE_BEFORE,result.boundary());
            assertEquals("positive-resume-before",result.receipt());
            assertEquals(CustodyJournal.Stage.EXPORT_READY,journal.get(player).orElseThrow().stage());
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,current,worker,image("predeath"),finalProof));
            assertThrows(IOException.class,()->CheckpointRecovery.verify(entry,new Custody.View(player,worker,8,operation),worker,image("respawn"),finalProof));
        }
    }
}
