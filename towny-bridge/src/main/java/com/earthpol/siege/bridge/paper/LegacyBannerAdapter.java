package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.api.TownySiegeApi.Declaration;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.gmail.goosius.siegewar.events.SiegeInstanceTakeoverEvent;
import com.gmail.goosius.siegewar.objects.SiegeCamp;
import com.palmergames.bukkit.towny.object.Nation;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.logging.Level;

/** Converts validated native banners into one durable remote intent, without running native settlement. */
final class LegacyBannerAdapter implements Listener, AutoCloseable {
    /** The camp is evidence of the native validation; consume its live Towny fields on the global scheduler. */
    record Request(Declaration declaration, SiegeCamp camp) { }
    record Reservation(Declaration declaration, boolean complete, String error) { }
    record Selection(Reservation reservation, boolean created) { }

    /** Target keys survive restarts and failures, so another banner cannot create a second remote siege. */
    static final class Reservations implements AutoCloseable {
        private final AtomicJsonStore<Reservation> store;
        private final Map<UUID, Reservation> targets;
        private IOException unavailable;

        Reservations(Path directory) throws IOException {
            store = new AtomicJsonStore<>(directory, Reservation.class);
            try {
                targets = new LinkedHashMap<>(store.loadAll());
                for (var entry : targets.entrySet())
                    if (!entry.getKey().equals(entry.getValue().declaration().townId()))
                        throw new IOException("Banner reservation target does not match its durable key");
            } catch (IOException | RuntimeException error) {
                store.close();
                throw error;
            }
        }

        synchronized Selection reserve(Declaration proposed) throws IOException {
            if (unavailable != null) throw new IOException("Banner reservation storage requires reconciliation", unavailable);
            Reservation existing = targets.get(proposed.townId());
            if (existing != null && !existing.complete()) return new Selection(existing, false);
            Reservation reservation = new Reservation(proposed, false, "");
            save(reservation);
            return new Selection(reservation, true);
        }

        synchronized void failed(UUID declarationId, String error) throws IOException {
            for (Reservation value : targets.values()) {
                if (value.declaration().declarationId().equals(declarationId)) {
                    save(new Reservation(value.declaration(), value.complete(), error));
                    return;
                }
            }
        }

        synchronized void complete(UUID declarationId) throws IOException {
            for (Reservation value : targets.values()) {
                if (value.declaration().declarationId().equals(declarationId)) {
                    if (value.complete()) return;
                    save(new Reservation(value.declaration(), true, value.error()));
                    return;
                }
            }
        }

        private void save(Reservation reservation) throws IOException {
            UUID town = reservation.declaration().townId();
            try { store.save(town, reservation); }
            catch (IOException error) { unavailable = error; throw error; }
            targets.put(town, reservation);
        }

        @Override public void close() throws IOException { store.close(); }
    }

    private final JavaPlugin plugin;
    private final Executor io;
    private final Function<Request, CompletionStage<UUID>> submit;
    private final CompletableFuture<Reservations> reservations;
    private volatile boolean stopping;

    /** Instantiate only while banner automation is enabled and the native SiegeWar hook is available. */
    LegacyBannerAdapter(JavaPlugin plugin, Path directory, Executor io,
                        Function<Request, CompletionStage<UUID>> submit) {
        this.plugin = Objects.requireNonNull(plugin);
        this.io = Objects.requireNonNull(io);
        this.submit = Objects.requireNonNull(submit);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        CompletableFuture<Reservations> opening;
        try {
            opening = CompletableFuture.supplyAsync(() -> {
                try { return new Reservations(directory); }
                catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
            }, io);
        } catch (RuntimeException error) {
            opening = CompletableFuture.failedFuture(error);
        }
        reservations = opening;
        reservations.whenComplete((ignored, error) -> {
            if (error != null) plugin.getLogger().log(Level.SEVERE,
                    "Cannot open native banner reservations; remote banner starts remain blocked", error);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void banner(SiegeInstanceTakeoverEvent event) {
        if (event.isHandled()) return;
        // Claim first: exceptions, capture failures and shutdown cannot fall back to native charges or gameplay.
        event.claim().takeOver(this);
        SiegeCamp camp = event.getCamp();
        Player player = camp.getPlayer();
        try {
            if (stopping) throw new IllegalStateException("Remote banner controller is stopping");
            if (!(camp.getAttacker() instanceof Nation attacker))
                throw new IllegalStateException("A remote siege needs an attacking nation");
            var banner = camp.getBannerBlock().getLocation();
            UUID actor = player == null ? UUID.nameUUIDFromBytes(("native-siege-addon:" + camp.getSiegeTypeId())
                    .getBytes(StandardCharsets.UTF_8)) : player.getUniqueId();
            Declaration proposed = new Declaration(UUID.randomUUID(), actor, camp.getTargetTown().getUUID(),
                    attacker.getUUID(), camp.getSiegeTypeId().toString(), banner.getWorld().getUID(),
                    banner.getBlockX(), banner.getBlockY(), banner.getBlockZ(), camp.getBattleSessionsRequired(), camp.getCustomData());
            reservations.thenApplyAsync(state -> {
                try { return state.reserve(proposed); }
                catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
            }, io).whenComplete((selection, error) -> {
                if (error != null) { failure(player, proposed.declarationId(), error); return; }
                Declaration declaration = selection.reservation().declaration();
                if (!selection.created()) {
                    message(player, Component.text("This town already has a remote banner request. ", NamedTextColor.YELLOW)
                            .append(BridgeCommandUi.run("Status", "/stb status " + declaration.declarationId(), "Inspect the existing request")));
                    if (!selection.reservation().error().isBlank())
                        message(player, BridgeCommandUi.error(selection.reservation().error()));
                    return;
                }
                try {
                    BackendScheduler.global(plugin, () -> {
                        try {
                            if (stopping) throw new IllegalStateException("Remote banner controller is stopping");
                            submit.apply(new Request(declaration, camp)).whenComplete((id, submitError) -> {
                                if (submitError != null) { failure(player, declaration.declarationId(), submitError); return; }
                                message(player, Component.text("Siege snapshot captured. Preparing the battle instance… ", NamedTextColor.GOLD)
                                        .append(BridgeCommandUi.run("Status", "/stb status " + declaration.declarationId(), "View provisioning progress")));
                            });
                        } catch (RuntimeException submitError) { failure(player, declaration.declarationId(), submitError); }
                    });
                } catch (RuntimeException schedulingError) { failure(player, declaration.declarationId(), schedulingError); }
            });
        } catch (RuntimeException error) { failure(player, null, error); }
    }

    /** Call only after the remote siege is closed and its settlement has been applied. */
    CompletionStage<Void> complete(UUID declarationId) {
        return reservations.thenAcceptAsync(state -> {
            try { state.complete(declarationId); }
            catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
        }, io);
    }

    private void failure(Player player, UUID id, Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        String detail = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        plugin.getLogger().log(Level.WARNING, "Remote banner request failed" + (id == null ? "" : " " + id), error);
        if (id != null) reservations.thenAcceptAsync(state -> {
            try { state.failed(id, detail); }
            catch (IOException failure) { plugin.getLogger().log(Level.SEVERE, "Cannot retain failed banner request " + id, failure); }
        }, io);
        message(player, BridgeCommandUi.error("Remote siege could not start: " + detail
                + ". The banner request has not started a legacy siege."));
    }

    private void message(Player player, Component message) {
        if (stopping || player == null) return;
        try { BackendScheduler.player(plugin, player, () -> player.sendMessage(message), () -> { }); }
        catch (RuntimeException error) { plugin.getLogger().log(Level.FINE, "Cannot deliver banner status", error); }
    }

    @Override public void close() {
        stopping = true;
        HandlerList.unregisterAll(this);
        reservations.whenComplete((state, ignored) -> {
            if (state == null) return;
            try { state.close(); }
            catch (IOException error) { plugin.getLogger().log(Level.WARNING, "Cannot close banner reservations", error); }
        });
    }
}
