package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;

/** Checks online players on their owner threads; never loads or enumerates world chunks. */
final class NearbySiegeInvitations implements Listener, AutoCloseable {
    private record Key(UUID player, UUID siege) { }
    private final JavaPlugin plugin;
    private final double radius;
    private final long cooldown;
    private final BiFunction<UUID, Protocol.SiegeView, CompletionStage<Boolean>> eligible;
    private final Map<Key, Long> lastPrompt = new ConcurrentHashMap<>();
    private final Map<UUID, Long> nextCheck = new ConcurrentHashMap<>();
    private final Set<Key> checking = ConcurrentHashMap.newKeySet();
    private final ScheduledTask task;
    private volatile List<Protocol.SiegeView> views = List.of();
    private volatile boolean closed;

    NearbySiegeInvitations(JavaPlugin plugin, double radius, long cooldown,
                           BiFunction<UUID, Protocol.SiegeView, CompletionStage<Boolean>> eligible) {
        this.plugin = plugin; this.radius = radius; this.cooldown = cooldown; this.eligible = eligible;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        task = BackendScheduler.periodicGlobal(plugin, () -> {
            if (views.isEmpty()) return;
            for (Player player : plugin.getServer().getOnlinePlayers())
                BackendScheduler.player(plugin, player, () -> consider(player), () -> { });
        }, 20, 100);
    }
    void publish(List<Protocol.SiegeView> current) {
        views = current.stream().filter(BridgeCommandUi::joinable).filter(view -> view.runtimeState() != null
                && view.runtimeState().phase() == SiegeEngine.Phase.BATTLE).toList();
        Set<UUID> active = views.stream().map(view -> view.definition().siegeId()).collect(java.util.stream.Collectors.toSet());
        lastPrompt.keySet().removeIf(key -> !active.contains(key.siege()));
    }
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void moved(PlayerMoveEvent event) {
        Location to = event.getTo();
        if (to != null && (event.getFrom().getBlockX() != to.getBlockX() || event.getFrom().getBlockZ() != to.getBlockZ()
                || !event.getFrom().getWorld().equals(to.getWorld()))) consider(event.getPlayer());
    }
    @EventHandler public void quit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId(); nextCheck.remove(id);
        lastPrompt.keySet().removeIf(key -> key.player().equals(id));
    }
    private void consider(Player player) {
        if (closed || views.isEmpty()) return;
        long now = System.currentTimeMillis(); UUID id = player.getUniqueId();
        if (now < nextCheck.getOrDefault(id, 0L)) return;
        nextCheck.put(id, now + 2_000);
        Location location = player.getLocation();
        for (var view : views) {
            var definition = view.definition();
            if (!near(location.getWorld().getUID(), location.getX(), location.getZ(), definition, radius)) continue;
            Key key = new Key(id, definition.siegeId());
            if (now - lastPrompt.getOrDefault(key, 0L) < cooldown || !checking.add(key)) continue;
            try {
                eligible.apply(id, view).whenComplete((allowed, error) -> {
                    if (closed) { checking.remove(key); return; }
                    BackendScheduler.player(plugin, player, () -> {
                        try {
                            Location current = player.getLocation();
                            if (error != null || !Boolean.TRUE.equals(allowed)
                                    || views.stream().noneMatch(active -> active.definition().siegeId().equals(key.siege()))
                                    || !near(current.getWorld().getUID(), current.getX(), current.getZ(), definition, radius)) return;
                            lastPrompt.put(key, System.currentTimeMillis());
                            boolean battle = view.runtimeState() != null && view.runtimeState().phase() == SiegeEngine.Phase.BATTLE;
                            SiegeMessages.send(player, Component.text("Siege of " + definition.townName() + ": ", NamedTextColor.GOLD)
                                    .append(Component.text(battle ? "your battle is active. " : "your siege instance is ready. ", NamedTextColor.WHITE))
                                    .append(BridgeCommandUi.run(battle ? "Join battle" : "Enter siege", "/stb enter " + definition.siegeId(),
                                            "Travel with your current equipment; remaining loot returns with you")));
                        } finally { checking.remove(key); }
                    }, () -> checking.remove(key));
                });
            } catch (RuntimeException error) { checking.remove(key); }
        }
    }
    static boolean near(UUID world, double x, double z, Protocol.Definition siege, double radius) {
        if (!siege.snapshot().bounds().worldId().equals(world)) return false;
        double dx = x - (siege.bannerX() + .5), dz = z - (siege.bannerZ() + .5);
        return dx * dx + dz * dz <= radius * radius;
    }
    @Override public void close() {
        closed = true; task.cancel(); HandlerList.unregisterAll(this); views = List.of();
        lastPrompt.clear(); nextCheck.clear(); checking.clear();
    }
}
