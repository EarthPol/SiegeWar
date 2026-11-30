package com.earthpol.siege.storage;

import com.earthpol.siege.transfer.paper.BackendScheduler;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import java.io.IOException;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.regex.*;

/** Owner-region saves for the pinned Canvas implementations. */
public final class CanvasWorldBarrier {
    private CanvasWorldBarrier() { }
    public record Saved(World world,Object handle,long region,long[] chunks,Set<UUID> players) { }
    record Unloaded(UUID world,Path root,Object handle) { }
    private static final Map<UUID,Unloaded> UNLOADED=new ConcurrentHashMap<>();
    record RegionFile(Path world,String storage,int x,int z) { }
    private static final Pattern REGION=Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.(?:mca|oversized\\.nbt)");

    /** Invoke only inside the pinned native unload SUCCESS callback, after registry removal and I/O shutdown. */
    public static void recordUnloaded(World world)throws IOException {
        try {
            UUID id=world.getUID();Object handle=call(world,"getHandle");
            if(Bukkit.getWorld(id)!=null||Bukkit.getWorld(world.getName())!=null)throw new IOException("Native unload success still has a registered world");
            Path root=world.getWorldFolder().toPath().toAbsolutePath().normalize();
            // Canvas 1048 finishes empty-world I/O on the shutdown thread before scheduling its callback.
            if("26.2".equals(Bukkit.getMinecraftVersion()))finishEmptyUnload(handle,root);
            verifyClosed(handle,root);
            UNLOADED.put(id,new Unloaded(id,root,handle));
        }catch(ReflectiveOperationException error){throw new IOException("Native unload completion could not be certified",unwrap(error));}
    }
    static boolean matches(Unloaded proof,UUID world,Path root,Object handle) {
        return proof!=null&&proof.world().equals(world)&&proof.root().equals(root.toAbsolutePath().normalize())&&proof.handle()==handle;
    }
    static void requireUnloaded(UUID world,Path root,Object handle)throws IOException {
        if(!matches(UNLOADED.get(world),world,root,handle))throw new IOException("Instance retirement lacks its exact successful native unload certificate");
        if(Bukkit.getWorld(world)!=null)throw new IOException("Certified disposable world was registered again");
        try{verifyClosed(handle,root.toAbsolutePath().normalize());}
        catch(ReflectiveOperationException error){throw new IOException("Native storage close witness could not be revalidated",unwrap(error));}
    }
    static void releaseUnloaded(UUID world,Path root,Object handle) {
        Unloaded proof=UNLOADED.get(world);if(matches(proof,world,root,handle))UNLOADED.remove(world,proof);
    }
    static void invalidateUnloaded(UUID world){UNLOADED.remove(world);}
    static Set<String> outsideRetired(Collection<String> paths,Path retired) {
        Set<String> active=new HashSet<>();Path root=retired.toAbsolutePath().normalize();
        for(String path:paths)if(!Path.of(path).toAbsolutePath().normalize().startsWith(root))active.add(path);
        return Set.copyOf(active);
    }
    private static void verifyClosed(Object handle,Path root)throws ReflectiveOperationException,IOException {
        Object scheduler=call(handle,"moonrise$getChunkTaskScheduler");
        if(!(boolean)call(scheduler,"hasShutdown"))throw new IOException("Native unload success did not stop its chunk scheduler");
        verifyStorage(handle,root,true);
    }
    /** Canvas 941 skips its final region close when the successful unload had no remaining regions. */
    private static void finishEmptyUnload(Object handle,Path root)throws ReflectiveOperationException,IOException {
        Object scheduler=call(handle,"moonrise$getChunkTaskScheduler");if((boolean)call(scheduler,"hasShutdown"))return;
        Class<?> shutdown=Class.forName("io.canvasmc.canvas.threadedregions.WorldShutdownThread",true,handle.getClass().getClassLoader());
        Thread owner=Thread.currentThread();boolean sameOwner=false;
        if(owner.getClass()==shutdown){Field level=shutdown.getDeclaredField("level");level.setAccessible(true);sameOwner=level.get(owner)==handle;}
        Object regionizer=handle.getClass().getField("regioniser").get(handle);AtomicInteger regions=new AtomicInteger();
        regionizer.getClass().getMethod("computeForAllRegions",Consumer.class).invoke(regionizer,(Consumer<Object>)region->regions.incrementAndGet());
        Object manager=scheduler.getClass().getField("chunkHolderManager").get(scheduler);
        requireEmptyClose(sameOwner,regions.get(),(int)call(manager,"size"));
        verifyStorage(handle,root,false); // Same-boot healthy observer, exact folders, and no pending native I/O.
        // Generation was halted by this same native shutdown owner. Finish its omitted last-region I/O close only.
        closeEmptyStorage(manager);
        Bukkit.getLogger().info("[siege-storage] completed-empty-native-unload-close world="+root.getFileName());
    }
    static void requireEmptyClose(boolean sameOwner,int regions,int chunks)throws IOException {
        if(!sameOwner||regions!=0||chunks!=0)throw new IOException("Native unload final close requires its exact shutdown owner and no remaining regions or chunks");
    }
    static void closeEmptyStorage(Object manager)throws ReflectiveOperationException {
        manager.getClass().getMethod("close",boolean.class,boolean.class,boolean.class,boolean.class,boolean.class)
                .invoke(manager,false,true,false,true,false);
    }
    private static void verifyStorage(Object handle,Path root,boolean requireClose)throws ReflectiveOperationException,IOException {
        ClassLoader loader=handle.getClass().getClassLoader();
        Class<?> io=Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO",true,loader);
        Class<?> type=Class.forName(io.getName()+"$RegionFileType",true,loader),controller=Class.forName(io.getName()+"$RegionDataController",true,loader);
        Field folder=Class.forName("net.minecraft.world.level.chunk.storage.RegionFileStorage",true,loader).getDeclaredField("folder");folder.setAccessible(true);
        Class<?> monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,ClassLoader.getSystemClassLoader());
        monitor.getMethod("healthy").invoke(null);
        for(Object kind:type.getEnumConstants()) {
            Object selected=io.getMethod("getControllerFor",handle.getClass(),type).invoke(null,handle,kind);
            if((boolean)controller.getMethod("hasTasks").invoke(selected))throw new IOException("Native unload success still has pending region I/O");
            Path actual=((Path)folder.get(controller.getMethod("getCache").invoke(selected))).toAbsolutePath().normalize();
            if(!root.resolve(storage(kind)).equals(actual)||requireClose&&!(boolean)monitor.getMethod("regionClosed",String.class).invoke(null,actual.toString()))
                throw new IOException("Native unload lacks a positive close witness for each exact region storage folder");
        }
    }

    /** Used only to persist a newly provisioned, explicitly selected disposable instance. */
    public static CompletionStage<Void> saveRegions(Plugin plugin,World world) {
        try {
            Object handle=call(world,"getHandle"),regionizer=handle.getClass().getField("regioniser").get(handle);
            List<Location> locations=new ArrayList<>();
            Consumer<Object> collect=region->{try{
                long[] chunks=(long[])call(region,"getOwnedPackedChunkPositions");
                if(chunks.length>0)locations.add(location(world,chunks[0]));}
                catch(ReflectiveOperationException error){throw new IllegalStateException(error);}};
            regionizer.getClass().getMethod("computeForAllRegions",Consumer.class).invoke(regionizer,collect);
            return saveAt(plugin,locations).thenAcceptAsync(saved->{try{flush(saved,Map.of(),List.of());}catch(IOException error){throw new CompletionException(error);}});
        }catch(ReflectiveOperationException|RuntimeException error){return CompletableFuture.failedFuture(error);}
    }

    /** Select regions by concrete affected locations; resolve merges/splits on the owning scheduler. */
    public static CompletionStage<List<Saved>> saveAt(Plugin plugin,Collection<Location> locations) {
        return saveAt(plugin,locations,ConcurrentHashMap.newKeySet());
    }
    /** A publication already completed on its entity owner need not be serialized again by its region. */
    public static CompletionStage<List<Saved>> saveAt(Plugin plugin,Collection<Location> locations,Set<UUID> savedPlayers) {
        return saveAt(plugin,locations,savedPlayers,true);
    }
    public static CompletionStage<List<Saved>> saveAt(Plugin plugin,Collection<Location> locations,Set<UUID> savedPlayers,Executor storage) {
        return prepareSavePaths(plugin,locations,storage).thenCompose(prepared->savePreparedAt(plugin,locations,savedPlayers,true,prepared));
    }
    /** Terrain declarations do not serialize player inventories or change the custody checkpoint. */
    public static CompletionStage<List<Saved>> saveTerrainAt(Plugin plugin,Collection<Location> locations) {
        return saveAt(plugin,locations,ConcurrentHashMap.newKeySet(),false);
    }
    private static CompletionStage<List<Saved>> saveAt(Plugin plugin,Collection<Location> locations,Set<UUID> savedPlayers,boolean includePlayers) {
        return prepareSavePaths(plugin,locations,ForkJoinPool.commonPool()).thenCompose(prepared->savePreparedAt(plugin,locations,savedPlayers,includePlayers,prepared));
    }
    private record Anchor(UUID world,int x,int z) {
        static Anchor of(Location point){return new Anchor(point.getWorld().getUID(),point.getBlockX()>>4,point.getBlockZ()>>4);}
    }
    record Prepared(Object region,Path root,long[] chunks) { }
    @FunctionalInterface interface PreparationRead {Prepared read()throws ReflectiveOperationException;}
    static Prepared prepareRegion(Map<String,Prepared> regions,String key,Object region,PreparationRead read)throws ReflectiveOperationException {
        Prepared existing=regions.get(key);if(existing!=null&&existing.region()==region)return existing;
        Prepared prepared=read.read();regions.put(key,prepared);return prepared;
    }
    /** Read only already-owned holders, then force their exact native write-ahead names off every ticking owner. */
    private static CompletionStage<Map<Anchor,Prepared>> prepareSavePaths(Plugin plugin,Collection<Location> locations,Executor storage) {
        Map<Anchor,Prepared> prepared=new ConcurrentHashMap<>();Map<String,Prepared> regions=new ConcurrentHashMap<>();List<CompletableFuture<Void>> tasks=new ArrayList<>();
        for(Location point:locations) {
            Location anchor=point.clone();var done=new CompletableFuture<Void>();tasks.add(done);
            try {
                World world=Objects.requireNonNull(anchor.getWorld());Object handle=call(world,"getHandle");
                Object regionizer=handle.getClass().getField("regioniser").get(handle);
                if(regionizer.getClass().getMethod("getRegionAtSynchronised",int.class,int.class)
                        .invoke(regionizer,anchor.getBlockX()>>4,anchor.getBlockZ()>>4)==null) {
                    prepared.put(Anchor.of(anchor),new Prepared(null,world.getWorldFolder().toPath().toAbsolutePath().normalize(),new long[0]));done.complete(null);continue;
                }
            }catch(Throwable error){done.completeExceptionally(unwrap(error));continue;}
            try{BackendScheduler.region(plugin,anchor,()->{try {
                if(!BackendScheduler.owns(anchor))throw new IOException("Canvas checkpoint does not own its preparation region");
                World world=Objects.requireNonNull(anchor.getWorld());Object handle=call(world,"getHandle");
                Object regionizer=handle.getClass().getField("regioniser").get(handle);
                Object region=regionizer.getClass().getMethod("getRegionAtSynchronised",int.class,int.class)
                        .invoke(regionizer,anchor.getBlockX()>>4,anchor.getBlockZ()>>4);
                Prepared selected;
                if(region==null)selected=new Prepared(null,world.getWorldFolder().toPath().toAbsolutePath().normalize(),new long[0]);
                else selected=prepareRegion(regions,world.getUID()+":"+call(region,"getId"),region,()-> {
                    List<Long> chunks=new ArrayList<>();
                    Object scheduler=call(handle,"moonrise$getChunkTaskScheduler"),manager=scheduler.getClass().getField("chunkHolderManager").get(scheduler);
                    Method holder=manager.getClass().getMethod("getChunkHolder",int.class,int.class);
                    for(long chunk:(long[])call(region,"getOwnedPackedChunkPositions"))
                        if(holder.invoke(manager,(int)chunk,(int)(chunk>>>32))!=null)chunks.add(chunk);
                    return new Prepared(region,world.getWorldFolder().toPath().toAbsolutePath().normalize(),chunks.stream().mapToLong(Long::longValue).toArray());
                });
                prepared.put(Anchor.of(anchor),selected);
                done.complete(null);
            }catch(Throwable error){done.completeExceptionally(unwrap(error));}});}catch(Throwable error){done.completeExceptionally(error);}
        }
        return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).orTimeout(60,TimeUnit.SECONDS).thenApplyAsync(ignored->{try {
            Set<String> names=new HashSet<>();for(Prepared region:new HashSet<>(prepared.values()))names.addAll(savePaths(region.root(),region.chunks()));
            Class<?> monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,ClassLoader.getSystemClassLoader());
            monitor.getMethod("watchPaths",Collection.class).invoke(null,names);
            return Map.copyOf(prepared);
        }catch(ReflectiveOperationException error){throw new CompletionException(unwrap(error));}},storage);
    }
    /** Exact names touched by StorageMonitor.beforeRegionWrite, including absent native sidecar tombstones. */
    static Set<String> savePaths(Path world,long[] chunks) {
        Set<String> paths=new HashSet<>();Path root=world.toAbsolutePath().normalize();
        for(String storage:List.of("region","entities","poi"))for(long chunk:chunks) {
            int x=(int)chunk,z=(int)(chunk>>>32);String stem="r."+(x>>5)+"."+(z>>5);Path folder=root.resolve(storage);
            paths.add(folder.resolve(stem+".mca").toString());paths.add(folder.resolve("c."+x+"."+z+".mcc").toString());
            paths.add(folder.resolve(stem+".oversized.nbt").toString());paths.add(folder.resolve(stem+"_oversized_"+x+"_"+z+".nbt").toString());
        }
        return Set.copyOf(paths);
    }
    static void requirePreparedRegion(Object prepared,Object current)throws IOException {
        if(prepared!=current)throw new com.earthpol.siege.transfer.paper.DurabilityAdapter.CheckpointBusy("Canvas affected region changed after write-ahead preparation");
    }
    private static CompletionStage<List<Saved>> savePreparedAt(Plugin plugin,Collection<Location> locations,Set<UUID> savedPlayers,boolean includePlayers,Map<Anchor,Prepared> prepared) {
        Map<String,Saved> saved=new ConcurrentHashMap<>();List<CompletableFuture<Void>> tasks=new ArrayList<>();
        for(Location point:locations) {
            var done=new CompletableFuture<Void>();tasks.add(done);Location anchor=point.clone();
            try {
                World world=Objects.requireNonNull(anchor.getWorld());Object handle=call(world,"getHandle");
                Object regionizer=handle.getClass().getField("regioniser").get(handle);
                if(regionizer.getClass().getMethod("getRegionAtSynchronised",int.class,int.class)
                        .invoke(regionizer,anchor.getBlockX()>>4,anchor.getBlockZ()>>4)==null) {
                    saved.put(world.getUID()+":unloaded:"+anchor.getBlockX()+":"+anchor.getBlockZ(),
                            new Saved(world,handle,-1,new long[]{packed(anchor.getBlockX()>>4,anchor.getBlockZ()>>4)},Set.of()));done.complete(null);continue;
                }
            }catch(Throwable error){done.completeExceptionally(unwrap(error));continue;}
            try{BackendScheduler.region(plugin,anchor,()->{
                try {
                    if(!BackendScheduler.owns(anchor))throw new IOException("Canvas checkpoint does not own its affected region");
                    World world=Objects.requireNonNull(anchor.getWorld());Object handle=call(world,"getHandle");
                    Object regionizer=handle.getClass().getField("regioniser").get(handle);
                    Object region=regionizer.getClass().getMethod("getRegionAtSynchronised",int.class,int.class)
                            .invoke(regionizer,anchor.getBlockX()>>4,anchor.getBlockZ()>>4);
                    Prepared preparation=prepared.get(Anchor.of(anchor));
                    if(preparation==null)throw new IOException("Canvas affected region lacks write-ahead preparation");
                    requirePreparedRegion(preparation.region(),region);
                    // An already-unloaded anchor has no ticking state; its exact queued native writes still drain.
                    if(region==null){saved.put(world.getUID()+":unloaded:"+anchor.getBlockX()+":"+anchor.getBlockZ(),
                            new Saved(world,handle,-1,new long[]{packed(anchor.getBlockX()>>4,anchor.getBlockZ()>>4)},Set.of()));done.complete(null);return;}
                    long id=(long)call(region,"getId");String key=world.getUID()+":"+id;
                    if(saved.containsKey(key)){done.complete(null);return;}
                    String state=call(region,"getState").toString();
                    if(!state.equals("READY")&&!state.equals("TICKING"))throw new IOException("Canvas affected region is unstable");
                    long[] chunks=(long[])call(region,"getOwnedPackedChunkPositions");
                    Object scheduler=call(handle,"moonrise$getChunkTaskScheduler"),manager=scheduler.getClass().getField("chunkHolderManager").get(scheduler);
                    // Both flush flags are false: native true invokes world-wide I/O/cache flushing.
                    manager.getClass().getMethod("saveAllChunksRegionised",boolean.class,boolean.class,boolean.class,boolean.class,
                            boolean.class,boolean.class,boolean.class).invoke(manager,false,false,false,false,false,false,false);
                    Class<?> ticks=Class.forName("io.papermc.paper.threadedregions.TickRegionScheduler",true,handle.getClass().getClassLoader());
                    Object local=ticks.getMethod("getCurrentRegionizedWorldData").invoke(null);Set<UUID> players=new HashSet<>();
                    if(includePlayers)for(Object nativePlayer:(List<?>)call(local,"getLocalPlayers")) {
                        Player player=(Player)call(nativePlayer,"getBukkitEntity");
                        BackendScheduler.requirePlayer(player);UUID playerId=player.getUniqueId();
                        if(savedPlayers.add(playerId))player.saveData();players.add(playerId);
                    }
                    if(regionizer.getClass().getMethod("getRegionAtSynchronised",int.class,int.class)
                            .invoke(regionizer,anchor.getBlockX()>>4,anchor.getBlockZ()>>4)!=region)
                        throw new IOException("Canvas affected region changed during its save");
                    saved.put(key,new Saved(world,handle,id,chunks,Set.copyOf(players)));done.complete(null);
                }catch(Throwable error){done.completeExceptionally(unwrap(error));}
            });}catch(Throwable error){done.completeExceptionally(error);}
        }
        return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new)).orTimeout(60,TimeUnit.SECONDS)
                .thenApply(ignored->List.copyOf(saved.values()));
    }

    /** Drain selected chunk queues and force selected cached region files; never enumerate a cache. */
    public record FlushTimings(long queueNanos,long forceNanos,int readsSkipped) {
        FlushTimings plus(FlushTimings next){return new FlushTimings(queueNanos+next.queueNanos,forceNanos+next.forceNanos,readsSkipped+next.readsSkipped);}
    }
    public static FlushTimings flush(Collection<Saved> saved,Map<String,Object> observed,Collection<String> pending)throws IOException {
        Map<Object,Map<String,Set<Long>>> chunks=new IdentityHashMap<>();
        for(Saved region:saved)for(String storage:List.of("region","entities","poi")) {
            Set<Long> positions=chunks.computeIfAbsent(region.handle(),ignored->new HashMap<>()).computeIfAbsent(storage,ignored->new HashSet<>());
            for(long position:region.chunks())positions.add(position);
        }
        for(RegionFile region:pendingRegionFiles(pending)) {
            Object handle=observed.get(region.world().toString());
            if(handle==null)throw new IOException("Changed native region file has no observed world handle");
            Set<Long> positions=chunks.computeIfAbsent(handle,ignored->new HashMap<>()).computeIfAbsent(region.storage(),ignored->new HashSet<>());
            for(int z=0;z<32;z++)for(int x=0;x<32;x++)positions.add(packed((region.x()<<5)+x,(region.z()<<5)+z));
        }
        FlushTimings timings=new FlushTimings(0,0,0);
        try{
            // Publish priority for every required world/type before waiting on any one queue.
            // Otherwise the first queued save can wait behind unrelated normal-priority autosaves.
            for(var world:chunks.entrySet())prioritizeChunks(world.getKey(),world.getValue());
            for(var world:chunks.entrySet())timings=timings.plus(flushChunks(world.getKey(),world.getValue()));
        }
        catch(ReflectiveOperationException error){Throwable cause=unwrap(error);throw new IOException("Canvas scoped native storage flush was not acknowledged: "+cause.getClass().getSimpleName(),cause);}
        return timings;
    }
    /** Exact native task fields are inspected together under the same lock used by pending-write mutation. */
    static final class QueuedWrites {
        private final Class<?> type;
        private final Field current,pending,failed;
        QueuedWrites(Class<?> type)throws ReflectiveOperationException,IOException {
            this.type=type;current=type.getDeclaredField("inProgressWrite");pending=type.getDeclaredField("allPendingWrites");failed=type.getDeclaredField("failedWrite");
            if(current.getType().isPrimitive()||!Collection.class.isAssignableFrom(pending.getType())||failed.getType()!=boolean.class)
                throw new IOException("Canvas native write queue fields changed");
            current.setAccessible(true);pending.setAccessible(true);failed.setAccessible(true);
        }
        boolean hasWrites(Object task)throws IllegalAccessException,IOException {
            if(task==null)return false;
            if(task.getClass()!=type)throw new IOException("Canvas native write queue task type changed");
            synchronized(task) {
                if(failed.getBoolean(task))throw new IOException("Canvas selected native chunk write failed");
                Object queued=pending.get(task);
                if(!(queued instanceof Collection<?> writes))throw new IOException("Canvas native pending-write collection is unavailable");
                return current.get(task)!=null||!writes.isEmpty();
            }
        }
    }
    @FunctionalInterface interface TaskLookup {Object get(long chunk)throws ReflectiveOperationException;}
    @FunctionalInterface interface TaskPromotion {void raise(long chunk)throws ReflectiveOperationException;}
    static void prioritizeQueuedWrites(Collection<Long> selected,QueuedWrites classifier,TaskLookup lookup,TaskPromotion promotion)
            throws ReflectiveOperationException,IOException {
        for(long chunk:selected)if(classifier.hasWrites(lookup.get(chunk)))promotion.raise(chunk);
    }
    /** A native task can appear or be replaced after the initial priority pass. */
    static final class DrainPriority {
        private Object observed;
        boolean pending(long chunk,Object task,QueuedWrites classifier,TaskPromotion promotion)throws ReflectiveOperationException,IOException {
            if(!classifier.hasWrites(task))return false;
            if(observed!=task){promotion.raise(chunk);observed=task;}
            return true;
        }
    }
    /** Raise only existing write/compression dependencies; never enqueue work or promote pure reads. */
    private static void prioritizeChunks(Object handle,Map<String,Set<Long>> selected)throws ReflectiveOperationException,IOException {
        ClassLoader loader=handle.getClass().getClassLoader();Class<?> io=Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO",true,loader);
        Class<?> type=Class.forName(io.getName()+"$RegionFileType",true,loader),controllerType=Class.forName(io.getName()+"$RegionDataController",true,loader);
        Class<?> priority=Class.forName("ca.spottedleaf.concurrentutil.util.Priority",true,loader);Object high=priority.getField("HIGH").get(null);
        Method raise=io.getMethod("raisePriority",handle.getClass(),int.class,int.class,type,priority);
        QueuedWrites classifier=new QueuedWrites(Class.forName(io.getName()+"$ChunkIOTask",true,loader));
        Field tasksField=controllerType.getDeclaredField("chunkTasks");tasksField.setAccessible(true);
        for(Object kind:type.getEnumConstants()) {
            Set<Long> chunks=selected.get(storage(kind));if(chunks==null||chunks.isEmpty())continue;
            Object controller=io.getMethod("getControllerFor",handle.getClass(),type).invoke(null,handle,kind);
            Object tasks=tasksField.get(controller);Method get=tasks.getClass().getMethod("get",long.class);
            prioritizeQueuedWrites(chunks,classifier,chunk->get.invoke(tasks,chunk),
                    chunk->raise.invoke(null,handle,(int)chunk,(int)(chunk>>>32),kind,high));
        }
    }
    private static FlushTimings flushChunks(Object handle,Map<String,Set<Long>> selected)throws ReflectiveOperationException,IOException {
        ClassLoader loader=handle.getClass().getClassLoader();Class<?> io=Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO",true,loader);
        Class<?> type=Class.forName(io.getName()+"$RegionFileType",true,loader),controllerType=Class.forName(io.getName()+"$RegionDataController",true,loader);
        Class<?> taskType=Class.forName(io.getName()+"$ChunkIOTask",true,loader);
        QueuedWrites queuedWrites=new QueuedWrites(taskType);
        Class<?> priority=Class.forName("ca.spottedleaf.concurrentutil.util.Priority",true,loader);Object high=priority.getField("HIGH").get(null);
        Method raise=io.getMethod("raisePriority",handle.getClass(),int.class,int.class,type,priority);
        Method getPriority=taskType.getMethod("getPriority");getPriority.setAccessible(true);
        Field tasksField=controllerType.getDeclaredField("chunkTasks");tasksField.setAccessible(true);
        long queueNanos=0,forceNanos=0;int readsSkipped=0;boolean slowReported=false;
        for(Object kind:type.getEnumConstants()) {
            String storage=storage(kind);
            Set<Long> chunks=selected.get(storage);if(chunks==null||chunks.isEmpty())continue;
            Object controller=io.getMethod("getControllerFor",handle.getClass(),type).invoke(null,handle,kind);
            Object tasks=tasksField.get(controller);Method get=tasks.getClass().getMethod("get",long.class);
            TaskPromotion promote=position->raise.invoke(null,handle,(int)position,(int)(position>>>32),kind,high);
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
            long queueStarted=System.nanoTime();
            for(long chunk:chunks) {
                Object task;DrainPriority draining=null;long waitingSince=0;
                while((task=get.invoke(tasks,chunk))!=null) {
                    if(draining==null){draining=new DrainPriority();waitingSince=System.nanoTime();}
                    // A read/decompression task with no requested write does not participate in this save barrier.
                    if(!draining.pending(chunk,task,queuedWrites,promote)){readsSkipped++;break;}
                    if(!slowReported&&System.nanoTime()-waitingSince>=TimeUnit.SECONDS.toNanos(2)) {
                        slowReported=true;
                        Bukkit.getLogger().warning("[siege-storage] slow native write wait kind="+kind+" chunk="+(int)chunk+","+(int)(chunk>>>32)+" priority="+getPriority.invoke(task));
                    }
                    if(System.nanoTime()>deadline)throw new IOException("Canvas selected chunk write queue did not drain");
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                    if(Thread.currentThread().isInterrupted())throw new IOException("Canvas selected chunk queue was interrupted");
                }
            }
            queueNanos+=System.nanoTime()-queueStarted;long forceStarted=System.nanoTime();
            Object cache=controllerType.getMethod("getCache").invoke(controller);Set<Long> files=new HashSet<>();
            for(long chunk:chunks) {
                int x=(int)chunk,z=(int)(chunk>>>32);if(!files.add(packed(x>>5,z>>5)))continue;
                Object file=cache.getClass().getMethod("moonrise$getRegionFileIfLoaded",int.class,int.class).invoke(cache,x,z);
                if(file!=null)call(file,"flush");
            }
            forceNanos+=System.nanoTime()-forceStarted;
        }
        return new FlushTimings(queueNanos,forceNanos,readsSkipped);
    }
    private static String storage(Object kind)throws IOException {
        return switch(((Enum<?>)kind).name()){case "CHUNK_DATA"->"region";case "ENTITY_DATA"->"entities";case "POI_DATA"->"poi";default->throw new IOException("Unexpected Canvas native storage type");};
    }
    /** Native hooks always journal the MCA alongside its sidecars, so tombstones need no duplicate queue sweep. */
    static Set<RegionFile> pendingRegionFiles(Collection<String> paths) {
        Set<RegionFile> files=new HashSet<>();
        for(String name:paths) {
            Path path=Path.of(name);if(!path.getFileName().toString().endsWith(".mca"))continue;
            regionFile(path).ifPresent(files::add);
        }
        return Set.copyOf(files);
    }
    static Optional<RegionFile> regionFile(Path file) {
        Path absolute=file.toAbsolutePath().normalize(),folder=absolute.getParent();if(folder==null||folder.getParent()==null)return Optional.empty();
        String storage=folder.getFileName().toString();if(!Set.of("region","entities","poi").contains(storage))return Optional.empty();
        Matcher matcher=REGION.matcher(absolute.getFileName().toString());if(!matcher.matches())return Optional.empty();
        try{return Optional.of(new RegionFile(folder.getParent(),storage,Integer.parseInt(matcher.group(1)),Integer.parseInt(matcher.group(2))));}
        catch(NumberFormatException error){return Optional.empty();}
    }
    private static Location location(World world,long chunk){return new Location(world,((int)chunk)*16.0,0,((int)(chunk>>>32))*16.0);}
    private static long packed(int x,int z){return ((long)z<<32)|(x&0xffffffffL);}
    private static Object call(Object target,String method)throws ReflectiveOperationException{return target.getClass().getMethod(method).invoke(target);}
    private static Throwable unwrap(Throwable error){return error instanceof InvocationTargetException invocation&&invocation.getCause()!=null?invocation.getCause():error;}
}
