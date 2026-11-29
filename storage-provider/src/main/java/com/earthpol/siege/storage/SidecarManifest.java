package com.earthpol.siege.storage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/** Removes only missing sidecars whose retained native parent witnesses prove they are unused. */
public final class SidecarManifest {
    private SidecarManifest() { }
    private static final Pattern EXTERNAL=Pattern.compile("c\\.(-?\\d+)\\.(-?\\d+)\\.mcc");
    private static final Pattern LEGACY=Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)_oversized_(-?\\d+)_(-?\\d+)\\.nbt");
    private static final Pattern SHA256=Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> STORAGE=Set.of("region","entities","poi");

    /** Caller holds the native writer fence and has snapshotted every pending path before this reduction. */
    public static Map<String,String> compact(Map<String,String> files) {
        Map<String,String> compact=new TreeMap<>(files);Map<Path,Optional<Region>> regions=new HashMap<>();
        try {
            for(var entry:files.entrySet())if(ReceiptStore.ABSENT.equals(entry.getValue())&&unusedChild(files,entry.getKey(),regions))compact.remove(entry.getKey());
        } finally {close(regions);}
        return compact;
    }

    /** A pruned cold witness covers a new journal name only when the real path remains absent and its acknowledged parent still proves it unused. */
    public static boolean coversPending(Map<String,String> acknowledged,Collection<String> pending) {
        if(acknowledged.keySet().containsAll(pending))return true;
        Map<Path,Optional<Region>> regions=new HashMap<>();Set<Path> parents=new HashSet<>();
        try {
            for(String name:pending) {
                if(acknowledged.containsKey(name))continue;
                Path path=Path.of(name);
                if(!absent(path,parents)||!unusedChild(acknowledged,name,regions))return false;
            }
            return true;
        }catch(IOException|RuntimeException uncertain){return false;}
        finally{close(regions);}
    }

    private static boolean absent(Path path,Set<Path> validatedParents)throws IOException {
        if(!path.isAbsolute()||!path.normalize().equals(path))return false;
        List<Path> unseen=new ArrayList<>();
        for(Path parent=path.getParent();parent!=null&&!validatedParents.contains(parent);parent=parent.getParent())unseen.add(parent);
        for(int index=unseen.size()-1;index>=0;index--) {
            Path parent=unseen.get(index);
            try {
                var attributes=Files.readAttributes(parent,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
                if(attributes.isSymbolicLink()||!attributes.isDirectory())return false;
            }catch(NoSuchFileException missing){/* Missing ordinary parent folders are also absence witnesses. */}
            validatedParents.add(parent);
        }
        try{Files.readAttributes(path,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);return false;}
        catch(NoSuchFileException missing){return true;}
    }

    private static boolean unusedChild(Map<String,String> files,String pathName,Map<Path,Optional<Region>> regions) {
        Path path=Path.of(pathName),folder=path.getParent();
        if(folder==null||folder.getFileName()==null||!STORAGE.contains(folder.getFileName().toString())
                ||!path.isAbsolute()||!path.normalize().equals(path))return false;
        String name=path.getFileName().toString();Matcher external=EXTERNAL.matcher(name),legacy=LEGACY.matcher(name);
        try {
            if(external.matches()) {
                int x=Integer.parseInt(external.group(1)),z=Integer.parseInt(external.group(2));
                if(!name.equals("c."+x+"."+z+".mcc"))return false;
                Path parent=folder.resolve("r."+(x>>5)+"."+(z>>5)+".mca");String witness=files.get(parent.toString());
                if(ReceiptStore.ABSENT.equals(witness))return true;
                if(witness!=null&&SHA256.matcher(witness).matches()) {
                    Region region=regions.computeIfAbsent(parent,key->Region.open(key,witness)).orElse(null);
                    return region!=null&&region.unusedExternal(x,z);
                }
            } else if(legacy.matches()) {
                int rx=Integer.parseInt(legacy.group(1)),rz=Integer.parseInt(legacy.group(2));
                int x=Integer.parseInt(legacy.group(3)),z=Integer.parseInt(legacy.group(4));String stem="r."+rx+"."+rz;
                if(!name.equals(stem+"_oversized_"+x+"_"+z+".nbt"))return false;
                String parent=files.get(folder.resolve(stem+".mca").toString());
                return (x>>5)==rx&&(z>>5)==rz&&parent!=null&&(ReceiptStore.ABSENT.equals(parent)||SHA256.matcher(parent).matches())
                        &&ReceiptStore.ABSENT.equals(files.get(folder.resolve(stem+".oversized.nbt").toString()));
            }
        }catch(NumberFormatException malformed){/* Unknown native-looking names retain their witnesses. */}
        return false;
    }

    private static void close(Map<Path,Optional<Region>> regions){for(var region:regions.values())region.ifPresent(Region::close);}

    private static final class Region {
        private final FileChannel channel;
        private final ByteBuffer locations;
        private final long size;
        private final byte[] decisions=new byte[1024];
        private Region(FileChannel channel,ByteBuffer locations,long size){this.channel=channel;this.locations=locations;this.size=size;}
        static Optional<Region> open(Path path,String expected) {
            FileChannel channel=null;
            try {
                // The classification must describe the parent bytes retained in this exact manifest.
                if(!ReceiptStore.hash(path).equals(expected))return Optional.empty();
                channel=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS);long size=channel.size();
                if(size<8192){channel.close();return Optional.empty();}
                ByteBuffer locations=ByteBuffer.allocate(4096);read(channel,locations,0);locations.flip();
                return Optional.of(new Region(channel,locations,size));
            }catch(IOException|RuntimeException uncertain){if(channel!=null)try{channel.close();}catch(IOException ignored){}return Optional.empty();}
        }
        boolean unusedExternal(int x,int z) {
            int index=(x&31)+(z&31)*32;if(decisions[index]!=0)return decisions[index]==1;
            boolean unused=false;
            try {
                int location=locations.getInt(index*4);
                if(location==0)unused=true;
                else {
                    int sector=location>>>8,count=location&255;long offset=(long)sector*4096;
                    if(sector>=2&&count>0&&offset+5<=size) {
                        ByteBuffer prefix=ByteBuffer.allocate(5);read(channel,prefix,offset);prefix.flip();
                        int length=prefix.getInt(),compression=Byte.toUnsignedInt(prefix.get());
                        // Pinned Canvas RegionFile.isExternalStreamChunk tests bit 0x80. Only standard codecs 1..4 supply an inline proof; custom codec semantics remain conservative.
                        int version=compression&127;boolean known=version>=1&&version<=4;
                        unused=(compression&128)==0&&known&&length>1&&length<=(long)count*4096-4&&offset+4+length<=size;
                    }
                }
            }catch(IOException|RuntimeException uncertain){/* Corrupt or unreadable references retain the missing child witness. */}
            decisions[index]=(byte)(unused?1:2);return unused;
        }
        private static void read(FileChannel channel,ByteBuffer buffer,long position)throws IOException {
            while(buffer.hasRemaining()){int count=channel.read(buffer,position);if(count<=0)throw new IOException("Incomplete native region header");position+=count;}
        }
        void close(){try{channel.close();}catch(IOException ignored){/* Read-only channel; all retained parent hashes remain unchanged. */}}
    }
}
