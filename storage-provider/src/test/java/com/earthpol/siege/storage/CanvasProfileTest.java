package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import java.nio.file.*;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipFile;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CanvasProfileTest {
    @Test void pinnedNativeIoProvidesPublicSelectedWritePriorityApi()throws Exception {
        Path jar=Path.of("../.local-network-canvas/downloads/canvas-26.2.jar");assumeTrue(Files.isRegularFile(jar));
        String owner="ca/spottedleaf/moonrise/patches/chunk_system/io/MoonriseRegionFileIO";
        String signature="(Lnet/minecraft/server/level/ServerLevel;IIL"+owner+"$RegionFileType;Lca/spottedleaf/concurrentutil/util/Priority;)V";
        var found=new java.util.concurrent.atomic.AtomicBoolean();
        try(var zip=new ZipFile(jar.toFile())) {
            byte[] bytes=zip.getInputStream(zip.getEntry(owner+".class")).readAllBytes();
            assertEquals("80e28b12cdf81cd6910146087c7971beeb038ef9f6d3fcff77a6ee9109da9787",ReceiptStore.hash(bytes));
            new org.objectweb.asm.ClassReader(bytes).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
                @Override public org.objectweb.asm.MethodVisitor visitMethod(int access,String name,String descriptor,String generic,String[] exceptions) {
                    if(name.equals("raisePriority")&&descriptor.equals(signature)
                            &&(access&(org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_STATIC))
                            ==(org.objectweb.asm.Opcodes.ACC_PUBLIC|org.objectweb.asm.Opcodes.ACC_STATIC))found.set(true);
                    return null;
                }
            },org.objectweb.asm.ClassReader.SKIP_CODE|org.objectweb.asm.ClassReader.SKIP_DEBUG|org.objectweb.asm.ClassReader.SKIP_FRAMES);
        }
        assertTrue(found.get(),"Pinned native selective write-priority API must remain available");
    }
    @Test void exactCanvas941ClassesMatchIndependentPinsAndAcceptEveryObserverHook()throws Exception {
        Path jar=Path.of("../.local-network-canvas/downloads/canvas-26.2.jar");assumeTrue(Files.isRegularFile(jar));
        assertEquals("5d85043f89a873298f0e5d27770620769d3f8becac6ef1c87dd4d352adabba16",ReceiptStore.hash(jar));
        var pins=StorageAgent.pins(StorageProfiles.CANVAS);assertEquals(12,pins.size());
        String previous=StorageMonitor.PROFILE;StorageMonitor.PROFILE=StorageProfiles.CANVAS;
        try(var zip=new ZipFile(jar.toFile())) {for(String owner:pins.stringPropertyNames()) {
            byte[] bytes=zip.getInputStream(zip.getEntry(owner+".class")).readAllBytes();assertEquals(pins.getProperty(owner),ReceiptStore.hash(bytes));
            byte[] observed=StorageAgent.instrument(owner,bytes);assertTrue(observed.length>bytes.length,owner);
            new org.objectweb.asm.ClassReader(observed);
        }}finally{StorageMonitor.PROFILE=previous;}
        assertNotEquals(StorageProfiles.pin(StorageProfiles.PAPER),StorageProfiles.pin(StorageProfiles.CANVAS));
    }

    @Test void exactCanvas1048ClassesMatchPinsAndObserveRepairedExternalChunks()throws Exception {
        String fixture=System.getProperty("canvas1048ServerJar");
        assumeTrue(fixture!=null,"Provide the exact patched Canvas 1048 JAR with -Dcanvas1048ServerJar");
        Path jar=Path.of(fixture);
        assertEquals("0d07aa6128d9a5c41f1c71b5f1721a92cd537bc0fdcdeeb575ad33897c9e1a2e",ReceiptStore.hash(jar));
        String profile=StorageProfiles.CANVAS_1048;
        var pins=StorageAgent.pins(profile);
        assertEquals(12,pins.size());
        Set<String> observedHooks=new HashSet<>();
        String previous=StorageMonitor.PROFILE;
        StorageMonitor.PROFILE=profile;
        try(var zip=new ZipFile(jar.toFile())) {
            for(String owner:pins.stringPropertyNames()) {
                byte[] bytes=zip.getInputStream(zip.getEntry(owner+".class")).readAllBytes();
                assertEquals(pins.getProperty(owner),ReceiptStore.hash(bytes),owner);
                byte[] observed=StorageAgent.instrument(owner,bytes);
                assertTrue(observed.length>bytes.length,owner);
                observeHooks(observed,observedHooks);
            }
        }finally{
            StorageMonitor.PROFILE=previous;
        }
        assertTrue(observedHooks.containsAll(Set.of(
                "RegionFile.moonrise$recalculateHeader:beforeRegionFileWrite",
                "RegionFile.moveToExternalFile:beforeRegionWrite",
                "RegionFile.backupRegionFile:caught",
                "RegionFileStorage.getRegionFile:beginRegionWrite",
                "RegionFileStorage.close:afterRegionClose",
                "MinecraftServer.stopPart2:finalShutdown")),observedHooks::toString);
        assertNotEquals(StorageProfiles.pin(StorageProfiles.CANVAS),StorageProfiles.pin(profile));
    }

    private static void observeHooks(byte[] observed,Set<String> hooks) {
        ClassReader reader=new ClassReader(observed);
        String owner=reader.getClassName();
        String type=owner.substring(owner.lastIndexOf('/')+1);
        reader.accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int access,String name,String descriptor,String signature,String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitMethodInsn(int opcode,String calledOwner,String calledName,String calledDescriptor,boolean itf) {
                        if(calledOwner.equals("com/earthpol/siege/storage/StorageMonitor"))hooks.add(type+"."+name+":"+calledName);
                    }
                };
            }
        },ClassReader.SKIP_FRAMES|ClassReader.SKIP_DEBUG);
    }
}
