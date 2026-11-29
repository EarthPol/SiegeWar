package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.SiegeEngine.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.transfer.paper.SiegeMessages;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class SiegeRuntimePlugin extends JavaPlugin implements TabExecutor {
    private InstanceManager manager;
    private SandboxSessions sessions;
    private WorkerControl worker;
    private WorkerChat chat;
    private com.earthpol.siege.transfer.paper.PaperCustody custody;
    private final Map<UUID, UUID> selectedInstances = new ConcurrentHashMap<>();

    @Override public void onEnable() {
        saveDefaultConfig();
        SiegeMessages.initialize();
        BattlePresentation.initialize(this);
        if (BackendScheduler.regionized() && getConfig().getBoolean("development-mode", false)) {
            getLogger().severe("Canvas requires coordinator-managed custody; disposable sandbox mode is supported only on Paper.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        manager = new InstanceManager(this);
        boolean network = getConfig().getBoolean("transfers.enabled", false);
        if (network && (!getConfig().getBoolean("worker.enabled", false) || getConfig().getBoolean("development-mode", false))) {
            getLogger().severe("Network transfers require worker.enabled and development-mode=false");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        sessions = network || BackendScheduler.regionized()
                ? new NetworkSessions(this, manager) : new SandboxSessions(this, manager);
        manager.sessions(sessions);
        getServer().getServicesManager().register(com.earthpol.siege.runtime.api.TownyInstanceApi.class,
                manager, this, org.bukkit.plugin.ServicePriority.Normal);
        new TownyInfoCommands(this, manager, sessions).register();
        if (getConfig().getBoolean("worker.enabled", false)) {
            try {
                worker = new WorkerControl(this, manager);
                manager.executionReady(worker::executionReady);
            } catch (IllegalArgumentException exception) {
                getLogger().severe("Worker configuration rejected: " + exception.getMessage());
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
        }
        Objects.requireNonNull(getCommand("siegeinstance")).setExecutor(this);
        Objects.requireNonNull(getCommand("siegeinstance")).setTabCompleter(this);
        getServer().getPluginManager().registerEvents(new SandboxListener(this, manager, sessions), this);
        if (network) {
            try {
                NetworkSessions networkSessions = (NetworkSessions) sessions;
                custody = RuntimeTransfers.create(this, manager, networkSessions);
                manager.custody(custody);
                networkSessions.custody(custody);
                manager.executionReady(() -> worker != null && worker.executionReady() && !custody.quarantined());
                getServer().getServicesManager().register(com.earthpol.siege.transfer.paper.PaperCustody.class,
                        custody, this, org.bukkit.plugin.ServicePriority.Normal);
                BackendScheduler.global(this, () -> {
                    try {
                        com.earthpol.siege.storage.StorageProviders.attach(this, custody);
                        custody.start();
                    } catch (RuntimeException error) {
                        getLogger().severe("Cannot establish inventory custody; stopping the backend: " + error.getMessage());
                        custody.failClosed("Inventory custody startup failed");
                        Bukkit.shutdown();
                    }
                });
            } catch (java.io.IOException | RuntimeException error) {
                getLogger().severe("Cannot start network custody: " + error.getMessage());
                Bukkit.shutdown();
                getServer().getPluginManager().disablePlugin(this);
                return;
            }
        }
        if (network && BackendScheduler.regionized()) WorkerInitialSpawn.register(this, manager);
        BackendScheduler.global(this, () -> {
            manager.start();
            if (worker != null) worker.start();
        });
        if (network && getConfig().getBoolean("chat.enabled", true)) {
            chat = new WorkerChat(this, sessions);
            chat.start();
        }
        BackendScheduler.periodicGlobal(this, manager::tick, 20, 20);
        if (getConfig().getBoolean("development-mode"))
            getLogger().warning("Development sandbox enabled: empty entry and disposable test inventory only. No real item handoffs.");
    }

    @Override public void onDisable() {
        if (chat != null) chat.close();
        if (getConfig().getBoolean("transfers.enabled", false) && !Bukkit.isStopping()) {
            getLogger().severe("Inventory custody cannot be hot-disabled; stopping the backend with its recovery guard retained.");
            if (custody != null) custody.failClosed("Inventory custody was hot-disabled");
            Bukkit.shutdown();
        }
        if (custody != null) {
            try { custody.close(); }
            catch (java.io.IOException error) { getLogger().severe("Cannot checkpoint custody: " + error.getMessage()); }
        }
        if (worker != null) worker.close();
        if (manager != null) manager.close();
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (sender instanceof Player player && !BackendScheduler.owns(player)) {
            BackendScheduler.player(this, player, () -> onCommand(sender, command, label, args), () -> { });
            return true;
        }
        UUID preferred = sender instanceof Player player ? sessions.sessionId(player) : null;
        if (preferred == null && sender instanceof Player player) preferred = selectedInstances.get(player.getUniqueId());
        UUID selected = preferred;
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (!List.of("join", "leave", "supply").contains(action) && !BackendScheduler.globalThread()) {
            BackendScheduler.global(this, () -> executeCommand(sender, args, selected));
            return true;
        }
        return executeCommand(sender, args, selected);
    }

    private boolean executeCommand(CommandSender sender, String[] input, UUID preferred) {
        try {
            String[] args = withDefaultInstance(input, preferred);
            if (args.length == 0) { help(sender); return true; }
            String action = args[0].toLowerCase(Locale.ROOT);
            switch (action) {
                case "help" -> help(sender);
                case "list" -> {
                    SiegeMessages.send(sender, Component.text("Siege instances", NamedTextColor.GOLD));
                    manager.instances().stream().sorted(java.util.Comparator.comparing(managed -> managed.id().toString()))
                            .forEach(managed -> showInstance(sender, managed));
                    if (manager.instances().isEmpty()) SiegeMessages.send(sender, "No local siege instances.");
                }
                case "status" -> {
                    require(args, 2, "/sr status [instance|current]");
                    var managed = manager.find(args[1]);
                    if (sender instanceof Player player) selectedInstances.put(player.getUniqueId(), managed.id());
                    showInstance(sender, managed);
                    State state = managed.engine().snapshot();
                    SiegeMessages.send(sender, "Controllers: " + state.controllers().size() + "; capturing: " + state.captures().size()
                            + "; current score: " + state.attackerPoints() + " : " + state.defenderPoints());
                    if (!state.results().isEmpty()) SiegeMessages.send(sender, "Last result: " + state.results().getLast());
                }
                case "create" -> {
                    admin(sender);
                    if (worker != null) throw new IllegalStateException("Coordinator worker mode does not allow local declarations");
                    require(args, 5, "/sr create <snapshot> <banner-x> <banner-y> <banner-z>");
                    manager.create(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]), Integer.parseInt(args[4]), message -> SiegeMessages.send(sender, message));
                }
                case "retry" -> {
                    admin(sender);
                    require(args, 2, "/sr retry <instance>");
                    var managed = manager.find(args[1]);
                    localMutation(managed);
                    manager.retry(managed, message -> SiegeMessages.send(sender, message));
                }
                case "grant" -> {
                    admin(sender);
                    require(args, 4, "/sr grant <instance> <online-player-or-uuid> <attackers|defenders|spectator>");
                    var managed = playable(args[1]);
                    localMutation(managed);
                    Player online = Bukkit.getPlayerExact(args[2]);
                    UUID playerId = online == null ? UUID.fromString(args[2]) : online.getUniqueId();
                    Side side = args[3].equalsIgnoreCase("spectator") ? Side.NONE : Side.valueOf(args[3].toUpperCase(Locale.ROOT));
                    long now = System.currentTimeMillis();
                    long expiry = Math.addExact(now, Math.multiplyExact(Math.max(1, getConfig().getLong("preparation-grant-hours", 24)), 3_600_000));
                    managed.engine().grant(new Grant(UUID.randomUUID(), playerId, side, preparationScopes(side), null, now, expiry));
                    State state = managed.engine().snapshot();
                    if (state.battle() != null && state.results().stream().noneMatch(result -> result.battleId().equals(state.battle().battleId())))
                        managed.engine().grant(battleGrant(playerId, side, state.battle(), now));
                    saved(sender, managed, "Participation grant saved for " + playerId);
                }
                case "battle" -> {
                    admin(sender);
                    require(args, 4, "/sr battle <instance> <delay-seconds> <duration-seconds>");
                    var managed = playable(args[1]);
                    localMutation(managed);
                    long now = System.currentTimeMillis();
                    long delay = Long.parseLong(args[2]), duration = Long.parseLong(args[3]);
                    if (delay < 0 || duration <= 0) throw new IllegalArgumentException("Delay must be nonnegative and duration positive");
                    long start = Math.addExact(now, Math.multiplyExact(delay, 1000));
                    BattlePlan plan = new BattlePlan(UUID.randomUUID(), start, Math.addExact(start, Math.multiplyExact(duration, 1000)));
                    List<Grant> grants = managed.engine().snapshot().grants().stream()
                            .filter(grant -> grant.battleId() == null && grant.validFromMillis() <= now && now < grant.expiresAtMillis())
                            .map(grant -> battleGrant(grant.playerId(), grant.side(), plan, now)).toList();
                    managed.engine().authorize(plan, grants);
                    saved(sender, managed, "Battle authorized: " + plan.battleId() + " (" + duration + " seconds)");
                }
                case "resume" -> {
                    admin(sender);
                    require(args, 2, "/sr resume <instance>");
                    var managed = playable(args[1]);
                    localMutation(managed);
                    managed.engine().recover(System.currentTimeMillis());
                    saved(sender, managed, "Recovered persisted battle without awarding downtime points.");
                }
                case "join" -> {
                    require(args, 2, "/sr join [instance|current]");
                    sessions.join(player(sender), playable(args[1]));
                }
                case "leave" -> sessions.leave(player(sender));
                case "supply" -> {
                    admin(sender);
                    require(args, 2, "/sr supply <material> [amount]");
                    Material material = Material.matchMaterial(args[1]);
                    if (material == null || !material.isItem() || material.isAir()) throw new IllegalArgumentException("Use an item material");
                    int amount = args.length > 2 ? Integer.parseInt(args[2]) : 1;
                    if (amount < 1 || amount > 64) throw new IllegalArgumentException("Amount must be 1 to 64");
                    sessions.give(player(sender), material, amount);
                }
                default -> throw new IllegalArgumentException("Unknown action; use /sr help.");
            }
        } catch (IllegalArgumentException | IllegalStateException | ArithmeticException exception) {
            SiegeMessages.sendError(sender, exception.getMessage());
        }
        return true;
    }

    private String[] withDefaultInstance(String[] args, UUID preferred) {
        if (args.length == 0) return args;
        String action = args[0].toLowerCase(Locale.ROOT);
        if (!List.of("status", "join", "retry", "resume", "battle", "grant").contains(action)) return args;
        boolean implicit = List.of("status", "join", "retry", "resume").contains(action) && args.length == 1
                || List.of("battle", "grant").contains(action) && args.length == 3;
        boolean current = args.length > 1 && args[1].equalsIgnoreCase("current");
        if (!implicit && !current) {
            if (args.length < 2) return args;
            String[] normalized = args.clone();
            normalized[1] = normalized[1].toLowerCase(Locale.ROOT);
            return normalized;
        }
        List<UUID> candidates = manager.instances().stream().filter(managed -> {
            var provisioning = managed.metadata().provisioning();
            if (provisioning == InstanceRecord.Provisioning.DELETED || provisioning == InstanceRecord.Provisioning.CANCELLED
                    || provisioning == InstanceRecord.Provisioning.DELETION_PENDING) return false;
            if (!eligible(managed, action)) return false;
            return !List.of("retry", "grant", "battle", "resume").contains(action)
                    || worker == null || !worker.controlled(managed.id());
        }).map(InstanceManager.Managed::id).toList();
        UUID id = RuntimeCommandUi.resolve(candidates, preferred, null);
        String[] resolved = new String[args.length + (implicit ? 1 : 0)];
        resolved[0] = args[0];
        resolved[1] = id.toString();
        System.arraycopy(args, implicit ? 1 : 2, resolved, 2, args.length - (implicit ? 1 : 2));
        return resolved;
    }

    private static boolean eligible(InstanceManager.Managed managed, String action) {
        if (action.equals("retry")) return managed.metadata().provisioning() == InstanceRecord.Provisioning.FAILED;
        if (List.of("join", "grant", "battle", "resume").contains(action))
            return managed.metadata().provisioning() == InstanceRecord.Provisioning.READY
                    && !managed.failed() && managed.engine().phase() != Phase.RETURN_ONLY;
        return true;
    }

    private InstanceManager.Managed playable(String value) {
        var managed = manager.find(value);
        if (managed.failed() || managed.world() == null || managed.metadata().provisioning() != InstanceRecord.Provisioning.READY)
            throw new IllegalStateException("Instance is not ready; inspect /sr status or retry provisioning");
        return managed;
    }

    private void localMutation(InstanceManager.Managed managed) {
        if (worker != null && worker.controlled(managed.id()))
            throw new IllegalStateException("This instance is coordinator-managed; submit changes through Towny/coordinator");
    }

    private void saved(CommandSender sender, InstanceManager.Managed managed, String message) {
        manager.changed(managed).thenRun(() -> {
            if (isEnabled()) BackendScheduler.global(this, () -> SiegeMessages.send(sender, message));
        });
    }

    private static EnumSet<Scope> preparationScopes(Side side) {
        return side == Side.NONE ? EnumSet.of(Scope.ENTER) : EnumSet.of(Scope.ENTER, Scope.PREPARE);
    }

    private static Grant battleGrant(UUID player, Side side, BattlePlan plan, long from) {
        return new Grant(UUID.randomUUID(), player, side, side == Side.NONE ? EnumSet.of(Scope.ENTER)
                : EnumSet.allOf(Scope.class), plan.battleId(), from, Math.max(plan.endsAtMillis(), from + 1));
    }

    private static String summary(InstanceManager.Managed managed) {
        State state = managed.engine().snapshot();
        return managed.id() + " | " + managed.metadata().provisioning() + " | " + state.phase()
                + " | battles " + state.battlesCompleted() + "/" + state.spec().rules().requiredBattleSessions()
                + " | balance " + state.siegeBalance() + (managed.failed() ? " | FROZEN" : "");
    }

    private void showInstance(CommandSender sender, InstanceManager.Managed managed) {
        UUID id = managed.id();
        SiegeMessages.send(sender, Component.text(summary(managed), managed.failed() ? NamedTextColor.RED : NamedTextColor.GRAY));
        Component controls = RuntimeCommandUi.run("Status", "/sr status " + id, "Inspect and select this siege")
                .appendSpace().append(RuntimeCommandUi.copy(id));
        if (managed.metadata().provisioning() == InstanceRecord.Provisioning.READY && !managed.failed()
                && managed.engine().phase() != Phase.RETURN_ONLY && sender instanceof Player) {
            controls = controls.appendSpace().append(sessions.networked()
                    ? RuntimeCommandUi.suggest("Towny entry", "/stb enter " + id, "Use this command on Towny to enter with your inventory")
                    : RuntimeCommandUi.run("Join", "/sr join " + id, "Enter with a current participation grant"));
        }
        if (sender instanceof Player) controls = controls.appendSpace().append(RuntimeCommandUi.run(
                sessions.networked() ? "Return to Towny" : "Leave", "/sr leave", "Safely return from your current siege"));
        if (sender.hasPermission("siegeruntime.admin") && (worker == null || !worker.controlled(id))) {
            if (managed.metadata().provisioning() == InstanceRecord.Provisioning.FAILED)
                controls = controls.appendSpace().append(RuntimeCommandUi.suggest("Retry", "/sr retry " + id, "Review and retry this local snapshot"));
            if (managed.metadata().provisioning() == InstanceRecord.Provisioning.READY && managed.engine().phase() != Phase.RETURN_ONLY)
                controls = controls.appendSpace().append(RuntimeCommandUi.suggest("Battle", "/sr battle " + id + " 0 300",
                        "Review a local battle starting now for 300 seconds"));
        }
        SiegeMessages.send(sender, controls);
    }

    private void help(CommandSender sender) {
        SiegeMessages.send(sender, Component.text("Siege runtime", NamedTextColor.GOLD).appendSpace()
                .append(RuntimeCommandUi.run("Instances", "/sr list", "Browse instances and select one")));
        SiegeMessages.send(sender, "/sr status [instance] — current, selected, or only active siege; UUID prefixes work.");
        SiegeMessages.send(sender, "Click Status to select an instance. Use current instead of its UUID in other commands.");
        if (sender instanceof Player) {
            if (sessions.networked()) SiegeMessages.send(sender, "Enter from Towny with /stb enter <siege>. Use /sr leave to return safely.");
            else SiegeMessages.send(sender, "/sr join [instance] | /sr leave");
        }
        if (sender.hasPermission("siegeruntime.admin")) {
            if (worker != null) SiegeMessages.send(sender, "Coordinator-managed siege changes must be submitted from Towny with /stb.");
            if (worker == null || manager.instances().stream().anyMatch(managed -> !worker.controlled(managed.id()))) {
                SiegeMessages.send(sender, "/sr grant [instance] <player|uuid> <attackers|defenders|spectator>");
                SiegeMessages.send(sender, "/sr battle [instance] <delay-seconds> <duration-seconds> | /sr resume [instance] | /sr retry [instance]");
            }
            if (worker == null) SiegeMessages.send(sender, "/sr create <snapshot> <banner-x> <banner-y> <banner-z>");
            if (!sessions.networked()) SiegeMessages.send(sender, "/sr supply <material> [amount] — disposable sandbox supplies");
        }
    }

    private static void admin(CommandSender sender) {
        if (!sender.hasPermission("siegeruntime.admin")) throw new IllegalStateException("Administrator permission required");
    }
    private static Player player(CommandSender sender) {
        if (!(sender instanceof Player player)) throw new IllegalArgumentException("Player command only");
        return player;
    }
    private static void require(String[] args, int length, String usage) {
        if (args.length < length) throw new IllegalArgumentException(usage);
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 0 || manager == null) return List.of();
        List<String> choices = new ArrayList<>();
        boolean administrator = sender.hasPermission("siegeruntime.admin");
        String action = args[0].toLowerCase(Locale.ROOT);
        boolean localAction = List.of("retry", "grant", "battle", "resume").contains(action);
        if ((localAction || List.of("create", "supply").contains(action)) && !administrator) return List.of();
        if (action.equals("create") && worker != null || action.equals("supply") && sessions.networked()) return List.of();
        if (args.length == 1) {
            choices.addAll(List.of("help", "list", "status"));
            if (sender instanceof Player) choices.addAll(List.of("join", "leave"));
            if (administrator) {
                if (worker == null) choices.add("create");
                if (worker == null || manager.instances().stream().anyMatch(managed -> !worker.controlled(managed.id())))
                    choices.addAll(List.of("retry", "grant", "battle", "resume"));
                if (!sessions.networked() && sender instanceof Player) choices.add("supply");
            }
        } else if (args.length == 2 && List.of("status", "join", "retry", "grant", "battle", "resume").contains(action)) {
            manager.instances().stream().filter(managed -> !localAction || worker == null || !worker.controlled(managed.id()))
                    .filter(managed -> eligible(managed, action))
                    .forEach(managed -> choices.add(managed.id().toString()));
            if (!choices.isEmpty()) choices.add("current");
        } else if (action.equals("grant") && args.length == 3) {
            Bukkit.getOnlinePlayers().forEach(player -> choices.add(player.getName()));
        } else if (action.equals("grant") && args.length == 4) choices.addAll(List.of("attackers", "defenders", "spectator"));
        else if (action.equals("battle") && args.length == 3) choices.addAll(List.of("0", "10", "30"));
        else if (action.equals("battle") && args.length == 4) choices.addAll(List.of("60", "300", "900"));
        else if (action.equals("supply") && args.length == 2) {
            for (Material material : Material.values()) if (material.isItem() && !material.isAir())
                choices.add(material.name().toLowerCase(Locale.ROOT));
        } else if (action.equals("supply") && args.length == 3) choices.addAll(List.of("1", "16", "64"));
        return RuntimeCommandUi.matching(choices, args[args.length - 1]);
    }
}
