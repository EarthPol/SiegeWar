package com.earthpol.siege.runtime.persistence;

import org.junit.jupiter.api.Test;
import java.io.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import static org.junit.jupiter.api.Assertions.*;

class StructureFragmentsTest {
    private StructureFragments.Tag tag(int type,Object value){return new StructureFragments.Tag(type,value);}
    private StructureFragments.Tag ints(int... values){return tag(9,new StructureFragments.Tags(3,Arrays.stream(values).mapToObj(value->tag(3,value)).toList()));}
    private byte[] fragment(boolean reversed)throws IOException {
        var stone=tag(10,Map.of("Name",tag(8,"minecraft:stone")));
        var chest=tag(10,Map.of("Name",tag(8,"minecraft:chest"),"Properties",tag(10,Map.of("facing",tag(8,"north")))));
        var nbt=tag(10,Map.of("CustomName",tag(8,"original container"),"opaque",tag(7,new byte[]{0,1,127,-1})));
        var first=tag(10,Map.of("state",tag(3,0),"pos",ints(0,0,0)));
        var second=tag(10,Map.of("state",tag(3,1),"pos",ints(0,1,0),"nbt",nbt));
        var root=new LinkedHashMap<String,StructureFragments.Tag>();
        root.put("DataVersion",tag(3,4903));root.put("size",ints(1,2,1));
        root.put("palette",tag(9,new StructureFragments.Tags(10,reversed?List.of(chest,stone):List.of(stone,chest))));
        root.put("blocks",tag(9,new StructureFragments.Tags(10,List.of(first,second))));
        root.put("entities",tag(9,new StructureFragments.Tags(10,List.of())));
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(new GZIPOutputStream(bytes))) {out.writeByte(10);out.writeUTF("");StructureFragments.write(out,tag(10,root));}
        return bytes.toByteArray();
    }
    private byte[] snapshot(int sx,int sy,int sz)throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10);out.writeUTF("");
            StructureFragments.named(out,"DataVersion",tag(3,4903));
            out.writeByte(9);out.writeUTF("blocks");out.writeByte(10);out.writeInt(sx*sy*sz);
            for(int y=0;y<sy;y++)for(int z=0;z<sz;z++)for(int x=0;x<sx;x++) {
                var block=new LinkedHashMap<String,StructureFragments.Tag>();
                block.put("state",tag(3,y==sy-1?1:0));block.put("pos",ints(x,y,z));
                if(x==0 && z==0 && y==sy-1)
                    block.put("nbt",tag(10,Map.of("opaque",tag(7,new byte[]{0,127,-1}))));
                StructureFragments.write(out,tag(10,block));
            }
            // Metadata order is deliberately different from the capture writer.
            StructureFragments.named(out,"size",ints(sx,sy,sz));
            StructureFragments.named(out,"palette",tag(9,new StructureFragments.Tags(10,List.of(
                    tag(10,Map.of("Name",tag(8,"minecraft:stone"))),
                    tag(10,Map.of("Name",tag(8,"minecraft:chest"))),
                    tag(10,Map.of("Name",tag(8,"minecraft:dirt")))))));
            StructureFragments.named(out,"entities",tag(9,new StructureFragments.Tags(10,List.of())));
            out.writeByte(0);
        }
        return bytes.toByteArray();
    }
    private byte[] encode(Map<String,StructureFragments.Tag> root)throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(new GZIPOutputStream(bytes))) {
            out.writeByte(10);out.writeUTF("");StructureFragments.write(out,tag(10,root));
        }
        return bytes.toByteArray();
    }
    @Test void declarationSplitBoundsEveryPieceAndCompactsPalettesWithoutLosingBlocksOrOpaqueNbt()throws Exception {
        byte[] original=snapshot(17,33,17);
        var pieces=StructureFragments.split(original,15,-1,17,33,17);
        assertEquals(12,pieces.size());int count=0;boolean foundOpaque=false;
        for(var piece:pieces) {
            var root=StructureFragments.read(piece.bytes());
            var size=((StructureFragments.Tags)root.get("size").value()).values();
            int sx=(int)size.get(0).value(),sy=(int)size.get(1).value(),sz=(int)size.get(2).value();
            assertTrue(sx<=16 && sy<=16 && sz<=16);
            assertEquals((15+piece.x())>>4,(15+piece.x()+sx-1)>>4);
            assertEquals((-1+piece.z())>>4,(-1+piece.z()+sz-1)>>4);
            var palette=((StructureFragments.Tags)root.get("palette").value()).values();
            assertEquals(1,palette.size()); // Each vertical piece uses only one of the three source states.
            var blocks=((StructureFragments.Tags)root.get("blocks").value()).values();count+=blocks.size();
            assertEquals(sx*sy*sz,blocks.size());
            for(var block:blocks) {
                var values=StructureFragments.compound(block);assertEquals(0,values.get("state").value());
                if(values.containsKey("nbt")) {
                    assertArrayEquals(new byte[]{0,127,-1},(byte[])StructureFragments.compound(values.get("nbt")).get("opaque").value());
                    foundOpaque=true;
                }
            }
        }
        assertEquals(17*33*17,count);assertTrue(foundOpaque);
        byte[] merged=StructureFragments.merge(pieces,17,33,17,1_000_000);
        assertEquals(count,((StructureFragments.Tags)StructureFragments.read(merged).get("blocks").value()).values().size());
    }
    @Test void declarationSplitRejectsMismatchedBoundsMissingDuplicateAndInvalidPaletteBlocks()throws Exception {
        byte[] original=snapshot(2,2,1);
        assertThrows(IOException.class,()->StructureFragments.split(original,0,0,3,2,1));
        var root=StructureFragments.read(original);
        var blocks=new ArrayList<>(((StructureFragments.Tags)root.get("blocks").value()).values());
        blocks.removeLast();root.put("blocks",tag(9,new StructureFragments.Tags(10,blocks)));
        assertThrows(IOException.class,()->StructureFragments.split(encode(root),0,0,2,2,1));
        blocks.add(blocks.getFirst());
        assertThrows(IOException.class,()->StructureFragments.split(encode(root),0,0,2,2,1));
        var invalidRoot=StructureFragments.read(original);
        StructureFragments.compound(((StructureFragments.Tags)invalidRoot.get("blocks").value()).values().getFirst()).put("state",tag(3,99));
        byte[] invalid=encode(invalidRoot);
        assertThrows(IOException.class,()->StructureFragments.split(invalid,0,0,2,2,1));
    }
    @Test void mergesRegionPalettesAndPreservesOpaqueContainerNbtThenSplitsAtWorldChunkBoundaries()throws Exception {
        byte[] merged=StructureFragments.merge(List.of(new StructureFragments.Fragment(0,0,0,fragment(false)),
                new StructureFragments.Fragment(1,0,0,fragment(true))),2,2,1,1_000_000);
        var root=StructureFragments.read(merged);
        var palette=(StructureFragments.Tags)root.get("palette").value();assertEquals(2,palette.values().size());
        var blocks=(StructureFragments.Tags)root.get("blocks").value();assertEquals(4,blocks.values().size());
        var last=StructureFragments.compound(blocks.values().getLast());assertEquals(0,last.get("state").value());
        var nbt=StructureFragments.compound(last.get("nbt"));assertEquals("original container",nbt.get("CustomName").value());
        assertArrayEquals(new byte[]{0,1,127,-1},(byte[])nbt.get("opaque").value());
        var pieces=StructureFragments.split(merged,15,-1);assertEquals(2,pieces.size());
        assertEquals(List.of(0,1),pieces.stream().map(StructureFragments.Fragment::x).toList());
        byte[] rejoined=StructureFragments.merge(pieces,2,2,1,1_000_000);
        assertEquals(4,((StructureFragments.Tags)StructureFragments.read(rejoined).get("blocks").value()).values().size());
        byte[] exposed=pieces.getFirst().bytes();exposed[0]=0;assertEquals(31,pieces.getFirst().bytes()[0]);
    }
    @Test void rejectsOverlapsMissingRegionsAndOversizedArtifacts()throws Exception {
        var one=new StructureFragments.Fragment(0,0,0,fragment(false));
        assertThrows(IOException.class,()->StructureFragments.merge(List.of(one,one),2,2,1,1_000_000));
        assertThrows(IOException.class,()->StructureFragments.merge(List.of(one),2,2,1,1_000_000));
        assertThrows(IOException.class,()->StructureFragments.merge(List.of(one),1,2,1,4));
    }
}
