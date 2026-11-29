package com.earthpol.siege.storage;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/** Forced write-ahead list of exact native paths. It never discovers files by enumerating a directory. */
public final class ScopedStorageLedger {
    private static final int MAGIC=0x53575032,MAX_PATHS=2_000_000;
    private final Path journal;
    // A path becomes visible here only after its write-ahead append is forced.
    private final Set<String> pending=ConcurrentHashMap.newKeySet();
    private Map<String,String> watched;
    public ScopedStorageLedger(Path directory,Map<String,String> acknowledged)throws IOException {
        journal=directory.resolve("TOUCHED");watched=Map.copyOf(acknowledged);
        if(!Files.exists(journal,LinkOption.NOFOLLOW_LINKS)){replaceJournal();return;}
        if(Files.isSymbolicLink(journal)||!Files.isRegularFile(journal,LinkOption.NOFOLLOW_LINKS))throw new IOException("Invalid scoped storage journal");
        try(DataInputStream in=new DataInputStream(Files.newInputStream(journal))) {
            if(in.readInt()!=MAGIC)throw new IOException("Invalid scoped storage journal header");
            while(in.available()>0) {
                String path=in.readUTF();if(!path.equals(normalize(path)))throw new IOException("Noncanonical scoped storage path");
                pending.add(path);if(pending.size()>MAX_PATHS)throw new IOException("Scoped storage journal exceeds limit");
            }
        }
    }
    /** Must complete before native writes. A torn or failed append permanently prevents an acknowledgment. */
    public void touch(Collection<String> names)throws IOException {
        Set<String> canonical=new HashSet<>();for(String name:names)canonical.add(normalize(name));
        // Already witnessed writes must not wait behind unrelated first-touch fsyncs.
        if(pending.containsAll(canonical))return;
        synchronized(this) {
            Set<String> added=new TreeSet<>(canonical);added.removeAll(pending);if(added.isEmpty())return;
            if((long)pending.size()+added.size()>MAX_PATHS)throw new IOException("Scoped storage journal exceeds limit");
            ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(bytes)){for(String name:added)out.writeUTF(name);}
            try(FileChannel channel=FileChannel.open(journal,StandardOpenOption.WRITE,StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer=ByteBuffer.wrap(bytes.toByteArray());while(buffer.hasRemaining())channel.write(buffer);channel.force(true);
            }
            pending.addAll(added);
        }
    }
    public synchronized Set<String> pending(){return Set.copyOf(pending);}
    public synchronized Set<String> paths(){Set<String> paths=new TreeSet<>(watched.keySet());paths.addAll(pending);return Set.copyOf(paths);}
    public synchronized Map<String,String> baseFiles(){return Map.copyOf(watched);}
    /** Only after the manifest HEAD is forced, while the native writer fence is held. */
    public synchronized void acknowledged(Map<String,String> files)throws IOException {
        Map<String,String> next=new TreeMap<>();for(var entry:files.entrySet())next.put(normalize(entry.getKey()),entry.getValue());
        acknowledgedTrusted(Map.copyOf(next));
    }
    /** Only the monitor's exact immutable, canonical snapshot after its own durable manifest commit. */
    synchronized void acknowledgedTrusted(Map<String,String> files)throws IOException {
        pending.clear();replaceJournal();watched=files;
    }
    /** A player witness updates exactly its selected files; unrelated world writes stay dirty across restart. */
    public synchronized void acknowledgedPartial(Map<String,String> files,Collection<String> names)throws IOException {
        Set<String> selected=new HashSet<>();for(String name:names)selected.add(normalize(name));
        Map<String,String> next=new TreeMap<>();for(var entry:files.entrySet())next.put(normalize(entry.getKey()),entry.getValue());
        if(selected.isEmpty()||!next.keySet().containsAll(selected))throw new IOException("Partial checkpoint lacks its selected file witnesses");
        Map<String,String> expected=new TreeMap<>(watched);for(String name:selected)expected.put(name,next.get(name));
        if(!expected.equals(next))throw new IOException("Partial checkpoint changed unselected file witnesses");
        pending.removeAll(selected);replaceJournal();watched=Map.copyOf(next);
    }
    /** Premain has verified the original HEAD; dropping proven-unused absences does not acknowledge pending writes. */
    public synchronized void compactVerifiedBase(){watched=Map.copyOf(SidecarManifest.compact(watched));}
    public synchronized void retire(String root)throws IOException {
        Path directory=Path.of(root).toAbsolutePath().normalize();
        Map<String,String> next=new TreeMap<>(watched);next.keySet().removeIf(name->Path.of(name).startsWith(directory));
        pending.removeIf(name->Path.of(name).startsWith(directory));replaceJournal();watched=Map.copyOf(next);
    }
    private void replaceJournal()throws IOException {
        Path temporary=journal.resolveSibling("TOUCHED."+UUID.randomUUID()+".tmp");
        try {
            try(FileChannel channel=FileChannel.open(temporary,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(bytes)){out.writeInt(MAGIC);for(String name:pending)out.writeUTF(name);}
                ByteBuffer buffer=ByteBuffer.wrap(bytes.toByteArray());while(buffer.hasRemaining())channel.write(buffer);channel.force(true);
            }
            Files.move(temporary,journal,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            ReceiptStore.forceDirectory(journal.getParent());
        }finally{Files.deleteIfExists(temporary);}
    }
    private static String normalize(String name){return Path.of(name).toAbsolutePath().normalize().toString();}
}
