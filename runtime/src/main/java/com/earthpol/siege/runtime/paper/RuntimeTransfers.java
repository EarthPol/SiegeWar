package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine.Phase;
import com.earthpol.siege.runtime.core.SiegeEngine.Scope;
import com.earthpol.siege.runtime.core.SiegeEngine.Side;
import com.earthpol.siege.transfer.paper.PaperCustody;
import com.earthpol.siege.transfer.paper.SafeArrival;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.URI;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

final class RuntimeTransfers {
    private RuntimeTransfers() {}

    static PaperCustody create(JavaPlugin plugin, InstanceManager manager, NetworkSessions sessions) throws IOException {
        String workerId = System.getenv("SIEGE_WORKER_ID");
        if (workerId == null || workerId.isBlank()) workerId = plugin.getConfig().getString("worker.id");
        String token = System.getenv(plugin.getConfig().getString("worker.token-environment", "SIEGE_WORKER_TOKEN"));
        var client = new ControlClient(URI.create(plugin.getConfig().getString("worker.coordinator-url")), token);
        var supplies = new PlayerSupplies(plugin);
        var requiredAdapters = new java.util.HashSet<>(plugin.getConfig().getStringList("transfers.required-state-adapters"));
        requiredAdapters.add("paper:standard-v1");
        return new PaperCustody(plugin, new PaperCustody.Settings(Custody.Kind.WORKER, workerId,
                plugin.getDataFolder().toPath().resolve("custody"), 20, requiredAdapters), client, new PaperCustody.Hooks() {
            @Override public boolean importMutatesWorld() { return false; }
            @Override public boolean exportMutatesWorld() { return false; }
            @Override public boolean validateEntry(Player player, UUID siegeId) {
                return manager.ready() && manager.executionReady() && manager.byId(siegeId).filter(instance ->
                        !instance.failed() && instance.world() != null && manager.networkEligible(instance)
                                && (instance.engine().allowed(player.getUniqueId(), Scope.ENTER, System.currentTimeMillis())
                                || sessions.closing(siegeId) && sessions.receiving(player,siegeId))).isPresent();
            }
            @Override public Location entryLocation(Player player, UUID siegeId) {
                if (com.earthpol.siege.transfer.paper.BackendScheduler.regionized())
                    throw new IllegalStateException("Canvas arrivals require the asynchronous region resolver");
                if (!validateEntry(player, siegeId)) throw new IllegalStateException("Instance admission is unavailable");
                var instance = manager.byId(siegeId).orElseThrow(); var metadata = instance.metadata();
                Location location = SafeArrival.near(new Location(instance.world(), metadata.bannerX() + 2.5,
                        metadata.bannerY() + 1, metadata.bannerZ() + .5));
                if (location == null || !manager.withinSnapshot(instance, location))
                    throw new IllegalStateException("No safe instance arrival inside snapshot bounds");
                sessions.arriving(player, siegeId);
                return location;
            }
            @Override public CompletionStage<Location> entryLocationAsync(Player player, UUID siegeId) {
                if (!validateEntry(player, siegeId)) return CompletableFuture.failedFuture(new IllegalStateException("Instance admission is unavailable"));
                var instance = manager.byId(siegeId).orElseThrow(); var metadata = instance.metadata();
                return SafeArrival.nearAsync(plugin, new Location(instance.world(), metadata.bannerX() + 2.5,
                        metadata.bannerY() + 1, metadata.bannerZ() + .5)).thenApply(location -> {
                    if (location == null || !manager.withinSnapshot(instance, location))
                        throw new IllegalStateException("No safe instance arrival inside snapshot bounds");
                    sessions.arriving(player, siegeId);
                    return location;
                });
            }
            @Override public Location returnLocation(Player player, Custody.Reason reason) {
                throw new IllegalStateException("A siege worker cannot resolve a Towny return location");
            }
            @Override public void beforeExport(Player player, Custody.Reason reason, UUID siegeId) {
                if (siegeId == null) throw new IllegalStateException("Missing instance custody");
                for (var item : player.getInventory().getContents()) supplies.export(item, siegeId);
                supplies.export(player.getItemOnCursor(), siegeId);
                manager.byId(siegeId).ifPresent(instance -> instance.engine().removePlayer(player.getUniqueId()));
            }
            @Override public void afterImport(Player player, UUID siegeId) {
                if (siegeId == null) throw new IllegalStateException("Worker import requires an instance");
                var contents = player.getInventory().getContents();
                for (int i = 0; i < contents.length; i++) contents[i] = supplies.mark(contents[i], siegeId);
                player.getInventory().setContents(contents);
                player.setItemOnCursor(supplies.mark(player.getItemOnCursor(), siegeId));
            }
            @Override public void activated(Player player, UUID siegeId) { sessions.arrived(player); }
            @Override public void deactivated(Player player, UUID siegeId) {
                BattlePresentation.remove(player);
                sessions.arrived(player);
                if (siegeId != null) manager.byId(siegeId).ifPresent(instance -> {
                    instance.engine().removePlayer(player.getUniqueId()); manager.changed(instance);
                });
            }
            @Override public void death(PlayerDeathEvent event, UUID deathId, UUID siegeId) {
                Player player = event.getEntity();
                if (siegeId != null) manager.byId(siegeId).ifPresent(instance -> {
                    var engine = instance.engine();
                    long now = System.currentTimeMillis();
                    boolean inZone = manager.deathScoresAt(instance, player.getLocation());
                    Side side;
                    boolean scored, activeZone;
                    int points, projectedBalance;
                    synchronized (engine) {
                        var before = engine.snapshot();
                        side = engine.side(player.getUniqueId(), now);
                        scored = engine.recordDeath(deathId, player.getUniqueId(), now, inZone);
                        engine.removePlayer(player.getUniqueId());
                        var after = scored ? engine.snapshot() : before;
                        points = side == Side.ATTACKERS ? after.defenderPoints() - before.defenderPoints()
                                : after.attackerPoints() - before.attackerPoints();
                        activeZone = inZone && before.phase() != Phase.RETURN_ONLY && before.phase() != Phase.RECOVERY_REQUIRED;
                        projectedBalance = engine.projectedSiegeBalance();
                    }
                    var rules = manager.combatRules(instance);
                    if (rules != null)
                        NativeDeathInventory.apply(event, rules, manager.townyView(instance), activeZone, side, projectedBalance);
                    if(scored&&manager.definition(instance)!=null&&instance.world()!=null){
                        var definition=manager.definition(instance);var context=manager.townyContext(siegeId).orElse(null);
                        String dead=player.getName(),killer=player.getKiller()==null?null:player.getKiller().getName();
                        for(Player viewer:instance.world().getPlayers())com.earthpol.siege.transfer.paper.BackendScheduler.player(plugin,viewer,()->{
                            if(viewer.getWorld().equals(instance.world()))BattlePresentation.death(viewer,definition,context,deathId,dead,killer,side,points);
                        },()->{});
                    }
                });
            }
            @Override public CompletionStage<Void> checkpoint(Player player) {
                UUID siege = sessions.sessionId(player);
                return siege == null ? CompletableFuture.completedFuture(null)
                        : manager.byId(siege).map(manager::changed).orElseGet(() -> CompletableFuture.failedFuture(
                                new IllegalStateException("Current instance checkpoint is missing")));
            }
        });
    }
}
