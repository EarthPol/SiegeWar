package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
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
}
