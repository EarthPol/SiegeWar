package com.earthpol.siege.runtime.persistence;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Detached vanilla structure NBT assembly. This class never reads a world or region file. */
public final class StructureFragments {
    public record Fragment(int x,int y,int z,byte[] bytes) {
        public Fragment { bytes=bytes.clone(); }
        @Override public byte[] bytes(){return bytes.clone();}
        int byteLength(){return bytes.length;}
        boolean isGzip(){return bytes.length>=2 && bytes[0]==31 && bytes[1]==(byte)139;}
        void writeTo(OutputStream out)throws IOException {out.write(bytes);}
    }
    record Tag(int type,Object value) { }
    record Tags(int type,List<Tag> values) { }
    private StructureFragments() { }

    /** Validates one bounded section without materializing the rest of its declaration snapshot. */
    static void validateSection(byte[] bytes,int sizeX,int sizeY,int sizeZ)throws IOException {
        if(sizeX<=0 || sizeY<=0 || sizeZ<=0 || sizeX>16 || sizeY>16 || sizeZ>16)
            throw new IOException("Invalid structure section dimensions");
        final long maximumExpanded=16L*1024*1024;
        try(var gzip=new GZIPInputStream(new ByteArrayInputStream(bytes));
            var in=new DataInputStream(new FilterInputStream(gzip) {
                long read;
                private void count(int count)throws IOException {
                    if(count>0 && (read+=count)>maximumExpanded)throw new IOException("Structure section exceeds expanded byte limit");
                }
                @Override public int read()throws IOException {int value=in.read();if(value>=0)count(1);return value;}
                @Override public int read(byte[] target,int offset,int length)throws IOException {
                    int count=in.read(target,offset,(int)Math.min(length,maximumExpanded-read+1));count(count);return count;
                }
            })) {
            if(in.readUnsignedByte()!=10)throw new IOException("Structure root is not a compound");in.readUTF();
            Map<String,Tag> root=compound(read(in,10,0,new long[]{2L*1024*1024}));
            if(in.read()!=-1)throw new IOException("Unexpected structure section bytes");
            List<Tag> dimensions=list(root,"size",3);
            if(dimensions.size()!=3 || (int)dimensions.get(0).value()!=sizeX
                    || (int)dimensions.get(1).value()!=sizeY || (int)dimensions.get(2).value()!=sizeZ)
                throw new IOException("Structure section dimensions do not match bundle grid");
            Tag version=root.get("DataVersion");
            if(version==null || version.type()!=3 || (int)version.value()<=0)
                throw new IOException("Invalid structure section data version");
            if(!list(root,"entities",10).isEmpty())throw new IOException("Instanced structures must not include copied entities");
            int volume=sizeX*sizeY*sizeZ;
            List<Tag> palette=list(root,"palette",10),blocks=list(root,"blocks",10);
            if(palette.isEmpty() || palette.size()>4096 || blocks.size()!=volume)
                throw new IOException("Structure section has invalid palette or missing blocks");
            var occupied=new BitSet(volume);
            for(Tag block:blocks) {
                Map<String,Tag> values=compound(block);List<Tag> position=list(values,"pos",3);
                if(position.size()!=3 || values.get("state")==null || values.get("state").type()!=3)
                    throw new IOException("Invalid structure section block");
                int x=(int)position.get(0).value(),y=(int)position.get(1).value(),z=(int)position.get(2).value();
                int state=(int)values.get("state").value();
                if(x<0 || y<0 || z<0 || x>=sizeX || y>=sizeY || z>=sizeZ || state<0 || state>=palette.size())
                    throw new IOException("Structure section block escaped its bounds or palette");
                int index=(y*sizeZ+z)*sizeX+x;
                if(occupied.get(index))throw new IOException("Duplicate structure section block");
                occupied.set(index);
            }
        }
    }

    private record Chunk(int x,int z) { }
    private record Output(int x,int z,int sizeX,int sizeZ,ByteArrayOutputStream bytes,DataOutputStream out) { }
    @FunctionalInterface private interface BlockConsumer { void accept(Tag block)throws IOException; }

    private record Section(int x,int y,int z) { }
    private static final class SectionBlocks {
        final int x,y,z,sizeX,sizeY,sizeZ;
        final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        final DataOutputStream out=new DataOutputStream(bytes);
        final Map<Integer,Integer> palette=new LinkedHashMap<>();
        int count;
        SectionBlocks(int x,int y,int z,int sizeX,int sizeY,int sizeZ) {
            this.x=x;this.y=y;this.z=z;this.sizeX=sizeX;this.sizeY=sizeY;this.sizeZ=sizeZ;
        }
    }

    /** One detached NBT pass; complete declaration snapshots become at most 4096-block owner-chunk pieces. */
    public static List<Fragment> split(byte[] bytes,int originX,int originZ,int sizeX,int sizeY,int sizeZ)throws IOException {
        if(sizeX<=0 || sizeY<=0 || sizeZ<=0 || (long)sizeX*sizeY*sizeZ>Integer.MAX_VALUE)
            throw new IOException("Invalid structure volume");
        int volume=Math.multiplyExact(Math.multiplyExact(sizeX,sizeY),sizeZ);
        var occupied=new BitSet(volume);var sections=new HashMap<Section,SectionBlocks>();
        Map<String,Tag> metadata=scan(bytes,block->{
            var values=compound(block);List<Tag> position=list(values,"pos",3);
            if(position.size()!=3 || values.get("state")==null || values.get("state").type()!=3)
                throw new IOException("Invalid structure block");
            int x=(int)position.get(0).value(),y=(int)position.get(1).value(),z=(int)position.get(2).value();
            if(x<0 || y<0 || z<0 || x>=sizeX || y>=sizeY || z>=sizeZ)
                throw new IOException("Structure block escaped its bounds");
            int index=(y*sizeZ+z)*sizeX+x;
            if(occupied.get(index))throw new IOException("Duplicate structure block");
            occupied.set(index);
            int cx=Math.floorDiv(Math.addExact(originX,x),16),cz=Math.floorDiv(Math.addExact(originZ,z),16),cy=y>>4;
            SectionBlocks section=sections.computeIfAbsent(new Section(cx,cy,cz),key->{
                int ox=Math.max(0,key.x()*16-originX),oy=key.y()*16,oz=Math.max(0,key.z()*16-originZ);
                return new SectionBlocks(ox,oy,oz,Math.min(sizeX,key.x()*16+16-originX)-ox,
                        Math.min(16,sizeY-oy),Math.min(sizeZ,key.z()*16+16-originZ)-oz);
            });
            int state=(int)values.get("state").value();
            if(state<0)throw new IOException("Invalid structure palette index");
            values.put("state",new Tag(3,section.palette.computeIfAbsent(state,ignored->section.palette.size())));
            values.put("pos",ints(x-section.x,y-section.y,z-section.z));
            write(section.out,block);section.count++;
        });
        List<Tag> dimensions=list(metadata,"size",3);
        if(dimensions.size()!=3 || (int)dimensions.get(0).value()!=sizeX
                || (int)dimensions.get(1).value()!=sizeY || (int)dimensions.get(2).value()!=sizeZ)
            throw new IOException("Structure dimensions do not match declaration bounds");
        if(occupied.cardinality()!=volume)throw new IOException("Structure capture has missing blocks");
        if(!list(metadata,"entities",10).isEmpty())throw new IOException("Instanced structures must not include copied entities");
        Tag version=metadata.get("DataVersion");
        if(version==null || version.type()!=3)throw new IOException("Invalid structure data version");
        List<Tag> palette=list(metadata,"palette",10);
        var ordered=new ArrayList<>(sections.values());
        sections.clear();
        ordered.sort(Comparator.comparingInt((SectionBlocks section)->section.x)
                .thenComparingInt(section->section.z).thenComparingInt(section->section.y));
        var fragments=new ArrayList<Fragment>(ordered.size());
        for(int index=0;index<ordered.size();index++) {
            SectionBlocks section=ordered.set(index,null);
            var localPalette=new ArrayList<Tag>(section.palette.size());
            for(int state:section.palette.keySet()) {
                if(state>=palette.size())throw new IOException("Invalid structure palette index");
                localPalette.add(palette.get(state));
            }
            var buffer=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(new GZIPOutputStream(buffer))) {
                out.writeByte(10);out.writeUTF("");named(out,"DataVersion",version);
                named(out,"size",ints(section.sizeX,section.sizeY,section.sizeZ));
                named(out,"palette",new Tag(9,new Tags(10,localPalette)));
                out.writeByte(9);out.writeUTF("blocks");out.writeByte(10);out.writeInt(section.count);
                section.bytes.writeTo(out);
                named(out,"entities",new Tag(9,new Tags(10,List.of())));out.writeByte(0);
            }
            fragments.add(new Fragment(section.x,section.y,section.z,buffer.toByteArray()));
        }
        return List.copyOf(fragments);
    }

    /** Repackages a detached artifact by owning world chunk without expanding all blocks into memory. */
    public static List<Fragment> split(byte[] bytes,int originX,int originZ)throws IOException {
        Map<Chunk,Integer> counts=new LinkedHashMap<>();
        Map<String,Tag> metadata=scan(bytes,block->{
            List<Tag> pos=list(compound(block),"pos",3);if(pos.size()!=3)throw new IOException("Invalid structure position");
            int x=(int)pos.get(0).value(),z=(int)pos.get(2).value();
            Chunk chunk=new Chunk(Math.floorDiv(Math.addExact(originX,x),16),Math.floorDiv(Math.addExact(originZ,z),16));
            counts.merge(chunk,1,Math::addExact);
        });
        List<Tag> dimensions=list(metadata,"size",3);if(dimensions.size()!=3)throw new IOException("Invalid structure dimensions");
        int sx=(int)dimensions.get(0).value(),sy=(int)dimensions.get(1).value(),sz=(int)dimensions.get(2).value();
        if(sx<=0 || sy<=0 || sz<=0 || Math.multiplyExact(Math.multiplyExact((long)sx,sy),sz)>Integer.MAX_VALUE)
            throw new IOException("Invalid structure volume");
        if(!list(metadata,"entities",10).isEmpty())throw new IOException("Instanced structures must not include copied entities");
        var outputs=new LinkedHashMap<Chunk,Output>();
        try {
            for(var entry:counts.entrySet()) {
                int x=Math.max(0,entry.getKey().x()*16-originX),z=Math.max(0,entry.getKey().z()*16-originZ);
                int width=Math.min(sx,entry.getKey().x()*16+16-originX)-x,depth=Math.min(sz,entry.getKey().z()*16+16-originZ)-z;
                if(width<=0 || depth<=0)throw new IOException("Structure block escaped its bounds");
                var buffer=new ByteArrayOutputStream();var out=new DataOutputStream(new GZIPOutputStream(buffer));
                outputs.put(entry.getKey(),new Output(x,z,width,depth,buffer,out));
                out.writeByte(10);out.writeUTF("");named(out,"DataVersion",metadata.get("DataVersion"));
                named(out,"size",ints(width,sy,depth));named(out,"palette",metadata.get("palette"));
                out.writeByte(9);out.writeUTF("blocks");out.writeByte(10);out.writeInt(entry.getValue());
            }
            BitSet occupied=new BitSet(Math.multiplyExact(Math.multiplyExact(sx,sy),sz));
            scan(bytes,block->{
                var values=new LinkedHashMap<>(compound(block));List<Tag> position=list(values,"pos",3);
                int x=(int)position.get(0).value(),y=(int)position.get(1).value(),z=(int)position.get(2).value();
                if(x<0 || y<0 || z<0 || x>=sx || y>=sy || z>=sz)throw new IOException("Structure block escaped its bounds");
                int index=(y*sz+z)*sx+x;if(occupied.get(index))throw new IOException("Duplicate structure block");occupied.set(index);
                Output target=outputs.get(new Chunk(Math.floorDiv(originX+x,16),Math.floorDiv(originZ+z,16)));
                values.put("pos",ints(x-target.x(),y,z-target.z()));write(target.out(),new Tag(10,values));
            });
            var fragments=new ArrayList<Fragment>();
            for(Output output:outputs.values()) {
                named(output.out(),"entities",new Tag(9,new Tags(10,List.of())));output.out().writeByte(0);output.out().close();
                fragments.add(new Fragment(output.x(),0,output.z(),output.bytes().toByteArray()));
            }
            return List.copyOf(fragments);
        }finally {for(Output output:outputs.values())try{output.out().close();}catch(IOException ignored){}}
    }

    private static Map<String,Tag> scan(byte[] bytes,BlockConsumer consumer)throws IOException {
        try(DataInputStream in=new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes)))) {
            if(in.readUnsignedByte()!=10)throw new IOException("Structure root is not a compound");in.readUTF();
            var metadata=new LinkedHashMap<String,Tag>();long[] budget={512L*1024*1024};boolean blocks=false;
            for(int type;(type=in.readUnsignedByte())!=0;) {
                String key=in.readUTF();
                if(key.equals("blocks")) {
                    if(blocks || type!=9 || in.readUnsignedByte()!=10)throw new IOException("Invalid structure block list");blocks=true;
                    int count=length(in,budget,1);for(int i=0;i<count;i++)consumer.accept(read(in,10,1,budget));
                } else if(metadata.put(key,read(in,type,1,budget))!=null)throw new IOException("Duplicate structure key");
            }
            if(!blocks || in.read()!=-1)throw new IOException("Invalid structure stream");return metadata;
        }
    }

    public static byte[] merge(List<Fragment> fragments,int sizeX,int sizeY,int sizeZ,long maximumBytes)throws IOException {
        if(fragments.isEmpty() || sizeX<=0 || sizeY<=0 || sizeZ<=0)throw new IOException("Empty structure capture");
        long volume=Math.multiplyExact(Math.multiplyExact((long)sizeX,sizeY),sizeZ);
        if(volume>Integer.MAX_VALUE)throw new IOException("Structure volume exceeds detached assembler limit");
        var palette=new LinkedHashMap<Tag,Integer>();var mappings=new ArrayList<int[]>();
        int count=0;Tag dataVersion=null;
        for(Fragment fragment:fragments) {
            Map<String,Tag> root=read(fragment.bytes());
            Tag version=root.get("DataVersion");
            if(version==null || version.type()!=3 || dataVersion!=null && !dataVersion.equals(version))throw new IOException("Structure fragment data version differs");
            dataVersion=version;
            List<Tag> local=list(root,"palette",10);int[] remap=new int[local.size()];
            for(int i=0;i<local.size();i++)remap[i]=palette.computeIfAbsent(local.get(i),ignored->palette.size());
            mappings.add(remap);count=Math.addExact(count,list(root,"blocks",10).size());
            if(count>volume || !list(root,"entities",10).isEmpty())throw new IOException("Structure fragments contain invalid blocks or entities");
        }
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        OutputStream bounded=new FilterOutputStream(bytes) {
            long written;
            @Override public void write(int value)throws IOException { if(++written>maximumBytes)throw new IOException("Snapshot exceeds configured byte limit");out.write(value); }
            @Override public void write(byte[] buffer,int offset,int length)throws IOException {
                if(length>maximumBytes-written)throw new IOException("Snapshot exceeds configured byte limit");written+=length;out.write(buffer,offset,length);
            }
        };
        try(DataOutputStream out=new DataOutputStream(new GZIPOutputStream(bounded))) {
            out.writeByte(10);out.writeUTF("");named(out,"DataVersion",dataVersion);
            named(out,"size",ints(sizeX,sizeY,sizeZ));named(out,"palette",new Tag(9,new Tags(10,new ArrayList<>(palette.keySet()))));
            out.writeByte(9);out.writeUTF("blocks");out.writeByte(10);out.writeInt(count);
            BitSet occupied=new BitSet((int)volume);
            for(int f=0;f<fragments.size();f++) {
                Fragment fragment=fragments.get(f);Map<String,Tag> root=read(fragment.bytes());int[] remap=mappings.get(f);
                List<Tag> dimensions=list(root,"size",3);
                if(dimensions.size()!=3)throw new IOException("Invalid structure fragment dimensions");
                int sx=(int)dimensions.get(0).value(),sy=(int)dimensions.get(1).value(),sz=(int)dimensions.get(2).value();
                if(sx<=0 || sy<=0 || sz<=0 || fragment.x()<0 || fragment.y()<0 || fragment.z()<0
                        || (long)fragment.x()+sx>sizeX || (long)fragment.y()+sy>sizeY || (long)fragment.z()+sz>sizeZ)
                    throw new IOException("Structure fragment lies outside declaration bounds");
                for(Tag block:list(root,"blocks",10)) {
                    var values=new LinkedHashMap<>(compound(block));List<Tag> position=list(values,"pos",3);
                    if(position.size()!=3 || values.get("state")==null || values.get("state").type()!=3)throw new IOException("Invalid structure block");
                    int lx=(int)position.get(0).value(),ly=(int)position.get(1).value(),lz=(int)position.get(2).value();
                    int state=(int)values.get("state").value();
                    if(lx<0 || lx>=sx || ly<0 || ly>=sy || lz<0 || lz>=sz || state<0 || state>=remap.length)
                        throw new IOException("Structure block escaped its region fragment");
                    int x=fragment.x()+lx,y=fragment.y()+ly,z=fragment.z()+lz;
                    int index=(y*sizeZ+z)*sizeX+x;
                    if(occupied.get(index))throw new IOException("Structure fragment overlaps another captured block");
                    occupied.set(index);values.put("pos",ints(x,y,z));values.put("state",new Tag(3,remap[state]));
                    write(out,new Tag(10,values));
                }
            }
            if(occupied.cardinality()!=volume)throw new IOException("Structure capture has missing blocks");
            named(out,"entities",new Tag(9,new Tags(10,List.of())));out.writeByte(0);
        }
        return bytes.toByteArray();
    }
    private static Tag ints(int... values) { return new Tag(9,new Tags(3,Arrays.stream(values).mapToObj(value->new Tag(3,value)).toList())); }
    @SuppressWarnings("unchecked") static Map<String,Tag> compound(Tag tag)throws IOException {
        if(tag==null || tag.type()!=10)throw new IOException("Expected NBT compound");return (Map<String,Tag>)tag.value();
    }
    private static List<Tag> list(Map<String,Tag> values,String key,int type)throws IOException {
        Tag tag=values.get(key);if(tag==null || tag.type()!=9 || !(tag.value() instanceof Tags list)
                || list.type()!=type && !list.values().isEmpty())throw new IOException("Expected structure NBT list: "+key);
        return ((Tags)tag.value()).values();
    }
    static Map<String,Tag> read(byte[] bytes)throws IOException {
        try(DataInputStream in=new DataInputStream(new GZIPInputStream(new ByteArrayInputStream(bytes)))) {
            if(in.readUnsignedByte()!=10)throw new IOException("Structure root is not a compound");in.readUTF();
            Map<String,Tag> root=compound(read(in,10,0,new long[]{64L*1024*1024}));
            if(in.read()!=-1)throw new IOException("Unexpected structure bytes");return root;
        }
    }
    private static int length(DataInputStream in,long[] budget,int unit)throws IOException {
        int length=in.readInt();if(length<0 || (long)length*unit>budget[0])throw new IOException("Structure NBT exceeds limits");
        budget[0]-=(long)length*unit;return length;
    }
    private static Tag read(DataInputStream in,int type,int depth,long[] budget)throws IOException {
        if(depth>64 || --budget[0]<0)throw new IOException("Structure NBT exceeds nesting or size limit");
        Object value=switch(type) {
            case 1 -> in.readByte();case 2 -> in.readShort();case 3 -> in.readInt();case 4 -> in.readLong();
            case 5 -> in.readFloat();case 6 -> in.readDouble();
            case 7 -> {int count=length(in,budget,1);byte[] data=in.readNBytes(count);if(data.length!=count)throw new EOFException();yield data;}
            case 8 -> in.readUTF();
            case 9 -> {int child=in.readUnsignedByte(),count=length(in,budget,1);var tags=new ArrayList<Tag>(count);
                for(int i=0;i<count;i++)tags.add(read(in,child,depth+1,budget));yield new Tags(child,tags);}
            case 10 -> {var values=new LinkedHashMap<String,Tag>();for(int child;(child=in.readUnsignedByte())!=0;) {
                String name=in.readUTF();if(values.put(name,read(in,child,depth+1,budget))!=null)throw new IOException("Duplicate structure NBT key");
            }yield values;}
            case 11 -> {int count=length(in,budget,4);int[] data=new int[count];for(int i=0;i<count;i++)data[i]=in.readInt();yield data;}
            case 12 -> {int count=length(in,budget,8);long[] data=new long[count];for(int i=0;i<count;i++)data[i]=in.readLong();yield data;}
            default -> throw new IOException("Unsupported structure NBT type");
        };return new Tag(type,value);
    }
    static void named(DataOutputStream out,String name,Tag tag)throws IOException { out.writeByte(tag.type());out.writeUTF(name);write(out,tag); }
    static void write(DataOutputStream out,Tag tag)throws IOException {
        switch(tag.type()) {
            case 1 -> out.writeByte((byte)tag.value());case 2 -> out.writeShort((short)tag.value());case 3 -> out.writeInt((int)tag.value());
            case 4 -> out.writeLong((long)tag.value());case 5 -> out.writeFloat((float)tag.value());case 6 -> out.writeDouble((double)tag.value());
            case 7 -> {byte[] values=(byte[])tag.value();out.writeInt(values.length);out.write(values);}
            case 8 -> out.writeUTF((String)tag.value());
            case 9 -> {Tags values=(Tags)tag.value();out.writeByte(values.type());out.writeInt(values.values().size());for(Tag child:values.values())write(out,child);}
            case 10 -> {for(var entry:compound(tag).entrySet())named(out,entry.getKey(),entry.getValue());out.writeByte(0);}
            case 11 -> {int[] values=(int[])tag.value();out.writeInt(values.length);for(int value:values)out.writeInt(value);}
            case 12 -> {long[] values=(long[])tag.value();out.writeInt(values.length);for(long value:values)out.writeLong(value);}
            default -> throw new IOException("Unsupported structure NBT type");
        }
    }
}
