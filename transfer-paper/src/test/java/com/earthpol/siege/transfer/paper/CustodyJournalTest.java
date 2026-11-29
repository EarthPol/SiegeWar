package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class CustodyJournalTest {
    @TempDir Path directory;
    private static Custody.Payload payload(String item) {
        return new Custody.Payload("paper-item-nbt-v1","1.21.8",4440,Base64.getEncoder().encodeToString(item.getBytes()),Map.of("state","test"));
    }
    @Test void savesBeforeAndAfterAndRejectsChangedExport() throws Exception {
        UUID player=UUID.randomUUID(),transfer=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,payload("original"),payload("loot"),null);
            assertFalse(journal.settled());
            assertThrows(java.io.IOException.class,() -> journal.record(player,transfer,CustodyJournal.Stage.EXPORTED,payload("original"),payload("changed"),null));
            journal.record(player,transfer,CustodyJournal.Stage.EXPORTED,payload("original"),payload("loot"),null);
        }
        try(var journal=new CustodyJournal(directory)) {
            assertEquals("bG9vdA==",journal.get(player).orElseThrow().payload().itemsBase64());
            assertFalse(journal.settled());
            journal.record(player,transfer,CustodyJournal.Stage.RELEASED,payload("original"),payload("loot"),null);
            assertTrue(journal.settled());
        }
    }
    @Test void activationCannotReplayStaleImport() throws Exception {
        UUID player=UUID.randomUUID(),transfer=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.STAGED,payload("old"),payload("current"),null);
            journal.record(player,transfer,CustodyJournal.Stage.ACTIVATED,payload("old"),payload("current"),null);
            assertThrows(java.io.IOException.class,() -> journal.record(player,transfer,CustodyJournal.Stage.IMPORT_INTENT,payload("old"),payload("current"),null));
        }
    }
    @Test void deathBeforeImageDoesNotBecomeRespawnInventory() throws Exception {
        UUID player=UUID.randomUUID(),death=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,death,CustodyJournal.Stage.DEATH_INTENT,payload("lost"),payload("lost"),death);
            journal.record(player,death,CustodyJournal.Stage.DEATH_SAVED,payload("lost"),payload("lost"),death);
            journal.record(player,death,CustodyJournal.Stage.EXPORT_INTENT,payload("lost"),payload("postdeath"),death);
            assertEquals(payload("postdeath"),journal.get(player).orElseThrow().payload());
            assertFalse(journal.settled());
        }
    }
    @Test void positiveStorageReceiptIsBoundToSavedImageAndCannotChange() throws Exception {
        UUID player=UUID.randomUUID(),transfer=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory)) {
            var entry=journal.record(player,transfer,CustodyJournal.Stage.STAGED,payload("old"),payload("incoming"),null);
            journal.afterImage(player,transfer,payload("actual-after-hooks"));
            var saved=journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DESTINATION_STAGED,"storage:receipt-1");
            assertNotEquals(entry.receipt(),saved.receipt());
            assertEquals(payload("actual-after-hooks"),saved.after());
            assertEquals(saved,journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DESTINATION_STAGED,"storage:receipt-1"));
            assertThrows(java.io.IOException.class,() -> journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.DESTINATION_STAGED,"different"));
        }
    }
    @Test void stageAndAfterImageSurviveTogetherWithPriorReceipts() throws Exception {
        UUID player=UUID.randomUUID(),transfer=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory)) {
            journal.record(player,transfer,CustodyJournal.Stage.EXPORT_INTENT,payload("loot"),payload("loot"),null,payload("loot"));
            journal.acknowledge(player,transfer,DurabilityAdapter.Boundary.SOURCE_BEFORE,"storage:before");
            var drained=journal.record(player,transfer,CustodyJournal.Stage.EXPORTED,payload("loot"),payload("loot"),null,payload("empty"));
            assertSame(drained,journal.afterImage(player,transfer,payload("empty")));
        }
        try(var journal=new CustodyJournal(directory)) {
            var saved=journal.get(player).orElseThrow();
            assertEquals(CustodyJournal.Stage.EXPORTED,saved.stage());
            assertEquals(payload("empty"),saved.after());
            assertEquals("storage:before",saved.durability().get(DurabilityAdapter.Boundary.SOURCE_BEFORE));
        }
    }
    @Test void publishedReadsDoNotWaitForTheDiskWriterMonitor() throws Exception {
        UUID player=UUID.randomUUID();
        try(var journal=new CustodyJournal(directory);var reader=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var entry=journal.record(player,UUID.randomUUID(),CustodyJournal.Stage.ACTIVATED,payload("old"),payload("current"),null);
            synchronized(journal) {
                var read=reader.submit(()->java.util.List.of(journal.get(player).orElseThrow(),journal.entries().get(player),journal.settled()));
                assertEquals(java.util.List.of(entry,entry,true),read.get(2,java.util.concurrent.TimeUnit.SECONDS));
            }
        }
    }
}
