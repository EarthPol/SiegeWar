package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class ScopedStorageTest {
    @TempDir Path temporary;
    @Test void explicitRegionAndPlayerReceiptNeverIncludesOrReadsUnrelatedWorldStorage()throws Exception {
        Path world=Files.createDirectories(temporary.resolve("world")),regions=Files.createDirectory(world.resolve("region"));
        Path affected=Files.writeString(regions.resolve("r.0.0.mca"),"changed chest"),player=Files.writeString(world.resolve("player.dat"),"drained inventory");
        Path unrelated=Files.writeString(regions.resolve("r.90000.90000.mca"),"unrelated existing region");
        // A whole-world walker would discover this directory; the explicit checkpoint never enumerates its contents.
        Files.createDirectories(world.resolve("unrelated-inaccessible-storage/r.3.3.mca"));
        var files=ReceiptStore.snapshotFiles(List.of(affected.toString(),player.toString()),true);
        var store=new ReceiptStore(temporary.resolve("receipts"));
        String id=store.commit(ReceiptStore.scoped(new ReceiptStore.Receipt("boot","SOURCE_DRAINED","p","t","before","after",1,StorageMonitor.PIN,1,List.of(world.toString()),files)));
        assertEquals(2,store.read(id).schema());assertEquals(Set.of(affected.toString(),player.toString()),store.read(id).files().keySet());
        Files.writeString(unrelated,"arbitrary unrelated drift");assertTrue(store.verify(id));
        Files.writeString(affected,"restored chest");assertFalse(store.verify(id));
    }
    @Test void absenceWitnessDetectsDeletedPayloadReturningOrNewPayloadCreation()throws Exception {
        Path payload=temporary.resolve("c.-1.32.mcc");
        var store=new ReceiptStore(temporary.resolve("receipts"));
        var absent=ReceiptStore.snapshotFiles(List.of(payload.toString()),true);assertEquals(ReceiptStore.ABSENT,absent.get(payload.toString()));
        String id=store.commit(ReceiptStore.scoped(new ReceiptStore.Receipt("boot","SOURCE_DRAINED","p","t","b","a",1,StorageMonitor.PIN,1,List.of(),absent)));
        assertTrue(store.verify(id));Files.writeString(payload,"restored dropped items");assertFalse(store.verify(id));
        Files.delete(payload);assertTrue(store.verify(id));
    }
    @Test void nativeWriteAheadPathsSurviveRestartAndClearOnlyAfterAcknowledgment()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("ledger")),region=temporary.resolve("r.-1.1.mca"),player=temporary.resolve("player.dat");
        var ledger=new ScopedStorageLedger(directory,Map.of());ledger.touch(List.of(region.toString(),player.toString()));
        assertEquals(Set.of(region.toString(),player.toString()),new ScopedStorageLedger(directory,Map.of()).pending());
        var acknowledged=Map.of(region.toString(),"region-hash",player.toString(),"player-hash");ledger.acknowledged(acknowledged);
        var restarted=new ScopedStorageLedger(directory,acknowledged);assertTrue(restarted.pending().isEmpty());assertEquals(acknowledged,restarted.baseFiles());
        restarted.touch(List.of(player.toString()));assertEquals(Set.of(player.toString()),restarted.pending());
        assertEquals(Set.of(region.toString(),player.toString()),restarted.paths());
    }
    @Test void partialPlayerAcknowledgmentPreservesUnselectedDirtyHistoryAndFailsClosedForDeferredWorldDrift()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("partial-ledger"));
        Path world=Files.writeString(temporary.resolve("r.0.0.mca"),"old world"),alice=Files.writeString(temporary.resolve("alice.dat"),"before"),bob=Files.writeString(temporary.resolve("bob.dat"),"bob");
        String backup=temporary.resolve("alice.dat_old").toString();
        Map<String,String> base=ReceiptStore.snapshotFiles(List.of(world.toString(),alice.toString(),bob.toString(),backup),false);
        var ledger=new ScopedStorageLedger(directory,base);ledger.touch(List.of(world.toString(),alice.toString(),bob.toString(),backup));
        Files.writeString(world,"new deferred world");Files.writeString(alice,"new player");
        Map<String,String> next=new TreeMap<>(base);next.putAll(ReceiptStore.snapshotFiles(List.of(alice.toString(),backup),true));
        var store=new ReceiptStore(temporary.resolve("partial-receipts"));
        String receipt=store.commit(ReceiptStore.scoped(new ReceiptStore.Receipt("boot","SOURCE_DRAINED","alice","t","before","after",1,StorageMonitor.PIN,1,List.of(),next)));
        ledger.acknowledgedPartial(next,List.of(alice.toString(),backup));
        var restarted=new ScopedStorageLedger(directory,next);
        assertEquals(Set.of(world.toString(),bob.toString()),restarted.pending());assertEquals(next,restarted.baseFiles());
        assertEquals(base.get(world.toString()),next.get(world.toString()));assertFalse(store.verify(receipt));
        Map<String,String> complete=ReceiptStore.snapshotFiles(next.keySet(),true);restarted.acknowledged(complete);assertTrue(restarted.pending().isEmpty());
    }
    @Test void partialAcknowledgmentCannotChangeDropOrAddUnselectedWitnesses()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("strict-partial"));String alice=temporary.resolve("alice.dat").toString(),world=temporary.resolve("r.0.0.mca").toString(),unknown=temporary.resolve("unrelated.dat").toString();
        var ledger=new ScopedStorageLedger(directory,Map.of(alice,"old player",world,"old world"));ledger.touch(List.of(alice,world));
        assertThrows(IOException.class,()->ledger.acknowledgedPartial(Map.of(alice,"new player",world,"forged world"),Set.of(alice)));
        assertThrows(IOException.class,()->ledger.acknowledgedPartial(Map.of(alice,"new player"),Set.of(alice)));
        assertThrows(IOException.class,()->ledger.acknowledgedPartial(Map.of(alice,"new player",world,"old world",unknown,"extra"),Set.of(alice)));
        assertEquals(Set.of(alice,world),ledger.pending());assertEquals("old world",ledger.baseFiles().get(world));
    }
    @Test void verifiedColdBaseCompactionNeverClearsPendingOrRewritesTheJournal()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("cold-base")),region=Files.createDirectory(temporary.resolve("region"));
        String parent=region.resolve("r.0.0.mca").toString(),child=region.resolve("c.0.0.mcc").toString();
        var ledger=new ScopedStorageLedger(directory,Map.of(parent,ReceiptStore.ABSENT,child,ReceiptStore.ABSENT));ledger.touch(Set.of(child));
        byte[] journal=Files.readAllBytes(directory.resolve("TOUCHED"));ledger.compactVerifiedBase();
        assertEquals(Map.of(parent,ReceiptStore.ABSENT),ledger.baseFiles());assertEquals(Set.of(child),ledger.pending());assertArrayEquals(journal,Files.readAllBytes(directory.resolve("TOUCHED")));
        assertEquals(Set.of(child),new ScopedStorageLedger(directory,ledger.baseFiles()).pending());
    }
    @Test void tornJournalOrUnavailableAffectedFileCannotBeAccepted()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("ledger"));var ledger=new ScopedStorageLedger(directory,Map.of());
        ledger.touch(List.of(temporary.resolve("player.dat").toString()));
        Files.write(directory.resolve("TOUCHED"),new byte[]{0,9,65},StandardOpenOption.APPEND);
        assertThrows(IOException.class,()->new ScopedStorageLedger(directory,Map.of()));
        Path notAFile=Files.createDirectory(temporary.resolve("r.0.0.mca"));
        assertThrows(IOException.class,()->ReceiptStore.snapshotFiles(List.of(notAFile.toString()),true));
    }
    @Test void repeatedPendingPathsDoNotRewriteTheJournalAndNewPathsRemainDurable()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("deduplicated-ledger")),first=temporary.resolve("first.dat"),second=temporary.resolve("second.dat");
        var ledger=new ScopedStorageLedger(directory,Map.of());ledger.touch(List.of(first.toString()));
        Path journal=directory.resolve("TOUCHED");byte[] before=Files.readAllBytes(journal);var modified=Files.getLastModifiedTime(journal);
        for(int index=0;index<20;index++)ledger.touch(List.of(first.toString(),first.resolveSibling(".").resolve(first.getFileName()).toString()));
        assertArrayEquals(before,Files.readAllBytes(journal));assertEquals(modified,Files.getLastModifiedTime(journal));
        ledger.touch(List.of(first.toString(),second.toString()));assertTrue(Files.size(journal)>before.length);
        assertEquals(Set.of(first.toString(),second.toString()),new ScopedStorageLedger(directory,Map.of()).pending());
        ledger.acknowledged(Map.of(first.toString(),"first",second.toString(),"second"));assertTrue(ledger.pending().isEmpty());
        long acknowledgedSize=Files.size(journal);ledger.touch(List.of(first.toString()));assertTrue(Files.size(journal)>acknowledgedSize);
        assertEquals(Set.of(first.toString()),new ScopedStorageLedger(directory,Map.of()).pending());
    }
    @Test void forcedPendingPathsBypassAnotherAppendMonitorButNewPathsStillWait()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("nonblocking-ledger")),first=temporary.resolve("first.dat"),second=temporary.resolve("second.dat");
        var ledger=new ScopedStorageLedger(directory,Map.of());ledger.touch(List.of(first.toString()));
        var duplicate=new CompletableFuture<Void>();var added=new CompletableFuture<Void>();var started=new CountDownLatch(1);
        synchronized(ledger) {
            Thread.ofPlatform().start(()->{try{ledger.touch(List.of(first.toString()));duplicate.complete(null);}catch(Throwable error){duplicate.completeExceptionally(error);}});
            Thread.ofPlatform().start(()->{started.countDown();try{ledger.touch(List.of(second.toString()));added.complete(null);}catch(Throwable error){added.completeExceptionally(error);}});
            duplicate.get(2,TimeUnit.SECONDS);assertTrue(started.await(2,TimeUnit.SECONDS));assertFalse(added.isDone());
            assertEquals(Set.of(first.toString()),ledger.pending());
        }
        added.get(2,TimeUnit.SECONDS);assertEquals(Set.of(first.toString(),second.toString()),new ScopedStorageLedger(directory,Map.of()).pending());
    }
    @Test void retirementDropsOnlyExactDimensionPathsAndRetainsOtherAnchors()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("ledger")),world=temporary.resolve("dimensions/siege_a"),other=temporary.resolve("dimensions/siege_ab/region/r.0.0.mca");
        Path file=world.resolve("region/r.0.0.mca");var ledger=new ScopedStorageLedger(directory,Map.of(file.toString(),"old",other.toString(),"other"));
        ledger.touch(List.of(file.toString(),other.toString()));ledger.retire(world.toString());
        assertEquals(Set.of(other.toString()),ledger.paths());assertEquals(Set.of(other.toString()),new ScopedStorageLedger(directory,Map.of(other.toString(),"other")).pending());
    }
    @Test void trustedImmutableSnapshotCanBeAcknowledgedThenRetiredWithoutRenormalizingHistory()throws Exception {
        Path directory=Files.createDirectory(temporary.resolve("trusted-ledger")),finished=temporary.resolve("dimensions/finished"),other=temporary.resolve("dimensions/other/region/r.0.0.mca");
        String retired=finished.resolve("region/r.0.0.mca").toString();Map<String,String> files=Map.of(retired,"old",other.toString(),"retained");
        var ledger=new ScopedStorageLedger(directory,Map.of());ledger.touch(files.keySet());ledger.acknowledgedTrusted(files);
        assertEquals(files,ledger.baseFiles());assertTrue(ledger.pending().isEmpty());
        ledger.retire(finished.toString());assertEquals(Map.of(other.toString(),"retained"),ledger.baseFiles());
    }
    @Test void legacyCanvasManifestIsRejectedWithoutFollowingItsWorldRoot()throws Exception {
        String prior=StorageMonitor.PIN;
        try {
            StorageMonitor.PIN="canvas-26.2-941:test";var store=new ReceiptStore(temporary.resolve("receipts"));
            String id=store.commit(new ReceiptStore.Receipt("boot","CLEAN_SHUTDOWN","","","","",1,StorageMonitor.PIN,1,List.of(temporary.resolve("nonexistent-world").toString()),Map.of()));
            assertFalse(store.verify(id));
        }finally{StorageMonitor.PIN=prior;}
    }
}
