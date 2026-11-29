package com.earthpol.siege.storage;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.transfer.paper.DurabilityAdapter;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.event.world.WorldUnloadEvent;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Path;
import java.util.*;

/** Positive acknowledgments from the actual supported writer, followed by an immutable global disk receipt. */
public final class PaperStorageProvider implements DurabilityAdapter, Listener {
    private final Class<?> monitor;
    private final ReceiptStore receipts;
    private final Optional<Recovery> cold;
    private final Set<String> roots=new TreeSet<>();
    private final Map<UUID,Object> worlds=new LinkedHashMap<>();
    private final Map<UUID,String> worldRoots=new LinkedHashMap<>();
    private final Set<UUID> leasedPlayers=new HashSet<>();
    private final Map<UUID,PaperOfflinePlayer> offlinePlayers=new HashMap<>();
    public PaperStorageProvider(Path directory)throws IOException {
        try {
            monitor=Class.forName("com.earthpol.siege.storage.StorageMonitor",true,ClassLoader.getSystemClassLoader());
            invoke("healthy");
            if(!Path.of((String)invoke("directory")).equals(directory.toAbsolutePath().normalize()))throw new IOException("Storage agent checkpoint directory differs from backend configuration");
            if(!Bukkit.getMinecraftVersion().equals("1.21.8")||!Bukkit.getVersion().contains("1.21.8-55-"))throw new IOException("Storage provider requires official Paper 1.21.8 build 55");
            ImplementationPin.verify(Bukkit.getServer().getClass());
            for(String name:StorageAgent.pins().stringPropertyNames()) {
                Class.forName(name.replace('/','.'),true,Bukkit.getServer().getClass().getClassLoader());
                if(!(boolean)invoke("instrumented",new Class<?>[]{String.class},name))throw new IOException("Required storage instrumentation is missing: "+name);
            }
            receipts=new ReceiptStore(directory);
            Optional<String> head=receipts.head();if(head.isPresent())roots.addAll(receipts.read(head.get()).roots());
            for(World world:Bukkit.getWorlds())observe(world);
            String proof=(String)invoke("coldReceipt");cold=proof==null?Optional.empty():Optional.of(recovery(proof,receipts.read(proof)));
        }catch(ReflectiveOperationException error){throw new IOException("Storage startup agent is unavailable",error);}
    }
    @Override public String compatibilityId(){return "paper-1.21.8-55-observed-v1";}
    @Override public OfflinePlayer openOffline(UUID playerId)throws IOException {
        if(!Bukkit.isPrimaryThread())throw new IOException("Offline custody requires the Paper scheduler");
        invoke("healthy");
        if(!leasedPlayers.add(Objects.requireNonNull(playerId)))throw new IOException("Offline player already has a custody lease");
        try {
            Path directory=Bukkit.getWorlds().getFirst().getWorldFolder().toPath().resolve("playerdata");
            var lease=new PaperOfflinePlayer(playerId,directory,()->{offlinePlayers.remove(playerId);leasedPlayers.remove(playerId);});
            offlinePlayers.put(playerId,lease);return lease;
        }catch(IOException|RuntimeException error){leasedPlayers.remove(playerId);throw error;}
    }
    @Override public void checkHealth()throws IOException{invoke("healthy");}
    void listen(JavaPlugin plugin){Bukkit.getPluginManager().registerEvents(this,plugin);}
    @EventHandler(priority=EventPriority.MONITOR) public void loaded(WorldLoadEvent event){observeUnchecked(event.getWorld());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void unloaded(WorldUnloadEvent event){observeUnchecked(event.getWorld());}
    private void observeUnchecked(World world){try{observe(world);}catch(IOException e){throw new java.io.UncheckedIOException(e);}}
    private void observe(World world)throws IOException {
        String root=world.getWorldFolder().toPath().toAbsolutePath().normalize().toString();
        roots.add(root);worlds.put(world.getUID(),reflect(world,"getHandle"));worldRoots.put(world.getUID(),root);
    }
    @Override public Optional<Recovery> recoveryCheckpoint()throws IOException {
        invoke("healthy");
        // Startup can write worlds before plugins enable. A premain match alone cannot authorize a changed image.
        return cold.isPresent()&&receipts.verify(cold.get().receipt())?cold:Optional.empty();
    }
    public ReceiptStore.Receipt query(String receipt)throws IOException{return receipts.read(receipt);}
    @Override public String retireWorld(UUID siegeId,Path directory)throws IOException {
        if(!Bukkit.isPrimaryThread())throw new IOException("Instance retirement requires the Paper scheduler");
        Path expected=com.earthpol.siege.runtime.persistence.FinishedInstanceFiles.directory(
                Bukkit.getWorldContainer().toPath(),siegeId);
        if(!expected.equals(directory.toAbsolutePath().normalize()))throw new IOException("Invalid disposable instance directory");
        if(Bukkit.getWorlds().stream().anyMatch(world->world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(expected)))
            throw new IOException("Instance must be unloaded before storage retirement");
        invoke("healthy");
        String root=expected.toString();boolean removed=roots.remove(root);
        try {
            // Retained handles still drain through checkpoint(); only this disposable root leaves the manifest.
            String receipt=checkpoint(new Checkpoint(Boundary.INSTANCE_RETIRED,null,siegeId,null,null));
            if(Bukkit.getWorlds().stream().anyMatch(world->world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(expected))
                    || receipts.read(receipt).roots().contains(root))
                throw new IOException("Instance was loaded again during its storage retirement checkpoint");
            var ids=worldRoots.entrySet().stream().filter(entry->entry.getValue().equals(root)).map(Map.Entry::getKey).toList();
            ids.forEach(id->{worlds.remove(id);worldRoots.remove(id);});
            return receipt;
        }catch(IOException|RuntimeException error){if(removed)roots.add(root);throw error;}
    }
    @Override public String checkpoint(Checkpoint checkpoint)throws IOException {
        if(!Bukkit.isPrimaryThread())throw new IOException("Storage checkpoint must run on the Paper scheduler");
        PaperOfflinePlayer offline=null;
        if(checkpoint.player()!=null && Bukkit.getPlayer(checkpoint.player().getUniqueId())!=checkpoint.player()) {
            offline=offlinePlayers.get(checkpoint.player().getUniqueId());
            if(offline==null || offline.player()!=checkpoint.player())throw new IOException("Offline checkpoint has no active native player lease");
            offline.verify();
        }
        long floor=(long)invoke("generation");
        // WorldSaveEvent handlers can mutate another world or player. Run all events before the final cut.
        for(World world:Bukkit.getWorlds())world.save(true);
        Set<UUID> loaded=new HashSet<>();
        for(World world:Bukkit.getWorlds()) {
            observe(world);loaded.add(world.getUID());Object chunks=reflect(reflect(world,"getHandle"),"getChunkSource");
            try {chunks.getClass().getMethod("save",boolean.class).invoke(chunks,true);}
            catch(ReflectiveOperationException error){throw new IOException("Final chunk save was not acknowledged",unwrap(error));}
        }
        for(Player player:Bukkit.getOnlinePlayers())player.saveData();
        Path playerDirectory=Bukkit.getWorlds().getFirst().getWorldFolder().toPath().resolve("playerdata");
        for(Player player:Bukkit.getOnlinePlayers()) {
            Path file=playerDirectory.resolve(player.getUniqueId()+".dat");
            if(!(boolean)invoke("publishedSince",new Class<?>[]{String.class,long.class},file.toString(),floor))throw new IOException("Player save publication was not positively acknowledged");
        }
        if(offline!=null) {
            // World save callbacks ran above. A changed final source image cannot be silently overwritten.
            offline.verify();offline.player().saveData();
            if(!(boolean)invoke("publishedSince",new Class<?>[]{String.class,long.class},offline.path().toString(),floor))
                throw new IOException("Offline player save publication was not positively acknowledged");
            offline.published();
        }
        for(var world:worlds.entrySet()) {
            Object handle=world.getValue();
            try {
                Class<?> io=Class.forName("ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO",true,handle.getClass().getClassLoader());
                Method flush=io.getMethod("flush",handle.getClass());flush.invoke(null,handle);
                // An unloaded world's caches are closed, but pending writes still belong to this global cut.
                if(loaded.contains(world.getKey()))io.getMethod("flushRegionStorages",handle.getClass()).invoke(null,handle);
            }catch(ReflectiveOperationException error){throw new IOException("Explicit storage flush was not acknowledged",unwrap(error));}
        }
        invoke("seal");
        try {
            List<String> checkpointRoots=List.copyOf(roots);
            Map<String,String> files=ReceiptStore.snapshot(checkpointRoots,true);
            invoke("healthy");
            ReceiptStore.Receipt receipt=new ReceiptStore.Receipt((String)field("BOOT"),checkpoint.boundary().name(),
                    checkpoint.player()==null?"":checkpoint.player().getUniqueId().toString(),checkpoint.transferId()==null?"":checkpoint.transferId().toString(),
                    fingerprint(checkpoint.before()),fingerprint(checkpoint.after()),(long)invoke("generation"),StorageMonitor.PIN,System.currentTimeMillis(),checkpointRoots,files);
            return receipts.commit(receipt);
        }finally{invoke("release");}
    }
    private static String fingerprint(Object value){return value==null?"":Protocol.fingerprint(value);}
    private static Recovery recovery(String id,ReceiptStore.Receipt receipt) {
        return new Recovery(id,Boundary.valueOf(receipt.boundary()),receipt.player().isEmpty()?null:UUID.fromString(receipt.player()),
                receipt.transfer().isEmpty()?null:UUID.fromString(receipt.transfer()),receipt.before(),receipt.after());
    }
    private Object invoke(String method)throws IOException{return invoke(method,new Class<?>[0]);}
    private Object invoke(String method,Class<?>[] types,Object...args)throws IOException {
        try{return monitor.getMethod(method,types).invoke(null,args);}
        catch(ReflectiveOperationException error){Throwable cause=unwrap(error);if(cause instanceof IOException io)throw io;throw new IOException("Storage observer failed",cause);}
    }
    private Object field(String field)throws IOException{try{return monitor.getField(field).get(null);}catch(ReflectiveOperationException e){throw new IOException(e);}}
    private static Object reflect(Object object,String method)throws IOException{try{return object.getClass().getMethod(method).invoke(object);}catch(ReflectiveOperationException e){throw new IOException("Pinned storage API changed",unwrap(e));}}
    private static Throwable unwrap(Throwable error){return error instanceof InvocationTargetException invocation&&invocation.getCause()!=null?invocation.getCause():error;}
}
