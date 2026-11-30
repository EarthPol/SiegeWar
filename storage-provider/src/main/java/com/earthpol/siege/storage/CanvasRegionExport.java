package com.earthpol.siege.storage;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.persistence.RegionSnapshotBundle;
import org.bukkit.*;
import org.bukkit.plugin.Plugin;

import java.io.*;
import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/** Native declaration export. No block iteration, world discovery, player save, or custody HEAD changes. */
public final class CanvasRegionExport {
    public static final String STORAGE_FORMAT=RegionSnapshotBundle.STORAGE_FORMAT;
    public record FileEntry(String relativePath,long length,String sha256) { }
    public record Export(Path directory,List<FileEntry> files,int dataVersion) {
        public Export { files=List.copyOf(files); }
    }
    private record Region(int x,int z) { }
    private record Manifest(String storageFormat,int dataVersion,Protocol.Bounds bounds,List<FileEntry> files) { }
    private CanvasRegionExport() { }

    /** Invoke after WorldLoadEvent registered the new handle, before the instance can admit players. */
    public static void registerImportedFiles(World world,Collection<String> relativePaths)throws IOException {
        Path root=world.getWorldFolder().toPath().toAbsolutePath().normalize();checkPath(root);
        List<String> paths=new ArrayList<>();
        if(relativePaths==null||relativePaths.isEmpty()||relativePaths.size()>131_200)
            throw new IOException("Invalid imported native region manifest");
        for(String relative:relativePaths) {
            if(relative==null||!relative.matches("(?:region|poi)/(?:r\\.-?\\d+\\.-?\\d+\\.(?:mca|oversized\\.nbt)|c\\.-?\\d+\\.-?\\d+\\.mcc|r\\.-?\\d+\\.-?\\d+_oversized_-?\\d+_-?\\d+\\.nbt)"))
                throw new IOException("Imported native manifest contains a non-region path");
            Path file=root.resolve(relative);checkPath(file);
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Imported native region baseline is missing");
            paths.add(file.toString());
        }
        invoke(monitor(),"watchPaths",paths);
    }

    public static CompletionStage<Export> exportAsync(Plugin plugin,World world,Protocol.Bounds bounds,
            Path freshStagingDirectory,long maximumBytes,Executor io) {
        try {
            if(!world.getUID().equals(bounds.worldId())||maximumBytes<=0)
                throw new IOException("Native declaration export has a different world or invalid byte limit");
            Class<?> monitor=monitor();
            List<Region> regions=regions(bounds);
            Path source=world.getWorldFolder().toPath().toAbsolutePath().normalize();
            int dataVersion=Bukkit.getUnsafe().getDataVersion();
            // Only exact selected file coordinates are queried. This does not load or generate chunks.
            List<Location> anchors=new ArrayList<>();
            for(Region region:regions)for(int z=0;z<32;z++)for(int x=0;x<32;x++) {
                int cx=region.x()*32+x,cz=region.z()*32+z;
                if(world.isChunkLoaded(cx,cz))anchors.add(new Location(world,cx*16.0,bounds.minY(),cz*16.0));
            }
            return CanvasWorldBarrier.saveTerrainAt(plugin,anchors).thenApplyAsync(saved->{
                try {
                    // Include old, untouched, or currently unloaded file cells, not just native dirty paths.
                    List<String> names=names(source,regions);
                    CanvasWorldBarrier.flush(saved,Map.of(source.toString(),handle(world)),names);
                    invoke(monitor,"lockRegionFiles",names);
                    try {
                        Export result=copySelected(source,freshStagingDirectory,bounds,maximumBytes,dataVersion);
                        invoke(monitor,"healthy",null);
                        return result;
                    } finally { invoke(monitor,"unlockRegionFiles",names); }
                }catch(IOException error){throw new CompletionException(error);}
            },io);
        }catch(Exception error){return CompletableFuture.failedFuture(error);}
    }

    public static boolean supported() {
        try {
            monitor();
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private static Class<?> monitor()throws IOException {
        try {
            Class<?> monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,ClassLoader.getSystemClassLoader());
            String profile=StorageProfiles.canvasForMinecraft(Bukkit.getMinecraftVersion());
            if(profile==null || !profile.equals(monitor.getField("PROFILE").get(null))
                    ||!StorageProfiles.pin(profile).equals(monitor.getField("PIN").get(null))
                    ||!(boolean)monitor.getMethod("instrumented",String.class).invoke(null,"net/minecraft/world/level/chunk/storage/RegionFileStorage")
                    ||!(boolean)monitor.getMethod("instrumented",String.class).invoke(null,"net/minecraft/world/level/chunk/storage/RegionFile"))
                throw new IOException("Native declaration export requires the pinned Canvas region writer hooks");
            monitor.getMethod("lockRegionFiles",Collection.class);monitor.getMethod("unlockRegionFiles",Collection.class);
            invoke(monitor,"healthy",null);return monitor;
        }catch(ReflectiveOperationException error){throw new IOException("Native region export startup agent is unavailable",error);}
    }
    private static Object handle(World world)throws IOException {
        try{return world.getClass().getMethod("getHandle").invoke(world);}
        catch(ReflectiveOperationException error){throw new IOException("Cannot resolve the selected native world",error);}
    }
    private static void invoke(Class<?> monitor,String method,Collection<String> names)throws IOException {
        try {
            if(names==null)monitor.getMethod(method).invoke(null);
            else monitor.getMethod(method,Collection.class).invoke(null,names);
        }catch(ReflectiveOperationException error) {
            Throwable cause=error instanceof InvocationTargetException&&error.getCause()!=null?error.getCause():error;
            if(cause instanceof IOException failure)throw failure;
            throw new IOException("Native region export fence failed",cause);
        }
    }
    private static List<Region> regions(Protocol.Bounds bounds)throws IOException {
        int minX=Math.floorDiv(bounds.minX(),512),minZ=Math.floorDiv(bounds.minZ(),512);
        int maxX=Math.floorDiv(Math.addExact(bounds.minX(),bounds.sizeX()-1),512);
        int maxZ=Math.floorDiv(Math.addExact(bounds.minZ(),bounds.sizeZ()-1),512);
        if(((long)maxX-minX+1)*((long)maxZ-minZ+1)>64)
            throw new IOException("Native declaration export exceeds the bounded 64 region-file selection");
        List<Region> regions=new ArrayList<>();
        for(int x=minX;x<=maxX;x++)for(int z=minZ;z<=maxZ;z++)regions.add(new Region(x,z));
        return List.copyOf(regions);
    }
    private static List<String> names(Path root,List<Region> regions) {
        List<String> names=new ArrayList<>();
        for(String storage:List.of("region","poi"))for(Region region:regions)
            names.add(root.resolve(storage).resolve(stem(region)+".mca").toString());
        names.sort(String::compareTo);return List.copyOf(names);
    }

    /** Caller owns all selected native file fences. Package visible for deterministic file-fixture tests. */
    static Export copySelected(Path source,Path destination,Protocol.Bounds bounds,long maximumBytes,int dataVersion)throws IOException {
        if(maximumBytes<=0||dataVersion<=0)throw new IOException("Invalid native export limits or data version");
        source=source.toAbsolutePath().normalize();destination=destination.toAbsolutePath().normalize();
        checkPath(source);checkPath(destination.getParent());
        if(!Files.isDirectory(source,LinkOption.NOFOLLOW_LINKS)||destination.startsWith(source)
                ||source.startsWith(destination)||Files.exists(destination,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Native region export requires a fresh independent staging directory");
        List<Region> selected=regions(bounds);Files.createDirectory(destination);
        List<FileEntry> files=new ArrayList<>();long[] total={0};
        for(String storage:List.of("region","poi"))for(Region region:selected) {
            String mca=storage+"/"+stem(region)+".mca";
            if(!copy(source,destination,mca,maximumBytes,total,files))continue;
            // Anvil's external payload flag names the exact corresponding MCC file.
            try(RandomAccessFile input=new RandomAccessFile(destination.resolve(mca).toFile(),"r")) {
                long size=input.length();
                // An open native file need not pad its final sector until RegionFile.close().
                if(size<8192)throw new IOException("Native region file has a truncated header");
                int[] locations=new int[1024];for(int i=0;i<1024;i++)locations[i]=input.readInt();
                for(int index=0;index<locations.length;index++) {
                    int location=locations[index];if(location==0)continue;
                    int sector=location>>>8,sectors=location&255;
                    if(sector<2||sectors==0||(long)sector*4096+5>size)
                        throw new IOException("Native region chunk escaped its region file");
                    input.seek((long)sector*4096);int length=input.readInt();
                    if(length<1||sectors!=255&&length>(long)sectors*4096-4||(long)sector*4096+4+length>size)
                        throw new IOException("Native region chunk is truncated");
                    if((input.readUnsignedByte()&128)!=0) {
                        int cx=region.x()*32+(index&31),cz=region.z()*32+(index>>>5);
                        if(!copy(source,destination,storage+"/c."+cx+"."+cz+".mcc",maximumBytes,total,files))
                            throw new IOException("Native region has a missing external chunk payload");
                    }
                }
            }
            String oversized=storage+"/"+stem(region)+".oversized.nbt";
            if(copy(source,destination,oversized,maximumBytes,total,files)) {
                byte[] flags=Files.readAllBytes(destination.resolve(oversized));
                if(flags.length!=1024)throw new IOException("Native oversized region metadata has invalid flag count");
                for(int index=0;index<flags.length;index++) {
                    if(flags[index]==0)continue;
                    if(flags[index]!=1)throw new IOException("Native oversized region metadata has an invalid flag");
                    int x=region.x()*32+(index&31),z=region.z()*32+(index>>>5);
                    if(!copy(source,destination,storage+"/"+stem(region)+"_oversized_"+x+"_"+z+".nbt",maximumBytes,total,files))
                        throw new IOException("Native region has a missing oversized chunk payload");
                }
            }
        }
        if(files.stream().noneMatch(file->file.relativePath().startsWith("region/")&&file.relativePath().endsWith(".mca")))
            throw new IOException("Selected declaration terrain has no existing native region files");
        files.sort(Comparator.comparing(FileEntry::relativePath));
        byte[] manifest=Protocol.JSON.toJson(new Manifest(RegionSnapshotBundle.storageFormat(dataVersion),dataVersion,bounds,files)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try(FileChannel output=FileChannel.open(destination.resolve("export-manifest.json"),StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)) {
            ByteBuffer bytes=ByteBuffer.wrap(manifest);while(bytes.hasRemaining())output.write(bytes);output.force(true);
        }
        for(String storage:List.of("region","poi"))if(Files.isDirectory(destination.resolve(storage)))forceDirectory(destination.resolve(storage));
        forceDirectory(destination);return new Export(destination,files,dataVersion);
    }
    private static String stem(Region region){return "r."+region.x()+"."+region.z();}
    private static boolean copy(Path source,Path destination,String relative,long maximumBytes,long[] total,List<FileEntry> files)throws IOException {
        Path input=source.resolve(relative);checkPath(input);
        if(!Files.exists(input,LinkOption.NOFOLLOW_LINKS))return false;
        if(!Files.isRegularFile(input,LinkOption.NOFOLLOW_LINKS))throw new IOException("Native region export source is not a regular file");
        long length=Files.size(input);
        if(relative.endsWith(".oversized.nbt")&&length!=1024)throw new IOException("Native oversized region metadata has invalid flag count");
        if(length<=0||length>maximumBytes-total[0])throw new IOException("Native region export exceeds configured bytes or contains an empty payload");
        Path target=destination.resolve(relative);Files.createDirectories(target.getParent());
        MessageDigest digest;
        try{digest=MessageDigest.getInstance("SHA-256");}catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
        long copied=0;
        try(InputStream in=Files.newInputStream(input,LinkOption.NOFOLLOW_LINKS);
            FileChannel out=FileChannel.open(target,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer=new byte[64*1024];
            for(int read;(read=in.read(buffer))!=-1;) {
                copied+=read;if(copied>length)throw new IOException("Native region changed while its export fence was held");
                digest.update(buffer,0,read);ByteBuffer bytes=ByteBuffer.wrap(buffer,0,read);while(bytes.hasRemaining())out.write(bytes);
            }
            if(copied!=length)throw new IOException("Native region changed while its export fence was held");
            out.force(true);
        }
        total[0]+=length;files.add(new FileEntry(relative,length,HexFormat.of().formatHex(digest.digest())));return true;
    }
    private static void checkPath(Path path)throws IOException {
        if(path==null)throw new IOException("Native export path has no parent");
        Path current=path.toAbsolutePath().normalize().getRoot();
        for(Path part:path.toAbsolutePath().normalize()) {
            current=current.resolve(part);
            if(Files.exists(current,LinkOption.NOFOLLOW_LINKS)&&(Files.isSymbolicLink(current)
                    ||!Files.isRegularFile(current,LinkOption.NOFOLLOW_LINKS)&&!Files.isDirectory(current,LinkOption.NOFOLLOW_LINKS)
                    ||!current.equals(current.toRealPath())))throw new IOException("Native export path is linked, redirected or special");
        }
    }
    private static void forceDirectory(Path path)throws IOException {
        // This exporter lives in the plugin loader; bootstrap ReceiptStore helpers are not package peers.
        try(FileChannel channel=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}
        catch(AccessDeniedException error){if(!System.getProperty("os.name","").startsWith("Windows"))throw error;}
    }
}
