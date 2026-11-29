package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.chat.ChatProtocol;
import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import com.google.gson.JsonObject;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.URI;
import java.util.*;
import java.util.concurrent.*;

/** Thin endpoint: Towny's EPMCChat owns channel selection, permissions, formatting and delivery. */
final class WorkerChat implements TabExecutor, Listener, AutoCloseable {
    private static final int CAPACITY = 2048;
    private static final long FRESH_MILLIS = 3000;
    private static final Map<String, String> COMMANDS = commands();
    private static final ClickEvent.Action RUN_COMMAND_ACTION = ClickEvent.runCommand("").action();
    private static final ClickEvent.Action SUGGEST_COMMAND_ACTION = ClickEvent.suggestCommand("").action();
    private final JavaPlugin plugin;
    private final SandboxSessions sessions;
    private final String workerId;
    private final ControlClient client;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "siege-chat-worker"); thread.setDaemon(true); return thread;
    });
    private final Map<UUID, Presence> presence = new ConcurrentHashMap<>();
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private final Map<UUID, ChatProtocol.Event> upstream = new LinkedHashMap<>();
    private final Map<UUID, Long> queuedAt = new HashMap<>();
    private final Set<UUID> acknowledgments = ConcurrentHashMap.newKeySet();
    private final Set<UUID> delivering = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> delivered = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private String lastError;
    private record Presence(Player player, long capturedAt) { }
    private record State(List<String> channels, List<String> onlineNames, long receivedAt) { }

    WorkerChat(JavaPlugin plugin, SandboxSessions sessions) {
        this.plugin = plugin; this.sessions = sessions;
        String configured = System.getenv("SIEGE_WORKER_ID");
        workerId = configured == null || configured.isBlank() ? plugin.getConfig().getString("worker.id") : configured;
        String token = System.getenv(plugin.getConfig().getString("worker.token-environment", "SIEGE_WORKER_TOKEN"));
        client = new ControlClient(URI.create(plugin.getConfig().getString("worker.coordinator-url")), token);
    }

    void start() {
        for (String command : new HashSet<>(COMMANDS.values())) {
            PluginCommand registered = Objects.requireNonNull(plugin.getCommand(command));
            registered.setExecutor(this); registered.setTabCompleter(this);
        }
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        BackendScheduler.periodicGlobal(plugin, () -> {
            if (closed) return;
            for (Player player : Bukkit.getOnlinePlayers()) BackendScheduler.player(plugin, player,
                    () -> capture(player), () -> forget(player.getUniqueId()));
        }, 1, 20);
        io.scheduleWithFixedDelay(this::exchange, 0, 250, TimeUnit.MILLISECONDS);
    }

    private void capture(Player player) {
        if (closed || !player.isOnline() || !sessions.active(player)) { forget(player.getUniqueId()); return; }
        var at = player.getLocation();
        JsonObject body = new JsonObject();
        body.addProperty("world", at.getWorld().getUID().toString());
        body.addProperty("x", at.getX()); body.addProperty("y", at.getY()); body.addProperty("z", at.getZ());
        body.addProperty("name", player.getName()); body.addProperty("locale", player.locale().toLanguageTag());
        if (enqueue(new ChatProtocol.Event(UUID.randomUUID(), player.getUniqueId(), "PRESENCE", body)))
            presence.put(player.getUniqueId(), new Presence(player, System.currentTimeMillis()));
    }

    private void forget(UUID playerId) {
        presence.remove(playerId); states.remove(playerId);
        synchronized (this) { upstream.values().removeIf(event -> {
            if (!event.playerId().equals(playerId)) return false;
            queuedAt.remove(event.id()); return true;
        }); }
    }
    @EventHandler public void quit(PlayerQuitEvent event) { forget(event.getPlayer().getUniqueId()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void chat(AsyncChatEvent event) {
        event.setCancelled(true);
        send(event.getPlayer(), "TEXT", PlainTextComponentSerializer.plainText().serialize(event.message()));
    }

    /** EPMCChat's click actions retain their namespace across the bridge. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void namespace(PlayerCommandPreprocessEvent event) {
        String message = event.getMessage();
        int space = message.indexOf(' ');
        String root = message.substring(1, space < 0 ? message.length() : space).toLowerCase(Locale.ROOT);
        if (root.startsWith("epmcchat:") && allowed(root))
            event.setMessage("/siegeruntime:" + canonical(root) + (space < 0 ? "" : message.substring(space)));
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) { sender.sendMessage("Use EPMCChat from a connected player."); return true; }
        if (!BackendScheduler.owns(player)) {
            BackendScheduler.player(plugin, player, () -> onCommand(sender, command, label, args), () -> { }); return true;
        }
        if (!sessions.active(player)) { unavailable(player); return true; }
        send(player, "COMMAND", command.getName() + (args.length == 0 ? "" : " " + String.join(" ", args)));
        return true;
    }

    private void send(Player player, String kind, String text) {
        Presence admitted = presence.get(player.getUniqueId());
        State state = states.get(player.getUniqueId());
        if (closed || admitted == null || System.currentTimeMillis() - admitted.capturedAt() > FRESH_MILLIS
                || state == null || System.currentTimeMillis() - state.receivedAt() > FRESH_MILLIS
                || text.isBlank() || text.length() > 2000) { unavailable(player); return; }
        JsonObject body = new JsonObject(); body.addProperty("text", text);
        if (!enqueue(new ChatProtocol.Event(UUID.randomUUID(), player.getUniqueId(), kind, body))) unavailable(player);
    }

    private void unavailable(Player player) {
        if (!closed && plugin.isEnabled()) BackendScheduler.player(plugin, player,
                () -> SiegeMessages.sendError(player, "Network chat is unavailable; please try again shortly."), () -> { });
    }

    private synchronized boolean enqueue(ChatProtocol.Event event) {
        if (closed) return false;
        // A new location supersedes an unsent heartbeat without displacing queued player messages.
        if (event.kind().equals("PRESENCE")) upstream.values().removeIf(previous -> {
            boolean replaced = previous.kind().equals("PRESENCE") && previous.playerId().equals(event.playerId());
            if (replaced) queuedAt.remove(previous.id()); return replaced;
        });
        if (upstream.size() >= CAPACITY) return false;
        upstream.put(event.id(), event); queuedAt.put(event.id(), System.currentTimeMillis()); return true;
    }

    private void exchange() {
        if (closed) return;
        List<ChatProtocol.Event> batch;
        synchronized (this) {
            long before = System.currentTimeMillis() - 3000;
            upstream.values().removeIf(event -> {
                if (queuedAt.getOrDefault(event.id(), 0L) >= before) return false;
                queuedAt.remove(event.id()); return true;
            });
            batch = upstream.values().stream().limit(ChatProtocol.MAX_BATCH).toList();
        }
        List<UUID> acks = acknowledgments.stream().limit(ChatProtocol.MAX_BATCH).toList();
        try {
            var response = client.chatCall(Protocol.request(UUID.randomUUID(), "CHAT_WORKER_EXCHANGE", null, -1,
                    Protocol.Actor.system(workerId), new ChatProtocol.WorkerExchange(batch, acks)));
            if (!response.accepted()) throw new IllegalStateException(response.code());
            var inbox = Protocol.read(response, ChatProtocol.WorkerInbox.class);
            synchronized (this) { for (var event : batch) { upstream.remove(event.id(), event); queuedAt.remove(event.id()); } }
            acknowledgments.removeAll(acks);
            for (var event : inbox.events()) receive(event);
            long before = System.currentTimeMillis() - 60_000;
            delivered.entrySet().removeIf(entry -> entry.getValue() < before);
            lastError = null;
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (Exception error) {
            String message = error.getMessage();
            if (!Objects.equals(lastError, message)) plugin.getLogger().warning("Network chat awaiting retry: " + message);
            lastError = message;
        }
    }

    private void receive(ChatProtocol.Event event) {
        if (delivered.containsKey(event.id())) { acknowledgments.add(event.id()); return; }
        if (!delivering.add(event.id())) return;
        Presence target = presence.get(event.playerId());
        if (target == null || System.currentTimeMillis() - target.capturedAt() > FRESH_MILLIS) { acknowledge(event.id()); return; }
        try {
            switch (event.kind()) {
                case "STATE" -> {
                    State state = Protocol.JSON.fromJson(event.body(), State.class);
                    states.put(event.playerId(), new State(List.copyOf(state.channels()), List.copyOf(state.onlineNames()), System.currentTimeMillis()));
                    acknowledge(event.id());
                }
                case "DELIVERY" -> {
                    Component message = localizeLinks(GsonComponentSerializer.gson().deserialize(event.body().get("message").getAsString()));
                    boolean mention = event.body().has("mention") && event.body().get("mention").getAsBoolean();
                    BackendScheduler.player(plugin, target.player(), () -> {
                        if (!closed && target.player().isOnline() && sessions.active(target.player())) {
                            target.player().sendMessage(message);
                            if (mention) target.player().playSound(target.player().getLocation(), org.bukkit.Sound.BLOCK_NOTE_BLOCK_PLING, 1, 1);
                        }
                        acknowledge(event.id());
                    }, () -> acknowledge(event.id()));
                }
                default -> acknowledge(event.id());
            }
        } catch (RuntimeException invalid) { acknowledge(event.id()); }
    }
    private void acknowledge(UUID id) {
        delivering.remove(id); delivered.put(id, System.currentTimeMillis()); acknowledgments.add(id);
    }

    /** Clients validate command clicks before sending them, so advertise the worker's registered roots. */
    static Component localizeLinks(Component component) {
        Component localized = component;
        ClickEvent click = component.clickEvent();
        if (click != null && (click.action().equals(RUN_COMMAND_ACTION) || click.action().equals(SUGGEST_COMMAND_ACTION))
                && click.payload() instanceof ClickEvent.Payload.Text text) {
            String value = text.value();
            int end = value.indexOf(' ');
            String root = value.substring(0, end < 0 ? value.length() : end);
            if (root.toLowerCase(Locale.ROOT).startsWith("/epmcchat:")) {
                String command = canonical(root.substring(1));
                if (command != null) {
                    String replacement = "/siegeruntime:" + command + (end < 0 ? "" : value.substring(end));
                    localized = localized.clickEvent(click.action().equals(RUN_COMMAND_ACTION)
                            ? ClickEvent.runCommand(replacement) : ClickEvent.suggestCommand(replacement));
                }
            }
        }
        if (!component.children().isEmpty()) localized = localized.children(component.children().stream().map(WorkerChat::localizeLinks).toList());
        return localized;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (!(sender instanceof Player player)) return List.of();
        State state = states.get(player.getUniqueId());
        if (state == null || System.currentTimeMillis() - state.receivedAt() > FRESH_MILLIS) return List.of();
        String name = command.getName();
        Collection<String> choices = List.of();
        if (name.equals("chat")) {
            if (args.length == 1) choices = List.of("status", "list", "join", "leave", "focus", "unfocus", "send");
            else if (args.length == 2 && Set.of("join", "leave", "focus", "send").contains(args[0].toLowerCase(Locale.ROOT))) choices = state.channels();
        } else if (name.equals("chatignore") && args.length == 1) choices = state.onlineNames();
        else if (name.equals("chatprefs") && args.length == 1) choices = List.of("discord", "mentions");
        else if (name.equals("chatprefs") && args.length == 2) choices = List.of("on", "off", "toggle");
        return RuntimeCommandUi.matching(choices, args.length == 0 ? "" : args[args.length - 1]);
    }

    static boolean allowed(String root) { return canonical(root) != null; }
    static String canonical(String root) {
        String normalized = root.toLowerCase(Locale.ROOT);
        int colon = normalized.indexOf(':');
        if (colon >= 0) {
            if (!Set.of("epmcchat", "siegeruntime").contains(normalized.substring(0, colon))) return null;
            normalized = normalized.substring(colon + 1);
        }
        return COMMANDS.get(normalized);
    }
    private static Map<String, String> commands() {
        Map<String, String> result = new LinkedHashMap<>();
        for (String group : List.of("chat channel ch", "g general", "tc townchat", "nc nationchat", "lc local", "ally alliance alliancechat",
                "trade tr", "moderator mod modchat moderatorchat mchat", "admin adminchat", "chatprefs", "chatignore ignore")) {
            String[] names = group.split(" "); for (String name : names) result.put(name, names[0]);
        }
        return Map.copyOf(result);
    }
    @Override public void close() { closed = true; io.shutdownNow(); presence.clear(); states.clear(); synchronized (this) { upstream.clear(); queuedAt.clear(); } }
}
