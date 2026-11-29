package com.earthpol.siege.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Explicit file witnesses while the native writer fence is held; parent validation is shared only within this call. */
final class ScopedFileSnapshot {
    private ScopedFileSnapshot() { }
    @FunctionalInterface interface Attributes { BasicFileAttributes read(Path path)throws IOException; }

    static Map<String,String> capture(Collection<String> paths,boolean force)throws IOException {
        return capture(paths,force,path->Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS));
    }

    static Map<String,String> capture(Collection<String> paths,boolean force,Attributes attributes)throws IOException {
        Map<String,String> files=new TreeMap<>();Set<Path> parents=new HashSet<>();
        for(String name:paths) {
            Path path=Path.of(name).toAbsolutePath().normalize();
            if(files.containsKey(path.toString()))continue;
            validateParents(path.getParent(),parents,attributes);
            BasicFileAttributes leaf;
            try {leaf=attributes.read(path);}
            catch(NoSuchFileException absent){files.put(path.toString(),ReceiptStore.ABSENT);continue;}
            if(leaf.isSymbolicLink()||!leaf.isRegularFile())throw new IOException("Scoped checkpoint file is linked or not regular");
            if(force)try(FileChannel channel=FileChannel.open(path,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}
            files.put(path.toString(),ReceiptStore.hash(path));
        }
        return files;
    }

    private static void validateParents(Path parent,Set<Path> validated,Attributes attributes)throws IOException {
        var unseen=new ArrayList<Path>();
        for(Path path=parent;path!=null&&!validated.contains(path);path=path.getParent())unseen.add(path);
        for(int index=unseen.size()-1;index>=0;index--) {
            Path path=unseen.get(index);
            try {
                BasicFileAttributes value=attributes.read(path);
                if(value.isSymbolicLink()||!value.isDirectory())throw new IOException("Linked or invalid checkpoint parent");
            }catch(NoSuchFileException absent){/* Native sidecar absence may include an as-yet absent storage folder. */}
            validated.add(path);
        }
    }
}
