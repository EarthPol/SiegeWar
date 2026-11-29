package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SafeArrival;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Canvas fires this async event before loading the initial seven-by-seven login chunk area. */
final class WorkerInitialSpawn implements Listener {
    private static final String EVENT = "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent";
    private final JavaPlugin plugin;
    private final InstanceManager manager;
    private final Method spawn, replace, connection, profile, identity;
    private volatile Location lobby;

    private WorkerInitialSpawn(JavaPlugin plugin, InstanceManager manager, Class<? extends Event> event) throws ReflectiveOperationException {
        this.plugin=plugin;this.manager=manager;
        spawn=event.getMethod("getSpawnLocation");replace=event.getMethod("setSpawnLocation",Location.class);
        connection=event.getMethod("getConnection");profile=connection.getReturnType().getMethod("getProfile");
        identity=profile.getReturnType().getMethod("getId");
    }

    static void register(JavaPlugin plugin, InstanceManager manager) {
        try {
            Class<? extends Event> type=Class.forName(EVENT,false,Bukkit.getServer().getClass().getClassLoader()).asSubclass(Event.class);
            var listener=new WorkerInitialSpawn(plugin,manager,type);
            plugin.getServer().getPluginManager().registerEvent(type,listener,EventPriority.LOWEST,
                    (ignored,event)->listener.initial(event),plugin);
            BackendScheduler.global(plugin,listener::prepareLobby);
        } catch(ReflectiveOperationException error) {
            throw new IllegalStateException("Pinned Canvas pre-login spawn event is unavailable",error);
        }
    }

    private void prepareLobby() {
        BackendScheduler.requireGlobal();
        String configured=plugin.getConfig().getString("lobby-world","");
        World world=configured==null||configured.isBlank()?Bukkit.getWorlds().stream()
                .filter(candidate->manager.byWorld(candidate).isEmpty()&&!nativeInstance(candidate.getName())).findFirst().orElse(null)
                :Bukkit.getWorld(configured);
        if(world==null||manager.byWorld(world).isPresent()||nativeInstance(world.getName())) {
            plugin.getLogger().warning("No unmanaged worker lobby is available for initial login");return;
        }
        SafeArrival.nearAsync(plugin,world.getSpawnLocation()).thenCompose(safe->{
            if(safe==null)return CompletableFuture.<Location>completedFuture(null);
            // Prepare precisely the radius used by Canvas's initial player chunk loader once, off the login path.
            var chunks=new ArrayList<CompletableFuture<?>>();int x=safe.getBlockX()>>4,z=safe.getBlockZ()>>4;
            for(int dz=-3;dz<=3;dz++)for(int dx=-3;dx<=3;dx++)chunks.add(world.getChunkAtAsync(x+dx,z+dz,true));
            return CompletableFuture.allOf(chunks.toArray(CompletableFuture[]::new)).thenApply(ignored->safe);
        }).whenComplete((safe,error)->{
            if(error!=null||safe==null) {
                plugin.getLogger().warning("Worker initial login lobby preparation is unavailable");return;
            }
            if(plugin.isEnabled()) {
                lobby=safe.clone();
                plugin.getLogger().info("[siege-transfer] initial-login-lobby ready world="+world.getName()
                        +" x="+safe.getBlockX()+" y="+safe.getBlockY()+" z="+safe.getBlockZ());
            }
        });
    }

    private void initial(Event event) throws EventException {
        try {
            Location original=(Location)spawn.invoke(event);
            World world=original==null?null:original.getWorld();
            boolean managed=world!=null&&(manager.byWorld(world).isPresent()||nativeInstance(world.getName()));
            Location target=resolve(original,managed,lobby);
            if(target==null)return;
            replace.invoke(event,target);
            Object id=identity.invoke(profile.invoke(connection.invoke(event)));
            plugin.getLogger().info("[siege-transfer] initial-spawn player="+id+" from="+world.getName()
                    +"@"+original.getBlockX()+","+original.getBlockZ()+" to="+target.getWorld().getName()
                    +"@"+target.getBlockX()+","+target.getBlockZ());
        } catch(ReflectiveOperationException error) {throw new EventException(error);}
    }

    /** No world, player, chunk or inventory mutation occurs on the async configuration callback. */
    static Location resolve(Location proposed, boolean managed, Location cachedLobby) {
        if(managed||proposed==null||proposed.getWorld()==null||cachedLobby==null||cachedLobby.getWorld()==null)return null;
        return cachedLobby.clone();
    }

    private static boolean nativeInstance(String world) {
        if(!world.startsWith("siege_"))return false;
        try {UUID.fromString(world.substring(6));return true;}catch(IllegalArgumentException ignored){return false;}
    }
}
