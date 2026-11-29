package com.earthpol.siege.storage;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Content-addressed checkpoint manifests. No inventory material is logged or included in control messages. */
public final class ReceiptStore {
    // The bootstrap hook and plugin share this class. Only a completed durable commit enters this cache.
    private static final Map<Path,Map.Entry<String,Receipt>> committed = new java.util.concurrent.ConcurrentHashMap<>();
    public record Receipt(String boot,String boundary,String player,String transfer,String before,String after,long generation,
                          String pin,long createdAt,List<String> roots,Map<String,String> files,int schema) {
        public Receipt {roots=List.copyOf(roots);files=Map.copyOf(files);if(schema!=1&&schema!=2)throw new IllegalArgumentException("Unsupported checkpoint schema");}
        public Receipt(String boot,String boundary,String player,String transfer,String before,String after,long generation,
                       String pin,long createdAt,List<String> roots,Map<String,String> files) {
            this(boot,boundary,player,transfer,before,after,generation,pin,createdAt,roots,files,1);
        }
    }
    public static final String ABSENT="ABSENT";
    /** Canvas receipts contain an explicit, closed list of files; roots are descriptive and never traversed. */
    public static Receipt scoped(Receipt value) {
        return new Receipt(value.boot(),value.boundary(),value.player(),value.transfer(),value.before(),value.after(),value.generation(),
                value.pin(),value.createdAt(),value.roots(),value.files(),2);
    }
    private final Path directory;
    public ReceiptStore(Path directory)throws IOException {
        this.directory=directory.toAbsolutePath().normalize();
        if(Files.isSymbolicLink(this.directory))throw new IOException("Linked checkpoint directory");
        Files.createDirectories(this.directory);
    }
    public String commit(Receipt receipt)throws IOException {
        byte[] bytes=encode(receipt);String id=hash(bytes);Path target=directory.resolve(id+".checkpoint");
        if(!Files.exists(target))writeNew(target,bytes);
        else if(!hash(target).equals(id))throw new IOException("Conflicting checkpoint manifest");
        if(receipt.schema()==2)forceDirectory(directory);
        Path pending=directory.resolve("HEAD."+UUID.randomUUID()+".tmp");writeNew(pending,(id+"\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        try {Files.move(pending,directory.resolve("HEAD"),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
        finally {Files.deleteIfExists(pending);}
        // writeNew already forced the temporary inode; rename keeps it. The directory force publishes its name.
        if(receipt.schema()==2)forceDirectory(directory);
        String result="paper-checkpoint:"+id;committed.put(directory,Map.entry(result,receipt));return result;
    }
    public Optional<String> head()throws IOException {
        Optional<String> identity=headIdentity();if(identity.isPresent())read(identity.get());return identity;
    }
    private Optional<String> headIdentity()throws IOException {
        Path head=directory.resolve("HEAD");if(!Files.exists(head))return Optional.empty();
        String id=Files.readString(head).strip();if(!id.matches("[0-9a-f]{64}"))throw new IOException("Invalid checkpoint HEAD");
        return Optional.of("paper-checkpoint:"+id);
    }
    /** The immediate acknowledgment can use its own forced manifest, without re-reading it twice. */
    Optional<Receipt> takeCommitted(String receipt)throws IOException {
        if(!headIdentity().equals(Optional.of(receipt)))throw new IOException("Scoped acknowledgment does not match the durable HEAD");
        Map.Entry<String,Receipt> value=committed.get(directory);
        return value!=null&&value.getKey().equals(receipt)&&committed.remove(directory,value)?Optional.of(value.getValue()):Optional.empty();
    }
    public static void markFault(Path directory,String boot,String operation,String error)throws IOException {
        Path file=directory.resolve("FAULT");byte[] data=(boot+"\n"+operation+"\n"+error+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if(!Files.exists(file))writeNew(file,data);
        else force(file);
    }
    public void reconcileFault(Optional<String> verifiedHead)throws IOException {
        Path fault=directory.resolve("FAULT");if(!Files.exists(fault,LinkOption.NOFOLLOW_LINKS))return;
        if(Files.isSymbolicLink(fault)||!Files.isRegularFile(fault,LinkOption.NOFOLLOW_LINKS)||verifiedHead.isEmpty()||!verify(verifiedHead.get()))
            throw new IOException("Previous storage fault requires exact checkpoint evidence before backend startup");
        Files.delete(fault);
    }
    public Receipt read(String receipt)throws IOException {
        if(receipt==null || !receipt.matches("paper-checkpoint:[0-9a-f]{64}"))throw new IOException("Invalid checkpoint receipt");
        String id=receipt.substring("paper-checkpoint:".length());Path file=directory.resolve(id+".checkpoint");
        if(!hash(file).equals(id))throw new IOException("Checkpoint checksum mismatch");
        try(DataInputStream in=new DataInputStream(Files.newInputStream(file))) {
            int schema=in.readInt();if(schema!=1&&schema!=2)throw new IOException("Unsupported checkpoint schema");
            String boot=in.readUTF(),boundary=in.readUTF(),player=in.readUTF(),transfer=in.readUTF(),before=in.readUTF(),after=in.readUTF();
            long generation=in.readLong();String pin=in.readUTF();long at=in.readLong();
            int rootCount=bounded(in.readInt(),10_000);List<String> roots=new ArrayList<>();for(int i=0;i<rootCount;i++)roots.add(in.readUTF());
            int count=bounded(in.readInt(),2_000_000);Map<String,String> files=new TreeMap<>();for(int i=0;i<count;i++)if(files.put(in.readUTF(),in.readUTF())!=null)throw new IOException("Duplicate checkpoint path");
            if(in.read()!=-1)throw new IOException("Trailing checkpoint bytes");
            return new Receipt(boot,boundary,player,transfer,before,after,generation,pin,at,roots,files,schema);
        }
    }
    public boolean verify(String receipt)throws IOException {
        Receipt value=read(receipt);
        if(!value.pin().equals(StorageMonitor.PIN))return false;
        if(value.schema()==2)return snapshotFiles(value.files().keySet(),false).equals(value.files());
        // Legacy Canvas receipts cannot authorize the bounded implementation, and must never trigger a world scan.
        if(value.pin().startsWith("canvas-"))return false;
        return snapshot(value.roots(),false).equals(value.files());
    }
    /** Reads exactly the named files, including absence witnesses for deletion and later creation. */
    public static Map<String,String> snapshotFiles(Collection<String> paths,boolean force)throws IOException {
        Map<String,String> files=new TreeMap<>();
        for(String name:paths) {
            Path path=Path.of(name).toAbsolutePath().normalize();
            for(Path parent=path;parent!=null;parent=parent.getParent())if(Files.isSymbolicLink(parent))throw new IOException("Linked checkpoint path");
            if(Files.notExists(path,LinkOption.NOFOLLOW_LINKS)){files.put(path.toString(),ABSENT);continue;}
            if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))throw new IOException("Scoped checkpoint file is inaccessible or not regular");
            if(force)force(path);files.put(path.toString(),hash(path));
        }
        return files;
    }
    public static Map<String,String> snapshot(List<String> roots,boolean force)throws IOException {
        Map<String,String> files=new TreeMap<>();
        for(String rootString:roots) {
            if(rootString.startsWith("metadata-file:")) {
                Path file=Path.of(rootString.substring("metadata-file:".length())).toAbsolutePath().normalize();
                String name=file.getFileName().toString();
                if(!name.equals("level.dat") && !name.equals("level.dat_old"))throw new IOException("Unsupported explicit global metadata file");
                if(name.equals("level.dat") && !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Global level metadata is missing");
                if(Files.exists(file,LinkOption.NOFOLLOW_LINKS)){if(force)force(file);files.put(file.toString(),hash(file));}
                continue;
            }
            Path root=Path.of(rootString).toAbsolutePath().normalize();
            if(!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(root))throw new IOException("World storage root is missing or linked");
            try(var walk=Files.walk(root)) {
                for(Path path:walk.toList()) {
                    if(Files.isSymbolicLink(path))throw new IOException("Linked world storage is unsupported");
                    if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))continue;
                    String name=path.getFileName().toString();
                    boolean regionStorage=false;
                    for(Path segment:root.relativize(path)) {
                        String part=segment.toString();
                        if(part.equals("region")||part.equals("entities")||part.equals("poi")){regionStorage=true;break;}
                    }
                    // Paper also supports legacy oversized chunk payloads and their metadata beside region files.
                    if(!regionStorage&&!name.endsWith(".dat")&&!name.endsWith(".dat_old"))continue;
                    if(force)force(path);files.put(path.toAbsolutePath().normalize().toString(),hash(path));
                }
            }
        }
        return files;
    }
    private static byte[] encode(Receipt r)throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(bytes)) {
            out.writeInt(r.schema());for(String s:List.of(r.boot(),r.boundary(),r.player(),r.transfer(),r.before(),r.after()))out.writeUTF(s);
            out.writeLong(r.generation());out.writeUTF(r.pin());out.writeLong(r.createdAt());
            out.writeInt(r.roots().size());for(String root:r.roots())out.writeUTF(root);
            out.writeInt(r.files().size());for(var entry:new TreeMap<>(r.files()).entrySet()){out.writeUTF(entry.getKey());out.writeUTF(entry.getValue());}
        }return bytes.toByteArray();
    }
    public static String hash(byte[] bytes){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}catch(NoSuchAlgorithmException e){throw new AssertionError(e);}}
    public static String hash(Path path)throws IOException {
        if(!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(path))throw new IOException("Checkpoint storage file missing or linked");
        try(InputStream in=Files.newInputStream(path)){MessageDigest digest=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[64*1024];for(int n;(n=in.read(buffer))!=-1;)digest.update(buffer,0,n);return HexFormat.of().formatHex(digest.digest());}
        catch(NoSuchAlgorithmException e){throw new AssertionError(e);}
    }
    private static void writeNew(Path path,byte[] bytes)throws IOException {
        try(FileChannel channel=FileChannel.open(path,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){java.nio.ByteBuffer buffer=java.nio.ByteBuffer.wrap(bytes);while(buffer.hasRemaining())channel.write(buffer);channel.force(true);}
    }
    private static void force(Path path)throws IOException {try(FileChannel channel=FileChannel.open(path,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}}
    static void forceDirectory(Path path)throws IOException {
        try(FileChannel channel=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){channel.force(true);}
        catch(AccessDeniedException error){if(!System.getProperty("os.name","").startsWith("Windows"))throw error;}
    }
    private static int bounded(int value,int max)throws IOException {if(value<0||value>max)throw new IOException("Checkpoint count exceeds limit");return value;}
}
