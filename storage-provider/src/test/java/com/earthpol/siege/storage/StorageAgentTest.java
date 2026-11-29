package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class StorageAgentTest {
    private static final String TARGET="net/minecraft/world/level/storage/PlayerDataStorage";
    @Test void instrumentedSaveProvidesAnAcknowledgmentAndBalancesWriterFence()throws Exception {
        ClassLoader loader=loader(fixture(false));Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Object target=loader.loadClass(TARGET.replace('/','.')).getConstructor().newInstance();
        target.getClass().getMethod("save").invoke(target);
        monitor.getMethod("healthy").invoke(null);assertEquals(1L,monitor.getMethod("generation").invoke(null));
        monitor.getMethod("seal").invoke(null);monitor.getMethod("release").invoke(null);
    }
    @Test void swallowedSaveFailurePermanentlyRejectsReceiptEvenWhenSaveReturnsNormally()throws Exception {
        ClassLoader loader=loader(fixture(true));Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Object target=loader.loadClass(TARGET.replace('/','.')).getConstructor().newInstance();
        target.getClass().getMethod("save").invoke(target);
        InvocationTargetException error=assertThrows(InvocationTargetException.class,()->monitor.getMethod("healthy").invoke(null));
        assertInstanceOf(IOException.class,error.getCause());
    }
    @Test void publishedPlayerBytesMustEqualPreparedReplacement()throws Exception {
        ClassLoader loader=loader(fixture(false));Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-publication-test");
        try {
            Path target=directory.resolve("player.dat"),prepared=directory.resolve("player.dat.tmp");
            Files.writeString(target,"old");Files.writeString(prepared,"new");
            monitor.getMethod("beforeReplace",Path.class,Path.class).invoke(null,target,prepared);
            // A swallowed failed move leaves the old target; returning from save must not acknowledge it.
            monitor.getMethod("afterReplace",Path.class).invoke(null,target);
            assertThrows(InvocationTargetException.class,()->monitor.getMethod("healthy").invoke(null));
        }finally{for(Path path:Files.list(directory).toList())Files.delete(path);Files.delete(directory);}
    }
    @Test void canvasNativeRegionHookPersistsExactPathsBeforeWriting()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFileStorage",previous=StorageMonitor.PROFILE;
        byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,regionFixture(owner));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-scoped-hook-test");
        try {
            monitor.getField("receiptDirectory").set(null,directory);monitor.getMethod("initializeScoped",java.util.Map.class).invoke(null,java.util.Map.of());
            Path region=directory.resolve("world/region");
            Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(region);
            target.getClass().getMethod("moonrise$finishWrite",int.class,int.class,Object.class).invoke(target,-1,32,null);
            @SuppressWarnings("unchecked") var paths=(java.util.Set<String>)monitor.getMethod("pendingPaths").invoke(null);
            assertEquals(java.util.Set.of(region.resolve("r.-1.1.mca").toString(),region.resolve("c.-1.32.mcc").toString(),
                    region.resolve("r.-1.1.oversized.nbt").toString(),region.resolve("r.-1.1_oversized_-1_32.nbt").toString()),paths);
            assertTrue(Files.size(directory.resolve("TOUCHED"))>4);
            monitor.getMethod("seal").invoke(null);monitor.getMethod("release").invoke(null);
        }finally{try(var paths=Files.list(directory)){for(Path path:paths.toList())Files.delete(path);}Files.delete(directory);}
    }
    @Test void selectedNativeWriterWaitsBeforeItsGlobalReadFence()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFileStorage",previous=StorageMonitor.PROFILE;byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,regionFixture(owner));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path folder=Path.of(System.getProperty("java.io.tmpdir"),"siege-native-fence-fixture","region").toAbsolutePath().normalize();
        Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(folder);
        var selected=java.util.List.of(folder.resolve("r.0.0.mca").toString());
        java.util.concurrent.ExecutorService threads=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        monitor.getMethod("lockRegionFiles",java.util.Collection.class).invoke(null,selected);
        try {
            var writing=threads.submit(()->{try{target.getClass().getMethod("moonrise$finishWrite",int.class,int.class,Object.class).invoke(target,0,0,null);}
                catch(ReflectiveOperationException error){throw new RuntimeException(error);}});
            Field field=monitor.getDeclaredField("regionFences");field.setAccessible(true);
            @SuppressWarnings("unchecked") var fences=(java.util.Map<String,java.util.concurrent.locks.ReentrantReadWriteLock>)field.get(null);
            long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
            while(!fences.get(selected.getFirst()).hasQueuedThreads()) {
                if(System.nanoTime()>deadline)fail("Native fixture did not reach its selected file fence");
                java.util.concurrent.locks.LockSupport.parkNanos(100_000);
            }
            threads.submit(()->{try{monitor.getMethod("seal").invoke(null);monitor.getMethod("release").invoke(null);}
                catch(ReflectiveOperationException error){throw new RuntimeException(error);}}).get(2,java.util.concurrent.TimeUnit.SECONDS);
            assertFalse(writing.isDone());
        }finally{monitor.getMethod("unlockRegionFiles",java.util.Collection.class).invoke(null,selected);threads.shutdownNow();}
    }
    @Test void nativeWriteExceptionBalancesBothGlobalAndSelectedFileFences()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFileStorage",previous=StorageMonitor.PROFILE;byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,regionFixture(owner,false,true));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path folder=Path.of(System.getProperty("java.io.tmpdir"),"siege-native-failure-fixture","region").toAbsolutePath().normalize();
        Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(folder);
        assertThrows(InvocationTargetException.class,()->target.getClass().getMethod("moonrise$finishWrite",int.class,int.class,Object.class).invoke(target,0,0,null));
        Field field=monitor.getDeclaredField("regionFences");field.setAccessible(true);
        @SuppressWarnings("unchecked") var fences=(java.util.Map<String,java.util.concurrent.locks.ReentrantReadWriteLock>)field.get(null);
        assertEquals(0,fences.get(folder.resolve("r.0.0.mca").toString()).getReadLockCount());
        Field global=monitor.getDeclaredField("fence");global.setAccessible(true);
        assertEquals(0,((java.util.concurrent.locks.ReentrantReadWriteLock)global.get(null)).getReadLockCount());
        assertThrows(InvocationTargetException.class,()->monitor.getMethod("healthy").invoke(null));
    }
    @Test void directNativeRegionCloseAndHeaderRepairUseTheSameSelectedFileFence()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFile",previous=StorageMonitor.PROFILE;byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,nativeFileFixture(owner));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path folder=Path.of(System.getProperty("java.io.tmpdir"),"siege-native-close-fixture","region").toAbsolutePath().normalize();
        Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(folder.resolve("r.0.0.mca"));
        var selected=java.util.List.of(folder.resolve("r.0.0.mca").toString());
        java.util.concurrent.ExecutorService threads=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        for(String method:java.util.List.of("close","recalculateHeader")) {
            monitor.getMethod("lockRegionFiles",java.util.Collection.class).invoke(null,selected);
            try {
                var nativeCall=threads.submit(()->{try{target.getClass().getMethod(method).invoke(target);}
                    catch(ReflectiveOperationException error){throw new RuntimeException(error);}});
                Field field=monitor.getDeclaredField("regionFences");field.setAccessible(true);
                @SuppressWarnings("unchecked") var fences=(java.util.Map<String,java.util.concurrent.locks.ReentrantReadWriteLock>)field.get(null);
                long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
                while(!fences.get(selected.getFirst()).hasQueuedThreads()) {
                    if(System.nanoTime()>deadline)fail("Direct native mutation did not reach its selected file fence");
                    java.util.concurrent.locks.LockSupport.parkNanos(100_000);
                }
                threads.submit(()->{try{monitor.getMethod("seal").invoke(null);monitor.getMethod("release").invoke(null);}
                    catch(ReflectiveOperationException error){throw new RuntimeException(error);}}).get(2,java.util.concurrent.TimeUnit.SECONDS);
                assertFalse(nativeCall.isDone());
            }finally{monitor.getMethod("unlockRegionFiles",java.util.Collection.class).invoke(null,selected);}
        }
        threads.shutdown();assertTrue(threads.awaitTermination(2,java.util.concurrent.TimeUnit.SECONDS));
        monitor.getMethod("healthy").invoke(null);
    }
    @Test void nativeJournalFailurePermanentlyHoldsReceiptsAndPersistsFault()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFileStorage",previous=StorageMonitor.PROFILE;byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,regionFixture(owner));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-scoped-fault-test");
        try {
            monitor.getField("receiptDirectory").set(null,directory);monitor.getMethod("initializeScoped",java.util.Map.class).invoke(null,java.util.Map.of());
            Files.delete(directory.resolve("TOUCHED"));Files.createDirectory(directory.resolve("TOUCHED"));
            Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(directory.resolve("world/region"));
            target.getClass().getMethod("moonrise$finishWrite",int.class,int.class,Object.class).invoke(target,0,0,null);
            assertThrows(InvocationTargetException.class,()->monitor.getMethod("healthy").invoke(null));assertTrue(Files.isRegularFile(directory.resolve("FAULT")));
            Files.delete(directory.resolve("TOUCHED"));
            assertThrows(InvocationTargetException.class,()->monitor.getMethod("healthy").invoke(null));
        }finally{try(var paths=Files.list(directory)){for(Path path:paths.toList())Files.delete(path);}Files.delete(directory);}
    }
    @Test void startupWitnessIsCallableAcrossTheAgentAndBootstrapClassLoaderBoundary()throws Exception {
        ClassLoader hooks=loader(fixture(false));Class<?> monitor=hooks.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-split-loader-test");
        try {
            monitor.getField("receiptDirectory").set(null,directory);monitor.getMethod("initializeScoped",java.util.Map.class).invoke(null,java.util.Map.of());
            String file=directory.resolve("player.dat").toString();monitor.getMethod("watchPaths",java.util.Collection.class).invoke(null,java.util.Set.of(file));
            String bridge="com.earthpol.siege.storage.AgentBridgeFixture";ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_MAXS);
            writer.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,bridge.replace('.','/'),null,"java/lang/Object",null);
            MethodVisitor method=writer.visitMethod(Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC,"covered","(Ljava/util/Collection;)Z",null,null);
            method.visitCode();method.visitVarInsn(Opcodes.ALOAD,0);method.visitMethodInsn(Opcodes.INVOKESTATIC,StorageMonitor.class.getName().replace('.','/'),
                    "scopedStartupCovered","(Ljava/util/Collection;)Z",false);method.visitInsn(Opcodes.IRETURN);method.visitMaxs(0,0);method.visitEnd();writer.visitEnd();
            byte[] bytes=writer.toByteArray();ClassLoader application=new ClassLoader(hooks) {
                @Override protected Class<?> findClass(String name)throws ClassNotFoundException {
                    if(name.equals(bridge))return defineClass(name,bytes,0,bytes.length);throw new ClassNotFoundException(name);
                }
            };
            Method covered=application.loadClass(bridge).getMethod("covered",java.util.Collection.class);
            assertEquals(true,covered.invoke(null,java.util.Set.of(file)));assertEquals(false,covered.invoke(null,java.util.Set.of()));
        }finally{try(var paths=Files.list(directory)){for(Path path:paths.toList())Files.delete(path);}Files.delete(directory);}
    }
    private static ClassLoader loader(byte[] fixture)throws Exception {
        byte[] transformed=StorageAgent.instrument(TARGET,fixture);
        return isolated(TARGET,transformed);
    }
    private static ClassLoader isolated(String owner,byte[] transformed)throws Exception {
        ClassLoader loader=new ClassLoader(StorageAgentTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name,boolean resolve)throws ClassNotFoundException {
                synchronized(getClassLoadingLock(name)) {
                    Class<?> loaded=findLoadedClass(name);
                    if(loaded==null&&(name.equals(StorageMonitor.class.getName())||name.startsWith(ReceiptStore.class.getName())||name.equals(ScopedStorageLedger.class.getName()))) {
                        try(InputStream in=getParent().getResourceAsStream(name.replace('.','/')+".class")){byte[] bytes=in.readAllBytes();loaded=defineClass(name,bytes,0,bytes.length);}
                        catch(IOException e){throw new ClassNotFoundException(name,e);}
                    }
                    if(loaded==null&&name.equals(owner.replace('/','.')))loaded=defineClass(name,transformed,0,transformed.length);
                    if(loaded==null)loaded=super.loadClass(name,false);if(resolve)resolveClass(loaded);return loaded;
                }
            }
        };
        Field installed=loader.loadClass(StorageMonitor.class.getName()).getDeclaredField("installed");installed.setAccessible(true);installed.setBoolean(null,true);
        return loader;
    }
    @Test void canvasSuccessfulNativeCloseNeedsItsNormalReturnAndIsInvalidatedByAnotherWrite()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFileStorage",previous=StorageMonitor.PROFILE;byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,regionFixture(owner,false));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-positive-close");
        try {
            monitor.getField("receiptDirectory").set(null,directory);monitor.getMethod("initializeScoped",java.util.Map.class).invoke(null,java.util.Map.of());
            Path folder=directory.resolve("world/region");Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(folder);
            assertEquals(false,monitor.getMethod("regionClosed",String.class).invoke(null,folder.toString()));
            target.getClass().getMethod("close").invoke(target);assertEquals(true,monitor.getMethod("regionClosed",String.class).invoke(null,folder.toString()));
            target.getClass().getMethod("moonrise$finishWrite",int.class,int.class,Object.class).invoke(target,0,0,null);
            assertEquals(false,monitor.getMethod("regionClosed",String.class).invoke(null,folder.toString()));
            monitor.getMethod("seal").invoke(null);monitor.getMethod("release").invoke(null);
        }finally{try(var paths=Files.list(directory)){for(Path path:paths.toList())Files.delete(path);}Files.delete(directory);}
    }
    @Test void swallowedNativeCloseFailurePersistsFaultAndCanNeverProducePositiveCloseEvidence()throws Exception {
        String owner="net/minecraft/world/level/chunk/storage/RegionFileStorage",previous=StorageMonitor.PROFILE;byte[] transformed;
        try{StorageMonitor.PROFILE=StorageProfiles.CANVAS;transformed=StorageAgent.instrument(owner,regionFixture(owner,true));}
        finally{StorageMonitor.PROFILE=previous;}
        ClassLoader loader=isolated(owner,transformed);Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-failed-close");
        try {
            monitor.getField("receiptDirectory").set(null,directory);monitor.getMethod("initializeScoped",java.util.Map.class).invoke(null,java.util.Map.of());
            Path folder=directory.resolve("world/region");Object target=loader.loadClass(owner.replace('/','.')).getConstructor(Path.class).newInstance(folder);
            assertThrows(InvocationTargetException.class,()->target.getClass().getMethod("close").invoke(target));
            assertThrows(InvocationTargetException.class,()->monitor.getMethod("healthy").invoke(null));
            assertThrows(InvocationTargetException.class,()->monitor.getMethod("regionClosed",String.class).invoke(null,folder.toString()));
            assertTrue(Files.isRegularFile(directory.resolve("FAULT")));
        }finally{try(var paths=Files.list(directory)){for(Path path:paths.toList())Files.delete(path);}Files.delete(directory);}
    }
    @Test void canvasFinalShutdownRefreshesInheritedStaleHashesWithoutDiscoveringUnlistedStorage()throws Exception {
        ClassLoader loader=loader(fixture(false));Class<?> monitor=loader.loadClass(StorageMonitor.class.getName());
        Path directory=Files.createTempDirectory("siege-final-explicit-refresh");
        try {
            Path known=Files.writeString(directory.resolve("r.0.0.mca"),"actual final native bytes");
            // This invalid unlisted region entry would reject a directory walker, but is outside the explicit proof.
            Path unlisted=Files.createDirectory(directory.resolve("r.90000.90000.mca"));
            monitor.getField("receiptDirectory").set(null,directory);monitor.getField("PROFILE").set(null,StorageProfiles.CANVAS);
            monitor.getField("PIN").set(null,StorageProfiles.pin(StorageProfiles.CANVAS));
            var stale=java.util.Map.of(known.toString(),ReceiptStore.hash("old unverified bytes".getBytes()));
            monitor.getMethod("initializeScoped",java.util.Map.class).invoke(null,stale);
            // Ordinary transfer receipts retain their incremental implementation.
            monitor.getMethod("seal").invoke(null);
            try{assertEquals(stale,monitor.getMethod("scopedSnapshot",boolean.class).invoke(null,true));}
            finally{monitor.getMethod("release").invoke(null);}
            var acknowledgment=new java.util.concurrent.atomic.AtomicReference<String>();
            monitor.getField("shutdownConsumer").set(null,(java.util.function.Consumer<String>)acknowledgment::set);
            monitor.getMethod("finalShutdown").invoke(null);assertNotNull(acknowledgment.get());
            var receipt=new ReceiptStore(directory).read(acknowledgment.get());
            assertEquals("CLEAN_SHUTDOWN",receipt.boundary());assertEquals(2,receipt.schema());
            assertEquals(java.util.Map.of(known.toString(),ReceiptStore.hash(known)),receipt.files());
            assertFalse(receipt.files().containsKey(unlisted.toString()));monitor.getMethod("healthy").invoke(null);
        }finally{try(var paths=Files.list(directory)){for(Path path:paths.toList())Files.delete(path);}Files.delete(directory);}
    }
    private static byte[] regionFixture(String owner) {return regionFixture(owner,false);}
    private static byte[] nativeFileFixture(String owner) {
        ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);writer.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,owner,null,"java/lang/Object",null);
        writer.visitField(Opcodes.ACC_PRIVATE|Opcodes.ACC_FINAL,"path","Ljava/nio/file/Path;",null,null).visitEnd();
        MethodVisitor init=writer.visitMethod(Opcodes.ACC_PUBLIC,"<init>","(Ljava/nio/file/Path;)V",null,null);init.visitCode();init.visitVarInsn(Opcodes.ALOAD,0);init.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false);
        init.visitVarInsn(Opcodes.ALOAD,0);init.visitVarInsn(Opcodes.ALOAD,1);init.visitFieldInsn(Opcodes.PUTFIELD,owner,"path","Ljava/nio/file/Path;");init.visitInsn(Opcodes.RETURN);init.visitMaxs(0,0);init.visitEnd();
        MethodVisitor close=writer.visitMethod(Opcodes.ACC_PUBLIC,"close","()V",null,null);close.visitCode();close.visitInsn(Opcodes.RETURN);close.visitMaxs(0,0);close.visitEnd();
        MethodVisitor repair=writer.visitMethod(Opcodes.ACC_PUBLIC,"recalculateHeader","()Z",null,null);repair.visitCode();repair.visitInsn(Opcodes.ICONST_1);repair.visitInsn(Opcodes.IRETURN);repair.visitMaxs(0,0);repair.visitEnd();writer.visitEnd();return writer.toByteArray();
    }
    private static byte[] regionFixture(String owner,boolean swallowedClose) {return regionFixture(owner,swallowedClose,false);}
    private static byte[] regionFixture(String owner,boolean swallowedClose,boolean failedWrite) {
        ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);writer.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,owner,null,"java/lang/Object",null);
        writer.visitField(Opcodes.ACC_PRIVATE|Opcodes.ACC_FINAL,"folder","Ljava/nio/file/Path;",null,null).visitEnd();
        MethodVisitor init=writer.visitMethod(Opcodes.ACC_PUBLIC,"<init>","(Ljava/nio/file/Path;)V",null,null);init.visitCode();init.visitVarInsn(Opcodes.ALOAD,0);init.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false);
        init.visitVarInsn(Opcodes.ALOAD,0);init.visitVarInsn(Opcodes.ALOAD,1);init.visitFieldInsn(Opcodes.PUTFIELD,owner,"folder","Ljava/nio/file/Path;");init.visitInsn(Opcodes.RETURN);init.visitMaxs(0,0);init.visitEnd();
        MethodVisitor save=writer.visitMethod(Opcodes.ACC_PUBLIC,"moonrise$finishWrite","(IILjava/lang/Object;)V",null,null);save.visitCode();
        if(failedWrite){save.visitTypeInsn(Opcodes.NEW,"java/io/IOException");save.visitInsn(Opcodes.DUP);save.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/io/IOException","<init>","()V",false);save.visitInsn(Opcodes.ATHROW);}
        else save.visitInsn(Opcodes.RETURN);
        save.visitMaxs(0,0);save.visitEnd();
        MethodVisitor close=writer.visitMethod(Opcodes.ACC_PUBLIC,"close","()V",null,null);close.visitCode();
        if(swallowedClose) {
            Label begin=new Label(),end=new Label(),handler=new Label(),done=new Label();close.visitTryCatchBlock(begin,end,handler,"java/io/IOException");
            close.visitLabel(begin);close.visitTypeInsn(Opcodes.NEW,"java/io/IOException");close.visitInsn(Opcodes.DUP);close.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/io/IOException","<init>","()V",false);close.visitInsn(Opcodes.ATHROW);
            close.visitLabel(end);close.visitJumpInsn(Opcodes.GOTO,done);close.visitLabel(handler);close.visitInsn(Opcodes.POP);close.visitLabel(done);
        }
        close.visitInsn(Opcodes.RETURN);close.visitMaxs(0,0);close.visitEnd();writer.visitEnd();return writer.toByteArray();
    }
    private static byte[] fixture(boolean swallowed) {
        ClassWriter writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V21,Opcodes.ACC_PUBLIC,TARGET,null,"java/lang/Object",null);
        MethodVisitor init=writer.visitMethod(Opcodes.ACC_PUBLIC,"<init>","()V",null,null);init.visitCode();init.visitVarInsn(Opcodes.ALOAD,0);init.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false);init.visitInsn(Opcodes.RETURN);init.visitMaxs(0,0);init.visitEnd();
        MethodVisitor save=writer.visitMethod(Opcodes.ACC_PUBLIC,"save","()V",null,null);save.visitCode();
        if(swallowed) {
            Label begin=new Label(),end=new Label(),handler=new Label(),done=new Label();save.visitTryCatchBlock(begin,end,handler,"java/io/IOException");
            save.visitLabel(begin);save.visitTypeInsn(Opcodes.NEW,"java/io/IOException");save.visitInsn(Opcodes.DUP);save.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/io/IOException","<init>","()V",false);save.visitInsn(Opcodes.ATHROW);
            save.visitLabel(end);save.visitJumpInsn(Opcodes.GOTO,done);save.visitLabel(handler);save.visitInsn(Opcodes.POP);save.visitLabel(done);
        }
        save.visitInsn(Opcodes.RETURN);save.visitMaxs(0,0);save.visitEnd();writer.visitEnd();return writer.toByteArray();
    }
}
