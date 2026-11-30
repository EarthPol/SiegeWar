package com.earthpol.siege.velocity;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.google.inject.Inject;
import com.velocitypowered.api.event.Continuation;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.PlayerChooseInitialServerEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Routing carries no inventory: each destination must separately verify and commit its custody receipt. */
public final class SiegeVelocityPlugin {
    private enum Mode { STARTING, DISABLED, READY, FAILED, STOPPED }
    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDirectory;
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128), Thread.ofPlatform().daemon().name("siege-route-", 0).factory());
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("siege-route-poll").factory());
    private final AtomicBoolean polling = new AtomicBoolean();
    private final Set<UUID> connecting = ConcurrentHashMap.newKeySet();
    private final ConnectionBackoff backoff = new ConnectionBackoff();
    private volatile Mode mode = Mode.STARTING;
    private ControlClient client;
    private RoutePolicy policy;
    private String lastWarning;

    @Inject
    public SiegeVelocityPlugin(ProxyServer server, Logger logger, @DataDirectory Path dataDirectory) {
        this.server = server;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void initialize(ProxyInitializeEvent ignored) {
        try {
            RoutingConfig config = RoutingConfig.load(dataDirectory);
            if (!config.enabled()) {
                mode = Mode.DISABLED;
                logger.info("Siege routing is disabled; configure config.json before enabling it.");
                return;
            }
            if (!server.getConfiguration().isOnlineMode()) throw new IOException("Siege routing requires Velocity online mode");
            for (String backend : config.allowedServers()) {
                if (server.getServer(backend).isEmpty()) throw new IOException("Configured siege backend is not registered: " + backend);
            }
            client = new ControlClient(URI.create(config.coordinatorUrl()), System.getenv(config.tokenEnvironment()));
            policy = new RoutePolicy(config.mainServerName(), config.allowedServers());
            mode = Mode.READY;
            timer.scheduleWithFixedDelay(this::schedulePoll, 0, config.pollMillis(), TimeUnit.MILLISECONDS);
            logger.info("Siege routing enabled for {} registered backends.", config.allowedServers().size());
        } catch (Exception exception) {
            mode = Mode.FAILED;
            // Do not include credential-bearing exception objects or configuration text in logs.
            logger.error("Siege routing configuration failed; new connections are blocked. Check config.json, environment token, online mode and registered backend names.");
        }
    }

    @Subscribe(order = PostOrder.LAST)
    public void chooseInitial(PlayerChooseInitialServerEvent event, Continuation continuation) {
        if (mode == Mode.DISABLED) { continuation.resume(); return; }
        dispatch(event.getPlayer(), continuation, () -> {
            RoutePolicy.Decision decision = query(event.getPlayer().getUniqueId());
            if (decision.allowed() && !decision.managed()) return;
            RegisteredServer target = target(decision);
            if (target == null) {
                event.setInitialServer(null);
                event.getPlayer().disconnect(message("Your inventory transfer is waiting for recovery. Please reconnect shortly."));
            } else event.setInitialServer(target);
        }, () -> {
            event.setInitialServer(null);
            event.getPlayer().disconnect(message("Siege routing is temporarily unavailable. Please reconnect shortly."));
        });
    }

    @Subscribe(order = PostOrder.LAST)
    public void beforeConnect(ServerPreConnectEvent event, Continuation continuation) {
        if (mode == Mode.DISABLED) { continuation.resume(); return; }
        // Respect another plugin's denial. Every allowed attempt is independently checked.
        if (!event.getResult().isAllowed()) { continuation.resume(); return; }
        dispatch(event.getPlayer(), continuation, () -> {
            RoutePolicy.Decision decision = query(event.getPlayer().getUniqueId());
            RegisteredServer requested = event.getResult().getServer().orElse(event.getOriginalServer());
            if (decision.allowed() && !decision.managed()) {
                if (!policy.allowsUnmanagedDestination(requested.getServerInfo().getName()))
                    event.setResult(ServerPreConnectEvent.ServerResult.denied());
                return;
            }
            String previous = event.getPreviousServer() == null ? null : event.getPreviousServer().getServerInfo().getName();
            if (policy.mayVisitLobby(decision, previous, requested.getServerInfo().getName())) return;
            RegisteredServer target = target(decision);
            if (target == null || previous != null && previous.equals(decision.serverName())) {
                event.setResult(ServerPreConnectEvent.ServerResult.denied());
                if (event.getPreviousServer() == null)
                    event.getPlayer().disconnect(message("Your inventory transfer is waiting for recovery. Please reconnect shortly."));
            } else event.setResult(ServerPreConnectEvent.ServerResult.allowed(target));
        }, () -> {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            if (event.getPreviousServer() == null)
                event.getPlayer().disconnect(message("Siege routing is temporarily unavailable. Please reconnect shortly."));
            // A coordinator outage never disconnects a player from an existing battlefield or falls back to Towny.
        });
    }

    private void dispatch(Player player, Continuation continuation, IoAction action, Runnable failure) {
        if (mode != Mode.READY) {
            failure.run(); continuation.resume(); return;
        }
        try {
            io.execute(() -> {
                try {
                    if (mode != Mode.READY || !player.isActive()) { failure.run(); return; }
                    action.run();
                    clearWarning();
                } catch (Exception exception) {
                    warn("Coordinator custody routing unavailable; new transfers remain blocked.");
                    failure.run();
                } finally { continuation.resume(); }
            });
        } catch (RejectedExecutionException exception) { failure.run(); continuation.resume(); }
    }

    private RoutePolicy.Decision query(UUID playerId) throws IOException, InterruptedException {
        Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "CUSTODY_ROUTE", null, -1,
                Protocol.Actor.system("siege-velocity"), new Custody.Player(playerId)));
        if (!response.accepted()) throw new IOException("Custody route denied");
        return policy.decide(playerId, Protocol.read(response, Custody.Route.class), System.currentTimeMillis());
    }

    private RegisteredServer target(RoutePolicy.Decision decision) {
        return decision.allowed() && decision.managed() ? server.getServer(decision.serverName()).orElse(null) : null;
    }

    private void schedulePoll() {
        if (mode != Mode.READY || server.getPlayerCount() == 0 || !polling.compareAndSet(false, true)) return;
        try {
            io.execute(() -> {
                try { poll(); clearWarning(); }
                catch (Exception exception) { warn("Coordinator custody routing unavailable; new transfers remain blocked."); }
                finally { polling.set(false); }
            });
        } catch (RejectedExecutionException exception) { polling.set(false); }
    }

    private void poll() throws IOException, InterruptedException {
        Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "CUSTODY_POLL", null, -1,
                Protocol.Actor.system("siege-velocity"), null));
        if (!response.accepted()) throw new IOException("Custody poll denied");
        Custody.Routes routes = Protocol.read(response, Custody.Routes.class);
        for (Custody.Route route : routes.routes()) {
            Player player = server.getPlayer(route.playerId()).orElse(null);
            if (player == null || !player.isActive()) continue;
            var current = player.getCurrentServer().orElse(null);
            if (current == null) continue;
            RoutePolicy.Decision decision = policy.decide(player.getUniqueId(), route, System.currentTimeMillis());
            String currentServer = current.getServerInfo().getName();
            RegisteredServer destination = target(decision);
            if (destination == null || currentServer.equals(decision.serverName())
                    || policy.mayRemainInLobby(decision, currentServer)) continue;
            long now = System.currentTimeMillis();
            if (backoff.delayed(route,now) || !connecting.add(player.getUniqueId())) continue;
            var attempt=backoff.started(route,now);
            // The resulting ServerPreConnectEvent performs another fresh authoritative query before the move.
            player.createConnectionRequest(destination).connect().whenComplete((result, error) -> {
                if(error==null && result!=null && result.isSuccessful())backoff.succeeded(player.getUniqueId(),attempt);
                connecting.remove(player.getUniqueId());
            });
        }
    }

    @Subscribe
    public void disconnected(DisconnectEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        connecting.remove(playerId); backoff.forget(playerId);
        if (policy != null) policy.forget(playerId);
    }

    @Subscribe
    public void shutdown(ProxyShutdownEvent ignored) {
        mode = Mode.STOPPED;
        timer.shutdownNow(); io.shutdownNow();
    }

    private synchronized void warn(String warning) {
        if (!warning.equals(lastWarning)) { logger.warn(warning); lastWarning = warning; }
    }
    private synchronized void clearWarning() {
        if (lastWarning != null) { logger.info("Coordinator custody routing is available again."); lastWarning = null; }
    }
    private static Component message(String text) { return Component.text(text); }
    @FunctionalInterface private interface IoAction { void run() throws Exception; }
}
