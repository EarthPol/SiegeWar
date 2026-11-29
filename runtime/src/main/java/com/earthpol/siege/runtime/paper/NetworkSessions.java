package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.SiegeEngine.Scope;
import com.earthpol.siege.transfer.paper.PaperCustody;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Coordinator-owned sessions never clear equipment or fall back to a local lobby. */
final class NetworkSessions extends SandboxSessions {
    private final InstanceManager manager;
    private final JavaPlugin plugin;
    private final Map<UUID, UUID> arrivals = new java.util.concurrent.ConcurrentHashMap<>();
    private PaperCustody custody;

    NetworkSessions(JavaPlugin plugin, InstanceManager manager) { super(plugin, manager); this.manager = manager; this.plugin = plugin; }
    void custody(PaperCustody value) { custody = value; }
    void arriving(Player player, UUID siegeId) { arrivals.put(player.getUniqueId(), siegeId); }
    void arrived(Player player) { arrivals.remove(player.getUniqueId()); }
    void closeSiege(UUID siegeId) { if(custody!=null)custody.closeSiege(siegeId); }
    boolean closing(UUID siegeId) {
        return custody!=null && custody.closingSiege(siegeId)
                || manager.byId(siegeId).filter(instance -> instance.engine().phase()==com.earthpol.siege.runtime.core.SiegeEngine.Phase.RETURN_ONLY).isPresent();
    }
    boolean receiving(Player player,UUID siegeId) { return custody!=null && custody.receiving(player,siegeId); }

    @Override public boolean networked() { return true; }
    @Override public boolean join(Player player, InstanceManager.Managed instance) {
        SiegeMessages.send(player, "Enter this siege from Towny so your equipment transfers safely.");
        SiegeMessages.send(player, RuntimeCommandUi.copy("Copy Towny entry", "/stb enter " + instance.id()).appendSpace()
                .append(RuntimeCommandUi.run("Status", "/sr status " + instance.id(), "Inspect this siege"))
                .appendSpace().append(RuntimeCommandUi.copy(instance.id())));
        return false;
    }
    @Override public boolean leave(Player player) {
        if (custody == null) { SiegeMessages.send(player, "Inventory custody is not ready. Your inventory remains protected."); return false; }
        SiegeMessages.send(player, "Returning your carried inventory to Towny...");
        custody.leave(player).whenComplete((ignored, error) -> {
            if (error != null && plugin.isEnabled()) com.earthpol.siege.transfer.paper.BackendScheduler.player(plugin, player,
                    () -> SiegeMessages.send(player, "Return is held for recovery: " + error.getMessage()), () -> { });
        });
        return true;
    }
    @Override public void reconcile(Player player) {
        if (custody != null && custody.active(player) && instance(player).isPresent()
                && !instance(player).orElseThrow().engine().allowed(player.getUniqueId(), Scope.ENTER, System.currentTimeMillis()))
            leave(player);
    }
    @Override public boolean give(Player player, org.bukkit.Material material, int amount) {
        SiegeMessages.send(player, "Bring supplies from Towny; generated sandbox items are disabled for network custody.");
        return false;
    }
    @Override public boolean active(Player player) {
        var instance = instance(player);
        return custody != null && custody.active(player) && manager.executionReady() && instance.isPresent()
                && !instance.get().failed() && instance.get().world() != null
                && instance.get().world().equals(player.getWorld())
                && instance.get().engine().allowed(player.getUniqueId(), Scope.ENTER, System.currentTimeMillis());
    }
    @Override Optional<InstanceManager.Managed> instance(Player player) {
        UUID id = sessionId(player);
        return id == null ? Optional.empty() : manager.byId(id);
    }
    @Override boolean allowed(Player player, Scope scope) {
        return active(player) && instance(player).orElseThrow().engine().allowed(player.getUniqueId(), scope, System.currentTimeMillis());
    }
    @Override boolean entering(Player player, InstanceManager.Managed instance) {
        return manager.executionReady() && custody != null && custody.moving(player)
                && instance.id().equals(arrivals.get(player.getUniqueId()))
                && !instance.failed() && instance.world() != null
                && (instance.engine().allowed(player.getUniqueId(), Scope.ENTER, System.currentTimeMillis())
                || closing(instance.id()) && receiving(player,instance.id()));
    }
    @Override boolean hasSession(Player player) { return sessionId(player) != null; }
    @Override UUID sessionId(Player player) { return custody == null ? null : custody.siege(player).orElse(null); }
    @Override void beginReturn(Player player) { leave(player); }
    @Override public Location returnLocation(Player player) { return null; }
}
