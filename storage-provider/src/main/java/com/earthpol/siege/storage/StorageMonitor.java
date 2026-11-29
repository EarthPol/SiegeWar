package com.earthpol.siege.storage;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Lives in the startup agent's bootstrap bridge; every backend adapter uses this same fence. */
public final class StorageMonitor {
    private StorageMonitor() {}
    public static volatile String PIN = "paper-1.21.8-55:8d2d772fbf77210ede1ea670c262aa7c8f8ef7f31d8e86e14a37c20b4d36fd20";
    public static volatile String PROFILE = "paper-1.21.8-55";
    public static final Set<String> transformed = ConcurrentHashMap.newKeySet();
    private static final ReentrantReadWriteLock fence = new ReentrantReadWriteLock(true);
    private static final Map<String,ReentrantReadWriteLock> regionFences = new ConcurrentHashMap<>();
    private static final ThreadLocal<Deque<String>> regionWrites = ThreadLocal.withInitial(ArrayDeque::new);
    private static final AtomicReference<String> failure = new AtomicReference<>();
    private static final AtomicLong sequence = new AtomicLong(), writers = new AtomicLong();
    private static final Map<String,Long> publications = new ConcurrentHashMap<>();
    private static final Set<String> closedRegionFolders=ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Map<Path,String>> replacements = ThreadLocal.withInitial(HashMap::new);
    private static final ThreadLocal<Integer> saving = ThreadLocal.withInitial(() -> 0);
    public static volatile boolean installed;
    public static volatile Path receiptDirectory;
    public static volatile String coldReceipt;
    private static volatile Set<String> coldPresentPaths=Set.of();
    private static volatile String coldBoundary;
    private static volatile ScopedStorageLedger scoped;
    private static Map<String,String> trustedScopedSnapshot;
    public static final String BOOT = UUID.randomUUID().toString();
    public static volatile java.util.List<String> shutdownRoots=java.util.List.of();
    public static volatile java.util.function.Consumer<String> shutdownConsumer;
    /** Canvas calls only after final region I/O flush and executor shutdown, before onServerExit. */
    public static void finalShutdown() {
        var consumer=shutdownConsumer;if(consumer==null)return;shutdownConsumer=null;
        try {
            seal();try {
                ReceiptStore store=new ReceiptStore(receiptDirectory);var roots=java.util.List.copyOf(shutdownRoots);
                // A boot without a cold witness may inherit hashes it never verified. Final native shutdown
                // refreshes every explicit watched name, including absence witnesses, without discovering files.
                Map<String,String> files=scoped==null?ReceiptStore.snapshot(roots,true)
                        :PROFILE.equals("canvas-26.2-941")?ReceiptStore.snapshotFiles(requiredScoped().paths(),true):scopedSnapshot(true);
                if(scoped!=null&&PROFILE.equals("canvas-26.2-941"))files=SidecarManifest.compact(files);
                var value=new ReceiptStore.Receipt(BOOT,"CLEAN_SHUTDOWN","","","","",generation(),PIN,
                        System.currentTimeMillis(),roots,files);
                String receipt=store.commit(scoped==null?value:ReceiptStore.scoped(value));
                if(scoped!=null)acknowledgeScoped(receipt,value.files());
                healthy();consumer.accept(receipt);
            }finally{release();}
        }catch(Throwable error){caught(error,"final Canvas shutdown checkpoint");}
    }

    public static void enter(String operation) {
        fence.readLock().lock(); writers.incrementAndGet(); saving.set(saving.get()+1);
    }
    public static void exit(String operation) {
        sequence.incrementAndGet(); saving.set(saving.get()-1); writers.decrementAndGet(); fence.readLock().unlock();
    }
    public static void caught(Throwable error, String operation) {
        if(failure.compareAndSet(null, operation + ": " + error.getClass().getName())&&receiptDirectory!=null) {
            try {ReceiptStore.markFault(receiptDirectory,BOOT,operation,error.getClass().getName());}
            catch(IOException ignored){/* No further receipt can be issued by this process. */}
        }
    }
    public static void thrown(Throwable error, String operation) { caught(error,operation); exit(operation); }
    public static void problem() {
        if(saving.get()>0)caught(new IOException("Incomplete serialized value"),"NBT serialization");
    }
    public static void beforeReplace(Path destination,Path replacement) {
        try { replacements.get().put(destination.toAbsolutePath().normalize(),ReceiptStore.hash(replacement)); }
        catch(Exception error) { caught(error,"replacement preparation"); }
    }
    public static void initializeScoped(Map<String,String> acknowledged)throws IOException {
        scoped=new ScopedStorageLedger(receiptDirectory,acknowledged);
    }
    public static boolean scopedStartupCovered(Collection<String> paths)throws IOException {
        var ledger=requiredScoped();var pending=ledger.pending();
        return paths.containsAll(pending)||SidecarManifest.coversPending(ledger.baseFiles(),pending);
    }
    public static Set<String> pendingPaths()throws IOException {healthy();return requiredScoped().pending();}
    public static Set<String> scopedPaths()throws IOException {healthy();return requiredScoped().paths();}
    public static Map<String,String> baseFiles()throws IOException {healthy();return requiredScoped().baseFiles();}
    /** Reuses acknowledged hashes only when no instrumented writer has touched their exact path. */
    public static Map<String,String> scopedSnapshot(boolean force)throws IOException {
        requireSealed();Map<String,String> files=new TreeMap<>(requiredScoped().baseFiles());
        files.putAll(ReceiptStore.snapshotFiles(requiredScoped().pending(),force));
        trustedScopedSnapshot=Map.copyOf(files);return trustedScopedSnapshot;
    }
    public static void acknowledgeScoped(String receipt,Map<String,String> files)throws IOException {
        requireSealed();ReceiptStore store=new ReceiptStore(receiptDirectory);
        Optional<ReceiptStore.Receipt> own=store.takeCommitted(receipt);
        ReceiptStore.Receipt value=own.isPresent()?own.get():store.read(receipt);
        if(value.schema()!=2||!value.files().equals(files)||!value.pin().equals(PIN))throw new IOException("Scoped acknowledgment differs from its manifest");
        try{
            if(own.isPresent()&&files==trustedScopedSnapshot)requiredScoped().acknowledgedTrusted(files);
            else requiredScoped().acknowledged(files);
            trustedScopedSnapshot=null;
        }catch(IOException error){caught(error,"scoped acknowledgment journal");throw error;}
    }
    public static void acknowledgePlayer(String receipt,Map<String,String> files,Collection<String> paths)throws IOException {
        requireSealed();ReceiptStore store=new ReceiptStore(receiptDirectory);
        var own=store.takeCommitted(receipt);ReceiptStore.Receipt value=own.isPresent()?own.get():store.read(receipt);
        if(value.schema()!=2||!value.files().equals(files)||!value.pin().equals(PIN)||!value.boot().equals(BOOT)
                ||!Set.of("SOURCE_BEFORE","SOURCE_DRAINED","DESTINATION_STAGED","DESTINATION_ACTIVATED").contains(value.boundary()))
            throw new IOException("Player acknowledgment differs from its current-boot manifest");
        UUID player;try{player=UUID.fromString(value.player());}catch(IllegalArgumentException error){throw new IOException("Player checkpoint has no exact identity",error);}
        Set<String> selected=Set.copyOf(paths);
        if(selected.size()!=2)throw new IOException("Player checkpoint must name its exact primary and backup files");
        Path primary=null;for(String path:selected)if(Path.of(path).getFileName().toString().equals(player+".dat"))primary=Path.of(path);
        if(primary==null||!primary.isAbsolute()||!primary.normalize().equals(primary)
                ||!selected.equals(Set.of(primary.toString(),primary.resolveSibling(player+".dat_old").toString())))
            throw new IOException("Player checkpoint files differ from its identity");
        String data=files.get(primary.toString()),backup=files.get(primary.resolveSibling(player+".dat_old").toString());
        if(data==null||!data.matches("[0-9a-f]{64}")||backup==null||!ReceiptStore.ABSENT.equals(backup)&&!backup.matches("[0-9a-f]{64}"))
            throw new IOException("Player checkpoint lacks its positive native data file");
        try{requiredScoped().acknowledgedPartial(files,selected);trustedScopedSnapshot=null;}
        catch(IOException error){caught(error,"partial player acknowledgment journal");throw error;}
    }
    public static void retireScoped(String root)throws IOException {
        requireSealed();try{requiredScoped().retire(root);}catch(IOException error){caught(error,"scoped retirement journal");throw error;}
    }
    /** Called at exact pinned RegionFileStorage entry, before either queued serialization or publication. */
    public static void beforeRegionWrite(Path folder,int x,int z) {
        if(scoped==null)return;
        closedRegionFolders.remove(folder.toAbsolutePath().normalize().toString());
        String stem="r."+(x>>5)+"."+(z>>5);
        touchPaths(List.of(folder.resolve(stem+".mca").toString(),folder.resolve("c."+x+"."+z+".mcc").toString(),
                folder.resolve(stem+".oversized.nbt").toString(),folder.resolve(stem+"_oversized_"+x+"_"+z+".nbt").toString()));
    }
    /** Acquired before the global read fence: a selected export cannot hold up unrelated writers. */
    public static void beginRegionWrite(Path folder,int x,int z) {
        String file=folder.toAbsolutePath().normalize().resolve("r."+(x>>5)+"."+(z>>5)+".mca").toString();
        beginRegionFile(file);
    }
    public static void beginRegionFileWrite(Path path) {beginRegionFile(path.toAbsolutePath().normalize().toString());}
    private static void beginRegionFile(String file) {
        regionFences.computeIfAbsent(file,ignored->new ReentrantReadWriteLock(true)).readLock().lock();
        regionWrites.get().push(file);
    }
    public static void beforeRegionFileWrite(Path path) {
        if(scoped==null)return;
        Path file=path.toAbsolutePath().normalize();closedRegionFolders.remove(file.getParent().toString());
        touchPaths(List.of(file.toString(),file.resolveSibling(file.getFileName().toString().replace(".mca",".oversized.nbt")).toString()));
    }
    public static void endRegionWrite() {
        Deque<String> stack=regionWrites.get();
        if(stack.isEmpty())throw new IllegalStateException("Native region write fence is unbalanced");
        regionFences.get(stack.pop()).readLock().unlock();
        if(stack.isEmpty())regionWrites.remove();
    }
    /** Exact MCA names only. The calling I/O thread must release the same sorted selection. */
    public static void lockRegionFiles(Collection<String> names)throws IOException {
        healthy();List<String> files=selectedRegionFiles(names);int acquired=0;boolean locked=false;
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        try {
            while(!locked) {
                // Cache eviction may close another file while a writer holds its first file.
                // Never wait with a partial export selection: release and retry the whole set.
                for(String file:files) {
                    if(!regionFences.computeIfAbsent(file,ignored->new ReentrantReadWriteLock(true)).writeLock().tryLock())break;
                    acquired++;
                }
                if(acquired==files.size()){healthy();locked=true;break;}
                for(int i=acquired-1;i>=0;i--)regionFences.get(files.get(i)).writeLock().unlock();acquired=0;
                if(System.nanoTime()>deadline)throw new IOException("Selected native region writer did not drain");
                Thread.sleep(1);
            }
        }catch(InterruptedException error) {
            Thread.currentThread().interrupt();throw new IOException("Selected native region export was interrupted",error);
        }finally {
            if(!locked)for(int i=acquired-1;i>=0;i--)regionFences.get(files.get(i)).writeLock().unlock();
        }
    }
    public static void unlockRegionFiles(Collection<String> names)throws IOException {
        List<String> files=selectedRegionFiles(names);
        for(String file:files)if(!regionFences.containsKey(file)||!regionFences.get(file).isWriteLockedByCurrentThread())
            throw new IOException("Selected native region export fence has a different owner");
        for(int i=files.size()-1;i>=0;i--)regionFences.get(files.get(i)).writeLock().unlock();
    }
    private static List<String> selectedRegionFiles(Collection<String> names)throws IOException {
        if(names==null||names.isEmpty()||names.size()>8192)throw new IOException("Invalid native region export selection");
        Set<String> files=new TreeSet<>();
        for(String name:names) {
            Path path=Path.of(name).toAbsolutePath().normalize();Path parent=path.getParent();
            if(!path.toString().equals(name)||parent==null||!Set.of("region","poi").contains(parent.getFileName().toString())
                    ||!path.getFileName().toString().matches("r\\.-?\\d+\\.-?\\d+\\.mca"))
                throw new IOException("Native region export requires exact terrain/POI MCA names");
            files.add(name);
        }
        return List.copyOf(files);
    }
    public static void beforeRegionClose(Path folder) {closedRegionFolders.remove(folder.toAbsolutePath().normalize().toString());}
    /** Only the pinned close method's normal return establishes this same-boot native close witness. */
    public static void afterRegionClose(Path folder)throws IOException {healthy();closedRegionFolders.add(folder.toAbsolutePath().normalize().toString());}
    public static boolean regionClosed(String folder)throws IOException {healthy();return closedRegionFolders.contains(Path.of(folder).toAbsolutePath().normalize().toString());}
    /** Includes the native backup destination, rather than inferring a version-specific filename. */
    public static void beforeScopedReplace(Path destination,Path backup) {
        if(scoped!=null)touchPaths(List.of(destination.toString(),backup.toString()));
    }
    public static void watchPaths(Collection<String> paths)throws IOException {
        fence.readLock().lock();try{healthy();requiredScoped().touch(paths);}catch(IOException error){caught(error,"scoped explicit file witness");throw error;}
        finally{fence.readLock().unlock();}
    }
    private static void touchPaths(Collection<String> paths) {
        try{requiredScoped().touch(paths);}catch(Throwable error){caught(error,"native scoped path witness");}
    }
    private static ScopedStorageLedger requiredScoped()throws IOException {
        ScopedStorageLedger value=scoped;if(value==null)throw new IOException("Scoped storage journal is unavailable");return value;
    }
    private static void requireSealed()throws IOException {
        healthy();if(!fence.isWriteLockedByCurrentThread())throw new IOException("Scoped storage changes require the native writer fence");
    }
    public static void afterReplace(Path destination) {
        Path key=destination.toAbsolutePath().normalize(); String expected=replacements.get().remove(key);
        try {
            if(expected==null || !expected.equals(ReceiptStore.hash(key))) throw new IOException("Published NBT does not match prepared NBT");
            publications.put(key.toString(),sequence.incrementAndGet());
        } catch(Exception error) { caught(error,"replacement publication"); }
    }
    public static void healthy() throws IOException {
        if(!installed)throw new IOException("Storage startup agent is missing");
        if(failure.get()!=null)throw new IOException("Storage evidence is uncertain: "+failure.get());
    }
    /** Called only by premain, after verification and before any server or plugin writer can start. */
    public static void establishColdReceipt(String receipt,ReceiptStore.Receipt value)throws IOException {
        if(installed||coldReceipt!=null||receipt==null||!value.pin().equals(PIN))throw new IOException("Cold storage witness can only be established during startup");
        if(scoped!=null&&PROFILE.equals("canvas-26.2-941"))requiredScoped().compactVerifiedBase();
        Set<String> present=new HashSet<>();value.files().forEach((path,hash)->{if(!ReceiptStore.ABSENT.equals(hash))present.add(path);});
        coldPresentPaths=Set.copyOf(present);coldBoundary=value.boundary();coldReceipt=receipt;
    }
    /** This is the original pre-writer witness, never a newer HEAD or an image read after gameplay resumed. */
    public static boolean coldContains(String absolutePath)throws IOException {
        healthy();
        if(coldReceipt==null||!"CLEAN_SHUTDOWN".equals(coldBoundary))throw new IOException("Recovery player has no verified clean shutdown witness");
        String normalized=Path.of(absolutePath).toAbsolutePath().normalize().toString();
        if(!normalized.equals(absolutePath))throw new IOException("Recovery player path is not absolute and canonical");
        return coldPresentPaths.contains(normalized);
    }
    public static long generation() throws IOException {healthy();return sequence.get();}
    public static boolean publishedSince(String file,long floor) {return publications.getOrDefault(Path.of(file).toAbsolutePath().normalize().toString(),-1L)>floor;}
    public static void seal() throws IOException {
        fence.writeLock().lock();
        try {healthy();if(writers.get()!=0)throw new IOException("Storage writers did not drain");}
        catch(IOException error){fence.writeLock().unlock();throw error;}
    }
    public static void release() {fence.writeLock().unlock();}
    public static String directory() {return receiptDirectory==null?null:receiptDirectory.toString();}
    public static String coldReceipt() throws IOException {healthy();return coldReceipt;}
    public static boolean instrumented(String name) {return transformed.contains(name);}
}
