package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CanvasWorldBarrierTest {
    @TempDir Path directory;
    @Test void resolvesOnlyExactNativeRegionFilesIncludingNegativeCoordinatesAndDimensions() {
        Path dimension=directory.resolve("dimensions/minecraft/siege_123");
        var file=CanvasWorldBarrier.regionFile(dimension.resolve("entities/r.-16.20.mca")).orElseThrow();
        assertEquals(dimension,file.world());assertEquals("entities",file.storage());assertEquals(-16,file.x());assertEquals(20,file.z());
        assertTrue(CanvasWorldBarrier.regionFile(dimension.resolve("poi/r.0.-1.oversized.nbt")).isPresent());
        assertTrue(CanvasWorldBarrier.regionFile(dimension.resolve("other/r.0.0.mca")).isEmpty());
        assertTrue(CanvasWorldBarrier.regionFile(dimension.resolve("region/c.0.0.mcc")).isEmpty());
        assertTrue(CanvasWorldBarrier.regionFile(dimension.resolve("region/r.2147483648.0.mca")).isEmpty());
    }
    @Test void pendingMcaQueuesAreDistinctByStorageAndNeverExpandedAgainForSidecarTombstones() {
        Path world=directory.resolve("world");List<String> pending=new ArrayList<>();
        pending.add(world.resolve("region/r.-1.0.mca").toString());
        pending.add(world.resolve("entities/r.-1.0.mca").toString());
        for(int index=0;index<1024;index++) {
            pending.add(world.resolve("region/c."+index+".0.mcc").toString());
            pending.add(world.resolve("region/r.-1.0.oversized.nbt").toString());
            pending.add(world.resolve("region/r.-1.0_oversized_"+index+"_0.nbt").toString());
        }
        var files=CanvasWorldBarrier.pendingRegionFiles(pending);
        assertEquals(Set.of(new CanvasWorldBarrier.RegionFile(world,"region",-1,0),
                new CanvasWorldBarrier.RegionFile(world,"entities",-1,0)),files);
    }
    @Test void unloadCertificateCannotMoveToAnotherWorldDirectoryOrNativeHandle()throws Exception {
        UUID world=UUID.randomUUID();Path root=directory.resolve("dimensions/minecraft/siege_a");Object handle=new Object();
        var proof=new CanvasWorldBarrier.Unloaded(world,root,handle);
        assertTrue(CanvasWorldBarrier.matches(proof,world,root,handle));
        assertFalse(CanvasWorldBarrier.matches(proof,UUID.randomUUID(),root,handle));
        assertFalse(CanvasWorldBarrier.matches(proof,world,directory.resolve("dimensions/minecraft/siege_ab"),handle));
        assertFalse(CanvasWorldBarrier.matches(proof,world,root,new Object()));assertFalse(CanvasWorldBarrier.matches(null,world,root,handle));
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requireUnloaded(world,root,handle));
    }
    @Test void retirementExcludesOnlyItsExactSubtreeKeepingOtherWorldAndPlayerPendingWrites() {
        Path root=directory.resolve("dimensions/minecraft/siege_a");
        String retired=root.resolve("region/r.0.0.mca").toString(),sibling=directory.resolve("dimensions/minecraft/siege_ab/region/r.0.0.mca").toString(),
                player=directory.resolve("players/data/player.dat").toString();
        assertEquals(Set.of(sibling,player),CanvasWorldBarrier.outsideRetired(List.of(retired,sibling,player),root));
    }
    @Test void zeroRegionUnloadCanFinishOnlyItsOwnEmptyNativeIoCloseWithoutSyntheticSaving()throws Exception {
        CanvasWorldBarrier.requireEmptyClose(true,0,0);
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requireEmptyClose(false,0,0));
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requireEmptyClose(true,1,0));
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requireEmptyClose(true,0,1));
        var nativeClose=new EmptyNativeClose();CanvasWorldBarrier.closeEmptyStorage(nativeClose);
        assertEquals(List.of(false,true,false,true,false),nativeClose.arguments);
    }
    @Test void batchedWriteAheadPathsMatchNativeChunkNamesWithoutExpandingUnownedChunks() {
        Path world=directory.resolve("world");long chunk=((long)32<<32)|(-1&0xffffffffL);
        Set<String> expected=new HashSet<>();
        for(String storage:List.of("region","entities","poi"))for(String name:List.of("r.-1.1.mca","c.-1.32.mcc","r.-1.1.oversized.nbt","r.-1.1_oversized_-1_32.nbt"))
            expected.add(world.resolve(storage).resolve(name).toString());
        assertEquals(expected,CanvasWorldBarrier.savePaths(world,new long[]{chunk,chunk}));
        assertTrue(CanvasWorldBarrier.savePaths(world,new long[0]).isEmpty());
    }
    @Test void writeAheadPreparationCannotBeReusedAfterARegionMergeSplitOrUnload()throws Exception {
        Object region=new Object();CanvasWorldBarrier.requirePreparedRegion(region,region);CanvasWorldBarrier.requirePreparedRegion(null,null);
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requirePreparedRegion(region,new Object()));
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requirePreparedRegion(region,null));
        assertThrows(java.io.IOException.class,()->CanvasWorldBarrier.requirePreparedRegion(null,region));
    }
    @Test void declarationAnchorsInTheSameNativeRegionReadItsHoldersOnlyOnce()throws Exception {
        Map<String,CanvasWorldBarrier.Prepared> regions=new HashMap<>();Object region=new Object();int[] reads={0};
        var expected=new CanvasWorldBarrier.Prepared(region,directory,new long[]{0});
        for(int anchor=0;anchor<1024;anchor++)assertSame(expected,CanvasWorldBarrier.prepareRegion(regions,"world:1",region,()->{reads[0]++;return expected;}));
        assertEquals(1,reads[0]);
        Object replacement=new Object();var next=new CanvasWorldBarrier.Prepared(replacement,directory,new long[]{1});
        assertSame(next,CanvasWorldBarrier.prepareRegion(regions,"world:1",replacement,()->{reads[0]++;return next;}));
        assertEquals(2,reads[0]);
    }
    public static final class EmptyNativeClose {
        List<Boolean> arguments;
        public void close(boolean save,boolean halt,boolean first,boolean last,boolean checkRegions){arguments=List.of(save,halt,first,last,checkRegions);}
    }
}
