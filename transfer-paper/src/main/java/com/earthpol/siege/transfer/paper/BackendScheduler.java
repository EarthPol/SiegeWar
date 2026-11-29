package com.earthpol.siege.transfer.paper;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.Objects;

/** Ownership-aware scheduler APIs supported by both Paper and region-threaded forks. No async-thread fallback. */
public final class BackendScheduler {
    private static final boolean REGIONIZED=present("io.papermc.paper.threadedregions.RegionizedServer");
    private BackendScheduler() { }

    public static ScheduledTask global(Plugin plugin,Runnable task) {
        return Bukkit.getGlobalRegionScheduler().run(plugin,ignored->task.run());
    }
    public static ScheduledTask periodicGlobal(Plugin plugin,Runnable task,long initialTicks,long periodTicks) {
        return Bukkit.getGlobalRegionScheduler().runAtFixedRate(plugin,ignored->task.run(),initialTicks,periodTicks);
    }
    /** Always schedules rather than running inline, preserving post-event death/drop ordering. */
    public static ScheduledTask player(Plugin plugin,Player player,Runnable task,Runnable retired) {
        return player.getScheduler().run(plugin,ignored->task.run(),Objects.requireNonNull(retired));
    }
    public static ScheduledTask region(Plugin plugin,Location location,Runnable task) {
        return Bukkit.getRegionScheduler().run(plugin,location,ignored->task.run());
    }
    public static boolean owns(Player player) {return Bukkit.isOwnedByCurrentRegion(player);}
    public static boolean owns(Location location) {return Bukkit.isOwnedByCurrentRegion(location);}
    public static boolean globalThread() {return Bukkit.isGlobalTickThread();}
    public static boolean regionized() {return REGIONIZED;}
    public static void requireGlobal() {
        if(!globalThread())throw new IllegalStateException("Operation requires the global region scheduler");
    }
    public static void requirePlayer(Player player) {
        if(!owns(player))throw new IllegalStateException("Player state requires its owning entity scheduler");
    }
    private static boolean present(String name) {
        try{Class.forName(name,false,Bukkit.getServer().getClass().getClassLoader());return true;}
        catch(ClassNotFoundException ignored){return false;}
    }
}
