package com.earthpol.siege.runtime.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class StructureFragmentBundleTest {
    @TempDir Path directory;
    private StructureFragments.Tag tag(int type,Object value){return new StructureFragments.Tag(type,value);}
    private StructureFragments.Tag ints(int... values) {
        return tag(9,new StructureFragments.Tags(3,Arrays.stream(values).mapToObj(value->tag(3,value)).toList()));
    }
    private Map<String,StructureFragments.Tag> structure(int sx,int sy,int sz) {
        var root=new LinkedHashMap<String,StructureFragments.Tag>();
        root.put("DataVersion",tag(3,4903));root.put("size",ints(sx,sy,sz));
        root.put("palette",tag(9,new StructureFragments.Tags(10,List.of(tag(10,Map.of("Name",tag(8,"minecraft:stone")))))));
        var blocks=new ArrayList<StructureFragments.Tag>();
        for(int y=0;y<sy;y++)for(int z=0;z<sz;z++)for(int x=0;x<sx;x++)
            blocks.add(tag(10,new LinkedHashMap<>(Map.of("pos",ints(x,y,z),"state",tag(3,0)))));
        root.put("blocks",tag(9,new StructureFragments.Tags(10,blocks)));
        root.put("entities",tag(9,new StructureFragments.Tags(10,List.of())));
        return root;
    }
    private byte[] gzip(Map<String,StructureFragments.Tag> root)throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10);out.writeUTF("");StructureFragments.write(out,tag(10,root));
        }
        return bytes.toByteArray();
    }
    private byte[] bundle(byte[] section)throws IOException {
        return StructureFragmentBundle.encode(List.of(new StructureFragments.Fragment(0,0,0,section)),0,0,1,2,1,1_000_000);
    }
    private Path file(byte[] bytes)throws IOException {return Files.write(directory.resolve(UUID.randomUUID()+".snapshot"),bytes);}
    private List<StructureFragmentBundle.Section> index(Path path)throws IOException {
        return StructureFragmentBundle.readIndex(path,0,0,1,2,1,1_000_000);
    }
    private void assertBadSection(Map<String,StructureFragments.Tag> root)throws IOException {
        Path path=file(bundle(gzip(root)));
        var section=index(path).getFirst();
        assertThrows(IOException.class,()->StructureFragmentBundle.readSection(path,section));
    }

    @Test void roundTripsClippedSectionsWithoutMergingPalettesOrPayloads()throws Exception {
        byte[] original=gzip(structure(17,33,17));
        var fragments=StructureFragments.split(original,15,-1,17,33,17);
        byte[] bundle=StructureFragmentBundle.encode(fragments,15,-1,17,33,17,1_000_000);
        Path path=file(bundle);
        assertTrue(StructureFragmentBundle.isBundle(bundle));assertTrue(StructureFragmentBundle.isBundle(path));
        assertFalse(StructureFragmentBundle.isBundle(original));assertFalse(StructureFragmentBundle.isBundle(new byte[4]));
        var sections=StructureFragmentBundle.readIndex(path,15,-1,17,33,17,1_000_000);
        assertEquals(12,sections.size());
        int volume=0;
        for(int i=0;i<sections.size();i++) {
            var entry=sections.get(i);var restored=StructureFragmentBundle.readSection(path,entry);
            assertEquals(fragments.get(i).x(),restored.x());assertEquals(fragments.get(i).y(),restored.y());
            assertEquals(fragments.get(i).z(),restored.z());assertArrayEquals(fragments.get(i).bytes(),restored.bytes());
            assertTrue(entry.sizeX()<=16 && entry.sizeY()<=16 && entry.sizeZ()<=16);
            volume+=entry.sizeX()*entry.sizeY()*entry.sizeZ();
        }
        assertEquals(17*33*17,volume);
    }
    @Test void rejectsMissingOverlappingUnalignedAndOversizedCaptureMetadata()throws Exception {
        byte[] bytes=gzip(structure(1,2,1));var one=new StructureFragments.Fragment(0,0,0,bytes);
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(one),0,0,17,2,1,1_000_000));
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(one,one),0,0,17,2,1,1_000_000));
        var unaligned=new StructureFragments.Fragment(1,0,0,bytes);
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(one,unaligned),0,0,17,2,1,1_000_000));
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(one),Integer.MAX_VALUE,0,2,2,1,1_000_000));
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(one),0,0,1,2,1,10));
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(one),0,0,Integer.MAX_VALUE,Integer.MAX_VALUE,1,Long.MAX_VALUE));
        assertThrows(IOException.class,()->StructureFragmentBundle.encode(List.of(new StructureFragments.Fragment(0,0,0,new byte[]{1,2})),0,0,1,2,1,100));
    }
    @Test void validatesVersionBoundsCountLengthsCoverageAndExactEndOfFile()throws Exception {
        byte[] original=bundle(gzip(structure(1,2,1)));
        for(int offset:new int[]{8,12,16,20,24,28,32,36,40,44}) {
            byte[] malformed=original.clone();ByteBuffer.wrap(malformed).putInt(offset,99);
            Path path=file(malformed);assertThrows(IOException.class,()->index(path),"offset "+offset);
        }
        for(int invalidLength:new int[]{-1,1,Integer.MAX_VALUE}) {
            byte[] malformed=original.clone();ByteBuffer.wrap(malformed).putInt(48,invalidLength);
            Path path=file(malformed);assertThrows(IOException.class,()->index(path));
        }
        Path truncated=file(Arrays.copyOf(original,original.length-1));assertThrows(IOException.class,()->index(truncated));
        Path trailing=file(Arrays.copyOf(original,original.length+1));assertThrows(IOException.class,()->index(trailing));
        Path good=file(original);
        assertThrows(IOException.class,()->StructureFragmentBundle.readIndex(good,0,0,1,2,1,original.length-1));
        byte[] two=StructureFragmentBundle.encode(List.of(new StructureFragments.Fragment(0,0,0,gzip(structure(16,2,1))),
                new StructureFragments.Fragment(16,0,0,gzip(structure(1,2,1)))),0,0,17,2,1,1_000_000);
        int secondOffset=52+ByteBuffer.wrap(two).getInt(48);
        ByteBuffer.wrap(two).putInt(secondOffset,0);
        Path duplicate=file(two);
        assertThrows(IOException.class,()->StructureFragmentBundle.readIndex(duplicate,0,0,17,2,1,1_000_000));
    }
    @Test void sectionLoadRejectsInvalidNbtDimensionsMissingDuplicateBlocksPaletteAndCopiedEntities()throws Exception {
        var root=structure(1,2,1);root.put("size",ints(1,3,1));assertBadSection(root);
        root=structure(1,2,1);((StructureFragments.Tags)root.get("blocks").value()).values().removeLast();assertBadSection(root);
        root=structure(1,2,1);var blocks=((StructureFragments.Tags)root.get("blocks").value()).values();
        blocks.set(1,blocks.getFirst());assertBadSection(root);
        root=structure(1,2,1);blocks=((StructureFragments.Tags)root.get("blocks").value()).values();
        StructureFragments.compound(blocks.getFirst()).put("pos",ints(1,0,0));assertBadSection(root);
        root=structure(1,2,1);blocks=((StructureFragments.Tags)root.get("blocks").value()).values();
        StructureFragments.compound(blocks.getFirst()).put("state",tag(3,1));assertBadSection(root);
        root=structure(1,2,1);root.put("entities",tag(9,new StructureFragments.Tags(10,List.of(tag(10,Map.of())))));assertBadSection(root);
    }
    @Test void rejectsCompressedExpansionBombBeforeLoadingItIntoTheWorld()throws Exception {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10);out.writeUTF("");
            // Each byte tag consumes a single budget unit; repeated keys are rejected, and this long array
            // must be rejected from its declared size before its highly compressible payload is allocated.
            out.writeByte(7);out.writeUTF("oversized");out.writeInt(17*1024*1024);
            byte[] zeros=new byte[8192];for(int i=0;i<17*128;i++)out.write(zeros);
            out.writeByte(0);
        }
        Path path=file(bundle(bytes.toByteArray()));var section=index(path).getFirst();
        assertThrows(IOException.class,()->StructureFragmentBundle.readSection(path,section));
    }
}
