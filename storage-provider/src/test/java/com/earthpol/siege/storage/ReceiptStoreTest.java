package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReceiptStoreTest {
    @Test void immediateAcknowledgmentConsumesOnlyItsOwnDurableHeadAcrossStoreInstances()throws Exception {
        Path directory=temporary.resolve("committed");ReceiptStore writer=new ReceiptStore(directory);
        var value=ReceiptStore.scoped(new ReceiptStore.Receipt("boot","SOURCE_DRAINED","p","t","before","after",1,StorageMonitor.PIN,1,List.of(),Map.of()));
        String receipt=writer.commit(value);ReceiptStore observer=new ReceiptStore(directory);
        assertSame(value,observer.takeCommitted(receipt).orElseThrow());
        assertTrue(observer.takeCommitted(receipt).isEmpty());
        assertEquals(value,observer.read(receipt));assertEquals(Optional.of(receipt),observer.head());
        var newer=ReceiptStore.scoped(new ReceiptStore.Receipt("boot","DESTINATION_ACTIVATED","p","t","before","after",2,StorageMonitor.PIN,2,List.of(),Map.of()));
        String current=writer.commit(newer);
        assertThrows(java.io.IOException.class,()->observer.takeCommitted(receipt));
        assertSame(newer,observer.takeCommitted(current).orElseThrow());
    }
    @Test void explicitGlobalMetadataRemainsVerifiedWhenOnlyTheFinishedDimensionIsRetired()throws Exception {
        Path server=Files.createDirectory(temporary.resolve("canvas")),level=server.resolve("level.dat");Files.writeString(level,"global header");
        Path world=Files.createDirectories(server.resolve("dimensions/siege/finished")),region=Files.createDirectory(world.resolve("region")),chunk=region.resolve("r.0.0.mca");
        Files.writeString(chunk,"disposable battlefield");String metadata="metadata-file:"+level;
        List<String> active=List.of(world.toString(),metadata,"metadata-file:"+server.resolve("level.dat_old"));
        var store=new ReceiptStore(temporary.resolve("canvas-receipts"));
        String first=store.commit(new ReceiptStore.Receipt("boot","SOURCE_DRAINED","p","t","before","after",1,StorageMonitor.PIN,1,active,ReceiptStore.snapshot(active,true)));
        assertTrue(store.verify(first));assertTrue(store.read(first).files().containsKey(level.toAbsolutePath().toString()));
        Files.writeString(level,"changed global header");assertFalse(store.verify(first));Files.writeString(level,"global header");
        List<String> retired=List.of(metadata,"metadata-file:"+server.resolve("level.dat_old"));
        String last=store.commit(new ReceiptStore.Receipt("boot","INSTANCE_RETIRED","","t","","",2,StorageMonitor.PIN,2,retired,ReceiptStore.snapshot(retired,true)));
        assertFalse(store.read(last).files().containsKey(chunk.toAbsolutePath().toString()));Files.delete(chunk);assertTrue(store.verify(last));
        Files.writeString(level,"post-retirement metadata drift");assertFalse(store.verify(last));
        assertThrows(java.io.IOException.class,()->ReceiptStore.snapshot(List.of("metadata-file:"+server.resolve("arbitrary.txt")),false));
    }
    @TempDir Path temporary;
    @Test void receiptBindsEntireGlobalImageAndDetectsMutationOrAdditionalStorage()throws Exception {
        Path world=Files.createDirectory(temporary.resolve("world"));Path region=Files.createDirectories(world.resolve("region"));
        Files.writeString(region.resolve("r.0.0.mca"),"chest contains the current supplies");
        Files.writeString(region.resolve("r.0.0_oversized_0_0.nbt"),"legacy oversized chest supplies");
        List<String> roots=List.of(world.toString());ReceiptStore store=new ReceiptStore(temporary.resolve("receipts"));
        var value=new ReceiptStore.Receipt("boot","SOURCE_DRAINED","player","transfer","before","after",19,
                StorageMonitor.PIN,123,roots,ReceiptStore.snapshot(roots,true));
        String receipt=store.commit(value);
        assertEquals(Optional.of(receipt),store.head());assertEquals(value,store.read(receipt));assertTrue(store.verify(receipt));
        assertTrue(value.files().keySet().stream().anyMatch(path->path.endsWith(".nbt")));
        Files.writeString(world.resolve("level.dat"),"an additional world state");assertFalse(store.verify(receipt));
        Files.delete(world.resolve("level.dat"));Files.writeString(region.resolve("r.0.0.mca"),"rolled back chest");assertFalse(store.verify(receipt));
    }
    @Test void corruptedManifestCannotBecomeRecoveryProof()throws Exception {
        Path world=Files.createDirectory(temporary.resolve("world"));ReceiptStore store=new ReceiptStore(temporary.resolve("receipts"));
        var value=new ReceiptStore.Receipt("boot","DEATH_AFTER","player","death","before","after",1,StorageMonitor.PIN,1,List.of(world.toString()),Map.of());
        String receipt=store.commit(value);String hash=receipt.substring("paper-checkpoint:".length());
        Files.writeString(temporary.resolve("receipts").resolve(hash+".checkpoint"),"damaged");
        assertThrows(java.io.IOException.class,()->store.read(receipt));assertThrows(java.io.IOException.class,store::head);
    }
    @Test void priorStorageFaultNeedsExactUnchangedGlobalProofBeforeStartup()throws Exception {
        Path world=Files.createDirectory(temporary.resolve("world"));Path file=world.resolve("level.dat");Files.writeString(file,"acknowledged world");
        Path directory=temporary.resolve("receipts");ReceiptStore store=new ReceiptStore(directory);List<String> roots=List.of(world.toString());
        String receipt=store.commit(new ReceiptStore.Receipt("boot","CLEAN_SHUTDOWN","","","","",1,StorageMonitor.PIN,1,roots,ReceiptStore.snapshot(roots,true)));
        ReceiptStore.markFault(directory,"boot","late world close","java.io.IOException");
        assertThrows(java.io.IOException.class,()->store.reconcileFault(Optional.empty()));
        Files.writeString(file,"different world after failed close");
        assertThrows(java.io.IOException.class,()->store.reconcileFault(Optional.of(receipt)));
        Files.writeString(file,"acknowledged world");store.reconcileFault(Optional.of(receipt));assertFalse(Files.exists(directory.resolve("FAULT")));
    }
}
