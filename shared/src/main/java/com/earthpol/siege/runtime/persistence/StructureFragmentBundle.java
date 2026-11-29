package com.earthpol.siege.runtime.persistence;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Versioned, indexed snapshot container. Section payloads remain independent vanilla gzip structures. */
public final class StructureFragmentBundle {
    private static final long MAGIC=0x5349454746524147L; // SIEGFRAG
    private static final int VERSION=1,HEADER_BYTES=36,ENTRY_BYTES=16;
    private static final int MAX_SECTIONS=1_000_000,MAX_SECTION_BYTES=16*1024*1024;
    public record Section(int x,int y,int z,int sizeX,int sizeY,int sizeZ,long offset,int length) { }
    private StructureFragmentBundle() { }

    public static boolean isBundle(byte[] bytes) {
        if(bytes.length<8)return false;
        long magic=0;for(int i=0;i<8;i++)magic=(magic<<8)|(bytes[i]&255L);
        return magic==MAGIC;
    }
    public static boolean isBundle(Path file)throws IOException {
        try(InputStream in=Files.newInputStream(file)){return isBundle(in.readNBytes(8));}
    }

    /** No NBT parse or palette merge: copies compressed section bytes directly into their container. */
    public static byte[] encode(List<StructureFragments.Fragment> fragments,int originX,int originZ,
                                int sizeX,int sizeY,int sizeZ,long maximumBytes)throws IOException {
        Grid grid=new Grid(originX,originZ,sizeX,sizeY,sizeZ);
        if(fragments.size()!=grid.count)throw new IOException("Structure bundle has missing or extra sections");
        var occupied=new BitSet(grid.count);long length=HEADER_BYTES;
        for(var fragment:fragments) {
            grid.section(fragment.x(),fragment.y(),fragment.z(),occupied,0,fragment.byteLength());
            if(!fragment.isGzip())throw new IOException("Structure section is not gzip compressed");
            length+=ENTRY_BYTES+(long)fragment.byteLength();
            if(length>maximumBytes || length>Integer.MAX_VALUE-8L)throw new IOException("Snapshot exceeds configured byte limit");
        }
        if(length>maximumBytes)throw new IOException("Snapshot exceeds configured byte limit");
        var buffer=new ByteArrayOutputStream((int)Math.min(length,1024*1024));
        try(var out=new DataOutputStream(buffer)) {
            out.writeLong(MAGIC);out.writeInt(VERSION);out.writeInt(originX);out.writeInt(originZ);
            out.writeInt(sizeX);out.writeInt(sizeY);out.writeInt(sizeZ);out.writeInt(grid.count);
            for(var fragment:fragments) {
                out.writeInt(fragment.x());out.writeInt(fragment.y());out.writeInt(fragment.z());
                out.writeInt(fragment.byteLength());fragment.writeTo(out);
            }
        }
        return buffer.toByteArray();
    }

    /** Validates container metadata and returns file offsets; never inflates or retains section payloads. */
    public static List<Section> readIndex(Path file,int originX,int originZ,int sizeX,int sizeY,int sizeZ,
                                          long maximumBytes)throws IOException {
        Grid grid=new Grid(originX,originZ,sizeX,sizeY,sizeZ);
        try(var in=new RandomAccessFile(file.toFile(),"r")) {
            long fileSize=in.length();
            if(fileSize<HEADER_BYTES || fileSize>maximumBytes)throw new IOException("Structure bundle exceeds configured byte limit or is truncated");
            if(in.readLong()!=MAGIC || in.readInt()!=VERSION)throw new IOException("Unsupported structure bundle format");
            if(in.readInt()!=originX || in.readInt()!=originZ || in.readInt()!=sizeX
                    || in.readInt()!=sizeY || in.readInt()!=sizeZ)throw new IOException("Structure bundle does not match declaration bounds");
            int count=in.readInt();
            if(count!=grid.count || (long)count*(ENTRY_BYTES+2)>fileSize-HEADER_BYTES)
                throw new IOException("Structure bundle has invalid section count");
            var occupied=new BitSet(count);var sections=new ArrayList<Section>(count);
            for(int i=0;i<count;i++) {
                if(fileSize-in.getFilePointer()<ENTRY_BYTES)throw new EOFException("Truncated structure bundle entry");
                int x=in.readInt(),y=in.readInt(),z=in.readInt(),length=in.readInt();long offset=in.getFilePointer();
                Section section=grid.section(x,y,z,occupied,offset,length);
                if(length>fileSize-offset)throw new EOFException("Truncated structure bundle section");
                if(in.readUnsignedByte()!=31 || in.readUnsignedByte()!=139)throw new IOException("Structure section is not gzip compressed");
                in.seek(offset+length);sections.add(section);
            }
            if(in.getFilePointer()!=fileSize)throw new IOException("Unexpected structure bundle bytes");
            return List.copyOf(sections);
        }
    }

    /** Loads and validates only the section being scheduled for placement. */
    public static StructureFragments.Fragment readSection(Path file,Section section)throws IOException {
        if(section.offset()<HEADER_BYTES+ENTRY_BYTES || section.length()<2 || section.length()>MAX_SECTION_BYTES)
            throw new IOException("Invalid structure section index");
        byte[] bytes=new byte[section.length()];
        try(var in=new RandomAccessFile(file.toFile(),"r")) {
            if(section.offset()>in.length()-section.length())throw new EOFException("Truncated structure bundle section");
            in.seek(section.offset());in.readFully(bytes);
        }
        StructureFragments.validateSection(bytes,section.sizeX(),section.sizeY(),section.sizeZ());
        return new StructureFragments.Fragment(section.x(),section.y(),section.z(),bytes);
    }

    private static final class Grid {
        final int originX,originZ,sizeX,sizeY,sizeZ,firstX,firstZ,columns,rows,layers,count;
        Grid(int originX,int originZ,int sizeX,int sizeY,int sizeZ)throws IOException {
            if(sizeX<=0 || sizeY<=0 || sizeZ<=0 || (long)originX+sizeX-1>Integer.MAX_VALUE
                    || (long)originZ+sizeZ-1>Integer.MAX_VALUE)throw new IOException("Invalid structure bundle dimensions");
            this.originX=originX;this.originZ=originZ;this.sizeX=sizeX;this.sizeY=sizeY;this.sizeZ=sizeZ;
            firstX=Math.floorDiv(originX,16);firstZ=Math.floorDiv(originZ,16);
            long cols=Math.floorDiv((long)originX+sizeX-1,16)-firstX+1;
            long rowCount=Math.floorDiv((long)originZ+sizeZ-1,16)-firstZ+1;
            long layerCount=((long)sizeY+15)/16;
            if(cols>MAX_SECTIONS || rowCount>MAX_SECTIONS || layerCount>MAX_SECTIONS
                    || cols*rowCount>MAX_SECTIONS || cols*rowCount*layerCount>MAX_SECTIONS)
                throw new IOException("Structure bundle exceeds section count limit");
            columns=(int)cols;rows=(int)rowCount;layers=(int)layerCount;count=columns*rows*layers;
        }
        Section section(int x,int y,int z,BitSet occupied,long offset,int length)throws IOException {
            if(x<0 || y<0 || z<0 || x>=sizeX || y>=sizeY || z>=sizeZ || y%16!=0
                    || length<2 || length>MAX_SECTION_BYTES)throw new IOException("Invalid structure bundle section");
            int column=(int)(Math.floorDiv((long)originX+x,16)-firstX);
            int row=(int)(Math.floorDiv((long)originZ+z,16)-firstZ),layer=y/16;
            int expectedX=(int)Math.max(0L,((long)firstX+column)*16-originX);
            int expectedZ=(int)Math.max(0L,((long)firstZ+row)*16-originZ);
            if(x!=expectedX || z!=expectedZ || column>=columns || row>=rows || layer>=layers)
                throw new IOException("Structure section is not aligned to declaration chunk grid");
            int index=(column*rows+row)*layers+layer;
            if(occupied.get(index))throw new IOException("Duplicate structure bundle section");occupied.set(index);
            return new Section(x,y,z,(int)Math.min(16L-Math.floorMod((long)originX+x,16),sizeX-x),
                    Math.min(16,sizeY-y),(int)Math.min(16L-Math.floorMod((long)originZ+z,16),sizeZ-z),offset,length);
        }
    }
}
