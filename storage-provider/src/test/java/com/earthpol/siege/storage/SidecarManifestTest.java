package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class SidecarManifestTest {
    @TempDir Path temporary;
    private Path folder()throws Exception{return Files.createDirectories(temporary.resolve("world/region"));}
    private Path region(Path folder,int rx,int rz,int x,int z,int compression)throws Exception {
        ByteBuffer bytes=ByteBuffer.allocate(12288);
        bytes.putInt(((x&31)+(z&31)*32)*4,(2<<8)|1);
        bytes.position(8192);bytes.putInt((compression&128)==0?2:1);bytes.put((byte)compression);bytes.put((byte)0);
        return Files.write(folder.resolve("r."+rx+"."+rz+".mca"),bytes.array());
    }
    private static String name(Path folder,String name){return folder.resolve(name).toString();}
    @Test void prunesOnlyUnusedInlineAndEmptySlotsIncludingNegativeCoordinates()throws Exception {
        Path folder=folder(),parent=region(folder,-1,-2,-1,-33,2);
        Map<String,String> input=new TreeMap<>(Map.of(parent.toString(),ReceiptStore.hash(parent),
                name(folder,"c.-1.-33.mcc"),ReceiptStore.ABSENT,name(folder,"c.-2.-33.mcc"),ReceiptStore.ABSENT,
                name(folder,"r.-1.-2.oversized.nbt"),ReceiptStore.ABSENT));
        var result=SidecarManifest.compact(input);
        assertEquals(Map.of(parent.toString(),input.get(parent.toString()),name(folder,"r.-1.-2.oversized.nbt"),ReceiptStore.ABSENT),result);
        assertEquals(4,input.size());
    }
    @Test void retainsMissingExternalChildrenAndAllPresentFiles()throws Exception {
        Path folder=folder(),parent=region(folder,0,0,0,0,128|2);
        var input=Map.of(parent.toString(),ReceiptStore.hash(parent),name(folder,"c.0.0.mcc"),ReceiptStore.ABSENT,
                name(folder,"c.1.0.mcc"),"a".repeat(64));
        assertEquals(input,SidecarManifest.compact(input));
    }
    @Test void missingParentWitnessPrunesButUnknownParentAndCorruptionRetain()throws Exception {
        Path folder=folder();String child=name(folder,"c.0.0.mcc"),parent=name(folder,"r.0.0.mca");
        assertEquals(Map.of(parent,ReceiptStore.ABSENT),SidecarManifest.compact(Map.of(parent,ReceiptStore.ABSENT,child,ReceiptStore.ABSENT)));
        assertEquals(Map.of(child,ReceiptStore.ABSENT),SidecarManifest.compact(Map.of(child,ReceiptStore.ABSENT)));
        Path damaged=Files.write(Path.of(parent),new byte[20]);var input=Map.of(parent,ReceiptStore.hash(damaged),child,ReceiptStore.ABSENT);
        assertEquals(input,SidecarManifest.compact(input));
        Path file=region(folder,0,0,0,0,0);input=Map.of(parent,ReceiptStore.hash(file),child,ReceiptStore.ABSENT);
        assertEquals(input,SidecarManifest.compact(input));
    }
    @Test void customCodecReferencesRemainConservative()throws Exception {
        Path folder=folder(),parent=region(folder,0,0,0,0,127);
        var input=Map.of(parent.toString(),ReceiptStore.hash(parent),name(folder,"c.0.0.mcc"),ReceiptStore.ABSENT);
        assertEquals(input,SidecarManifest.compact(input));
    }
    @Test void mismatchedParentDigestNeverSuppliesAnInlineProof()throws Exception {
        Path folder=folder(),parent=region(folder,0,0,0,0,2);String before=ReceiptStore.hash(parent);
        region(folder,0,0,0,0,128|2);
        var input=Map.of(parent.toString(),before,name(folder,"c.0.0.mcc"),ReceiptStore.ABSENT);
        assertEquals(input,SidecarManifest.compact(input));
    }
    @Test void legacyChildrenNeedRetainedParentAndAbsentMetadata()throws Exception {
        Path folder=folder(),parent=region(folder,-1,0,-1,0,2);String child=name(folder,"r.-1.0_oversized_-1_0.nbt"),meta=name(folder,"r.-1.0.oversized.nbt");
        var input=Map.of(parent.toString(),ReceiptStore.hash(parent),child,ReceiptStore.ABSENT,meta,ReceiptStore.ABSENT);
        assertFalse(SidecarManifest.compact(input).containsKey(child));
        assertTrue(SidecarManifest.compact(Map.of(parent.toString(),input.get(parent.toString()),child,ReceiptStore.ABSENT,meta,"b".repeat(64))).containsKey(child));
        assertTrue(SidecarManifest.compact(Map.of(child,ReceiptStore.ABSENT,meta,ReceiptStore.ABSENT)).containsKey(child));
    }
    @Test void bootstrapHelperIsPublicAndIncludesEveryNestedProofClass()throws Exception {
        assertTrue(java.lang.reflect.Modifier.isPublic(SidecarManifest.class.getModifiers()));
        assertTrue(java.lang.reflect.Modifier.isPublic(SidecarManifest.class.getDeclaredMethod("compact",Map.class).getModifiers()));
        Set<String> copied=new HashSet<>();
        var instrumentation=(java.lang.instrument.Instrumentation)java.lang.reflect.Proxy.newProxyInstance(
                java.lang.instrument.Instrumentation.class.getClassLoader(),new Class<?>[]{java.lang.instrument.Instrumentation.class},
                (proxy,method,args)-> {
                    if(method.getName().equals("appendToBootstrapClassLoaderSearch")) {
                        try(var jar=(java.util.jar.JarFile)args[0]){jar.stream().forEach(entry->copied.add(entry.getName()));}
                    }
                    return null;
                });
        var install=StorageAgent.class.getDeclaredMethod("installBootstrap",java.lang.instrument.Instrumentation.class);install.setAccessible(true);install.invoke(null,instrumentation);
        assertTrue(copied.contains("com/earthpol/siege/storage/SidecarManifest.class"));
        for(Class<?> nested:SidecarManifest.class.getDeclaredClasses())assertTrue(copied.contains(nested.getName().replace('.','/')+".class"));
    }
    @Test void coldCoverageAllowsOnlyActuallyAbsentUnusedChildren()throws Exception {
        Path folder=folder(),parent=region(folder,0,0,0,0,2);String child=name(folder,"c.0.0.mcc");
        var acknowledged=Map.of(parent.toString(),ReceiptStore.hash(parent),name(folder,"r.0.0.oversized.nbt"),ReceiptStore.ABSENT);
        assertTrue(SidecarManifest.coversPending(acknowledged,List.of(child)));
        assertTrue(SidecarManifest.coversPending(acknowledged,List.of(name(folder,"c.1.0.mcc"),name(folder,"r.0.0_oversized_0_0.nbt"))));
        Files.writeString(Path.of(child),"new unacknowledged payload");assertFalse(SidecarManifest.coversPending(acknowledged,List.of(child)));
        Files.delete(Path.of(child));region(folder,0,0,0,0,128|2);
        assertFalse(SidecarManifest.coversPending(acknowledged,List.of(child)));
        var external=Map.of(parent.toString(),ReceiptStore.hash(parent));
        assertFalse(SidecarManifest.coversPending(external,List.of(child)));
        assertFalse(SidecarManifest.coversPending(acknowledged,List.of(name(folder,"unknown.dat"))));
        assertFalse(SidecarManifest.coversPending(acknowledged,List.of(name(folder,"c.00.0.mcc"))));
    }
    @Test void coldCoverageDoesNotInferAParentOrLegacyMetadataWitness()throws Exception {
        Path folder=folder();String parent=name(folder,"r.0.0.mca"),child=name(folder,"c.0.0.mcc"),legacy=name(folder,"r.0.0_oversized_0_0.nbt");
        assertTrue(SidecarManifest.coversPending(Map.of(parent,ReceiptStore.ABSENT),List.of(child)));
        assertFalse(SidecarManifest.coversPending(Map.of(),List.of(parent,child)));
        assertFalse(SidecarManifest.coversPending(Map.of(parent,ReceiptStore.ABSENT),List.of(legacy)));
        assertFalse(SidecarManifest.coversPending(Map.of(parent,ReceiptStore.ABSENT),List.of(name(folder,"r.0.0.oversized.nbt"),legacy)));
    }
    @Test void preservesUnknownNamesMcaMetadataAndOtherStorageFolders()throws Exception {
        Path folder=folder();var input=new HashMap<String,String>();
        for(String file:List.of("r.0.0.mca","r.0.0.oversized.nbt","player.dat","c.99999999999.0.mcc","c.0.0.mcc.bak","c.00.0.mcc","c.-0.0.mcc","r.00.0_oversized_0_0.nbt","r.0.0_oversized_32_0.nbt"))input.put(name(folder,file),ReceiptStore.ABSENT);
        input.put(temporary.resolve("unknown/c.0.0.mcc").toString(),ReceiptStore.ABSENT);
        input.put(temporary.resolve("unknown/r.0.0.mca").toString(),ReceiptStore.ABSENT);
        assertEquals(input,SidecarManifest.compact(input));
    }
}
