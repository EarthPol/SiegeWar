package com.earthpol.siege.storage;

import com.earthpol.siege.control.Protocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class CanvasRegionExportTest {
    @TempDir Path directory;
    private Protocol.Bounds bounds(){return new Protocol.Bounds(UUID.randomUUID(),-16,-64,0,16,384,16);}

    @Test void copiesOnlySelectedNativeCellsAndTheirReferencedSidecarsWithoutDiscoveringWorldFiles()throws Exception {
        Path world=Files.createDirectory(directory.resolve("source")),terrain=Files.createDirectory(world.resolve("region"));
        nativeRegion(terrain.resolve("r.-1.0.mca"),true);
        Files.write(terrain.resolve("c.-1.0.mcc"),new byte[]{1,2,3});
        byte[] oversizedFlags=new byte[1024];oversizedFlags[31]=1;
        Files.write(terrain.resolve("r.-1.0.oversized.nbt"),oversizedFlags);
        Files.write(terrain.resolve("r.-1.0_oversized_-1_0.nbt"),new byte[]{6,7});
        Path poi=Files.createDirectory(world.resolve("poi"));nativeRegion(poi.resolve("r.-1.0.mca"),false);
        // Any directory walk that treated this unrelated entry as a region file would fail.
        Files.createDirectory(terrain.resolve("r.90000.90000.mca"));
        Files.createDirectories(world.resolve("entities"));Files.writeString(world.resolve("entities/r.-1.0.mca"),"never copy mobs or drops");
        Files.writeString(world.resolve("uid.dat"),"never copy world identity");
        var exported=CanvasRegionExport.copySelected(world,directory.resolve("snapshot"),bounds(),100_000,5000);
        assertEquals(Set.of("region/r.-1.0.mca","region/c.-1.0.mcc","region/r.-1.0.oversized.nbt",
                "region/r.-1.0_oversized_-1_0.nbt","poi/r.-1.0.mca"),
                exported.files().stream().map(CanvasRegionExport.FileEntry::relativePath).collect(java.util.stream.Collectors.toSet()));
        for(var file:exported.files()) {
            assertEquals(Files.size(world.resolve(file.relativePath())),file.length());
            assertEquals(ReceiptStore.hash(world.resolve(file.relativePath())),file.sha256());
            assertArrayEquals(Files.readAllBytes(world.resolve(file.relativePath())),Files.readAllBytes(exported.directory().resolve(file.relativePath())));
        }
        byte[] immutable=Files.readAllBytes(exported.directory().resolve("region/r.-1.0.mca"));
        Files.write(terrain.resolve("r.-1.0.mca"),new byte[]{9});
        assertArrayEquals(immutable,Files.readAllBytes(exported.directory().resolve("region/r.-1.0.mca")));
        assertFalse(Files.exists(exported.directory().resolve("entities")));
        assertTrue(Files.isRegularFile(exported.directory().resolve("export-manifest.json")));
    }

    @Test void missingExternalPayloadMalformedRegionOrOversizedExportCannotPublishAManifest()throws Exception {
        Path world=Files.createDirectory(directory.resolve("source")),terrain=Files.createDirectory(world.resolve("region"));
        nativeRegion(terrain.resolve("r.-1.0.mca"),true);
        Path missing=directory.resolve("missing");
        assertThrows(IOException.class,()->CanvasRegionExport.copySelected(world,missing,bounds(),100_000,5000));
        assertFalse(Files.exists(missing.resolve("export-manifest.json")));
        Files.write(terrain.resolve("c.-1.0.mcc"),new byte[]{1});
        Path budget=directory.resolve("budget");
        assertThrows(IOException.class,()->CanvasRegionExport.copySelected(world,budget,bounds(),8192,5000));
        assertFalse(Files.exists(budget.resolve("export-manifest.json")));
        Files.write(terrain.resolve("r.-1.0.mca"),new byte[]{1,2,3});
        assertThrows(IOException.class,()->CanvasRegionExport.copySelected(world,directory.resolve("truncated"),bounds(),100_000,5000));
        assertThrows(IOException.class,()->CanvasRegionExport.copySelected(world,world.resolve("nested"),bounds(),100_000,5000));
    }
    @Test void openNativeFilesMayHaveAnUnpaddedFinalSectorButNotATruncatedPayload()throws Exception {
        Path world=Files.createDirectory(directory.resolve("source")),terrain=Files.createDirectory(world.resolve("region"));
        Path source=terrain.resolve("r.-1.0.mca");
        try(RandomAccessFile output=new RandomAccessFile(source.toFile(),"rw")) {
            output.setLength(8192);output.seek(31*4);output.writeInt((2<<8)|1);
            output.seek(8192);output.writeInt(2);output.writeByte(2);output.writeByte(7);
        }
        var snapshot=CanvasRegionExport.copySelected(world,directory.resolve("unpadded"),bounds(),100_000,5000);
        assertEquals(8198,snapshot.files().getFirst().length());
        assertArrayEquals(Files.readAllBytes(source),Files.readAllBytes(snapshot.directory().resolve("region/r.-1.0.mca")));
        try(RandomAccessFile output=new RandomAccessFile(source.toFile(),"rw")){output.setLength(8197);}
        assertThrows(IOException.class,()->CanvasRegionExport.copySelected(world,directory.resolve("truncated-sector"),bounds(),100_000,5000));
    }

    @Test void selectedExportFenceAllowsOtherNativeFilesAndTheGlobalCheckpointFenceToProgress()throws Exception {
        Class<?> monitor=monitor();Path folder=directory.resolve("region");
        List<String> selected=List.of(folder.resolve("r.0.0.mca").toString());
        ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch selectedStarted=new CountDownLatch(1),selectedRelease=new CountDownLatch(1);
        CountDownLatch copyStarted=new CountDownLatch(1),copyRelease=new CountDownLatch(1),copyAttempt=new CountDownLatch(1);
        try {
            Future<?> writer=executor.submit(()->{try {
                call(monitor,"beginRegionWrite",new Class<?>[]{Path.class,int.class,int.class},folder,0,0);
                call(monitor,"enter",new Class<?>[]{String.class},"native");selectedStarted.countDown();
                try{assertTrue(selectedRelease.await(3,TimeUnit.SECONDS));}
                finally{call(monitor,"exit",new Class<?>[]{String.class},"native");call(monitor,"endRegionWrite",new Class<?>[0]);}
            }catch(Exception error){throw new CompletionException(error);}});
            assertTrue(selectedStarted.await(2,TimeUnit.SECONDS));
            Future<?> export=executor.submit(()->{try {
                copyAttempt.countDown();call(monitor,"lockRegionFiles",new Class<?>[]{Collection.class},selected);copyStarted.countDown();
                try{assertTrue(copyRelease.await(3,TimeUnit.SECONDS));}
                finally{call(monitor,"unlockRegionFiles",new Class<?>[]{Collection.class},selected);}
            }catch(Exception error){throw new CompletionException(error);}});
            assertTrue(copyAttempt.await(2,TimeUnit.SECONDS));assertFalse(copyStarted.await(100,TimeUnit.MILLISECONDS));
            nativeWrite(executor,monitor,folder,32).get(2,TimeUnit.SECONDS);
            selectedRelease.countDown();writer.get(2,TimeUnit.SECONDS);assertTrue(copyStarted.await(2,TimeUnit.SECONDS));
            Future<?> blocked=nativeWrite(executor,monitor,folder,0);
            nativeWrite(executor,monitor,folder,32).get(2,TimeUnit.SECONDS);
            // Waiting for the selected file must happen BEFORE its native global read lock.
            executor.submit(()->{try{call(monitor,"seal",new Class<?>[0]);call(monitor,"release",new Class<?>[0]);}
                catch(Exception error){throw new CompletionException(error);}}).get(2,TimeUnit.SECONDS);
            assertFalse(blocked.isDone());copyRelease.countDown();export.get(2,TimeUnit.SECONDS);blocked.get(2,TimeUnit.SECONDS);
        } finally {selectedRelease.countDown();copyRelease.countDown();executor.shutdownNow();}
    }

    @Test void interruptedMultiFileFenceReleasesAlreadyAcquiredFiles()throws Exception {
        Class<?> monitor=monitor();Path folder=directory.resolve("region");
        List<String> selected=List.of(folder.resolve("r.0.0.mca").toString(),folder.resolve("r.1.0.mca").toString());
        ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch held=new CountDownLatch(1),release=new CountDownLatch(1),finished=new CountDownLatch(1);
        try {
            Future<?> writer=executor.submit(()->{try {
                call(monitor,"beginRegionWrite",new Class<?>[]{Path.class,int.class,int.class},folder,32,0);held.countDown();
                try{release.await();}finally{call(monitor,"endRegionWrite",new Class<?>[0]);}
            }catch(Exception error){throw new CompletionException(error);}});
            assertTrue(held.await(2,TimeUnit.SECONDS));
            Future<?> export=executor.submit(()->{try {
                call(monitor,"lockRegionFiles",new Class<?>[]{Collection.class},selected);fail("Second file must stay locked");
            }catch(Exception expected){}finally{finished.countDown();}});
            // Observe an actual attempt, then prove file zero is not retained while file one is unavailable.
            Field fences=monitor.getDeclaredField("regionFences");fences.setAccessible(true);
            @SuppressWarnings("unchecked") Map<String,java.util.concurrent.locks.ReentrantReadWriteLock> locks=(Map<String,java.util.concurrent.locks.ReentrantReadWriteLock>)fences.get(null);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(!locks.containsKey(selected.getFirst())) {
                if(System.nanoTime()>deadline)fail("First native file fence was not acquired");Thread.onSpinWait();
            }
            nativeWrite(executor,monitor,folder,0).get(2,TimeUnit.SECONDS);
            export.cancel(true);assertTrue(finished.await(2,TimeUnit.SECONDS));
            nativeWrite(executor,monitor,folder,0).get(2,TimeUnit.SECONDS);
            release.countDown();writer.get(2,TimeUnit.SECONDS);
        }finally{release.countDown();executor.shutdownNow();}
    }

    private static Future<?> nativeWrite(ExecutorService executor,Class<?> monitor,Path folder,int x) {
        return executor.submit(()->{try {
            call(monitor,"beginRegionWrite",new Class<?>[]{Path.class,int.class,int.class},folder,x,0);
            call(monitor,"enter",new Class<?>[]{String.class},"native");
            try{}finally{call(monitor,"exit",new Class<?>[]{String.class},"native");call(monitor,"endRegionWrite",new Class<?>[0]);}
        }catch(Exception error){throw new CompletionException(error);}});
    }
    private static Object call(Class<?> monitor,String name,Class<?>[] types,Object... values)throws Exception {
        return monitor.getMethod(name,types).invoke(null,values);
    }
    private static Class<?> monitor()throws Exception {
        ClassLoader loader=new ClassLoader(CanvasRegionExportTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name,boolean resolve)throws ClassNotFoundException {
                if(!name.equals(StorageMonitor.class.getName()))return super.loadClass(name,resolve);
                synchronized(getClassLoadingLock(name)) {
                    Class<?> type=findLoadedClass(name);
                    if(type==null)try(InputStream input=getParent().getResourceAsStream(name.replace('.','/')+".class")) {
                        byte[] bytes=input.readAllBytes();type=defineClass(name,bytes,0,bytes.length);
                    }catch(IOException error){throw new ClassNotFoundException(name,error);}
                    if(resolve)resolveClass(type);return type;
                }
            }
        };
        Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());monitor.getField("installed").setBoolean(null,true);return monitor;
    }
    private static void nativeRegion(Path file,boolean external)throws IOException {
        try(RandomAccessFile output=new RandomAccessFile(file.toFile(),"rw")) {
            output.setLength(external?12288:8192);
            if(external) {output.seek(31*4);output.writeInt((2<<8)|1);output.seek(8192);output.writeInt(1);output.writeByte(130);}
        }
    }
}
