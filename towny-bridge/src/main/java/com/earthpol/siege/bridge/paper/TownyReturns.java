package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.api.SiegeRespawnResolveEvent;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import com.earthpol.siege.transfer.paper.SafeArrival;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/** Main positions and normal spawn facts stay local; respawn side effects are never blindly repeated. */
final class TownyReturns implements AutoCloseable {
    record Point(UUID world, double x, double y, double z, float yaw, float pitch) {
        static Point of(Location at) { return new Point(at.getWorld().getUID(), at.getX(), at.getY(), at.getZ(), at.getYaw(), at.getPitch()); }
        Location location() { var loaded = Bukkit.getWorld(world); return loaded == null ? null : new Location(loaded, x, y, z, yaw, pitch); }
    }
    record Resolution(UUID playerId, boolean resolved, Point location) {}
    private final AtomicJsonStore<Resolution> resolutions;
    private final NamespacedKey departure;
    private final JavaPlugin plugin;
    TownyReturns(JavaPlugin plugin) throws IOException {
        this.plugin=plugin;
        resolutions = new AtomicJsonStore<>(plugin.getDataFolder().toPath().resolve("return-resolutions"), Resolution.class);
        departure = new NamespacedKey(plugin, "main_departure");
    }
    private record Normal(Location location,boolean bed,boolean anchor,boolean missing,Location anchorBlock) { }

    CompletionStage<Location> resolveAsync(Player player,Custody.Transfer transfer) {
        if(!BackendScheduler.regionized()) {
            try{return CompletableFuture.completedFuture(resolve(player,transfer));}
            catch(RuntimeException error){return CompletableFuture.failedFuture(error);}
        }
        BackendScheduler.requirePlayer(player);
        try {
            if(transfer.reason()!=Custody.Reason.DEATH) {
                String origin=player.getPersistentDataContainer().get(departure,PersistentDataType.STRING);
                Point point=origin==null?null:com.earthpol.siege.control.Protocol.JSON.fromJson(origin,Point.class);
                return safeOrFallback(point==null?null:point.location());
            }
            UUID id=transfer.deathId(),playerId=player.getUniqueId();Resolution prior=resolutions.load(id).orElse(null);
            if(prior!=null) {
                if(!prior.playerId().equals(playerId) || !prior.resolved())throw new IOException("Respawn hook has an uncertain receipt; reconciliation required");
                return safeOrFallback(prior.location().location());
            }
            Location block=player.getRespawnLocation(false);
            Object handle=player.getClass().getMethod("getHandle").invoke(player);
            Object config=handle.getClass().getMethod("getRespawnConfig").invoke(handle);
            CompletionStage<Normal> normal=block==null || config==null
                    ?CompletableFuture.completedFuture(new Normal(null,false,false,block!=null,null))
                    :region(block,()->nativeRespawn(block,config));
            return normal.thenCompose(facts->safeOrFallback(facts.location()).thenCompose(target-> {
                try{resolutions.save(id,new Resolution(playerId,false,Point.of(target)));}
                catch(IOException error){return CompletableFuture.failedFuture(error);}
                CompletionStage<Void> charged=facts.anchorBlock()==null?CompletableFuture.completedFuture(null)
                        :region(facts.anchorBlock(),()-> {
                            var anchorBlock=facts.anchorBlock().getBlock();
                            if(!(anchorBlock.getBlockData() instanceof org.bukkit.block.data.type.RespawnAnchor anchor) || anchor.getCharges()<=0)
                                throw new IOException("Respawn anchor changed after its resolution intent");
                            anchor.setCharges(anchor.getCharges()-1);anchorBlock.setBlockData(anchor,false);return null;
                        });
                return charged.thenCompose(ignored->entity(player,()-> {
                    var standard=new PlayerRespawnEvent(player,target,facts.bed(),facts.anchor(),facts.missing(),PlayerRespawnEvent.RespawnReason.DEATH);
                    Bukkit.getPluginManager().callEvent(standard);
                    var event=new SiegeRespawnResolveEvent(player,id,standard.getRespawnLocation());Bukkit.getPluginManager().callEvent(event);
                    return event.getRespawnLocation().clone();
                })).thenCompose(this::safe).thenApply(selected-> {
                    if(selected==null)throw new IllegalStateException("Respawn policy returned an unsafe location");
                    try{resolutions.save(id,new Resolution(playerId,true,Point.of(selected)));return selected;}
                    catch(IOException error){throw new java.util.concurrent.CompletionException(error);}
                });
            }));
        }catch(Exception error){return CompletableFuture.failedFuture(error);}
    }

    /** Config is captured from the entity owner; vanilla destination-block checks run on the target region. */
    private Normal nativeRespawn(Location block,Object config)throws Exception {
        ClassLoader loader=Bukkit.getServer().getClass().getClassLoader();
        Class<?> serverPlayer=Class.forName("net.minecraft.server.level.ServerPlayer",true,loader);
        Class<?> level=Class.forName("net.minecraft.server.level.ServerLevel",true,loader);
        Class<?> respawnConfig=Class.forName("net.minecraft.server.level.ServerPlayer$RespawnConfig",true,loader);
        Object world=block.getWorld().getClass().getMethod("getHandle").invoke(block.getWorld());
        Optional<?> found=(Optional<?>)serverPlayer.getMethod("findRespawnAndUseSpawnBlock",level,respawnConfig,boolean.class)
                .invoke(null,world,config,false);
        if(found.isEmpty())return new Normal(null,false,false,true,null);
        Object result=found.get(),position=result.getClass().getMethod("position").invoke(result);
        double x=(double)position.getClass().getField("x").get(position),y=(double)position.getClass().getField("y").get(position),z=(double)position.getClass().getField("z").get(position);
        float yaw=(float)result.getClass().getMethod("yaw").invoke(result),pitch=block.getPitch();
        try{pitch=(float)result.getClass().getMethod("pitch").invoke(result);}catch(NoSuchMethodException ignored){ }
        boolean bed=(boolean)result.getClass().getMethod("isBedSpawn").invoke(result);
        boolean anchor=(boolean)result.getClass().getMethod("isAnchorSpawn").invoke(result);
        return new Normal(new Location(block.getWorld(),x,y,z,yaw,pitch),bed,anchor,false,anchor?block.clone():null);
    }
    private CompletionStage<Location> safeOrFallback(Location location) {
        return safe(location).thenCompose(safe->safe!=null?CompletableFuture.completedFuture(safe):fallbackAsync()).thenApply(safe-> {
            if(safe==null)throw new IllegalStateException("No safe Towny return location is available");return safe;
        });
    }
    private CompletionStage<Location> fallbackAsync() {
        CompletableFuture<Location> spawn=new CompletableFuture<>();
        BackendScheduler.global(plugin,()->spawn.complete(Bukkit.getWorlds().isEmpty()?null:Bukkit.getWorlds().getFirst().getSpawnLocation()));
        return spawn.thenCompose(this::safe);
    }
    private CompletionStage<Location> safe(Location location) {
        return SafeArrival.nearAsync(plugin,location);
    }
    private <T> CompletionStage<T> region(Location location,Callable<T> action) {
        var loads=new ArrayList<CompletableFuture<?>>();int cx=location.getBlockX()>>4,cz=location.getBlockZ()>>4;
        for(int x=cx-1;x<=cx+1;x++)for(int z=cz-1;z<=cz+1;z++)loads.add(location.getWorld().getChunkAtAsync(x,z,true));
        return CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)).thenCompose(ignored-> {
            CompletableFuture<T> result=new CompletableFuture<>();
            BackendScheduler.region(plugin,location,()-> {try{result.complete(action.call());}catch(Exception error){result.completeExceptionally(error);}});
            return result;
        });
    }
    private <T> CompletionStage<T> entity(Player player,Callable<T> action) {
        CompletableFuture<T> result=new CompletableFuture<>();
        BackendScheduler.player(plugin,player,()-> {try{result.complete(action.call());}catch(Exception error){result.completeExceptionally(error);}},
                ()->result.completeExceptionally(new IllegalStateException("Player retired during respawn resolution")));
        return result;
    }
    void departing(Player player) {
        Location at = SafeArrival.near(player.getLocation());
        if (at == null) throw new IllegalStateException("Departure has no safe return location");
        player.getPersistentDataContainer().set(departure, PersistentDataType.STRING,
                com.earthpol.siege.control.Protocol.JSON.toJson(Point.of(at)));
        player.saveData();
    }
    Location resolve(Player player, Custody.Transfer transfer) {
        if (transfer.reason() != Custody.Reason.DEATH) {
            String origin = player.getPersistentDataContainer().get(departure, PersistentDataType.STRING);
            if (origin != null) {
                var point = com.earthpol.siege.control.Protocol.JSON.fromJson(origin, Point.class);
                Location safe = point == null ? null : SafeArrival.near(point.location());
                if (safe != null) return safe;
            }
            return fallback();
        }
        try {
            UUID id = transfer.deathId();
            Resolution prior = resolutions.load(id).orElse(null);
            if (prior != null) {
                if (!prior.playerId().equals(player.getUniqueId()) || !prior.resolved())
                    throw new IllegalStateException("Respawn hook has an uncertain receipt; reconciliation required");
                Location safe = SafeArrival.near(prior.location().location());
                return safe == null ? fallback() : safe;
            }
            Location normal = player.getRespawnLocation();
            Location spawnBlock = player.getRespawnLocation(false);
            org.bukkit.block.Block anchorBlock = null;
            boolean bedSpawn = false;
            if (normal != null && spawnBlock != null) {
                var block = spawnBlock.getBlock();
                bedSpawn = block.getWorld().isBedWorks() && block.getBlockData() instanceof org.bukkit.block.data.type.Bed;
                if (block.getWorld().isRespawnAnchorWorks() && block.getBlockData() instanceof org.bukkit.block.data.type.RespawnAnchor anchor
                        && anchor.getCharges() > 0) anchorBlock = block;
            }
            Location target = SafeArrival.near(normal);
            if (target == null) target = fallback();
            if (target == null) throw new IllegalStateException("No safe normal respawn location is available");
            resolutions.save(id, new Resolution(player.getUniqueId(), false, Point.of(target)));
            // The intent precedes this main-owned block mutation; an uncertain retry never consumes twice.
            if (anchorBlock != null) {
                var anchor = (org.bukkit.block.data.type.RespawnAnchor) anchorBlock.getBlockData();
                anchor.setCharges(anchor.getCharges() - 1);
                anchorBlock.setBlockData(anchor, false);
            }
            // Resolve existing Towny/respawn-plugin hooks without killing the player or generating another drop set.
            var standard = new PlayerRespawnEvent(player, target, bedSpawn, anchorBlock != null, normal == null && spawnBlock != null,
                    PlayerRespawnEvent.RespawnReason.DEATH);
            Bukkit.getPluginManager().callEvent(standard);
            var event = new SiegeRespawnResolveEvent(player, id, standard.getRespawnLocation());
            Bukkit.getPluginManager().callEvent(event);
            target = SafeArrival.near(event.getRespawnLocation());
            if (target == null) throw new IllegalStateException("Respawn policy returned an unsafe location");
            resolutions.save(id, new Resolution(player.getUniqueId(), true, Point.of(target)));
            return target;
        } catch (IOException error) { throw new IllegalStateException("Cannot persist normal respawn resolution", error); }
    }
    private Location fallback() {
        return Bukkit.getWorlds().isEmpty() ? null : SafeArrival.near(Bukkit.getWorlds().getFirst().getSpawnLocation());
    }
    @Override public void close() throws IOException { resolutions.close(); }
}
