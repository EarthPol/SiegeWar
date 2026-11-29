package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.towny.TownyContext;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownyEconomyHandler;
import com.palmergames.bukkit.towny.TownyFormatter;
import com.palmergames.bukkit.towny.object.statusscreens.StatusScreen;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import java.util.logging.Logger;

/** Native public Towny cards, captured using the same economy executor as Towny's commands. */
final class NativeTownyScreens {
    private static final String PREFIX = "towny.screen.";
    private static final int MAX_CARD_BYTES = 64 * 1024;
    private static final int MAX_SCREEN_BYTES = 512 * 1024;
    private static final long CACHE_MILLIS = 5_000;
    private record Cached(String json, long expiresAt) { }
    private final Map<String, Cached> cache = new LinkedHashMap<>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) { return size() > 256; }
    };
    private final PublicTownyViewer viewer = new PublicTownyViewer();
    private final Logger logger;
    private final BiPredicate<UUID, UUID> liveSiegeInInstance;

    NativeTownyScreens(Logger logger, BiPredicate<UUID, UUID> liveSiegeInInstance) {
        this.logger = logger;
        this.liveSiegeInInstance = liveSiegeInInstance;
    }

    CompletionStage<TownyContext.Projection> enrich(TownyContext.Projection context) {
        if (context == null) return CompletableFuture.completedFuture(null);
        try {
            return CompletableFuture.supplyAsync(() -> capture(context), TownyEconomyHandler.economyExecutor())
                    .exceptionally(error -> {
                        logger.warning("Native Towny screen capture unavailable; retaining the siege's typed information: "
                                + error.getClass().getSimpleName());
                        return context;
                    });
        } catch (RuntimeException error) {
            logger.warning("Native Towny screen scheduling unavailable; retaining the siege's typed information");
            return CompletableFuture.completedFuture(context);
        }
    }

    CompletionStage<Protocol.Request> enrich(Protocol.Request request) {
        TownyContext.Projection context = switch (request.type()) {
            case "CONTEXT" -> Protocol.body(request, TownyContext.Projection.class);
            case "GRANT" -> Protocol.body(request, Protocol.GrantUpdate.class).context();
            case "AUTHORIZE" -> Protocol.body(request, Protocol.BattleAuthorization.class).context();
            default -> null;
        };
        if (context == null) return CompletableFuture.completedFuture(request);
        return enrich(context).thenApply(value -> withContext(request, value));
    }

    static Protocol.Request withContext(Protocol.Request request, TownyContext.Projection context) {
        Object payload = switch (request.type()) {
            case "CONTEXT" -> context;
            case "GRANT" -> new Protocol.GrantUpdate(Protocol.body(request, Protocol.GrantUpdate.class).grant(), context);
            case "AUTHORIZE" -> {
                var authorization = Protocol.body(request, Protocol.BattleAuthorization.class);
                yield new Protocol.BattleAuthorization(authorization.plan(), authorization.grants(), context);
            }
            default -> throw new IllegalArgumentException("Request has no mutable Towny presentation context");
        };
        return Protocol.request(request.commandId(), request.type(), request.siegeId(), request.expectedRevision(), request.actor(), payload);
    }

    private TownyContext.Projection capture(TownyContext.Projection context) {
        Map<String, String> messages = new LinkedHashMap<>(context.messages());
        messages.keySet().removeIf(key -> key.startsWith(PREFIX));
        int budget = Math.min(MAX_SCREEN_BYTES, Math.max(0,
                1_500_000 - Protocol.JSON.toJson(context).getBytes(StandardCharsets.UTF_8).length));
        var cards = new Cards(messages, budget);
        var api = TownyAPI.getInstance();
        // The graph is already scoped by TownyContextFactory. Never enumerate Towny's worlds or global registries.
        for (var projected : context.towns()) {
            if (cards.full()) break;
            var town = api.getTown(projected.id());
            if (town == null) continue;
            boolean live = liveSiegeInInstance.test(projected.id(), context.siegeId());
            cards.add(key("town", projected.id()), live, () -> {
                StatusScreen screen = TownyFormatter.getStatus(town, viewer);
                if (live) screen.removeStatusComponent("siegeWar_siegeHover");
                return screen;
            });
        }
        for (var projected : context.nations()) {
            if (cards.full()) break;
            var nation = api.getNation(projected.id());
            if (nation != null) cards.add(key("nation", projected.id()), false, () -> TownyFormatter.getStatus(nation, viewer));
        }
        for (var projected : context.residents()) {
            if (cards.full()) break;
            var resident = api.getResident(projected.id());
            if (resident != null) cards.add(key("resident", projected.id()), false, () -> TownyFormatter.getStatus(resident, viewer));
        }
        if (cards.added > 0) messages.put(PREFIX + "format", "1");
        if (cards.failures > 0) logger.warning("Native Towny screens unavailable for " + cards.failures
                + " scoped objects; their typed information remains available");
        return new TownyContext.Projection(context.siegeId(), context.revision(), context.capturedAtMillis(),
                context.claims(), context.towns(), context.nations(), context.residents(), context.settings(), messages);
    }

    private static String key(String kind, UUID id) { return PREFIX + kind + "." + id; }

    private final class Cards {
        private final Map<String, String> target;
        private int remaining, added, failures;
        Cards(Map<String, String> target, int remaining) { this.target = target; this.remaining = remaining; }
        boolean full() { return remaining <= 0; }
        void add(String key, boolean liveSiege, Supplier<StatusScreen> renderer) {
            try {
                long now = System.currentTimeMillis();
                String cacheKey = liveSiege ? key + ".live" : key;
                Cached previous;
                synchronized (cache) { previous = cache.get(cacheKey); }
                String json = previous != null && previous.expiresAt() > now ? previous.json()
                        : GsonComponentSerializer.gson().serialize(renderer.get().getFormattedStatusScreen());
                // Count the escaped string as it will appear inside the control request, rather than its raw JSON.
                int bytes = Protocol.JSON.toJson(json).getBytes(StandardCharsets.UTF_8).length + key.length() + 8;
                if (bytes > MAX_CARD_BYTES) return;
                if (bytes > remaining) { remaining = 0; return; }
                if (previous == null || previous.expiresAt() <= now)
                    synchronized (cache) { cache.put(cacheKey, new Cached(json, now + CACHE_MILLIS)); }
                target.put(key, json);
                remaining -= bytes;
                added++;
            } catch (RuntimeException | LinkageError error) {
                failures++; // Addon renderers must never reject an otherwise valid siege or inventory entry.
            }
        }
    }
}
