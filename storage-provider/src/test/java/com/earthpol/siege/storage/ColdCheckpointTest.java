package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ColdCheckpointTest {
    @TempDir Path directory;
    private static final String BOOT="verified-before-native-writers",PIN="canvas-26.2-941:3fc95dbfadb8c447035563f09a81951faf90f5e9a66062ca3f513041197a1ad3";

    @Test void recoveryMembershipUsesOnlyTheOriginalPresentCleanShutdownPaths()throws Exception {
        var presentField=StorageMonitor.class.getDeclaredField("coldPresentPaths");presentField.setAccessible(true);
        var boundaryField=StorageMonitor.class.getDeclaredField("coldBoundary");boundaryField.setAccessible(true);
        Object oldPresent=presentField.get(null),oldBoundary=boundaryField.get(null);
        boolean oldInstalled=StorageMonitor.installed;String oldReceipt=StorageMonitor.coldReceipt,oldPin=StorageMonitor.PIN;
        try {
            StorageMonitor.installed=false;StorageMonitor.coldReceipt=null;StorageMonitor.PIN=PIN;
            Path player=Files.writeString(directory.resolve("player.dat"),"clean carried gear"),absent=directory.resolve("absent.dat"),later=directory.resolve("later.dat");
            var store=new ReceiptStore(directory.resolve("membership"));
            var original=ReceiptStore.scoped(new ReceiptStore.Receipt("previous-boot","CLEAN_SHUTDOWN","","","","",1,PIN,1,List.of(),ReceiptStore.snapshotFiles(List.of(player.toString(),absent.toString()),false)));
            String id=store.commit(original);assertTrue(store.verify(id));
            StorageMonitor.establishColdReceipt(id,store.read(id));StorageMonitor.installed=true;
            Files.writeString(player,"legitimate newly looted gear");Files.writeString(absent,"now present");Files.writeString(later,"later player");
            var newer=ReceiptStore.scoped(new ReceiptStore.Receipt("current-boot","SOURCE_DRAINED","","","","",2,PIN,2,List.of(),ReceiptStore.snapshotFiles(List.of(player.toString(),absent.toString(),later.toString()),false)));
            store.commit(newer);
            assertTrue(StorageMonitor.coldContains(player.toString()));
            assertFalse(StorageMonitor.coldContains(absent.toString()));assertFalse(StorageMonitor.coldContains(later.toString()));
            assertThrows(IOException.class,()->StorageMonitor.coldContains("relative-player.dat"));
            assertThrows(IOException.class,()->StorageMonitor.establishColdReceipt(id,original));
        }finally {
            presentField.set(null,oldPresent);boundaryField.set(null,oldBoundary);StorageMonitor.installed=oldInstalled;StorageMonitor.coldReceipt=oldReceipt;StorageMonitor.PIN=oldPin;
        }
    }

    @Test void verifiedPreWriterWitnessSurvivesLegitimateNativeStartupMetadataWrites()throws Exception {
        Path world=Files.createDirectory(directory.resolve("world")),level=world.resolve("level.dat");
        Files.writeString(level,"acknowledged shutdown metadata");
        var store=new ReceiptStore(directory.resolve("receipts"));
        var paths=List.of(level.toString());
        String id=store.commit(ReceiptStore.scoped(new ReceiptStore.Receipt("previous-boot","CLEAN_SHUTDOWN","","","","",1,PIN,1,List.of(),ReceiptStore.snapshotFiles(paths,false))));
        assertEquals(ReceiptStore.snapshotFiles(paths,false),store.read(id).files());
        Files.writeString(level,"native startup changed the level metadata");
        assertNotEquals(ReceiptStore.snapshotFiles(paths,false),store.read(id).files());
        assertEquals("CLEAN_SHUTDOWN",verify(store,id,id,BOOT,PIN).orElseThrow().boundary());
    }

    @Test void absentMismatchedTamperedOrDifferentBootWitnessCannotAuthorizeRecovery()throws Exception {
        var store=new ReceiptStore(directory.resolve("receipts"));
        String id=store.commit(ReceiptStore.scoped(new ReceiptStore.Receipt("previous-boot","CLEAN_SHUTDOWN","","","","",1,PIN,1,List.of(),Map.of())));
        assertTrue(verify(store,null,null,BOOT,PIN).isEmpty());
        assertThrows(IOException.class,()->verify(store,id,null,BOOT,PIN));
        assertThrows(IOException.class,()->verify(store,null,id,BOOT,PIN));
        assertThrows(IOException.class,()->verify(store,id,id,"another-boot",PIN));
        assertThrows(IOException.class,()->verify(store,id,id,BOOT,StorageProfiles.pin(StorageProfiles.PAPER)));
        Path receipt=directory.resolve("receipts").resolve(id.substring("paper-checkpoint:".length())+".checkpoint");
        Files.writeString(receipt,"tampered");
        assertThrows(IOException.class,()->verify(store,id,id,BOOT,PIN));
    }

    @Test void legacyCanvasWitnessCannotAuthorizeTheNewScopedIdentity()throws Exception {
        var store=new ReceiptStore(directory.resolve("receipts"));
        String id=store.commit(new ReceiptStore.Receipt("previous-boot","CLEAN_SHUTDOWN","","","","",1,PIN,1,
                List.of(directory.resolve("must-never-enumerate").toString()),Map.of()));
        assertThrows(IOException.class,()->verify(store,id,id,BOOT,PIN));
    }

    private Optional<ReceiptStore.Receipt> verify(ReceiptStore store,String expected,String observed,String boot,String pin)throws IOException {
        return ColdCheckpoint.verified(store,expected,observed,BOOT,boot,PIN,pin);
    }
}
