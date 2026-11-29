package com.earthpol.siege.bridge.paper;

import com.earthpol.epmcchat.api.NetworkChatApi;
import com.earthpol.siege.chat.ChatProtocol;
import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.google.gson.JsonObject;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.event.*;
import org.bukkit.event.server.ServiceRegisterEvent;
import org.bukkit.event.server.ServiceUnregisterEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.*;

/** Authenticated transport only; EPMCChat remains the single chat authority. */
final class BridgeChat implements Listener, AutoCloseable {
    private static final int CAPACITY = 4096;
    private final JavaPlugin plugin;
    private final ControlClient client;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "siege-chat-towny"); thread.setDaemon(true); return thread;
    });
    private final Map<UUID, ChatProtocol.RoutedEvent> downstream = new LinkedHashMap<>();
    private final Map<UUID, Long> queuedAt = new HashMap<>();
    private final Set<UUID> acknowledgments = ConcurrentHashMap.newKeySet();
    private final Set<UUID> inFlight = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> completed = new ConcurrentHashMap<>();
    private final Map<UUID, Route> routes = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> tails = new ConcurrentHashMap<>();
    private volatile NetworkChatApi api;
    private volatile boolean closed;
    private String lastError;
    private record Route(String workerId, long updatedAt) { }

    BridgeChat(JavaPlugin plugin, ControlClient client) { this.plugin = plugin; this.client = client; }
    void start() {
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        BackendScheduler.global(plugin, this::service);
        io.scheduleWithFixedDelay(this::exchange, 0, 250, TimeUnit.MILLISECONDS);
    }
    private void service() {
        NetworkChatApi service = plugin.getServer().getServicesManager().load(NetworkChatApi.class);
        if (service != null && service != api) plugin.getLogger().info("Cross-server chat connected to EPMCChat.");
        api = service;
    }
    @EventHandler public void registered(ServiceRegisterEvent event) {
        if (event.getProvider().getService().equals(NetworkChatApi.class)) service();
    }
    @EventHandler public void unregistered(ServiceUnregisterEvent event) {
        if (event.getProvider().getService().equals(NetworkChatApi.class)) service();
    }

    private void exchange() {
        if (closed || api == null) return;
        List<ChatProtocol.RoutedEvent> batch;
        synchronized (this) {
            long before = System.currentTimeMillis() - 3000;
            downstream.values().removeIf(routed -> {
                if (queuedAt.getOrDefault(routed.event().id(), 0L) >= before) return false;
                queuedAt.remove(routed.event().id()); return true;
            });
            batch = downstream.values().stream().limit(ChatProtocol.MAX_BATCH).toList();
        }
        List<UUID> acks = acknowledgments.stream().limit(ChatProtocol.MAX_BATCH).toList();
        try {
            var response = client.chatCall(Protocol.request(UUID.randomUUID(), "CHAT_TOWNY_EXCHANGE", null, -1,
                    Protocol.Actor.system("towny-chat"), new ChatProtocol.TownyExchange(batch, acks)));
            if (!response.accepted()) throw new IllegalStateException(response.code());
            var inbox = Protocol.read(response, ChatProtocol.TownyInbox.class);
            synchronized (this) { for (var routed : batch) { downstream.remove(routed.event().id(), routed); queuedAt.remove(routed.event().id()); } }
            acknowledgments.removeAll(acks);
            for (var routed : inbox.events()) receive(routed);
            long now = System.currentTimeMillis();
            completed.entrySet().removeIf(entry -> entry.getValue() < now - 60_000);
            for (var entry : routes.entrySet()) {
                if (entry.getValue().updatedAt() >= now - 3000) continue;
                if (routes.remove(entry.getKey(), entry.getValue())) { NetworkChatApi current = api; if (current != null) current.remove(entry.getKey()); }
            }
            lastError = null;
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (Exception error) {
            String message = error.getMessage();
            if (!Objects.equals(lastError, message)) plugin.getLogger().warning("EPMCChat transport awaiting retry: " + message);
            lastError = message;
        }
    }

    private void receive(ChatProtocol.RoutedEvent routed) {
        ChatProtocol.Event event = routed.event();
        if (completed.containsKey(event.id())) { acknowledgments.add(event.id()); return; }
        if (!inFlight.add(event.id())) return;
        NetworkChatApi current = api;
        if (current == null) { inFlight.remove(event.id()); return; }
        CompletableFuture<Void> previous = tails.getOrDefault(event.playerId(), CompletableFuture.completedFuture(null));
        CompletableFuture<Void> next = previous.handle((ignored, failure) -> null).thenCompose(ignored -> {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Chat bridge is stopping"));
            try {
                if (event.kind().equals("PRESENCE")) {
                    JsonObject body = event.body();
                    NetworkChatApi.Presence presence = new NetworkChatApi.Presence(event.playerId(), body.get("name").getAsString(),
                            UUID.fromString(body.get("world").getAsString()), body.get("x").getAsDouble(), body.get("y").getAsDouble(),
                            body.get("z").getAsDouble(), body.get("locale").getAsString());
                    routes.put(event.playerId(), new Route(routed.workerId(), System.currentTimeMillis()));
                    return current.refresh(presence, this::delivery).thenAccept(state ->
                            enqueue(routed.workerId(), new ChatProtocol.Event(UUID.randomUUID(), event.playerId(), "STATE",
                                    Protocol.JSON.toJsonTree(state).getAsJsonObject()))).toCompletableFuture();
                }
                Route route = routes.get(event.playerId());
                if (route == null || !route.workerId().equals(routed.workerId()) || System.currentTimeMillis() - route.updatedAt() > 3000)
                    return CompletableFuture.failedFuture(new IllegalStateException("Remote chat presence expired"));
                return current.execute(event.id(), event.playerId(), event.kind(), event.body().get("text").getAsString()).toCompletableFuture();
            } catch (RuntimeException error) { return CompletableFuture.failedFuture(error); }
        });
        tails.put(event.playerId(), next);
        next.whenComplete((ignored, failure) -> {
            tails.remove(event.playerId(), next); inFlight.remove(event.id());
            if (failure == null) { completed.put(event.id(), System.currentTimeMillis()); acknowledgments.add(event.id()); }
        });
    }

    private void delivery(NetworkChatApi.Delivery delivery) {
        Route route = routes.get(delivery.playerId());
        if (route == null || System.currentTimeMillis() - route.updatedAt() > 3000) return;
        JsonObject body = new JsonObject();
        body.addProperty("message", GsonComponentSerializer.gson().serialize(delivery.message()));
        body.addProperty("mention", delivery.mention());
        enqueue(route.workerId(), new ChatProtocol.Event(UUID.randomUUID(), delivery.playerId(), "DELIVERY", body));
    }
    private synchronized void enqueue(String workerId, ChatProtocol.Event event) {
        if (event.kind().equals("STATE")) downstream.values().removeIf(previous -> {
            boolean replaced = previous.event().kind().equals("STATE") && previous.event().playerId().equals(event.playerId());
            if (replaced) queuedAt.remove(previous.event().id()); return replaced;
        });
        if (closed || downstream.size() >= CAPACITY) throw new RejectedExecutionException("Network chat delivery queue is full");
        downstream.put(event.id(), new ChatProtocol.RoutedEvent(workerId, event)); queuedAt.put(event.id(), System.currentTimeMillis());
    }
    @Override public void close() {
        closed = true; io.shutdownNow();
        NetworkChatApi current = api;
        if (current != null) for (UUID playerId : routes.keySet()) {
            try { current.remove(playerId); }
            catch (RuntimeException unavailable) { plugin.getLogger().warning("EPMCChat stopped before its remote session closed"); }
        }
        routes.clear(); synchronized (this) { downstream.clear(); queuedAt.clear(); }
    }
}
