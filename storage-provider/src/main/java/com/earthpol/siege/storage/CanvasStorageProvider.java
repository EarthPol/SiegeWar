package com.earthpol.siege.storage;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.transfer.paper.*;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.world.*;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Exact Canvas profiles with affected owner regions and explicit native dirty-file publications only. */
public final class CanvasStorageProvider implements DurabilityAdapter,Listener {
    private final JavaPlugin plugin;
    private final Class<?> monitor;
    private final String profile, pin;
    private final ReceiptStore receipts;
    private final Optional<Recovery> cold;
    private final String witnessBoot;
    private final Map<UUID,Object> worlds=new ConcurrentHashMap<>();
    private final Map<UUID,String> worldRoots=new ConcurrentHashMap<>(),worldKeys=new ConcurrentHashMap<>();
    private final Map<UUID,PaperOfflinePlayer> offline=new ConcurrentHashMap<>();
    private record Place(UUID world,int x,int z) {
        static Place of(Player player){Location point=player.getLocation();return new Place(point.getWorld().getUID(),point.getBlockX()>>4,point.getBlockZ()>>4);}
    }
    private record Actor(long revision,Set<Place> places) { }
    private final AtomicLong revisions=new AtomicLong();
    private final Map<UUID,Actor> affected=new ConcurrentHashMap<>();
    private final Map<UUID,String> retiring=new ConcurrentHashMap<>();
    private final Path players,levelRoot;
    private final ExecutorService storage=Executors.newSingleThreadExecutor(task->{Thread thread=new Thread(task,"siege-canvas-storage");thread.setDaemon(true);return thread;});
    private CompletableFuture<Void> tail=CompletableFuture.completedFuture(null);
    record Last(Boundary boundary,UUID player,UUID transfer) { }
    private final Map<UUID,Last> last=new ConcurrentHashMap<>();
    private static final class Timings {long players,regions,flush,fence,receipt,queueWait,nativeForce;int actors,regionCount,pendingFiles,readsSkipped;boolean playerOnly;}
    public CanvasStorageProvider(JavaPlugin plugin,Path directory)throws IOException {
        this.plugin=plugin;
        try {
            monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,ClassLoader.getSystemClassLoader());checkHealth();
            profile = StorageProfiles.canvasForMinecraft(Bukkit.getMinecraftVersion());
            if (profile == null || !profile.equals(field("PROFILE")))
                throw new IOException("Canvas custody requires the exact startup profile for this Minecraft version");
            pin = StorageProfiles.pin(profile);
            if (!pin.equals(field("PIN")))
                throw new IOException("Canvas custody startup implementation differs from the exact profile");
            if (!Path.of((String)invoke("directory")).equals(directory.toAbsolutePath().normalize()))
                throw new IOException("Canvas agent checkpoint directory differs from plugin configuration");
            ImplementationPin.verifyProfile(Bukkit.getServer().getClass(), profile);
            for (String name : StorageAgent.pins(profile).stringPropertyNames()) {
                Class.forName(name.replace('/','.'),true,Bukkit.getServer().getClass().getClassLoader());
                if(!(boolean)invoke("instrumented",new Class<?>[]{String.class},name))throw new IOException("Required Canvas storage instrumentation is missing: "+name);
            }
            witnessBoot=(String)field("BOOT");receipts=new ReceiptStore(directory);
            Object server=reflect(Bukkit.getServer(),"getServer"),list=reflect(server,"getPlayerList"),playerIo=list.getClass().getField("playerIo").get(list);
            players=((File)reflect(playerIo,"getPlayerDir")).toPath().toAbsolutePath().normalize();
            levelRoot=((Path)reflect(Bukkit.getServer(),"getLevelDirectory")).toAbsolutePath().normalize();
            // Metadata registration only. No directory contents are read, and checkpoint never iterates worlds.
            for(World world:Bukkit.getWorlds())observe(world);
            String previous=(String)invoke("coldReceipt");
            if(previous!=null&&receipts.read(previous).schema()!=2)throw new IOException("Canvas scoped custody requires an independently migrated region-v2 checkpoint directory");
            cold=previous==null?Optional.empty():Optional.of(recovery(previous,receipts.read(previous)));
            Bukkit.getPluginManager().registerEvents(this,plugin);
        }catch(ReflectiveOperationException error){throw new IOException("Pinned Canvas startup instrumentation is unavailable",unwrap(error));}
    }
    @Override public String compatibilityId(){return profile+"-region-v2";}
    @Override public void checkHealth()throws IOException{invoke("healthy");}
    @Override public boolean recoveryCovers(UUID playerId)throws IOException {
        checkHealth();
        return (boolean)invoke("coldContains",new Class<?>[]{String.class},players.resolve(playerId+".dat").toString());
    }
    @Override public Optional<Recovery> recoveryCheckpoint()throws IOException {
        checkHealth();
        var witnessed=ColdCheckpoint.verified(receipts,cold.map(Recovery::receipt).orElse(null),(String)invoke("coldReceipt"),
                witnessBoot,(String)field("BOOT"),pin,(String)field("PIN"));
        return witnessed.isPresent()?cold:Optional.empty();
    }
    @Override public void noteAffected(Player player)throws IOException {
        BackendScheduler.requirePlayer(player);checkHealth();Place place=Place.of(player);
        affected.compute(player.getUniqueId(),(id,prior)->{
            Set<Place> places=new HashSet<>(prior==null?Set.of():prior.places());places.add(place);
            return new Actor(revisions.incrementAndGet(),Set.copyOf(places));
        });
    }
    @EventHandler(priority=EventPriority.MONITOR) public void loaded(WorldLoadEvent event){try{CanvasWorldBarrier.invalidateUnloaded(event.getWorld().getUID());observe(event.getWorld());}catch(IOException error){throw new UncheckedIOException(error);}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void unloaded(WorldUnloadEvent event){try{observe(event.getWorld());}catch(IOException error){throw new UncheckedIOException(error);}}
    private void observe(World world)throws IOException {
        worlds.put(world.getUID(),reflect(world,"getHandle"));worldRoots.put(world.getUID(),world.getWorldFolder().toPath().toAbsolutePath().normalize().toString());
        worldKeys.put(world.getUID(),world.getKey().toString());
    }
    @Override public OfflinePlayer openOffline(UUID playerId)throws IOException {
        BackendScheduler.requireGlobal();checkHealth();
        if(offline.containsKey(playerId))throw new IOException("Offline player already has a custody lease");
        var lease=new PaperOfflinePlayer(playerId,players,()->offline.remove(playerId));offline.put(playerId,lease);return lease;
    }
    @Override public String checkpoint(Checkpoint checkpoint)throws IOException {throw new IOException("Canvas checkpoints must use the asynchronous owner-region barrier");}
    @Override public synchronized CompletionStage<String> checkpointAsync(Checkpoint checkpoint) {
        var result=new CompletableFuture<String>();long requested=System.nanoTime();var timings=new Timings();
        tail=tail.handle((ignored,error)->null).thenCompose(ignored->{
            plugin.getLogger().info("[siege-storage] begin "+identity(checkpoint)+" queuedMs="+millis(System.nanoTime()-requested));
            return begin(checkpoint,0,timings);
        }).handle((receipt,error)-> {
            String timing=" totalMs="+millis(System.nanoTime()-requested)+" playerMs="+millis(timings.players)+" regionMs="+millis(timings.regions)
                    +" flushMs="+millis(timings.flush)+" fenceMs="+millis(timings.fence)+" receiptMs="+millis(timings.receipt)+" actors="+timings.actors+" regions="+timings.regionCount
                    +" pendingFiles="+timings.pendingFiles+" playerOnly="+timings.playerOnly
                    +(timings.queueWait+timings.nativeForce>=TimeUnit.MILLISECONDS.toNanos(500)?" queueWaitMs="+millis(timings.queueWait)+" nativeForceMs="+millis(timings.nativeForce)+" readTasksSkipped="+timings.readsSkipped:"");
            if(error==null){plugin.getLogger().info("[siege-storage] complete "+identity(checkpoint)+timing+" receipt="+receipt);result.complete(receipt);}
            else {Throwable cause=unwrapCompletion(error);plugin.getLogger().warning("[siege-storage] held "+identity(checkpoint)+timing+" cause="+cause.getClass().getSimpleName()+": "+cause.getMessage());result.completeExceptionally(error);}
            return null;
        });return result;
    }
    private CompletableFuture<String> begin(Checkpoint checkpoint,int attempt,Timings timings) {
        var result=new CompletableFuture<String>();
        // Path parsing, native journal snapshots and write-ahead fsync preparation stay off every ticking owner.
        try{storage.execute(()-> {
            try {
                checkHealth();long floor=(long)invoke("generation");Map<UUID,Actor> actors=Map.copyOf(affected);
                UUID checkpointPlayer=checkpoint.player()==null?null:checkpoint.player().getUniqueId();
                Last previous=checkpointPlayer==null?null:last.get(checkpointPlayer);
                boolean playerOnly=playerOnly(checkpoint.boundary(),checkpointPlayer,checkpoint.transferId(),actors.isEmpty(),previous,checkpoint.playerOnlyAllowed());
                timings.playerOnly=playerOnly;timings.actors=playerOnly?0:actors.size();
                Set<UUID> ids=checkpointPlayers(checkpointPlayer,actors.keySet(),playerOnly);
                if(!playerOnly) {
                    for(String dirty:paths("pendingPaths")) {
                        Path file=Path.of(dirty);if(players.equals(file.getParent()))try{ids.add(UUID.fromString(file.getFileName().toString().replaceFirst("\\.dat(?:_old)?$","")));}catch(IllegalArgumentException ignored){}
                    }
                }
                BackendScheduler.global(plugin,()-> {try {
                Set<Place> places=ConcurrentHashMap.newKeySet();actors.values().forEach(actor->places.addAll(actor.places()));
                List<CompletableFuture<Void>> saves=new ArrayList<>();Set<UUID> savedPlayers=ConcurrentHashMap.newKeySet();long savingPlayers=System.nanoTime();
                for(UUID id:ids) {
                    Player player=Bukkit.getPlayer(id);PaperOfflinePlayer lease=offline.get(id);
                    if(lease!=null) {
                        if(checkpoint.player()!=lease.player())throw new IOException("Canvas offline checkpoint has no exact native lease");
                        lease.verify();places.add(Place.of(lease.player()));lease.player().saveData();published(id,floor);lease.published();savedPlayers.add(id);
                    }else if(player!=null) {
                        var done=new CompletableFuture<Void>();saves.add(done);
                        Runnable retired=()->{try{published(id,floor);done.complete(null);}catch(IOException error){done.completeExceptionally(error);}};
                        if(BackendScheduler.player(plugin,player,()->{try{places.add(Place.of(player));player.saveData();published(id,floor);savedPlayers.add(id);done.complete(null);}catch(Throwable error){done.completeExceptionally(error);}},retired)==null)retired.run();
                    }else if(actors.containsKey(id))published(id,0);
                }
                CompletableFuture.allOf(saves.toArray(CompletableFuture[]::new)).orTimeout(60,TimeUnit.SECONDS)
                        .thenComposeAsync(ignored->{
                            timings.players+=System.nanoTime()-savingPlayers;long regionStart=System.nanoTime();
                            try{return (playerOnly?CompletableFuture.<List<CanvasWorldBarrier.Saved>>completedFuture(List.of()):savePlaces(places,savedPlayers))
                                    .whenComplete((saved,error)->{timings.regions+=System.nanoTime()-regionStart;if(saved!=null)timings.regionCount=saved.size();});}
                            catch(IOException error){return CompletableFuture.failedFuture(error);}
                        },storage)
                        .thenApplyAsync(saved->{
                            try {
                                for(var region:saved)for(UUID id:region.players())published(id,floor);
                                if(!sameActors(actors))throw new Changed();
                                return seal(checkpoint,saved,actors,timings,floor);
                            }catch(IOException error){throw new CompletionException(error);}
                        },storage).whenComplete((receipt,error)->{
                            Throwable cause=unwrapCompletion(error);
                            if(cause instanceof Changed&&attempt<2)begin(checkpoint,attempt+1,timings).whenComplete((retry,retryError)->{if(retryError==null)result.complete(retry);else result.completeExceptionally(retryError);});
                            else if(error==null)result.complete(receipt);else result.completeExceptionally(cause);
                        });
                }catch(Throwable error){result.completeExceptionally(unwrap(error));}});
            }catch(Throwable error){result.completeExceptionally(unwrap(error));}
        });}catch(Throwable error){result.completeExceptionally(error);}return result;
    }
    private CompletionStage<List<CanvasWorldBarrier.Saved>> savePlaces(Set<Place> places,Set<UUID> savedPlayers)throws IOException {
        List<Location> locations=new ArrayList<>();Set<String> files=new HashSet<>();
        for(Place place:places) {
            String root=worldRoots.get(place.world());if(root==null)throw new IOException("Affected storage world was not observed");
            for(String storage:List.of("region","entities","poi")) {
                Path folder=Path.of(root).resolve(storage);files.add(folder.resolve("r."+(place.x()>>5)+"."+(place.z()>>5)+".mca").toString());
            }
            World world=Bukkit.getWorld(place.world());if(world!=null)locations.add(new Location(world,place.x()*16.0,0,place.z()*16.0));
        }
        invoke("watchPaths",new Class<?>[]{Collection.class},files);
        return CanvasWorldBarrier.saveAt(plugin,locations,savedPlayers,storage);
    }
    private boolean sameActors(Map<UUID,Actor> actors){return actors.equals(affected);}
    private static final class Changed extends DurabilityAdapter.CheckpointBusy {Changed(){super("Affected inventory actors changed during the scoped storage barrier");}}
    private void published(UUID player,long floor)throws IOException {
        if(!(boolean)invoke("publishedSince",new Class<?>[]{String.class,long.class},players.resolve(player+".dat").toString(),floor))
            throw new IOException("Canvas player publication was not positively acknowledged");
    }
    private String seal(Checkpoint checkpoint,List<CanvasWorldBarrier.Saved> saved,Map<UUID,Actor> actors,Timings timings,long floor)throws IOException {
        if(timings.playerOnly)return sealPlayer(checkpoint,timings,floor);
        Map<String,Object> observed=new HashMap<>();worldRoots.forEach((id,root)->observed.put(root,worlds.get(id)));
        String retired=checkpoint.boundary()==Boundary.INSTANCE_RETIRED?retiring.get(checkpoint.transferId()):null;
        Set<Object> retiredHandles=Collections.newSetFromMap(new IdentityHashMap<>());
        if(retired!=null)for(var world:worldRoots.entrySet())if(world.getValue().equals(retired)) {
            Object handle=worlds.get(world.getKey());CanvasWorldBarrier.requireUnloaded(world.getKey(),Path.of(retired),handle);retiredHandles.add(handle);
        }
        List<CanvasWorldBarrier.Saved> activeSaved=saved.stream().filter(region->!retiredHandles.contains(region.handle())).toList();
        for(int attempt=0;attempt<3;attempt++) {
            Set<String> pending=paths("pendingPaths"),activePending=retired==null?pending:CanvasWorldBarrier.outsideRetired(pending,Path.of(retired));
            timings.pendingFiles=pending.size();long generation=(long)invoke("generation"),flushStart=System.nanoTime();
            var flushed=CanvasWorldBarrier.flush(activeSaved,observed,activePending);timings.flush+=System.nanoTime()-flushStart;
            timings.queueWait+=flushed.queueNanos();timings.nativeForce+=flushed.forceNanos();timings.readsSkipped+=flushed.readsSkipped();
            long fenceStart=System.nanoTime();invoke("seal");timings.fence+=System.nanoTime()-fenceStart;try {
                checkHealth();if(!sameActors(actors))throw new Changed();
                if(generation!=(long)invoke("generation")||!pending.containsAll(paths("pendingPaths")))continue;
                if(retired!=null) {
                    // Recheck the same-boot close witnesses inside the native writer fence, immediately before exclusion.
                    for(var world:worldRoots.entrySet())if(world.getValue().equals(retired))
                        CanvasWorldBarrier.requireUnloaded(world.getKey(),Path.of(retired),worlds.get(world.getKey()));
                    invoke("retireScoped",new Class<?>[]{String.class},retired);
                }
                long receiptStart=System.nanoTime();
                @SuppressWarnings("unchecked") Map<String,String> base=(Map<String,String>)invoke("baseFiles");
                Map<String,String> files=new TreeMap<>(base);
                files.putAll(ScopedFileSnapshot.capture(paths("pendingPaths"),true));
                files=SidecarManifest.compact(files);
                var receipt=ReceiptStore.scoped(new ReceiptStore.Receipt((String)field("BOOT"),checkpoint.boundary().name(),checkpoint.player()==null?"":checkpoint.player().getUniqueId().toString(),
                        checkpoint.transferId()==null?"":checkpoint.transferId().toString(),fingerprint(checkpoint.before()),fingerprint(checkpoint.after()),
                        (long)invoke("generation"),pin,System.currentTimeMillis(),List.of(),files));
                String id=receipts.commit(receipt);invoke("acknowledgeScoped",new Class<?>[]{String.class,Map.class},id,files);
                actors.forEach((player,actor)->affected.remove(player,actor));
                if(checkpoint.player()!=null)last.put(checkpoint.player().getUniqueId(),new Last(checkpoint.boundary(),checkpoint.player().getUniqueId(),checkpoint.transferId()));
                timings.receipt+=System.nanoTime()-receiptStart;return id;
            }finally{invoke("release");}
        }
        checkHealth();
        throw new CheckpointBusy("Native scoped writes changed during the bounded storage barrier");
    }
    private String sealPlayer(Checkpoint checkpoint,Timings timings,long floor)throws IOException {
        UUID player=checkpoint.player().getUniqueId();Set<String> selected=Set.of(players.resolve(player+".dat").toString(),players.resolve(player+".dat_old").toString());
        timings.pendingFiles=selected.size();long fenceStart=System.nanoTime();invoke("seal");timings.fence+=System.nanoTime()-fenceStart;
        try {
            checkHealth();if(!affected.isEmpty())throw new Changed();published(player,floor);
            long receiptStart=System.nanoTime();
            @SuppressWarnings("unchecked") Map<String,String> base=(Map<String,String>)invoke("baseFiles");
            Map<String,String> files=new TreeMap<>(base);files.putAll(ScopedFileSnapshot.capture(selected,true));
            var receipt=ReceiptStore.scoped(new ReceiptStore.Receipt((String)field("BOOT"),checkpoint.boundary().name(),player.toString(),
                    checkpoint.transferId().toString(),fingerprint(checkpoint.before()),fingerprint(checkpoint.after()),
                    (long)invoke("generation"),pin,System.currentTimeMillis(),List.of(),files));
            String id=receipts.commit(receipt);invoke("acknowledgePlayer",new Class<?>[]{String.class,Map.class,Collection.class},id,files,selected);
            last.put(player,new Last(checkpoint.boundary(),player,checkpoint.transferId()));timings.receipt+=System.nanoTime()-receiptStart;return id;
        }finally{invoke("release");}
    }
    static Set<UUID> checkpointPlayers(UUID player,Set<UUID> actors,boolean playerOnly) {
        Set<UUID> selected=new HashSet<>();if(player!=null)selected.add(player);if(!playerOnly)selected.addAll(actors);return selected;
    }
    static boolean playerOnly(Boundary boundary,UUID player,UUID transfer,boolean noActors,Last previous) {
        return playerOnly(boundary,player,transfer,noActors,previous,false);
    }
    static boolean playerOnly(Boundary boundary,UUID player,UUID transfer,boolean noActors,Last previous,boolean explicitlyPlayerOnly) {
        if(!noActors||player==null||transfer==null)return false;
        if(explicitlyPlayerOnly&&(boundary==Boundary.SOURCE_BEFORE||boundary==Boundary.SOURCE_DRAINED||boundary==Boundary.DESTINATION_STAGED))return true;
        return previous!=null&&player.equals(previous.player())&&transfer.equals(previous.transfer())
                &&(boundary==Boundary.SOURCE_DRAINED&&previous.boundary()==Boundary.SOURCE_BEFORE
                || boundary==Boundary.DESTINATION_ACTIVATED&&previous.boundary()==Boundary.DESTINATION_STAGED);
    }
    private static long millis(long nanos){return TimeUnit.NANOSECONDS.toMillis(nanos);}
    private static String identity(Checkpoint checkpoint){return "boundary="+checkpoint.boundary()+" player="+(checkpoint.player()==null?"none":checkpoint.player().getUniqueId())+" transfer="+checkpoint.transferId();}
    @SuppressWarnings("unchecked") private Set<String> paths(String method)throws IOException{return Set.copyOf((Set<String>)invoke(method));}
    @Override public CompletionStage<String> retireWorldAsync(UUID siegeId,Path directory) {
        try {
            BackendScheduler.requireGlobal();Path expected=com.earthpol.siege.runtime.persistence.FinishedInstanceFiles.canvasDirectory(levelRoot,siegeId);
            if(!expected.equals(directory.toAbsolutePath().normalize()) || Bukkit.getWorld("siege_"+siegeId)!=null)
                throw new IOException("Canvas instance retirement requires its exact unloaded disposable directory");
            String root=expected.toString(),key="minecraft:siege_"+siegeId;
            var observed=worldRoots.entrySet().stream().filter(entry->entry.getValue().equals(root)).map(Map.Entry::getKey).toList();
            if(observed.stream().anyMatch(id->!key.equals(worldKeys.get(id))) || (java.nio.file.Files.exists(expected,java.nio.file.LinkOption.NOFOLLOW_LINKS)&&observed.isEmpty()))
                throw new IOException("Canvas instance retirement has no exact observed native world key and directory");
            for(UUID id:observed)CanvasWorldBarrier.requireUnloaded(id,expected,worlds.get(id));
            retiring.put(siegeId,root);
            return checkpointAsync(new Checkpoint(Boundary.INSTANCE_RETIRED,null,siegeId,null,null)).whenComplete((receipt,error)-> {
                retiring.remove(siegeId,root);
                if(error==null)worldRoots.entrySet().removeIf(entry->{if(!entry.getValue().equals(root))return false;CanvasWorldBarrier.releaseUnloaded(entry.getKey(),expected,worlds.get(entry.getKey()));worlds.remove(entry.getKey());worldKeys.remove(entry.getKey());return true;});
            });
        }catch(IOException|RuntimeException error){return CompletableFuture.failedFuture(error);}
    }
    @Override public boolean deferCleanShutdown(Consumer<String> acknowledged)throws IOException {
        if(!tail.isDone())throw new IOException("An unfinished Canvas storage barrier prevents a clean shutdown receipt");
        checkHealth();try{monitor.getField("shutdownConsumer").set(null,acknowledged);return true;}
        catch(ReflectiveOperationException error){throw new IOException("Canvas final-flush acknowledgment hook is unavailable",error);}
    }
    private static String fingerprint(Object value){return value==null?"":Protocol.fingerprint(value);}
    private static Recovery recovery(String id,ReceiptStore.Receipt receipt){return new Recovery(id,Boundary.valueOf(receipt.boundary()),receipt.player().isEmpty()?null:UUID.fromString(receipt.player()),receipt.transfer().isEmpty()?null:UUID.fromString(receipt.transfer()),receipt.before(),receipt.after());}
    private Object field(String name)throws IOException {try{return monitor.getField(name).get(null);}catch(ReflectiveOperationException error){throw new IOException(error);}}
    private Object invoke(String name)throws IOException{return invoke(name,new Class<?>[0]);}
    private Object invoke(String name,Class<?>[] types,Object...args)throws IOException {try{return monitor.getMethod(name,types).invoke(null,args);}catch(ReflectiveOperationException error){Throwable cause=unwrap(error);if(cause instanceof IOException io)throw io;throw new IOException("Canvas storage observer failed",cause);}}
    private static Object reflect(Object object,String name)throws IOException {try{return object.getClass().getMethod(name).invoke(object);}catch(ReflectiveOperationException error){throw new IOException("Pinned Canvas storage API changed",unwrap(error));}}
    private static Throwable unwrap(Throwable error){return error instanceof InvocationTargetException invocation&&invocation.getCause()!=null?invocation.getCause():error;}
    private static Throwable unwrapCompletion(Throwable error){while(error instanceof CompletionException&&error.getCause()!=null)error=error.getCause();return error;}
}
