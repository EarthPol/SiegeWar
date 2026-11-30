package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.api.PolicyRegistry;
import com.earthpol.siege.bridge.api.TownySiegeApi;
import com.earthpol.siege.bridge.persistence.CommandOutbox;
import com.earthpol.siege.bridge.persistence.DeclarationJournal;
import com.earthpol.siege.bridge.persistence.EffectJournal;
import com.earthpol.siege.bridge.persistence.CancellationSettlement;
import com.earthpol.siege.bridge.persistence.NativeSiegeTerms;
import com.earthpol.siege.bridge.persistence.TownyLifecycle;
import com.earthpol.siege.bridge.persistence.TownyLifecycle.Loss;
import com.earthpol.siege.bridge.persistence.RoleEvidenceJournal;
import com.earthpol.siege.bridge.automation.AutomationDriver;
import com.earthpol.siege.bridge.automation.AutomationPlan;
import com.earthpol.siege.towny.TownyContext;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.transfer.paper.PaperCustody;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.runtime.core.NativeBattleRules;
import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownyEconomyHandler;
import com.palmergames.bukkit.towny.object.Nation;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.event.DeleteNationEvent;
import com.palmergames.bukkit.towny.event.DeleteTownEvent;
import com.palmergames.bukkit.towny.event.town.TownRuinedEvent;
import com.palmergames.bukkit.towny.object.metadata.BooleanDataField;
import com.palmergames.bukkit.towny.object.metadata.LongDataField;
import com.palmergames.bukkit.towny.object.metadata.StringDataField;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/** Towny owns policy and settlement. No player inventory or proxy handoff is enabled here. */
public final class TownyBridgePlugin extends JavaPlugin implements TownySiegeApi, Listener {
    private record Owned<T>(Plugin owner, T value) {}
    private final PolicyRegistry policies = new PolicyRegistry();
    private final Map<String, Owned<TypeDefinition>> types = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Owned<PoliticalProvider>> political = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Owned<SideProvider>> sideProviders = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, Protocol.Definition> policyDefinitions = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, Long> contextRevisions = new java.util.concurrent.ConcurrentHashMap<>();
    private record PlayerFacts(String name,boolean administrator,boolean declare,boolean declareNation,boolean participate,
                               boolean spectate,org.bukkit.GameMode mode,boolean townGuard,boolean nationSoldier,long capturedAt) { }
    private final Map<UUID,PlayerFacts> actorFacts=new LinkedHashMap<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "siege-towny-outbox"); thread.setDaemon(true); return thread;
    });
    private final ScheduledExecutorService entryIo = Executors.newScheduledThreadPool(2, task -> {
        Thread thread = new Thread(task, "siege-towny-entry"); thread.setDaemon(true); return thread;
    });
    private ControlClient client;
    private CommandOutbox outbox;
    private EffectJournal effects;
    private DeclarationJournal declarations;
    private RoleEvidenceJournal roleEvidence;
    private PaperCustody playerCustody;
    private TownyReturns returns;
    private NativeTownyScreens nativeScreens;
    private NativeConquests nativeConquests;
    private BridgeChat chat;
    private AutomationDriver automation;
    private LegacyBannerAdapter legacyBanners;
    private NearbySiegeInvitations invitations;
    private AutomationSettings automationSettings;
    private record ValidatedBanner(Declaration declaration, boolean addonWithoutPlayer) {}
    private final Map<UUID, ValidatedBanner> validatedBanners = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean ready;
    private volatile boolean stopping;
    private String lastDeliveryError = "";
    private final Set<UUID> capturing = new HashSet<>();
    private final Set<UUID> registeredNative = new HashSet<>();
    private final Set<UUID> restoredNative = new HashSet<>();
    private final Set<UUID> markedNativeVictories = new HashSet<>();
    private final Set<UUID> warnedRevoltReleases = new HashSet<>();
    private final Map<UUID, Loss> observedTownyLosses = new LinkedHashMap<>();
    private volatile Map<UUID, Loss> activeTownyLosses = Map.of();
    private final Map<UUID, String> nativeSyncErrors = new LinkedHashMap<>();
    private final BridgeCommandUi commandUi = new BridgeCommandUi();
    private record CompletionNames(List<String> towns, List<String> nations, List<String> players, Map<String, UUID> playerIds) { }
    private volatile CompletionNames completionNames = new CompletionNames(List.of(), List.of(), List.of(), Map.of());
    private long nextCompletionRefresh;
    private long nextRegionsRefresh;
    private final Map<UUID, Custody.RecoveryInspection> recoveryHints = new java.util.concurrent.ConcurrentHashMap<>();

    @Override public void onEnable() {
        saveDefaultConfig();
        SiegeMessages.initialize();
        nativeScreens = new NativeTownyScreens(getLogger(), (townId, siegeId) -> {
            var view = nativeConquests == null ? null : nativeConquests.find(townId);
            return view != null && view.siegeId().equals(siegeId);
        });
        try {
            automationSettings = AutomationSettings.from(getConfig());
            if (automationSettings.enabled() && !getConfig().getBoolean("transfers.enabled", false))
                throw new IllegalStateException("Automatic banner sieges require inventory transfers.enabled");
            String token = System.getenv(getConfig().getString("coordinator-token-environment", "SIEGE_TOWNY_TOKEN"));
            if (token == null || token.isBlank()) throw new IllegalStateException("Coordinator token environment variable is missing");
            client = new ControlClient(URI.create(getConfig().getString("coordinator-url")), token);
            if (getConfig().getBoolean("chat.enabled", true)) startNetworkChat();
            if (getConfig().getBoolean("transfers.enabled", false)) {
                returns = new TownyReturns(this);
                var requiredAdapters = new HashSet<>(getConfig().getStringList("transfers.required-state-adapters"));
                requiredAdapters.add("paper:standard-v1");
                playerCustody = new PaperCustody(this, new PaperCustody.Settings(Custody.Kind.TOWNY, null,
                        getDataFolder().toPath().resolve("custody"), 20, requiredAdapters), client, new PaperCustody.Hooks() {
                    @Override public boolean importMutatesWorld() { return false; }
                    @Override public boolean exportMutatesWorld() { return false; }
                    @Override public boolean validateEntry(Player player, UUID siegeId) { return ready; }
                    @Override public Location entryLocation(Player player, UUID siegeId) { throw new IllegalStateException("Towny cannot stage an instance arrival"); }
                    @Override public Location returnLocation(Player player, Custody.Reason reason) { throw new IllegalStateException("Return requires its transfer identity"); }
                    @Override public Location returnLocation(Player player, Custody.Transfer transfer) { return returns.resolve(player, transfer); }
                    @Override public CompletionStage<Location> returnLocationAsync(Player player,Custody.Transfer transfer) { return returns.resolveAsync(player,transfer); }
                    @Override public void beforeExport(Player player, Custody.Reason reason, UUID siegeId) {
                        if (reason != Custody.Reason.ENTRY) throw new IllegalStateException("Towny only exports siege entries");
                        returns.departing(player);
                    }
                    @Override public void activated(Player player, UUID siegeId) { }
                    @Override public void deactivated(Player player, UUID siegeId) { }
                });
                getServer().getServicesManager().register(PaperCustody.class, playerCustody, this, ServicePriority.Normal);
                BackendScheduler.global(this, () -> {
                    try {
                        com.earthpol.siege.storage.StorageProviders.attach(this, playerCustody);
                        playerCustody.start();
                    } catch (RuntimeException error) {
                        getLogger().severe("Cannot establish inventory custody; stopping the backend: " + error.getMessage());
                        playerCustody.failClosed("Inventory custody startup failed");
                        Bukkit.shutdown();
                    }
                });
            }
            policies.register(this, "towny:eligibility", this::eligibility);
            registerPoliticalProvider(this, "siegebridge:outcome-only", (id, definition, result) ->
                    "Outcome, immunity and warchest effects recorded separately; no occupation or nation transfer");
            registerType(this, "siegewar:conquest", new TypeDefinition(configuredRules(), Set.of(),
                    getConfig().getString("political-provider", "siegebridge:outcome-only"),
                    getConfig().getLong("war-chest-minor", 0), getConfig().getLong("immunity-millis", 86_400_000)));
            if (getServer().getPluginManager().isPluginEnabled("SiegeWar")) {
                try {
                    nativeConquests = new NativeConquests(this, this::submitNativeVictory);
                    registerPoliticalProvider(this, NativeSiegeTerms.PROVIDER,
                            (id, definition, result) -> nativeConquests.complete(definition, result, null, true));
                    registerPoliticalProvider(this, NativeSiegeTerms.LEGACY_PROVIDER,
                            (id, definition, result) -> nativeConquests.complete(definition, result, null, true));
                } catch (LinkageError incompatible) {
                    if (automationSettings.enabled()) throw new IllegalStateException("Automatic sieges require native conquest support", incompatible);
                    getLogger().warning("Installed SiegeWar does not provide remote conquest support");
                }
            }
            if (automationSettings.enabled()) {
                if (!getServer().getPluginManager().isPluginEnabled("SiegeWar"))
                    throw new IllegalStateException("Automatic banner sieges require the supported SiegeWar plugin");
                legacyBanners = new LegacyBannerAdapter(this, getDataFolder().toPath().resolve("banner-reservations"), worker, this::declareLegacy);
                invitations = new NearbySiegeInvitations(this, automationSettings.invitationRadius(),
                        automationSettings.invitationCooldownMillis(), this::mayInvite);
            }
            getServer().getPluginManager().registerEvents(this, this);
            java.util.Objects.requireNonNull(getCommand("siegebridge")).setExecutor(this);
            java.util.Objects.requireNonNull(getCommand("siegebridge")).setTabCompleter(this);
            getServer().getServicesManager().register(TownySiegeApi.class, this, this, ServicePriority.Normal);
            worker.execute(() -> {
                try {
                    outbox = new CommandOutbox(getDataFolder().toPath().resolve("outbox"));
                    effects = new EffectJournal(getDataFolder().toPath().resolve("effects"));
                    declarations = new DeclarationJournal(getDataFolder().toPath().resolve("declarations"));
                    roleEvidence = new RoleEvidenceJournal(getDataFolder().toPath().resolve("role-evidence"));
                    if (automationSettings.enabled()) automation = new AutomationDriver(getDataFolder().toPath().resolve("automation"),
                            outbox, this::automaticAuthorization, message -> getLogger().warning(message));
                    for (var entry : outbox.all()) {
                        TownyContext.Projection context = switch (entry.request().type()) {
                            case "DECLARE" -> Protocol.body(entry.request(), Protocol.Definition.class).context();
                            case "GRANT" -> Protocol.body(entry.request(), Protocol.GrantUpdate.class).context();
                            case "AUTHORIZE" -> Protocol.body(entry.request(), Protocol.BattleAuthorization.class).context();
                            case "CONTEXT" -> Protocol.body(entry.request(), TownyContext.Projection.class);
                            default -> null;
                        };
                        if (context != null) contextRevisions.merge(context.siegeId(), context.revision(), Math::max);
                    }
                    for (var job : declarations.all()) {
                        if (job.status() == DeclarationJournal.Status.QUEUED)
                            outbox.enqueue(Protocol.request(job.intent().declarationId(), "DECLARE", job.intent().declarationId(), -1,
                                    job.actor(), job.definition()), Path.of(job.artifactPath()), job.artifactSha());
                    }
                    ready = true;
                } catch (Exception error) { fail("Cannot open durable bridge state", error); }
            });
            worker.scheduleWithFixedDelay(this::pump, 1, Math.max(2, getConfig().getInt("poll-seconds", 5)), TimeUnit.SECONDS);
        } catch (RuntimeException | IOException error) {
            getLogger().severe(error.getMessage());
            if (getConfig().getBoolean("transfers.enabled", false)) Bukkit.shutdown();
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void startNetworkChat() {
        var epmcChat = getServer().getPluginManager().getPlugin("EPMCChat");
        if (epmcChat == null || !epmcChat.isEnabled()) return;
        try {
            Class.forName("com.earthpol.epmcchat.api.NetworkChatApi", false, epmcChat.getClass().getClassLoader());
            chat = new BridgeChat(this, client);
            chat.start();
        } catch (ClassNotFoundException | LinkageError incompatible) {
            getLogger().warning("Cross-server chat requires an EPMCChat build with NetworkChatApi.");
        }
    }

    @Override public void registerPolicy(Plugin owner, String id, PolicyRegistry.Policy policy) {
        requireOwner(owner); policies.register(owner, id, policy);
    }
    @Override public void registerType(Plugin owner, String id, TypeDefinition definition) {
        requireOwner(owner); PolicyRegistry.requireId(id);
        replaceOwned(types, owner, id, java.util.Objects.requireNonNull(definition));
    }
    @Override public void registerPoliticalProvider(Plugin owner, String id, PoliticalProvider provider) {
        requireOwner(owner); PolicyRegistry.requireId(id);
        replaceOwned(political, owner, id, java.util.Objects.requireNonNull(provider));
    }
    @Override public void registerSideProvider(Plugin owner, String id, SideProvider provider) {
        requireOwner(owner); PolicyRegistry.requireId(id);
        replaceOwned(sideProviders, owner, id, java.util.Objects.requireNonNull(provider));
    }
    private synchronized <T> void replaceOwned(Map<String, Owned<T>> registry, Plugin owner, String id, T value) {
        if (registry.containsKey(id) && registry.get(id).owner() != owner)
            throw new IllegalArgumentException("Identifier belongs to another plugin: " + id);
        registry.put(id, new Owned<>(owner, value));
    }
    private void requireOwner(Plugin owner) {
        if (owner == null || !owner.isEnabled()) throw new IllegalArgumentException("Owning plugin must be enabled");
    }
    @EventHandler public void disabled(PluginDisableEvent event) {
        policies.unregisterOwner(event.getPlugin());
        types.values().removeIf(value -> value.owner() == event.getPlugin());
        political.values().removeIf(value -> value.owner() == event.getPlugin());
        sideProviders.values().removeIf(value -> value.owner() == event.getPlugin());
    }

    @Override public CompletionStage<UUID> declare(Declaration declaration) {
        requireReady();
        var existing=declarations.get(declaration.declarationId());
        if(existing!=null) {
            if(!existing.intentHash().equals(Protocol.fingerprint(declaration)))throw new IllegalArgumentException("Declaration ID already has different intent");
            if(existing.status()==DeclarationJournal.Status.FAILED || existing.status()==DeclarationJournal.Status.RECONCILIATION_REQUIRED)
                throw new IllegalStateException(existing.error());
            return CompletableFuture.completedFuture(declaration.declarationId());
        }
        return refreshFacts(declaration.actorId()).thenCompose(ignored->onMainFuture(()->declarePrepared(declaration))).thenCompose(value->value);
    }
    private CompletionStage<UUID> declareLegacy(LegacyBannerAdapter.Request request) {
        main(); requireReady();
        Declaration original = request.declaration();
        Map<String, String> frozen = AutomationPlan.freeze(original.customData(), automationSettings.region(),
                automationSettings.durationMillis(), automationSettings.intermissionMillis());
        int sessions = original.requiredBattleSessions() == null ? automationSettings.sessions() : original.requiredBattleSessions();
        Declaration declaration = new Declaration(original.declarationId(), original.actorId(), original.townId(), original.attackingNationId(),
                original.typeId(), original.worldId(), original.bannerX(), original.bannerY(), original.bannerZ(), sessions, frozen);
        var proof = new ValidatedBanner(declaration, request.camp().getPlayer() == null);
        validatedBanners.put(declaration.declarationId(), proof);
        try {
            return (proof.addonWithoutPlayer() ? declarePrepared(declaration) : declare(declaration))
                    .whenComplete((id, error) -> validatedBanners.remove(declaration.declarationId(), proof));
        } catch (RuntimeException error) {
            validatedBanners.remove(declaration.declarationId(), proof);
            throw error;
        }
    }
    private boolean validatedBanner(PolicyRegistry.Context context) {
        ValidatedBanner proof = validatedBanners.get(context.siegeId());
        Declaration declaration = proof == null ? null : proof.declaration();
        return declaration != null && declaration.actorId().equals(context.actorId()) && declaration.townId().equals(context.targetTownId())
                && declaration.attackingNationId().equals(context.attackerNationId()) && declaration.typeId().equals(context.typeId());
    }
    private CompletionStage<UUID> declarePrepared(Declaration declaration) {
        main(); requireReady();
        var existing = declarations.get(declaration.declarationId());
        if (existing != null) {
            if (!existing.intentHash().equals(Protocol.fingerprint(declaration)))
                throw new IllegalArgumentException("Declaration ID already has different intent");
            if (existing.status() == DeclarationJournal.Status.FAILED || existing.status() == DeclarationJournal.Status.RECONCILIATION_REQUIRED)
                throw new IllegalStateException(existing.error());
            return CompletableFuture.completedFuture(declaration.declarationId());
        }
        if (!capturing.add(declaration.declarationId())) throw new IllegalStateException("Declaration capture is already in progress");
        try {
            TypeDefinition configured = type(declaration.typeId());
            var proof = validatedBanners.get(declaration.declarationId());
            if (proof == null && "siegewar:revolt".equals(declaration.typeId()))
                throw new IllegalArgumentException("Place a native revolt banner to declare a revolt");
            boolean useNative = nativeConquests != null && (proof != null || "siegewar:conquest".equals(declaration.typeId())
                    && ("siegebridge:outcome-only".equals(configured.politicalProviderId())
                        || NativeSiegeTerms.PROVIDER.equals(configured.politicalProviderId())
                        || NativeSiegeTerms.LEGACY_PROVIDER.equals(configured.politicalProviderId())));
            Town target = useNative ? town(declaration.townId()) : null;
            NativeSiegeTerms nativeTerms = useNative ? nativeConquests.terms(declaration.declarationId(), target, declaration.typeId(), proof != null) : null;
            TypeDefinition type = nativeTerms == null ? configured : new TypeDefinition(configured.rules(), configured.requiredPolicies(),
                    NativeSiegeTerms.PROVIDER, nativeTerms.warChestMinor(), nativeConquests.immunityMillis(target));
            Player actor = Bukkit.getPlayer(declaration.actorId());
            if (actor == null && (proof == null || !proof.addonWithoutPlayer()))
                throw new IllegalArgumentException("Declaration actor must be online");
            PolicyRegistry.Context context = new PolicyRegistry.Context(PolicyRegistry.Action.DECLARE,
                    declaration.actorId(), declaration.declarationId(), declaration.townId(), declaration.attackingNationId(), declaration.typeId(), Side.ATTACKERS);
            approved(type, context);
            Protocol.Actor wireActor = new Protocol.Actor(declaration.actorId().toString(), actor != null && facts(actor.getUniqueId()).administrator());
            return CompletableFuture.supplyAsync(() -> {
                try { return declarations.reserve(declaration, type, wireActor, nativeTerms); }
                catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
            }, worker).thenCompose(job -> onMainFuture(() -> captureJob(job))).thenCompose(value->value)
                    .thenCompose(draft -> CompletableFuture.supplyAsync(() -> {
                try {
                    SnapshotCapture.Artifact artifact = SnapshotCapture.write(draft.captured(), getDataFolder().toPath().resolve("artifacts"));
                    getLogger().info("Declaration snapshot " + declaration.declarationId() + " captured: "
                            + artifact.bytes() + " bytes in native region files, captureMs="
                            + Math.max(0, System.currentTimeMillis() - artifact.manifest().bounds().capturedAtMillis()));
                    var boundary = artifact.manifest().bounds();
                    Protocol.Snapshot snapshot = new Protocol.Snapshot(UUID.nameUUIDFromBytes(artifact.sha256().getBytes(StandardCharsets.UTF_8)),
                            artifact.sha256(), artifact.bytes(), new Protocol.Bounds(boundary.worldId(), boundary.minX(), boundary.minY(),
                            boundary.minZ(), boundary.sizeX(), boundary.sizeY(), boundary.sizeZ()), draft.claims(), boundary.capturedAtMillis());
                    Protocol.Definition definition = new Protocol.Definition(declaration.declarationId(), declaration.townId(),
                            declaration.attackingNationId(), draft.defendingNation(), draft.townName(), draft.attackerName(), declaration.typeId(), snapshot,
                            declaration.bannerX(), declaration.bannerY(), declaration.bannerZ(), draft.radius(), draft.offset(), draft.worldSize(), draft.rules(),
                            type.warChestMinor(), type.immunityMillis(), draft.wilderness(), type.politicalProviderId(), draft.customData(), draft.context());
                    declarations.captured(declaration.declarationId(), definition, artifact.file(), artifact.sha256());
                    outbox.enqueue(Protocol.request(declaration.declarationId(), "DECLARE", declaration.declarationId(), -1, wireActor, definition),
                            artifact.file(), artifact.sha256());
                    return declaration.declarationId();
                } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
            }, worker)).whenComplete((id, error) -> {
                onMain(() -> capturing.remove(declaration.declarationId()));
                if (error != null && !stopping) worker.execute(() -> {
                    try {
                        var job = declarations.get(declaration.declarationId());
                        if (job != null && job.status() == DeclarationJournal.Status.CAPTURING) {
                            boolean artifactExists = java.nio.file.Files.exists(getDataFolder().toPath().resolve("artifacts").resolve(declaration.declarationId() + ".nbt"));
                            declarations.update(declaration.declarationId(), artifactExists ? DeclarationJournal.Status.RECONCILIATION_REQUIRED : DeclarationJournal.Status.FAILED,
                                    "Declaration was not accepted: " + rootMessage(error));
                        }
                    } catch (IOException failure) { fail("Cannot retain failed declaration", failure); }
                });
            });
        } catch (RuntimeException error) {
            capturing.remove(declaration.declarationId());
            throw new IllegalStateException("Declaration was not accepted: " + error.getMessage(), error);
        }
    }

    private record CapturedDraft(SnapshotCapture.Captured captured, List<Protocol.Claim> claims, UUID defendingNation,
                                 String townName, String attackerName, Rules rules, double radius, double offset,
                                 double worldSize, boolean wilderness, TownyContext.Projection context, Map<String, String> customData) {}

    private CompletionStage<CapturedDraft> captureJob(DeclarationJournal.Job job) throws IOException {
        main();
        Declaration declaration = job.intent(); TypeDefinition type = job.type();
        approved(type, new PolicyRegistry.Context(PolicyRegistry.Action.DECLARE, declaration.actorId(), declaration.declarationId(),
                declaration.townId(), declaration.attackingNationId(), declaration.typeId(), Side.ATTACKERS));
        Town town = town(declaration.townId()); Nation attacker = nation(declaration.attackingNationId());
        World world = Bukkit.getWorld(declaration.worldId());
        if (world == null) throw new IllegalArgumentException("Declaration world is unavailable");
        var plan = SnapshotCapture.plan(declaration.declarationId(), town,
                new Location(world, declaration.bannerX(), declaration.bannerY(), declaration.bannerZ()),
                getConfig().getInt("snapshot.surround-blocks", 32), getConfig().getLong("snapshot.maximum-blocks", 4_000_000_000L),
                getConfig().getLong("snapshot.maximum-bytes", 536_870_912), getConfig().getInt("snapshot.area-size", 2048));
        var bounds = plan.manifest().bounds();
        long chunks = (long) (Math.floorDiv(bounds.minX() + bounds.sizeX() - 1, 16) - Math.floorDiv(bounds.minX(), 16) + 1)
                * (Math.floorDiv(bounds.minZ() + bounds.sizeZ() - 1, 16) - Math.floorDiv(bounds.minZ(), 16) + 1);
        getLogger().info("Capturing declaration snapshot " + declaration.declarationId() + ": "
                + bounds.sizeX() + "x" + bounds.sizeY() + "x" + bounds.sizeZ() + " blocks in " + chunks
                + " chunks; exporting only their native region files");
        int blockSize = com.palmergames.bukkit.towny.TownySettings.getTownBlockSize();
        List<Protocol.Claim> claims = plan.manifest().claims().stream().map(claim -> new Protocol.Claim(claim.townId(),
                claim.townX() * blockSize, claim.townZ() * blockSize, blockSize, peaceful(town(claim.townId())), claim.pvp())).toList();
        Rules configured = type.rules();
        int sessions = declaration.requiredBattleSessions() == null ? configured.requiredBattleSessions() : declaration.requiredBattleSessions();
        var nativeScoring = job.nativeTerms() == null ? null : nativeConquests.battleScoring(attacker, sessions, job.nativeTerms().base());
        Rules rules = nativeScoring == null ? new Rules(configured.captureDurationMillis(), configured.controlIntervalMillis(),
                configured.attackerControlPoints(), configured.defenderControlPoints(), configured.attackerDeathPoints(), configured.defenderDeathPoints(),
                configured.reversalBonusEnabled(), configured.reversalBonusFactor(), configured.aggregation(), sessions) : nativeScoring.rules();
        UUID defendingNation=town.hasNation() && !"siegewar:revolt".equals(declaration.typeId()) ? town.getNationOrNull().getUUID() : null;
        String townName=town.getName(),attackerName=attacker.getName();
        double radius = nativeScoring == null ? getConfig().getDouble("capture-radius", 16) : nativeScoring.captureRadius();
        double offset = nativeScoring == null ? getConfig().getDouble("capture-minimum-height-offset", -.5) : -.5;
        boolean wilderness = nativeScoring == null ? getConfig().getBoolean("require-wilderness-capture", true) : nativeScoring.requireWilderness();
        var nativeCombat = nativeScoring == null ? null : nativeConquests.combatRules(world);
        var customData = nativeScoring == null ? declaration.customData() : nativeCombat.freeze(
                nativeScoring.nativeRules().freeze(job.nativeTerms().freeze(declaration.customData())));
        var projected = presentation(TownyContextFactory.capture(declaration.declarationId(), 1, town.getUUID(), attacker.getUUID(),
                plan.manifest().contextClaims(), captureSettings(world, nativeCombat != null),
                List.of(declaration.actorId()), roleEvidence::get, null), type.warChestMinor(), declaration.typeId());
        var context = nativeCombat == null ? projected : TownyContextFactory.combatContext(projected, world, null, false);
        return SnapshotCapture.captureAsync(this,plan,worker).thenCompose(captured -> nativeScreens.enrich(context)
                .thenApply(formatted -> new CapturedDraft(captured,claims,
                        defendingNation,townName,attackerName,rules,radius,offset,bounds.sizeX(),wilderness,formatted,customData)));
    }

    @Override public CompletionStage<Protocol.SiegeView> query(UUID siegeId) {
        requireReady();
        return query(siegeId, worker);
    }
    private CompletionStage<Protocol.SiegeView> query(UUID siegeId, java.util.concurrent.Executor executor) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "GET", siegeId, -1,
                        Protocol.Actor.system("towny-bridge"), null));
                if (!response.accepted()) throw new IllegalStateException(response.message());
                return Protocol.read(response, Protocol.SiegeView.class);
            } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
        }, executor);
    }

    @Override public CompletionStage<Custody.View> custody(UUID playerId) {
        requireReady();
        return CompletableFuture.supplyAsync(() -> {
            try {
                Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "CUSTODY_GET", null, -1,
                        Protocol.Actor.system("towny-custody"), new Custody.Player(playerId)));
                if (!response.accepted()) throw new IllegalStateException(response.message());
                return Protocol.read(response, Custody.View.class);
            } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
        }, worker);
    }

    @Override public CompletionStage<UUID> refreshContext(UUID siegeId) {
        requireReady();
        return query(siegeId).thenCompose(view -> onMainFuture(() -> {
            var context = refreshedContext(view, List.of());
            if (context == null) throw new IllegalStateException("This declaration predates the typed Towny land snapshot; its original claim protection cannot be reconstructed");
            return Protocol.request(UUID.randomUUID(), "CONTEXT", siegeId, view.revision(), Protocol.Actor.system("towny-context"), context);
        })).thenCompose(this::enqueue);
    }

    @Override public CompletionStage<Void> enterSiege(UUID playerId, UUID siegeId) {
        requireReady();
        if (playerCustody == null || playerCustody.quarantined()) throw new IllegalStateException("Network custody is unavailable");
        long started = System.nanoTime();
        long[] stages = new long[4];
        return entryReadyView(siegeId, System.currentTimeMillis() + 20_000).thenApply(view -> { stages[0] = System.nanoTime(); return view; })
                .thenCompose(view -> refreshFacts(playerId).thenApply(ignored -> view)).thenCompose(view -> onMainFuture(() -> {
            Player player = Bukkit.getPlayer(playerId);
            if (player == null || !player.isOnline()) throw new IllegalStateException("Entry requires an online Towny player");
            if (AutomaticEntryWindow.waiting(view, System.currentTimeMillis()))
                throw new IllegalStateException("The next battle is being authorized; try joining again shortly");
            if (facts(playerId).mode() != org.bukkit.GameMode.SURVIVAL && facts(playerId).mode() != org.bukkit.GameMode.ADVENTURE)
                throw new IllegalStateException("Entry requires survival or adventure mode");
            TypeDefinition type = type(view.definition().modeId());
            Side side = membership(playerId, view.definition());
            if (side == Side.NONE) throw new IllegalStateException("Player is not an eligible siege participant");
            for (var action : List.of(PolicyRegistry.Action.ENTER, PolicyRegistry.Action.PREPARE))
                approved(type, context(action, playerId, view.definition(), side));
            long now = System.currentTimeMillis();
            BattlePlan candidate = view.runtimeState() == null ? null : view.runtimeState().battle();
            BattlePlan battle = candidate == null || now >= candidate.endsAtMillis()
                    || view.results().stream().anyMatch(result -> result.battleId().equals(candidate.battleId())) ? null : candidate;
            if (battle != null) for (var action : List.of(PolicyRegistry.Action.FIGHT, PolicyRegistry.Action.CAPTURE))
                approved(type, context(action, playerId, view.definition(), side));
            var published=view.runtimeState();
            Grant reusable=PublishedEntryGrant.find(view.lifecycle(),view.epoch(),published==null?null:published.phase(),battle,
                    published==null?List.of():published.grants(),playerId,side,now);
            if(reusable!=null) {
                stages[1]=System.nanoTime();
                return new EntryAuthorization(view,reusable,reusable,null,true);
            }
            Grant preparation = new Grant(UUID.randomUUID(), playerId, side, Set.of(Scope.ENTER, Scope.PREPARE), null, now,
                    Math.addExact(now, getConfig().getLong("preparation-grant-millis", 86_400_000)));
            Grant grant = battle == null ? preparation : new Grant(UUID.randomUUID(), playerId, side, EnumSet.allOf(Scope.class),
                    battle.battleId(), now, battle.endsAtMillis());
            var entry = new EntryAuthorization(view, grant, preparation, refreshedContext(view, List.of(playerId)),false);
            stages[1] = System.nanoTime();
            return entry;
        })).thenCompose(entry -> CompletableFuture.supplyAsync(() -> {
            if(entry.published()){stages[2]=System.nanoTime();return entry;}
            try {
                List<Grant> grants = entry.grant().grantId().equals(entry.preparation().grantId())
                        ? List.of(entry.preparation()) : List.of(entry.preparation(), entry.grant());
                Protocol.Response accepted = client.call(Protocol.request(entry.preparation().grantId(), "ADMIT", siegeId, -1,
                        Protocol.Actor.system("towny-entry-policy"), new Protocol.Admission(grants, entry.context())));
                if (!accepted.accepted()) throw new IllegalStateException(accepted.message());
                stages[2] = System.nanoTime();
                return entry;
            } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
        }, entryIo)).thenCompose(entry -> awaitEntryGrant(entry, System.currentTimeMillis() + 60_000)).thenCompose(entry -> onPlayerFuture(playerId,() -> {
            stages[3] = System.nanoTime();
            Player player = Bukkit.getPlayer(playerId);
            if (player == null) throw new IllegalStateException("Player disconnected before entry");
            return playerCustody.enter(player, siegeId, entry.view().epoch(), entry.grant().grantId());
        })).thenCompose(stage -> stage).whenComplete((ignored, failure) -> {
            long finished = System.nanoTime();
            getLogger().info("Siege entry " + playerId + " -> " + siegeId + " " + (failure == null ? "submitted" : "failed")
                    + ": total=" + TimeUnit.NANOSECONDS.toMillis(finished - started) + "ms"
                    + ", lookup/policy/admission/worker-ready cumulative="
                    + java.util.Arrays.toString(java.util.Arrays.stream(stages)
                    .map(at -> at == 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(at - started)).toArray()) + "ms");
        });
    }
    private record EntryAuthorization(Protocol.SiegeView view, Grant grant, Grant preparation, TownyContext.Projection context,boolean published) { }

    private CompletionStage<Protocol.SiegeView> entryReadyView(UUID siegeId, long deadline) {
        return query(siegeId, entryIo).thenCompose(view -> {
            if (!AutomaticEntryWindow.waiting(view, System.currentTimeMillis())) return CompletableFuture.completedFuture(view);
            if (System.currentTimeMillis() >= deadline) return CompletableFuture.failedFuture(new IllegalStateException(
                    "Automatic battle authorization is not ready yet; your inventory remains on Towny. Check siege status and try again."));
            var pending = new CompletableFuture<Protocol.SiegeView>();
            entryIo.schedule(() -> entryReadyView(siegeId, deadline).whenComplete((current, error) -> {
                if (error == null) pending.complete(current); else pending.completeExceptionally(error);
            }), 250, TimeUnit.MILLISECONDS);
            return pending;
        });
    }

    private CompletionStage<EntryAuthorization> awaitEntryGrant(EntryAuthorization entry, long deadline) {
        // runtimeState comes from an accepted durable worker report for this exact assignment epoch.
        // Fresh Towny mode/membership/policy checks still ran before selecting this published grant.
        if(entry.published())return CompletableFuture.completedFuture(entry);
        return queryAdmission(entry).thenCompose(current -> {
            if (current.epoch() != entry.view().epoch() || current.lifecycle() != Protocol.Lifecycle.READY
                    && current.lifecycle() != Protocol.Lifecycle.ACTIVE)
                return CompletableFuture.failedFuture(new IllegalStateException("Instance is no longer available for entry"));
            if (current.acknowledged()) {
                if (!current.succeeded()) return CompletableFuture.failedFuture(new IllegalStateException(
                        current.error() == null ? "Worker rejected admission" : current.error()));
                if (!current.grantIds().containsAll(List.of(entry.grant().grantId(), entry.preparation().grantId())))
                    return CompletableFuture.failedFuture(new IllegalStateException("Worker admission differs from the approved grants"));
                return CompletableFuture.completedFuture(entry);
            }
            if (System.currentTimeMillis() >= deadline)
                return CompletableFuture.failedFuture(new IllegalStateException("Worker has not acknowledged admission; entry was not started"));
            CompletableFuture<EntryAuthorization> next = new CompletableFuture<>();
            entryIo.schedule(() -> awaitEntryGrant(entry, deadline).whenComplete((readyEntry, error) -> {
                if (error == null) next.complete(readyEntry); else next.completeExceptionally(error);
            }), 100, TimeUnit.MILLISECONDS);
            return next;
        });
    }

    private CompletionStage<Protocol.AdmissionStatus> queryAdmission(EntryAuthorization entry) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "GET_ADMISSION", entry.view().definition().siegeId(), -1,
                        Protocol.Actor.system("towny-entry-policy"), new Protocol.AdmissionQuery(entry.preparation().grantId(), entry.view().epoch())));
                if (!response.accepted()) throw new IllegalStateException(response.message());
                return Protocol.read(response, Protocol.AdmissionStatus.class);
            } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
        }, entryIo);
    }

    @Override public CompletionStage<UUID> grantPreparation(UUID siegeId, UUID playerId, boolean spectator) {
        return grantParticipant(siegeId, playerId, spectator, false);
    }
    @Override public CompletionStage<UUID> grantParticipation(UUID siegeId, UUID playerId, boolean spectator) {
        return grantParticipant(siegeId, playerId, spectator, true);
    }
    private CompletionStage<UUID> grantParticipant(UUID siegeId, UUID playerId, boolean spectator, boolean currentBattle) {
        requireReady();
        return query(siegeId).thenCompose(view -> refreshAuthorization(playerId, view).thenCompose(ignored -> onMainFuture(() -> {
            TypeDefinition type = type(view.definition().modeId());
            Side side = spectator ? Side.NONE : membership(playerId, view.definition());
            if (!spectator && side == Side.NONE) throw new IllegalArgumentException("Player is not an eligible participant");
            PolicyRegistry.Context context = context(PolicyRegistry.Action.ENTER, playerId, view.definition(), side);
            approved(type, context);
            if (!spectator) approved(type, context(PolicyRegistry.Action.PREPARE, playerId, view.definition(), side));
            long now = System.currentTimeMillis();
            BattlePlan plan = currentBattle && view.runtimeState() != null && view.runtimeState().phase() == Phase.BATTLE
                    ? view.runtimeState().battle() : null;
            if (plan != null && now >= plan.endsAtMillis()) plan = null;
            Set<Scope> scopes = spectator ? Set.of(Scope.ENTER) : Set.of(Scope.ENTER, Scope.PREPARE);
            if (plan != null && !spectator) {
                approved(type, context(PolicyRegistry.Action.FIGHT, playerId, view.definition(), side));
                approved(type, context(PolicyRegistry.Action.CAPTURE, playerId, view.definition(), side));
                scopes = EnumSet.allOf(Scope.class);
            }
            Grant grant = new Grant(UUID.randomUUID(), playerId, side, scopes, plan == null ? null : plan.battleId(),
                    now, plan == null ? Math.addExact(now, getConfig().getLong("preparation-grant-millis", 86_400_000)) : plan.endsAtMillis());
            return Protocol.request(UUID.randomUUID(), "GRANT", siegeId, -1, Protocol.Actor.system("towny-policy"),
                    new Protocol.GrantUpdate(grant, refreshedContext(view, List.of(playerId))));
        }))).thenCompose(this::enqueue);
    }

    @Override public CompletionStage<UUID> authorizeBattle(CommandSender administrator, UUID siegeId,
                                                          BattlePlan plan, Collection<UUID> players) {
        requireReady();
        List<UUID> roster = List.copyOf(players);
        return onSenderFuture(administrator,()->{admin(administrator);return actor(administrator);}).thenCompose(wireActor ->
                query(siegeId).thenCompose(view -> CompletableFuture.allOf(roster.stream()
                        .map(player -> refreshAuthorization(player, view).toCompletableFuture()).toArray(CompletableFuture[]::new))
                        .thenCompose(ignored -> onMainFuture(() -> {
            TypeDefinition type = type(view.definition().modeId());
            List<Grant> grants = new ArrayList<>();
            for (UUID playerId : roster) {
                Side side = membership(playerId, view.definition());
                if (side == Side.NONE) throw new IllegalArgumentException("Ineligible battle participant " + playerId);
                for (var action : List.of(PolicyRegistry.Action.ENTER, PolicyRegistry.Action.PREPARE,
                        PolicyRegistry.Action.FIGHT, PolicyRegistry.Action.CAPTURE))
                    approved(type, context(action, playerId, view.definition(), side));
                grants.add(new Grant(UUID.randomUUID(), playerId, side, EnumSet.allOf(Scope.class), plan.battleId(),
                        plan.startsAtMillis(), plan.endsAtMillis()));
            }
            return Protocol.request(UUID.randomUUID(), "AUTHORIZE", siegeId, -1, wireActor,
                    new Protocol.BattleAuthorization(plan, grants, refreshedContext(view, roster)));
        }))).thenCompose(this::enqueue));
    }

    @Override public CompletionStage<UUID> chooseRegion(CommandSender administrator, UUID siegeId, String region) {
        return administrative(administrator,"REGION",siegeId,new Protocol.RegionChoice(region));
    }

    /** Refresh each candidate independently: one departed or demoted resident must not stop everybody else's session. */
    private CompletionStage<Protocol.BattleAuthorization> automaticAuthorization(Protocol.SiegeView view, BattlePlan plan) {
        if (view.victoryDecision() != null && activeTownyLosses.containsKey(view.definition().siegeId()))
            return CompletableFuture.completedFuture(new Protocol.BattleAuthorization(plan, List.of(), null));
        return onMainFuture(() -> {
            Set<UUID> candidates = new HashSet<>();
            for (Player online : Bukkit.getOnlinePlayers()) if (politicallyRelated(online.getUniqueId(), view.definition())) candidates.add(online.getUniqueId());
            if (view.runtimeState() != null) view.runtimeState().grants().forEach(grant -> candidates.add(grant.playerId()));
            return candidates;
        }).thenCompose(candidates -> {
            Map<UUID, Boolean> refreshed = new java.util.concurrent.ConcurrentHashMap<>();
            CompletableFuture<?>[] pending = candidates.stream().map(id -> refreshAuthorization(id, view)
                    .handle((ignored, error) -> { refreshed.put(id, error == null); return null; }).toCompletableFuture()).toArray(CompletableFuture[]::new);
            return CompletableFuture.allOf(pending).thenCompose(ignored -> onMainFuture(() -> {
                TypeDefinition type = type(view.definition().modeId()); List<Grant> grants = new ArrayList<>(); List<UUID> roster = new ArrayList<>();
                for (UUID id : candidates) {
                    if (!Boolean.TRUE.equals(refreshed.get(id))) continue;
                    try {
                        Side side = membership(id, view.definition()); if (side == Side.NONE) continue;
                        for (var action : List.of(PolicyRegistry.Action.ENTER, PolicyRegistry.Action.PREPARE, PolicyRegistry.Action.FIGHT, PolicyRegistry.Action.CAPTURE))
                            approved(type, context(action, id, view.definition(), side));
                        grants.add(new Grant(UUID.nameUUIDFromBytes((plan.battleId() + ":" + id).getBytes(StandardCharsets.UTF_8)), id, side,
                                EnumSet.allOf(Scope.class), plan.battleId(), plan.startsAtMillis(), plan.endsAtMillis()));
                        roster.add(id);
                    } catch (RuntimeException denied) { /* This player's current policy no longer allows the battle. */ }
                }
                return new Protocol.BattleAuthorization(plan, grants, refreshedContext(view, roster));
            }));
        }).thenCompose(authorization -> nativeScreens.enrich(Protocol.request(UUID.randomUUID(), "AUTHORIZE", view.definition().siegeId(), -1,
                        Protocol.Actor.system("towny-automatic-roster"), authorization))
                .thenApply(request -> Protocol.body(request, Protocol.BattleAuthorization.class)))
                .thenApplyAsync(authorization -> {
                    // Publish preparation before AUTHORIZE in the same durable outbox. Battle-only fast entry
                    // must not strand a player in the following intermission or omit them from the next roster.
                    var schedule = AutomationPlan.read(view.definition().customData()).orElseThrow();
                    long span = Math.addExact(Math.multiplyExact((long) view.definition().rules().requiredBattleSessions(), schedule.durationMillis()),
                            Math.multiplyExact(view.definition().rules().requiredBattleSessions() - 1L, schedule.intermissionMillis()));
                    for (Grant battleGrant : authorization.grants()) {
                        boolean covered = view.runtimeState() != null && view.runtimeState().grants().stream().anyMatch(grant ->
                                grant.playerId().equals(battleGrant.playerId()) && grant.battleId() == null && grant.side() == battleGrant.side()
                                        && grant.scopes().containsAll(Set.of(Scope.ENTER, Scope.PREPARE))
                                        && grant.validFromMillis() <= System.currentTimeMillis() && grant.expiresAtMillis() >= plan.endsAtMillis());
                        if (covered) continue;
                        UUID command = UUID.nameUUIDFromBytes((plan.battleId() + ":preparation:" + battleGrant.playerId()).getBytes(StandardCharsets.UTF_8));
                        if (outbox.get(command) != null) continue;
                        Grant preparation = new Grant(command, battleGrant.playerId(), battleGrant.side(), Set.of(Scope.ENTER, Scope.PREPARE), null,
                                Math.max(0, plan.startsAtMillis() - schedule.intermissionMillis()), Math.addExact(plan.endsAtMillis(), Math.addExact(span, 3_600_000)));
                        try { outbox.enqueue(Protocol.request(command, "GRANT", view.definition().siegeId(), -1, Protocol.Actor.system("towny-automatic-preparation"),
                                new Protocol.GrantUpdate(preparation)), null, null); }
                        catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
                    }
                    return authorization;
                }, worker);
    }

    private boolean politicallyRelated(UUID player, Protocol.Definition definition) {
        main();
        if (!sideProviders.isEmpty()) return true;
        if (nativeConquests != null) {
            var override = nativeConquests.sideOverride(definition, player);
            if (override.isPresent()) return override.get() != Side.NONE;
        }
        Resident resident = TownyAPI.getInstance().getResident(player); Town home = resident == null ? null : resident.getTownOrNull();
        if (home == null) return false;
        if (home.getUUID().equals(definition.townId())) return true;
        Nation own = home.getNationOrNull(), attacker = TownyAPI.getInstance().getNation(definition.attackingNationId());
        Nation defender = definition.defendingNationId() == null ? null : TownyAPI.getInstance().getNation(definition.defendingNationId());
        return own != null && (attacker != null && (own.equals(attacker) || own.hasMutualAlly(attacker))
                || defender != null && (own.equals(defender) || own.hasMutualAlly(defender)));
    }
    private CompletionStage<Boolean> mayInvite(UUID player, Protocol.SiegeView view) {
        return onMainFuture(() -> politicallyRelated(player, view.definition())).thenCompose(related -> {
            if (!related) return CompletableFuture.completedFuture(false);
            return refreshFacts(player).thenCompose(ignored -> onMainFuture(() -> {
                try {
                    Side side = membership(player, view.definition()); if (side == Side.NONE) return false;
                    TypeDefinition type = type(view.definition().modeId());
                    approved(type, context(PolicyRegistry.Action.ENTER, player, view.definition(), side));
                    approved(type, context(PolicyRegistry.Action.PREPARE, player, view.definition(), side));
                    return true;
                } catch (RuntimeException denied) { return false; }
            }));
        });
    }
    @Override public CompletionStage<UUID> retryProvisioning(CommandSender administrator, UUID siegeId) {
        return administrative(administrator,"RETRY",siegeId,null);
    }
    @Override public CompletionStage<UUID> recoverInstance(CommandSender administrator, UUID siegeId) {
        return administrative(administrator,"RECOVER",siegeId,null);
    }
    @Override public CompletionStage<UUID> cancelSiege(CommandSender administrator, UUID siegeId, String reason) {
        return administrative(administrator,"CANCEL",siegeId,new Protocol.Cancel(reason));
    }
    private CompletionStage<UUID> administrative(CommandSender sender,String type,UUID siegeId,Object body) {
        requireReady();
        return onSenderFuture(sender,()->{admin(sender);return actor(sender);})
                .thenCompose(actor->enqueue(Protocol.request(UUID.randomUUID(),type,siegeId,-1,actor,body)));
    }
    @Override public CompletionStage<Custody.RecoveryInspection> inspectCustody(CommandSender administrator, UUID playerId) {
        return recoveryControl(administrator,"CUSTODY_INSPECT",new Custody.Player(playerId));
    }
    @Override public CompletionStage<Custody.RecoveryInspection> prepareCustodyRecovery(CommandSender administrator,
            UUID playerId, UUID transferId, long ownershipEpoch) {
        return recoveryControl(administrator,"CUSTODY_RECOVERY_PREPARE",new Custody.RecoveryRequest(playerId,transferId,ownershipEpoch));
    }
    @Override public CompletionStage<Custody.RecoveryInspection> commitCustodyRecovery(CommandSender administrator,
            UUID playerId, UUID transferId, long ownershipEpoch, UUID planId) {
        return recoveryControl(administrator,"CUSTODY_RECOVERY_COMMIT",new Custody.RecoveryCommit(playerId,transferId,ownershipEpoch,planId));
    }
    private CompletionStage<Custody.RecoveryInspection> recoveryControl(CommandSender administrator,String type,Object body) {
        requireReady();
        return onSenderFuture(administrator,()->{admin(administrator);return actor(administrator);}).thenCompose(actor ->
                CompletableFuture.supplyAsync(() -> {
            try {
                Protocol.Request request=Protocol.request(UUID.randomUUID(),type,null,-1,actor,body);
                Protocol.Response response=client.call(request);
                if(!response.accepted())throw new IllegalStateException(response.code()+": "+response.message());
                return Protocol.read(response,Custody.RecoveryInspection.class);
            }catch(Exception error){throw new java.util.concurrent.CompletionException(error);}
        },worker));
    }
    private CompletionStage<UUID> submitNativeVictory(NativeConquests.EndRequest ending) {
        if (!ready || stopping) return CompletableFuture.failedFuture(new IllegalStateException("The Towny bridge is unavailable"));
        var local = declarations.get(ending.siegeId());
        if (local == null || local.definition() == null || !NativeSiegeTerms.appliesTo(local.definition())
                || local.status() != DeclarationJournal.Status.ACCEPTED)
            return CompletableFuture.failedFuture(new IllegalStateException("There is no active native remote declaration for this siege"));
        return enqueue(Protocol.request(UUID.randomUUID(), "DECIDE", ending.siegeId(), -1, ending.actor(), ending.decision()));
    }

    private CompletionStage<UUID> enqueue(Protocol.Request request) {
        return nativeScreens.enrich(request).thenCompose(enriched -> CompletableFuture.supplyAsync(() -> {
            try {
                outbox.enqueue(enriched, null, null);
                worker.execute(this::pump);
                return enriched.commandId();
            }
            catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
        }, worker));
    }

    private void pump() {
        if (!ready || stopping) return;
        try {
            // Receipt and local projection writes are separate durable steps; repair their crash gap.
            for (var entry : outbox.all()) {
                var job = declarations.get(entry.request().siegeId());
                if (job == null) continue;
                if (entry.status() == CommandOutbox.Status.ACCEPTED && entry.request().type().equals("DECLARE")
                        && job.status() == DeclarationJournal.Status.QUEUED)
                    declarations.update(entry.request().siegeId(), DeclarationJournal.Status.ACCEPTED, "");
                else if (entry.status() == CommandOutbox.Status.REJECTED && entry.request().type().equals("DECLARE")
                        && job.status() != DeclarationJournal.Status.REJECTED && job.status() != DeclarationJournal.Status.RECONCILIATION_REQUIRED)
                    rejectDeclaration(Protocol.body(entry.request(), Protocol.Definition.class), entry.detail());
                else if (entry.status() == CommandOutbox.Status.ACCEPTED && entry.request().type().equals("SETTLEMENT")
                        && Protocol.body(entry.request(), Protocol.SettlementReceipt.class).status() == Protocol.SettlementStatus.APPLIED
                        && job.status() != DeclarationJournal.Status.COMPLETE)
                    declarations.update(entry.request().siegeId(), DeclarationJournal.Status.COMPLETE, "");
            }
            for (var entry : outbox.all()) {
                if (entry.status() != CommandOutbox.Status.PENDING) continue;
                var prerequisite = declarations.get(entry.request().siegeId());
                if (!entry.request().type().equals("DECLARE") && prerequisite != null
                        && prerequisite.status() != DeclarationJournal.Status.ACCEPTED && prerequisite.status() != DeclarationJournal.Status.COMPLETE) {
                    if (prerequisite.status() == DeclarationJournal.Status.REJECTED || prerequisite.status() == DeclarationJournal.Status.FAILED)
                        outbox.delivered(entry.request().commandId(), Protocol.Response.error("DECLARATION_REJECTED", prerequisite.error(), -1));
                    continue;
                }
                if (entry.request().type().equals("DECLARE")) {
                    Protocol.Definition definition = Protocol.body(entry.request(), Protocol.Definition.class);
                    if (!reservation(definition)) continue;
                    client.upload(Path.of(entry.artifactPath()), entry.artifactSha());
                }
                Protocol.Response response = client.call(entry.request());
                outbox.delivered(entry.request().commandId(), response);
                if (entry.request().type().equals("DECLARE")) {
                    if (response.accepted()) declarations.update(entry.request().siegeId(), DeclarationJournal.Status.ACCEPTED, "");
                    else rejectDeclaration(Protocol.body(entry.request(), Protocol.Definition.class), response.message());
                } else if (response.accepted() && entry.request().type().equals("SETTLEMENT")
                        && Protocol.body(entry.request(), Protocol.SettlementReceipt.class).status() == Protocol.SettlementStatus.APPLIED) {
                    declarations.update(entry.request().siegeId(), DeclarationJournal.Status.COMPLETE, "");
                }
                if (!response.accepted()) getLogger().warning("Coordinator rejected " + entry.request().type() + " " + entry.request().commandId() + ": " + response.code());
            }
            Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "LIST", null, -1,
                    Protocol.Actor.system("towny-settlement"), null));
            if (response.accepted()) {
                List<Protocol.SiegeView> views = Protocol.read(response, Protocol.SiegeViews.class).sieges();
                Map<UUID, Loss> losses = reconcileTownyLifecycle(views);
                commandUi.publish(views);
                if (invitations != null) invitations.publish(views);
                if (nativeConquests != null) nativeConquests.publish(views);
                synchronizeNative(views, losses);
                if (automation != null) automation.advance(views.stream().filter(view -> {
                    var local = declarations.get(view.definition().siegeId());
                    if (local == null || local.status() != DeclarationJournal.Status.ACCEPTED) return false;
                    UUID id = view.definition().siegeId();
                    if (losses.containsKey(id)) return view.victoryDecision() != null;
                    return !NativeSiegeTerms.appliesTo(view.definition()) || registeredNative.contains(id);
                }).toList(), System.currentTimeMillis());
                for (Protocol.SiegeView view : views) {
                    if (view.lifecycle() == Protocol.Lifecycle.CLOSED) observedTownyLosses.remove(view.definition().siegeId());
                    if (legacyBanners != null && view.lifecycle() == Protocol.Lifecycle.CLOSED)
                        legacyBanners.complete(view.definition().siegeId());
                    if (view.settlement() != null && view.settlement().status() == Protocol.SettlementStatus.APPLIED) continue;
                    if (view.lifecycle() != Protocol.Lifecycle.OUTCOME_RECORDED) continue;
                    if(view.cancellation()!=null
                            && (view.workerId()==null || view.runtimeState()!=null
                            && view.cancellation().cancellationId().equals(view.runtimeState().cancellationId()))) {
                        settleCancellation(view, losses.get(view.definition().siegeId()));continue;
                    }
                    Result terminal = view.terminalResult();
                    if (terminal != null) settle(view, terminal, losses.get(view.definition().siegeId()));
                }
            }
            long now = System.currentTimeMillis();
            if (now >= nextCompletionRefresh) {
                nextCompletionRefresh = now + 10_000;
                onMain(() -> {
                    Map<String, UUID> online = new LinkedHashMap<>();
                    Bukkit.getOnlinePlayers().forEach(player -> online.put(player.getName(), player.getUniqueId()));
                    completionNames = new CompletionNames(TownyAPI.getInstance().getTowns().stream().map(Town::getName).toList(),
                            TownyAPI.getInstance().getNations().stream().map(Nation::getName).toList(), List.copyOf(online.keySet()), Map.copyOf(online));
                });
            }
            if (now >= nextRegionsRefresh) {
                nextRegionsRefresh = now + 60_000;
                Protocol.Response regions = client.call(Protocol.request(UUID.randomUUID(), "REGIONS", null, -1,
                        Protocol.Actor.system("towny-command-ui"), null));
                // An older coordinator still supports all original commands and observed region names.
                if (regions.accepted()) commandUi.regions(Protocol.read(regions, Protocol.Regions.class).regions());
            }
            lastDeliveryError = "";
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (Exception error) {
            String failure = rootMessage(error);
            if (!failure.equals(lastDeliveryError)) getLogger().warning("Bridge delivery retained for retry: " + failure);
            lastDeliveryError = failure;
        }
    }
    @EventHandler public void commandViewerLeft(PlayerQuitEvent event) { commandUi.forget(event.getPlayer().getUniqueId().toString()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void townRuined(TownRuinedEvent event) {
        recordTownyLoss(new Loss(TownyLifecycle.Kind.TOWN_RUINED, event.getTown().getUUID()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void townDeleted(DeleteTownEvent event) {
        recordTownyLoss(new Loss(TownyLifecycle.Kind.TOWN_DELETED, event.getTownUUID()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void nationDeleted(DeleteNationEvent event) {
        recordTownyLoss(new Loss(TownyLifecycle.Kind.NATION_DELETED, event.getNationUUID()));
    }

    private void recordTownyLoss(Loss loss) {
        if (!ready || stopping) return;
        worker.execute(() -> {
            for (var job : declarations.all()) {
                if (job.definition() != null && loss.affects(job.definition())
                        && (job.status() == DeclarationJournal.Status.ACCEPTED || job.status() == DeclarationJournal.Status.QUEUED))
                    observedTownyLosses.putIfAbsent(job.definition().siegeId(), loss);
            }
            pump();
        });
    }

    /** Recheck frozen identities in case the deletion occurred while the bridge was unavailable. */
    private Map<UUID, Loss> reconcileTownyLifecycle(List<Protocol.SiegeView> views) throws Exception {
        var local = views.stream().filter(view -> view.lifecycle() != Protocol.Lifecycle.CLOSED).filter(view -> {
            var job = declarations.get(view.definition().siegeId());
            return job != null && view.definition().equals(job.definition());
        }).toList();
        if (local.isEmpty()) {
            activeTownyLosses = Map.of();
            return activeTownyLosses;
        }
        var liveLosses = onMainFuture(() -> {
            Map<UUID, Loss> found = new LinkedHashMap<>();
            for (var view : local) {
                var definition = view.definition();
                Loss loss = townyLoss(definition);
                if (loss != null) found.put(definition.siegeId(), loss);
            }
            return found;
        }).get(30, TimeUnit.SECONDS);
        for (var view : local) {
            var definition = view.definition();
            UUID id = definition.siegeId();
            Loss loss = liveLosses.get(id);
            if (loss != null) observedTownyLosses.putIfAbsent(id, loss);
            loss = observedTownyLosses.get(id);
            if (loss == null) continue;
            liveLosses.put(id, loss);
            if (!TownyLifecycle.mayCancel(view) || outbox.get(TownyLifecycle.cancellationId(id)) != null) continue;
            var request = loss.cancellation(definition);
            outbox.enqueue(request, null, null);
            var response = client.call(request);
            outbox.delivered(request.commandId(), response);
            if (!response.accepted())
                getLogger().warning("Coordinator rejected Towny lifecycle cancellation " + id + ": " + response.code());
        }
        activeTownyLosses = Map.copyOf(liveLosses);
        return activeTownyLosses;
    }

    private Loss townyLoss(Protocol.Definition definition) {
        main();
        var api = TownyAPI.getInstance();
        Town target = api.getTown(definition.townId());
        if (target == null) return new Loss(TownyLifecycle.Kind.TOWN_DELETED, definition.townId());
        if (target.isRuined()) return new Loss(TownyLifecycle.Kind.TOWN_RUINED, definition.townId());
        UUID attacker = definition.attackingNationId();
        if (api.getNation(attacker) == null) return new Loss(TownyLifecycle.Kind.NATION_DELETED, attacker);
        UUID defender = definition.defendingNationId();
        if (defender != null && api.getNation(defender) == null) return new Loss(TownyLifecycle.Kind.NATION_DELETED, defender);
        return null;
    }

    private void synchronizeNative(List<Protocol.SiegeView> views, Map<UUID, Loss> losses) throws Exception {
        if (nativeConquests == null) return;
        Map<UUID, Protocol.SiegeView> recent = new LinkedHashMap<>();
        for (var view : views) {
            var definition = view.definition();
            UUID siegeId = definition.siegeId();
            if (!NativeSiegeTerms.appliesTo(definition)) continue;
            if (losses.containsKey(siegeId)) continue;
            var local = declarations.get(siegeId);
            if (local == null || local.definition() == null || !local.definition().equals(definition)) continue;
            if (view.settlement() != null && view.settlement().status() == Protocol.SettlementStatus.APPLIED) {
                if (view.cancellation() != null && !restoredNative.contains(siegeId)
                        && syncNative(siegeId, () -> nativeConquests.cancel(definition, view.cancellation(), false)))
                    restoredNative.add(siegeId);
                if (view.cancellation() == null && NativeConquests.terminal(view) != null)
                    recent.merge(definition.townId(), view, (previous, candidate) ->
                            NativeConquests.terminal(previous).endedAtMillis() >= NativeConquests.terminal(candidate).endedAtMillis() ? previous : candidate);
                continue;
            }
            if (view.cancellation() != null || view.lifecycle() == Protocol.Lifecycle.CLOSED
                    || local.status() != DeclarationJournal.Status.ACCEPTED) continue;
            if (!registeredNative.contains(siegeId)) {
                if (!syncNative(siegeId, () -> nativeConquests.register(definition, local.intent().actorId(), true))) continue;
                if ("siegewar:revolt".equals(definition.modeId()) && !releaseRevolt(definition)) continue;
                registeredNative.add(siegeId);
            }
            var ending = view.victoryDecision();
            if (ending != null && ending.reason() != Protocol.VictoryReason.CUSTOM
                    && !markedNativeVictories.contains(ending.decisionId())
                    && syncNative(siegeId, () -> nativeConquests.markEnding(definition, ending)))
                markedNativeVictories.add(ending.decisionId());
        }
        for (var view : recent.values()) {
            var definition = view.definition();
            if (restoredNative.contains(definition.siegeId())) continue;
            var result = NativeConquests.terminal(view);
            if (syncNative(definition.siegeId(), () -> nativeConquests.restore(definition, result, view.victoryDecision())))
                restoredNative.add(definition.siegeId());
        }
    }

    private boolean syncNative(UUID siegeId, Runnable action) throws InterruptedException {
        try {
            onMainFuture(() -> { action.run(); return null; }).get(30, TimeUnit.SECONDS);
            nativeSyncErrors.remove(siegeId);
            return true;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException error) {
            String message = rootMessage(error);
            if (!message.equals(nativeSyncErrors.put(siegeId, message)))
                getLogger().warning("Native SiegeWar synchronization retained for " + siegeId + ": " + message);
            return false;
        }
    }

    private boolean releaseRevolt(Protocol.Definition definition) throws Exception {
        UUID siegeId = definition.siegeId();
        var release = execute(effectId(siegeId, "revolt-occupation"), siegeId, EffectJournal.Kind.METADATA,
                definition.townId(), 0, () -> nativeConquests.releaseRevolt(definition));
        if (release.status() == EffectJournal.Status.APPLIED) return true;
        if (warnedRevoltReleases.add(siegeId))
            getLogger().warning("Native revolt could not release occupation for " + siegeId + ": " + release.detail());
        return false;
    }

    private boolean reservation(Protocol.Definition definition) throws Exception {
        long amount = NativeSiegeTerms.reservationMinor(definition);
        if (amount == 0) return true;
        UUID payer = NativeSiegeTerms.payer(definition);
        UUID effectId = effectId(definition.siegeId(), "reservation");
        EffectJournal.Effect effect = effects.apply(effectId, definition.siegeId(), EffectJournal.Kind.RESERVATION,
                payer, amount, () -> economy(payer, true,
                        amount, "Siege reservation " + definition.siegeId()));
        return effect.status() == EffectJournal.Status.APPLIED;
    }

    private void rejectDeclaration(Protocol.Definition definition, String reason) throws Exception {
        long amount = NativeSiegeTerms.reservationMinor(definition);
        UUID payer = NativeSiegeTerms.payer(definition);
        boolean released = amount == 0;
        if (!released) {
            var reservation = effects.get(effectId(definition.siegeId(), "reservation"));
            if (reservation.status() == EffectJournal.Status.APPLIED) {
                var refund = effects.apply(effectId(definition.siegeId(), "rejected-refund"), definition.siegeId(), EffectJournal.Kind.PAYOUT,
                        payer, amount, () -> economy(payer, false,
                                amount, "Rejected siege declaration refund " + definition.siegeId()));
                released = refund.status() == EffectJournal.Status.APPLIED;
            }
        }
        declarations.update(definition.siegeId(), released ? DeclarationJournal.Status.REJECTED : DeclarationJournal.Status.RECONCILIATION_REQUIRED,
                "Coordinator rejected declaration: " + reason);
    }

    private void settleCancellation(Protocol.SiegeView view, Loss loss) throws Exception {
        var definition=view.definition();var cancellation=view.cancellation();
        var local=declarations.get(definition.siegeId());
        if(local==null)return;
        if(local.definition()==null || !Protocol.fingerprint(local.definition()).equals(Protocol.fingerprint(definition)))
            throw new IllegalStateException("Cancellation definition differs from the original local declaration");
        if (NativeSiegeTerms.appliesTo(definition)) {
            if (nativeConquests == null && loss == null) return;
            if (nativeConquests != null && !syncNative(definition.siegeId(),
                    () -> nativeConquests.cancel(definition, cancellation, true))) return;
        }
        UUID payer = NativeSiegeTerms.payer(definition);
        Protocol.SettlementReceipt settlement=CancellationSettlement.settle(definition,cancellation,effects,() ->
                onMainFuture(() -> {
                    String audit=Protocol.JSON.toJson(Map.of("outcomeId",cancellation.outcomeId(),"cancellation",cancellation));
                    Town target=TownyAPI.getInstance().getTown(definition.townId());
                    if(target!=null){target.addMetaData(new StringDataField("siegebridge_cancellation",audit),false);target.save();}
                    return audit;
                }).get(30,TimeUnit.SECONDS), knownLostAccount(loss, payer), () -> economy(payer,false,
                        NativeSiegeTerms.reservationMinor(definition),"Siege cancellation refund "+cancellation.outcomeId()));
        UUID command=UUID.nameUUIDFromBytes(("settlement:"+Protocol.fingerprint(settlement)).getBytes(StandardCharsets.UTF_8));
        outbox.enqueue(Protocol.request(command,"SETTLEMENT",definition.siegeId(),-1,Protocol.Actor.system("towny-cancellation"),settlement),null,null);
    }

    private void settle(Protocol.SiegeView view, Result terminal, Loss loss) throws Exception {
        Protocol.Definition definition = view.definition();
        DeclarationJournal.Job local = declarations.get(definition.siegeId());
        if (local == null) return; // Never settle an outcome without this Towny service's original durable declaration.
        if (local.definition() == null || !Protocol.fingerprint(local.definition()).equals(Protocol.fingerprint(definition)))
            throw new IllegalStateException("Outcome definition differs from the original local declaration");
        boolean nativeOutcome = NativeSiegeTerms.appliesTo(definition);
        if (nativeOutcome && loss == null && (!registeredNative.contains(definition.siegeId())
                || !getServer().getPluginManager().isPluginEnabled("SiegeWar"))) return;
        UUID outcomeId = Protocol.outcomeId(definition.siegeId(), terminal.resultId());
        List<Protocol.EffectReceipt> receipts = new ArrayList<>();
        EffectJournal.Effect metadata = execute(effectId(outcomeId, "metadata"), definition.siegeId(), EffectJournal.Kind.METADATA,
                definition.townId(), 0, () -> {
                    Town town = TownyAPI.getInstance().getTown(definition.townId());
                    if (town == null && loss == null) throw new IllegalStateException("Settlement town is unavailable");
                    Map<String, Object> audit = new LinkedHashMap<>();
                    audit.put("outcomeId", outcomeId.toString());
                    audit.put("result", terminal);
                    if (view.victoryDecision() != null) audit.put("decision", view.victoryDecision());
                    if (loss != null) audit.put("townyLoss", loss);
                    String accepted = Protocol.JSON.toJson(audit);
                    if (town == null) return accepted;
                    town.addMetaData(new StringDataField("siegebridge_outcome", accepted), false);
                    if (!nativeOutcome) {
                        LongDataField previous = town.getMetadata("siegebridge_immunity_until", LongDataField.class);
                        long expires = Math.addExact(terminal.endedAtMillis(), definition.immunityMillis());
                        town.addMetaData(new LongDataField("siegebridge_immunity_until", Math.max(expires, previous == null ? 0 : previous.getValue())), false);
                    }
                    town.save();
                    return accepted;
                });
        receipts.add(receipt(metadata));
        UUID payoutAccount = terminal.winner() == Side.DEFENDERS ? definition.townId() : definition.attackingNationId();
        long reservedMinor = NativeSiegeTerms.reservationMinor(definition);
        if (reservedMinor > 0) {
            EffectJournal.Effect reserved = effects.ensure(effectId(definition.siegeId(), "reservation"), definition.siegeId(),
                    EffectJournal.Kind.RESERVATION, NativeSiegeTerms.payer(definition), reservedMinor);
            receipts.add(receipt(reserved));
            if (reserved.status() == EffectJournal.Status.APPLIED && definition.warChestMinor() > 0) {
                receipts.add(receipt(effects.pay(effectId(outcomeId, "payout"), definition.siegeId(),
                        payoutAccount, definition.warChestMinor(), knownLostAccount(loss, payoutAccount),
                        () -> economy(payoutAccount, false, definition.warChestMinor(), "Siege payout " + outcomeId))));
            }
        }
        String providerId = definition.politicalProviderId();
        Owned<PoliticalProvider> provider = onMainFuture(() -> political.get(providerId)).get(30, TimeUnit.SECONDS);
        if (nativeOutcome && receipts.stream().anyMatch(effect -> effect.status() != Protocol.EffectStatus.APPLIED)) {
            receipts.add(new Protocol.EffectReceipt(effectId(outcomeId, "political").toString(), "POLITICAL",
                    Protocol.EffectStatus.PENDING, "Awaiting confirmed native conquest economy effects"));
        } else if (provider != null) {
            receipts.add(receipt(execute(effectId(outcomeId, "political"), definition.siegeId(), EffectJournal.Kind.POLITICAL,
                    definition.townId(), 0, () -> {
                        Owned<PoliticalProvider> current = political.get(providerId);
                        if (current == null || !current.owner().isEnabled()) throw new IllegalStateException("Required political provider was disabled");
                        String reference = nativeOutcome ? nativeConquests.complete(definition, terminal, view.victoryDecision(), true, loss != null)
                                : current.value().apply(effectId(outcomeId, "political"), definition, terminal);
                        if (reference == null || reference.isBlank()) throw new IllegalStateException("Political provider returned no durable receipt");
                        return reference;
                    })));
        } else {
            receipts.add(new Protocol.EffectReceipt(effectId(outcomeId, "political").toString(), "POLITICAL",
                    Protocol.EffectStatus.PENDING, "Required political provider unavailable: " + providerId));
        }
        boolean reconciliation = receipts.stream().anyMatch(receipt -> receipt.status() == Protocol.EffectStatus.RECONCILIATION_REQUIRED);
        boolean applied = receipts.stream().allMatch(receipt -> receipt.status() == Protocol.EffectStatus.APPLIED);
        Protocol.SettlementReceipt settlement = new Protocol.SettlementReceipt(outcomeId,
                reconciliation ? Protocol.SettlementStatus.RECONCILIATION_REQUIRED : applied ? Protocol.SettlementStatus.APPLIED : Protocol.SettlementStatus.PENDING,
                receipts, reconciliation ? "An external effect needs manual reconciliation; it will not be repeated" : "");
        UUID commandId = UUID.nameUUIDFromBytes(("settlement:" + Protocol.fingerprint(settlement)).getBytes(StandardCharsets.UTF_8));
        outbox.enqueue(Protocol.request(commandId, "SETTLEMENT", definition.siegeId(), -1,
                Protocol.Actor.system("towny-settlement"), settlement), null, null);
    }

    private boolean knownLostAccount(Loss loss, UUID accountId) throws Exception {
        if (loss == null) return false;
        return onMainFuture(() -> {
            var api = TownyAPI.getInstance();
            return api.getTown(accountId) == null && api.getNation(accountId) == null;
        }).get(30, TimeUnit.SECONDS);
    }

    private EffectJournal.Effect execute(UUID id, UUID siegeId, EffectJournal.Kind kind, UUID account, long minor,
                                        Callable<String> action) throws Exception {
        EffectJournal.Effect effect = effects.ensure(id, siegeId, kind, account, minor);
        if (effect.status() != EffectJournal.Status.PENDING) return effect;
        effects.begin(id);
        try {
            String reference = onMainFuture(action).get(30, TimeUnit.SECONDS);
            return effects.complete(id, reference);
        } catch (Exception error) {
            return effects.reconcile(id, "External call outcome is ambiguous: " + rootMessage(error));
        }
    }

    private String economy(UUID accountId, boolean withdraw, long minor, String reason) throws Exception {
        if (!TownyEconomyHandler.isActive()) throw new IllegalStateException("Towny economy is unavailable");
        var account = onMainFuture(() -> {
            var nation = TownyAPI.getInstance().getNation(accountId);
            var town = TownyAPI.getInstance().getTown(accountId);
            return nation != null ? nation.getAccount() : town != null ? town.getAccount() : null;
        }).get(30, TimeUnit.SECONDS);
        if (account == null) throw new IllegalStateException("Settlement account no longer exists");
        double amount = BigDecimal.valueOf(minor, 2).doubleValue();
        if (BigDecimal.valueOf(amount).movePointRight(2).longValueExact() != minor)
            throw new IllegalArgumentException("Economy amount cannot round-trip exactly in minor units");
        boolean succeeded = CompletableFuture.supplyAsync(() -> withdraw ? account.withdraw(amount, reason) : account.deposit(amount, reason),
                TownyEconomyHandler.economyExecutor()).get(30, TimeUnit.SECONDS);
        if (!succeeded) throw new IllegalStateException("Economy provider did not confirm success");
        return "Towny account " + accountId + "; minor=" + minor;
    }

    private Protocol.EffectReceipt receipt(EffectJournal.Effect effect) {
        Protocol.EffectStatus status = switch (effect.status()) {
            case PENDING -> Protocol.EffectStatus.PENDING;
            case CALLING -> Protocol.EffectStatus.APPLYING;
            case APPLIED -> Protocol.EffectStatus.APPLIED;
            case RECONCILIATION_REQUIRED -> Protocol.EffectStatus.RECONCILIATION_REQUIRED;
        };
        return new Protocol.EffectReceipt(effect.effectId().toString(), effect.kind().name(), status, effect.detail());
    }

    private PolicyRegistry.Decision eligibility(PolicyRegistry.Context context) {
        main();
        Town target = TownyAPI.getInstance().getTown(context.targetTownId());
        Nation attacker = TownyAPI.getInstance().getNation(context.attackerNationId());
        if (target == null || attacker == null) return PolicyRegistry.Decision.deny("Town or nation is unavailable");
        // Native banner and addon entry points have already checked the mode's declaration rules.
        // Any configured bridge policies still run through approved().
        if (context.action() == PolicyRegistry.Action.DECLARE && validatedBanner(context)) return PolicyRegistry.Decision.allow();
        PlayerFacts player=facts(context.actorId());
        if (context.action() == PolicyRegistry.Action.DECLARE) {
            if (Bukkit.getPlayer(context.actorId()) == null) return PolicyRegistry.Decision.deny("Declaration actor must be online on Towny");
            Resident resident = TownyAPI.getInstance().getResident(context.actorId());
            if (resident == null || !attacker.hasResident(resident)
                    || !player.declare() || !attacker.isKing(resident) && !player.declareNation())
                return PolicyRegistry.Decision.deny("Declaration requires the attacking nation's authorized actor");
            if (target.hasNation() && target.getNationOrNull().getUUID().equals(attacker.getUUID()))
                return PolicyRegistry.Decision.deny("Cannot besiege the attacking nation's own town");
            if (!target.isAllowedToWar() || peaceful(target)) return PolicyRegistry.Decision.deny("Target is peaceful or war is disabled");
            LongDataField immunity = target.getMetadata("siegebridge_immunity_until", LongDataField.class);
            if (immunity != null && immunity.getValue() > System.currentTimeMillis()) return PolicyRegistry.Decision.deny("Target has siege immunity");
            return PolicyRegistry.Decision.allow();
        }
        if (activeTownyLosses.containsKey(context.siegeId()))
            return PolicyRegistry.Decision.deny("A participating Towny identity has been removed");
        if (context.side() == Side.NONE)
            return player.spectate() ? PolicyRegistry.Decision.allow() : PolicyRegistry.Decision.deny("Spectator permission required");
        Resident resident = TownyAPI.getInstance().getResident(context.actorId());
        Town home = resident == null ? null : resident.getTownOrNull();
        Protocol.Definition definition = policyDefinitions.get(context.siegeId());
        var override = definition == null ? java.util.Optional.<Side>empty() : sideOverride(context.actorId(), definition);
        if (home == null && override.isEmpty() || home != null && peaceful(home))
            return PolicyRegistry.Decision.deny("Participant has no eligible nonpeaceful town or explicit side override");
        if (home != null && occupiedTownDisqualified(home, definition))
            return PolicyRegistry.Decision.deny("Occupied-town residents cannot participate in this siege");
        Side authorized = override.orElseGet(() -> membership(context.actorId(), target, attacker));
        if (context.side() != authorized)
            return PolicyRegistry.Decision.deny("Political affiliation no longer permits that side");
        return PolicyRegistry.Decision.allow();
    }

    private boolean occupiedTownDisqualified(Town home, Protocol.Definition definition) {
        if (nativeConquests != null && definition != null && NativeSiegeTerms.appliesTo(definition)
                && NativeBattleRules.read(definition.customData()).isPresent())
            return nativeConquests.occupiedTownDisqualified(home);
        return home.isConquered() && getConfig().getBoolean("occupied-town-participation-disabled", true);
    }

    private Side membership(UUID playerId, Protocol.Definition definition) {
        main(); policyDefinitions.put(definition.siegeId(), definition);
        return sideOverride(playerId, definition).orElseGet(() -> membership(playerId, town(definition.townId()), nation(definition.attackingNationId())));
    }
    private java.util.Optional<Side> sideOverride(UUID playerId, Protocol.Definition definition) {
        main();
        for (String required : getConfig().getStringList("required-side-providers"))
            if (!sideProviders.containsKey(required)) throw new IllegalStateException("Required side provider is unavailable: " + required);
        java.util.Optional<Side> result = nativeConquests == null ? java.util.Optional.empty() : nativeConquests.sideOverride(definition, playerId);
        for (var entry : sideProviders.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList()) {
            var supplied = java.util.Objects.requireNonNull(entry.getValue().value().resolve(playerId, definition), "Side provider returned no decision");
            if (supplied.isPresent()) {
                if (result.isPresent()) throw new IllegalStateException("Multiple side providers apply to this participant");
                result = supplied;
            }
        }
        return result;
    }
    private Side membership(UUID playerId, Town target, Nation attacker) {
        main();
        Resident resident = TownyAPI.getInstance().getResident(playerId);
        Town home = resident == null ? null : resident.getTownOrNull();
        if (home == null) return Side.NONE;
        PlayerFacts roles = facts(playerId);
        Nation own = home.getNationOrNull();
        Nation defender = target.getNationOrNull();
        return MilitaryMembership.resolve(target.hasResident(resident), roles.townGuard(), roles.nationSoldier(),
                own != null && defender != null && (own.getUUID().equals(defender.getUUID()) || own.hasMutualAlly(defender)),
                own != null && (own.getUUID().equals(attacker.getUUID()) || own.hasMutualAlly(attacker)));
    }
    private TownyContext.Projection refreshedContext(Protocol.SiegeView view, Collection<UUID> players) {
        main();
        TownyContext.Projection previous = view.context() == null ? view.definition().context() : view.context();
        if (previous == null) return null; // Legacy declarations cannot invent a new declaration-time land snapshot.
        long revision = contextRevisions.compute(view.definition().siegeId(),
                (id, current) -> Math.addExact(Math.max(current == null ? 0 : current, previous.revision()), 1));
        Set<UUID> roster = new HashSet<>(players);
        if (view.runtimeState() != null) view.runtimeState().grants().forEach(grant -> roster.add(grant.playerId()));
        var refreshed = presentation(TownyContextFactory.capture(view.definition().siegeId(), revision, view.definition().townId(),
                view.definition().attackingNationId(), previous.claims(), previous.settings(), roster, roleEvidence::get, previous),
                view.definition().warChestMinor(), view.definition().modeId());
        if (nativeConquests != null && NativeCombatRules.read(view.definition().customData()).isPresent())
            refreshed = TownyContextFactory.combatContext(refreshed, null, previous, nativeConquests.sideOverridesEnabled(view.definition()));
        // Cards are presentation, not authorization. Keep the published cards while refreshing live typed facts;
        // declaration/battle/context updates refresh their rendering separately from inventory handoff.
        Map<String, String> messages = new LinkedHashMap<>(refreshed.messages());
        previous.messages().forEach((key, value) -> { if (key.startsWith("towny.screen.")) messages.put(key, value); });
        return new TownyContext.Projection(refreshed.siegeId(), refreshed.revision(), refreshed.capturedAtMillis(),
                refreshed.claims(), refreshed.towns(), refreshed.nations(), refreshed.residents(), refreshed.settings(), messages);
    }
    private TownyContext.Projection presentation(TownyContext.Projection context, long warChestMinor, String mode) {
        main();
        Map<String, String> messages = new LinkedHashMap<>(context.messages());
        messages.put("siege_ui.war_chest", TownyEconomyHandler.getFormattedBalance(BigDecimal.valueOf(warChestMinor, 2).doubleValue()));
        String type = mode.substring(mode.indexOf(':') + 1);
        String customName = nativeConquests == null ? null : nativeConquests.customTypeName(mode);
        messages.put("siege_type." + mode, customName == null ? messages.getOrDefault("siege_type_" + type, type) : customName);
        Plugin legacy = Bukkit.getPluginManager().getPlugin("SiegeWar");
        String color = legacy instanceof JavaPlugin plugin ? plugin.getConfig().getString("banner_control.capturing_message_color", "yellow")
                : getConfig().getString("banner_control.capturing_message_color", "yellow");
        messages.put("banner_control.capturing_message_color", color);
        return new TownyContext.Projection(context.siegeId(), context.revision(), context.capturedAtMillis(), context.claims(),
                context.towns(), context.nations(), context.residents(), context.settings(), messages);
    }
    private TownyContext.Settings captureSettings(World world, boolean nativeCombat) {
        main();
        Plugin legacy = Bukkit.getPluginManager().getPlugin("SiegeWar");
        var configuration = legacy instanceof JavaPlugin plugin ? plugin.getConfig() : getConfig();
        return TownyContextFactory.settings(world,
                configuration.getBoolean("pvp_protection_overrides.stop_towny_plot_protection", true),
                configuration.getBoolean("pvp_protection_overrides.stop_towny_friendly_fire_protection", false), nativeCombat);
    }
    private boolean peaceful(Town town) {
        BooleanDataField field = town.getMetadata("siegewar_peaceSetting", BooleanDataField.class);
        return field != null && field.getValue();
    }
    private void approved(TypeDefinition type, PolicyRegistry.Context context) {
        if (!political.containsKey(type.politicalProviderId()))
            throw new IllegalStateException("Required political provider is unavailable: " + type.politicalProviderId());
        Set<String> required = new HashSet<>(type.requiredPolicies());
        required.add("towny:eligibility");
        required.addAll(getConfig().getStringList("required-policies"));
        var decision = policies.evaluate(required, context);
        if (!decision.allowed()) throw new IllegalStateException(decision.reason());
    }
    private PolicyRegistry.Context context(PolicyRegistry.Action action, UUID actor, Protocol.Definition definition, Side side) {
        policyDefinitions.put(definition.siegeId(), definition);
        return new PolicyRegistry.Context(action, actor, definition.siegeId(), definition.townId(), definition.attackingNationId(), definition.modeId(), side);
    }
    private TypeDefinition type(String id) {
        main(); Owned<TypeDefinition> definition = types.get(id);
        if (definition == null && nativeConquests != null
                && ("siegewar:revolt".equals(id) || nativeConquests.registeredType(id)))
            definition = types.get("siegewar:conquest");
        if (definition == null) throw new IllegalStateException("Required local siege type unavailable: " + id);
        return definition.value();
    }
    private Town town(UUID id) { main(); Town town = TownyAPI.getInstance().getTown(id); if (town == null) throw new IllegalArgumentException("Town no longer exists"); return town; }
    private Nation nation(UUID id) { main(); Nation nation = TownyAPI.getInstance().getNation(id); if (nation == null) throw new IllegalArgumentException("Nation no longer exists"); return nation; }
    private Protocol.Actor actor(CommandSender sender) { return new Protocol.Actor(sender instanceof Player p ? p.getUniqueId().toString() : "console", sender.hasPermission("siegebridge.admin")); }
    private void admin(CommandSender sender) { if (!sender.hasPermission("siegebridge.admin")) throw new IllegalStateException("Administrator permission required"); }
    private void main() { BackendScheduler.requireGlobal(); }
    private void requireReady() { if (!ready || stopping) throw new IllegalStateException("Durable bridge storage is not ready"); }
    private static UUID effectId(UUID owner, String name) { return UUID.nameUUIDFromBytes((owner + ":" + name).getBytes(StandardCharsets.UTF_8)); }
    private void onMain(Runnable action) { if (!stopping && isEnabled()) BackendScheduler.global(this,action); }
    private <T> CompletableFuture<T> onMainFuture(Callable<T> action) {
        CompletableFuture<T> result = new CompletableFuture<>();
        if (stopping || !isEnabled()) { result.completeExceptionally(new IllegalStateException("Bridge is stopping")); return result; }
        onMain(() -> { try { result.complete(action.call()); } catch (Exception error) { result.completeExceptionally(error); } });
        return result;
    }
    private <T> CompletableFuture<T> onPlayerFuture(UUID playerId,Callable<T> action) {
        CompletableFuture<T> result=new CompletableFuture<>();Player player=Bukkit.getPlayer(playerId);
        if(player==null || stopping || !isEnabled())return CompletableFuture.failedFuture(new IllegalStateException("Player is unavailable"));
        BackendScheduler.player(this,player,()->{try{result.complete(action.call());}catch(Exception error){result.completeExceptionally(error);}},
                ()->result.completeExceptionally(new IllegalStateException("Player retired before authorization")));
        return result;
    }
    private <T> CompletableFuture<T> onSenderFuture(CommandSender sender,Callable<T> action) {
        return sender instanceof Player player?onPlayerFuture(player.getUniqueId(),action):onMainFuture(action);
    }
    private void onSender(CommandSender sender,Runnable action) { onSenderFuture(sender,()->{action.run();return null;}); }
    private CompletableFuture<Void> refreshFacts(UUID playerId) {
        return onMainFuture(() -> affiliation(playerId)).thenCompose(affiliation -> onPlayerFuture(playerId,()-> {
            Player player=Bukkit.getPlayer(playerId);
            if(player==null)throw new IllegalStateException("Player disconnected before authorization");
            return new PlayerFacts(player.getName(),player.hasPermission("siegebridge.admin"),player.hasPermission("siegebridge.declare"),
                    player.hasPermission("siegebridge.declare.nation"),player.hasPermission("siegebridge.participate"),
                    player.hasPermission("siegebridge.spectate"),player.getGameMode(),
                    player.hasPermission("siegewar.town.siege.battle.points"),player.hasPermission("siegewar.nation.siege.battle.points"),System.currentTimeMillis());
        }).thenCompose(facts->onMainFuture(()-> {
            if (!affiliation.equals(affiliation(playerId)))
                throw new IllegalStateException("Towny affiliation or ranks changed during permission capture; retry authorization");
            var evidence = new RoleEvidenceJournal.Evidence(playerId, facts.name(), affiliation.townId(), affiliation.nationId(),
                    affiliation.townRanks(), affiliation.nationRanks(),
                    facts.administrator(), facts.declare(), facts.declareNation(), facts.participate(), facts.spectate(), facts.mode().name(),
                    facts.townGuard(), facts.nationSoldier(), facts.capturedAt(),
                    Math.addExact(facts.capturedAt(), getConfig().getLong("role-evidence-millis", 86_400_000)));
            return new CapturedRole(facts, evidence);
        }))).thenCompose(captured -> CompletableFuture.runAsync(() -> {
            try { roleEvidence.save(captured.evidence()); }
            catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
        }, worker).thenCompose(ignored -> onMainFuture(() -> { actorFacts.put(playerId, captured.facts()); return null; })));
    }
    private record CapturedRole(PlayerFacts facts, RoleEvidenceJournal.Evidence evidence) { }
    private record Affiliation(UUID townId, UUID nationId, Set<String> townRanks, Set<String> nationRanks) { }
    private Affiliation affiliation(UUID playerId) {
        main();
        Resident resident = TownyAPI.getInstance().getResident(playerId);
        Town town = resident == null ? null : resident.getTownOrNull();
        return new Affiliation(town == null ? null : town.getUUID(), town == null || !town.hasNation() ? null : town.getNationOrNull().getUUID(),
                resident == null ? Set.of() : Set.copyOf(resident.getTownRanks()), resident == null ? Set.of() : Set.copyOf(resident.getNationRanks()));
    }

    private CompletionStage<Void> refreshAuthorization(UUID playerId, Protocol.SiegeView siege) {
        if (Bukkit.getPlayer(playerId) != null) return refreshFacts(playerId);
        return custody(playerId).thenCompose(owner -> onMainFuture(() -> {
            long now = System.currentTimeMillis();
            var evidence = roleEvidence.get(playerId);
            var affiliation = affiliation(playerId);
            WorkerRosterAuthorization.require(playerId, siege, owner, evidence, affiliation.townId(), affiliation.nationId(),
                    affiliation.townRanks(), affiliation.nationRanks(), now);
            actorFacts.put(playerId, new PlayerFacts(evidence.playerName(), evidence.administrator(), evidence.declare(), evidence.declareNation(),
                    evidence.participate(), evidence.spectate(), org.bukkit.GameMode.valueOf(evidence.gameMode()),
                    evidence.townGuard(), evidence.nationSoldier(), now));
            return null;
        }));
    }
    private PlayerFacts facts(UUID playerId) {
        main();PlayerFacts facts=actorFacts.get(playerId);
        if(facts==null || facts.capturedAt()<System.currentTimeMillis()-30_000)
            throw new IllegalStateException("Player authorization facts expired; retry the request");
        return facts;
    }
    private void fail(String message, Throwable error) { getLogger().log(Level.SEVERE, message, error); onMain(() -> getServer().getPluginManager().disablePlugin(this)); }
    private static String rootMessage(Throwable error) {
        while (error.getCause() != null) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }
    private Rules configuredRules() {
        var c = getConfig();
        return new Rules(c.getLong("rules.capture-seconds", 60) * 1000, c.getLong("rules.control-interval-seconds", 5) * 1000,
                c.getInt("rules.attacker-control-points", 10), c.getInt("rules.defender-control-points", 10),
                c.getInt("rules.attacker-death-points", 100), c.getInt("rules.defender-death-points", 100),
                c.getBoolean("rules.reversal-bonus-enabled", true), c.getDouble("rules.reversal-bonus-factor", 2),
                Aggregation.valueOf(c.getString("rules.aggregation", "NET")), c.getInt("rules.required-battle-sessions", 3));
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        try {
            requireReady();
            if (args.length == 0) { siegeList(sender, false, 1); return true; }
            switch (args[0].toLowerCase(java.util.Locale.ROOT)) {
                case "help" -> help(sender);
                case "list" -> {
                    boolean all = args.length > 1 && args[1].equalsIgnoreCase("all");
                    int page = args.length > (all ? 2 : 1) ? Integer.parseInt(args[all ? 2 : 1]) : 1;
                    siegeList(sender, all, page);
                }
                case "select" -> {
                    UUID id = siegeArgument(sender, args.length > 1 ? args[1] : null, "select");
                    commandUi.select(viewer(sender), id);
                    sender.sendMessage(BridgeCommandUi.title("Selected siege ").append(Component.text(commandUi.view(id).map(BridgeCommandUi::name).orElse(id.toString()), NamedTextColor.WHITE)));
                    commandUi.view(id).ifPresent(view -> siegeCard(sender, view, true));
                }
                case "declare" -> {
                    if (!(sender instanceof Player player)) throw new IllegalArgumentException("Declaration requires an online player");
                    if (args.length < 3) throw new IllegalArgumentException("/siegebridge declare <town> <attacking-nation> [type]");
                    UUID id=UUID.randomUUID();
                    var declaration=onPlayerFuture(player.getUniqueId(),()->player.getLocation().clone()).thenCompose(at->onMainFuture(()-> {
                        Town target=TownyAPI.getInstance().getTown(args[1]);Nation nation=TownyAPI.getInstance().getNation(args[2]);
                        if(target==null || nation==null)throw new IllegalArgumentException("Unknown town or nation");
                        return new Declaration(id,player.getUniqueId(),target.getUUID(),nation.getUUID(),
                                args.length>3?args[3]:"siegewar:conquest",at.getWorld().getUID(),at.getBlockX(),at.getBlockY(),at.getBlockZ(),null,Map.of());
                    })).thenCompose(this::declare);
                    declaration.whenComplete((siege, error) -> onSender(sender, () -> {
                        if (error != null) { sender.sendMessage(BridgeCommandUi.error("Declaration: " + rootMessage(error))); return; }
                        commandUi.select(viewer(sender), siege);
                        sender.sendMessage(BridgeCommandUi.title("Snapshot captured. Declaration queued.")
                                .append(Component.space()).append(BridgeCommandUi.run("Status", "/stb status " + siege, "View declaration and provisioning progress"))
                                .append(Component.space()).append(BridgeCommandUi.copy(siege)));
                        if (sender.hasPermission("siegebridge.admin")) sender.sendMessage(BridgeCommandUi.suggest("Assign region", "/stb region " + siege + " ", "Choose a region with Tab; the siege UUID is already filled in"));
                    }));
                }
                case "enter", "join" -> {
                    if (!(sender instanceof Player player)) throw new IllegalArgumentException("Join a siege in game with /stb enter [siege]");
                    UUID id = siegeArgument(sender, args.length > 1 ? args[1] : null, "enter");
                    SiegeMessages.send(sender, Component.text("Preparing your siege transfer…", NamedTextColor.GRAY));
                    enterSiege(player.getUniqueId(), id).whenComplete((ignored, error) -> {
                        if (error != null) getLogger().log(Level.WARNING, "Siege entry failed for " + player.getUniqueId() + " in " + id, error);
                        onSender(sender,() -> sender.sendMessage(error == null
                                ? SiegeMessages.prefix(Component.text("Transfer committed. Connecting to the siege…", NamedTextColor.GREEN))
                                : BridgeCommandUi.error("Siege transfer: " + rootMessage(error))));
                    });
                }
                case "custody" -> {
                    if(args.length>1 && Set.of("inspect","prepare","commit","discard-prepare","discard-commit","discard-abort")
                            .contains(args[1].toLowerCase(java.util.Locale.ROOT))) {
                        custodyCommand(sender,args);break;
                    }
                    UUID id = sender instanceof Player player ? player.getUniqueId() : null;
                    if (args.length > 1) { admin(sender); id = playerArgument(args[1]); }
                    if (id == null) throw new IllegalArgumentException("/stb custody <player-uuid>");
                    custody(id).whenComplete((view, error) -> onSender(sender,() -> sender.sendMessage(error == null
                            ? view.owner() + " | epoch " + view.ownershipEpoch() + " | " + (view.transfer() == null ? "No transfer" : view.transfer().phase())
                            : rootMessage(error))));
                }
                case "status" -> {
                    UUID id = siegeArgument(sender, args.length > 1 ? args[1] : null, "status");
                    showStatus(sender, id);
                }
                case "region" -> {
                    admin(sender); if (args.length < 2) throw new IllegalArgumentException("/stb region [siege] <region>");
                    UUID id = siegeArgument(sender, args.length > 2 ? args[1] : null, "region");
                    report(sender, chooseRegion(sender, id, args[args.length > 2 ? 2 : 1]), "Region assignment queued. ");
                }
                case "retry" -> { admin(sender); report(sender, retryProvisioning(sender, siegeArgument(sender, args.length > 1 ? args[1] : null, "retry")), "Provisioning retry queued with the original snapshot. "); }
                case "recover" -> { admin(sender); report(sender, recoverInstance(sender, siegeArgument(sender, args.length > 1 ? args[1] : null, "recover")), "Recovery queued. "); }
                case "cancel" -> {
                    if(args.length<3)throw new IllegalArgumentException("/stb cancel <siege-uuid> <reason>");
                    admin(sender);
                    report(sender,cancelSiege(sender,siegeArgument(sender,args[1],"cancel"),String.join(" ",java.util.Arrays.copyOfRange(args,2,args.length))),"Cancellation queued. ");
                }
                case "grant" -> {
                    admin(sender); if (args.length < 3) throw new IllegalArgumentException("/siegebridge grant <siege> <online-player> [spectator]");
                    report(sender, grantParticipation(siegeArgument(sender, args[1], "grant"), playerArgument(args[2]), args.length > 3 && args[3].equalsIgnoreCase("spectator")), "Participation grant queued. ");
                }
                case "battle" -> {
                    admin(sender); if (args.length < 4) throw new IllegalArgumentException("/siegebridge battle <siege> <delay-seconds> <duration-seconds> [online-players...]");
                    long start = Math.addExact(System.currentTimeMillis(), Math.multiplyExact(Long.parseLong(args[2]), 1000));
                    BattlePlan plan = new BattlePlan(UUID.randomUUID(), start, Math.addExact(start, Math.multiplyExact(Long.parseLong(args[3]), 1000)));
                    List<UUID> players = new ArrayList<>();
                    for (int i = 4; i < args.length; i++) players.add(playerArgument(args[i]));
                    report(sender, authorizeBattle(sender, siegeArgument(sender, args[1], "battle"), plan, players), "Battle authorization queued. ");
                }
                case "effects" -> { admin(sender); for (var effect : effects.all()) sender.sendMessage(effect.effectId() + " | " + effect.kind() + " | " + effect.status() + " | " + effect.detail()); }
                default -> throw new IllegalArgumentException("Unknown command. Use /stb help");
            }
        } catch (RuntimeException error) {
            sender.sendMessage(BridgeCommandUi.error("Siege: " + rootMessage(error)));
            if (error instanceof BridgeCommandUi.SelectionRequired) siegeList(sender, args.length > 0 && args[0].equalsIgnoreCase("status"), 1);
        }
        return true;
    }
    private void report(CommandSender sender, CompletionStage<UUID> stage, String prefix) {
        stage.whenComplete((id, error) -> onSender(sender,() -> sender.sendMessage(error == null
                ? SiegeMessages.prefix(Component.text(prefix + (sender instanceof Player ? "" : id + " "), NamedTextColor.GREEN).append(BridgeCommandUi.run("Track", "/stb status " + id, "View this command's delivery and siege status"))
                    .append(Component.space()).append(BridgeCommandUi.copy(id)))
                : BridgeCommandUi.error("Siege: " + rootMessage(error)))));
    }

    private static String viewer(CommandSender sender) { return sender instanceof Player player ? player.getUniqueId().toString() : "sender:" + sender.getName(); }
    private UUID siegeArgument(CommandSender sender, String token, String operation) {
        UUID id = commandUi.resolve(viewer(sender), token, operation);
        if (!operation.equals("status") || commandUi.view(id).isPresent()) commandUi.select(viewer(sender), id);
        return id;
    }
    private UUID playerArgument(String token) {
        try { return UUID.fromString(token); } catch (IllegalArgumentException ignored) { }
        var online = completionNames.playerIds().entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(token))
                .map(Map.Entry::getValue).findFirst();
        if (online.isPresent()) return online.get();
        var known = commandUi.listed(true).stream().map(Protocol.SiegeView::context).filter(java.util.Objects::nonNull)
                .flatMap(context -> context.residents().stream()).filter(resident -> resident.name().equalsIgnoreCase(token))
                .map(TownyContext.Resident::id).distinct().toList();
        if (known.size() == 1) return known.getFirst();
        throw new IllegalArgumentException("Use an online or authorized siege player name, or a player UUID");
    }
    private List<String> completionPlayers() {
        var players = new ArrayList<>(completionNames.players());
        for (var view : commandUi.listed(false)) {
            if (view.context() == null || view.runtimeState() == null) continue;
            Set<UUID> participants = view.runtimeState().grants().stream().map(Grant::playerId).collect(java.util.stream.Collectors.toSet());
            view.context().residents().stream().filter(resident -> participants.contains(resident.id())).map(TownyContext.Resident::name).forEach(players::add);
        }
        return players;
    }
    private void siegeList(CommandSender sender, boolean all, int page) {
        var views = commandUi.listed(all);
        int pages = Math.max(1, (views.size() + BridgeCommandUi.PAGE_SIZE - 1) / BridgeCommandUi.PAGE_SIZE);
        if (page < 1 || page > pages) throw new IllegalArgumentException("Choose a page from 1 to " + pages);
        sender.sendMessage(BridgeCommandUi.title((all ? "All sieges" : "Active sieges") + " · " + page + "/" + pages)
                .append(Component.space()).append(BridgeCommandUi.run("Help", "/stb help", "Command help and examples")));
        if (views.isEmpty()) sender.sendMessage(Component.text("No " + (all ? "known" : "active") + " sieges.", NamedTextColor.GRAY));
        views.stream().skip((long) (page - 1) * BridgeCommandUi.PAGE_SIZE).limit(BridgeCommandUi.PAGE_SIZE)
                .forEach(view -> siegeCard(sender, view, false));
        Component navigation = Component.empty();
        String command = "/stb list " + (all ? "all " : "");
        if (page > 1) navigation = navigation.append(BridgeCommandUi.run("Previous", command + (page - 1), "Previous page")).append(Component.space());
        if (page < pages) navigation = navigation.append(BridgeCommandUi.run("Next", command + (page + 1), "Next page")).append(Component.space());
        navigation = navigation.append(BridgeCommandUi.run(all ? "Active only" : "Include finished", all ? "/stb list" : "/stb list all", "Switch siege list"));
        sender.sendMessage(navigation);
    }
    private void siegeCard(CommandSender sender, Protocol.SiegeView view, boolean details) {
        UUID id = view.definition().siegeId();
        sender.sendMessage(Component.text((commandUi.selected(viewer(sender), id) ? "★ " : "") + view.definition().townName(), NamedTextColor.YELLOW)
                .append(Component.text(" ← " + view.definition().attackerName(), NamedTextColor.WHITE))
                .append(Component.text(" · " + BridgeCommandUi.readable(view.lifecycle()), NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("Region: " + (view.regionId() == null ? "unassigned" : view.regionId()), NamedTextColor.GRAY)
                .append(details ? Component.text(" · cleanup: " + BridgeCommandUi.readable(view.cleanupStatus()), NamedTextColor.GRAY) : Component.empty()));
        if (!(sender instanceof Player)) sender.sendMessage("Siege UUID: " + id);
        if (details && view.runtimeState() != null) {
            var state = view.runtimeState();
            sender.sendMessage(Component.text("Phase: " + BridgeCommandUi.readable(state.phase()) + " · attackers " + state.attackerPoints()
                    + " / defenders " + state.defenderPoints() + " · balance " + state.siegeBalance(), NamedTextColor.WHITE));
            if (state.battle() != null && state.phase() == Phase.BATTLE) sender.sendMessage(Component.text("Battle ends in "
                    + Math.max(0, (state.battle().endsAtMillis() - System.currentTimeMillis() + 999) / 1000) + "s", NamedTextColor.GRAY));
        }
        if (view.error() != null && !view.error().isBlank()) sender.sendMessage(BridgeCommandUi.error(view.error()));
        Component actions = BridgeCommandUi.run("Status", "/stb status " + id, "Refresh this siege's status")
                .append(Component.space()).append(BridgeCommandUi.run("Select", "/stb select " + id, "Use this siege when you omit the siege argument"))
                .append(Component.space()).append(BridgeCommandUi.copy(id));
        boolean administrator = sender.hasPermission("siegebridge.admin");
        if (sender instanceof Player && (administrator || canParticipate(sender) || sender.hasPermission("siegebridge.spectate")) && BridgeCommandUi.joinable(view))
            actions = actions.append(Component.space()).append(BridgeCommandUi.run("Enter", "/stb enter " + id, "Request entry; Towny checks your participation policy"));
        sender.sendMessage(actions);
        if (!administrator) return;
        Component controls = Component.empty();
        if (BridgeCommandUi.eligible(view, "region")) controls = controls.append(BridgeCommandUi.suggest("Assign region", "/stb region " + id + " ", "Press Tab to choose an available region")).append(Component.space());
        if (BridgeCommandUi.eligible(view, "battle")) controls = controls.append(BridgeCommandUi.suggest("Start battle", "/stb battle " + id + " 0 300" + (sender instanceof Player player ? " " + player.getName() : " "),
                "Review before sending: starts immediately, lasts 300 seconds. Add eligible online players to the roster.")).append(Component.space());
        if (BridgeCommandUi.eligible(view, "retry")) controls = controls.append(BridgeCommandUi.suggest("Retry provisioning", "/stb retry " + id, "Retry using the original declaration and snapshot")).append(Component.space());
        if (BridgeCommandUi.eligible(view, "recover")) controls = controls.append(BridgeCommandUi.suggest("Recover", "/stb recover " + id, "Request recovery of the existing instance")).append(Component.space());
        if (BridgeCommandUi.eligible(view, "cancel")) controls = controls.append(BridgeCommandUi.suggest("Cancel…", "/stb cancel " + id + " ", "Type a reason and review before sending"));
        if (!controls.equals(Component.empty())) sender.sendMessage(controls);
        if (details && view.cancellation() != null) sender.sendMessage(Component.text("Cancellation: " + view.cancellation().reason()
                + " · settlement: " + (view.settlement() == null ? "awaiting worker" : BridgeCommandUi.readable(view.settlement().status())), NamedTextColor.GRAY));
    }
    private record LocalStatus(UUID siege, CommandOutbox.Entry command, DeclarationJournal.Job declaration) { }
    private void showStatus(CommandSender sender, UUID id) {
        CompletableFuture.supplyAsync(() -> {
            var entry = outbox.get(id);
            UUID siege = entry == null ? id : entry.request().siegeId();
            return new LocalStatus(siege, entry, declarations.get(siege));
        }, worker).whenComplete((local, localError) -> {
            if (localError != null) { onSender(sender, () -> sender.sendMessage(BridgeCommandUi.error(rootMessage(localError)))); return; }
            query(local.siege()).whenComplete((view, error) -> onSender(sender, () -> {
                if (local.command() != null) sender.sendMessage(Component.text("Command: " + local.command().request().type() + " · "
                        + BridgeCommandUi.readable(local.command().status()) + " · " + local.command().detail(), NamedTextColor.GRAY));
                if (local.declaration() != null) {
                    sender.sendMessage(Component.text("Declaration: " + BridgeCommandUi.readable(local.declaration().status()), NamedTextColor.GRAY));
                    if (local.declaration().error() != null && !local.declaration().error().isBlank()) sender.sendMessage(BridgeCommandUi.error(local.declaration().error()));
                }
                if (error != null) {
                    sender.sendMessage(BridgeCommandUi.error("Coordinator: " + rootMessage(error)).append(Component.space())
                            .append(BridgeCommandUi.run("Refresh", "/stb status " + local.siege(), "Check declaration and coordinator status again")));
                    return;
                }
                commandUi.observed(view); commandUi.select(viewer(sender), view.definition().siegeId());
                siegeCard(sender, view, true);
            }));
        });
    }
    private void help(CommandSender sender) {
        sender.sendMessage(BridgeCommandUi.title("Siege commands").append(Component.space()).append(BridgeCommandUi.run("Sieges", "/stb list", "Browse active sieges")));
        helpLine(sender, "/stb status", "Show your selected or sole active siege");
        helpLine(sender, "/stb select ", "Choose a siege with Tab, town name or UUID prefix");
        if (sender instanceof Player) { helpLine(sender, "/stb enter", "Join your selected or sole available siege"); helpLine(sender, "/stb custody", "Check your inventory transfer"); }
        if (sender.hasPermission("siegebridge.declare") || sender.hasPermission("siegebridge.admin")) helpLine(sender, "/stb declare ", "Choose a town, attacking nation and optional siege type with Tab");
        if (sender.hasPermission("siegebridge.admin")) {
            helpLine(sender, "/stb region current ", "Assign the selected siege to a region");
            helpLine(sender, "/stb battle current 0 300 ", "Review delay, duration and eligible player roster before sending");
            helpLine(sender, "/stb grant current ", "Authorize an online participant; optionally add spectator");
            helpLine(sender, "/stb retry", "Retry provisioning with the original snapshot");
            helpLine(sender, "/stb recover", "Recover the selected siege instance");
            helpLine(sender, "/stb cancel current ", "Cancel after supplying a reason");
            helpLine(sender, "/stb custody inspect ", "Inspect a player and get recovery actions with IDs already filled in");
        }
    }
    private void helpLine(CommandSender sender, String command, String explanation) {
        sender.sendMessage(BridgeCommandUi.suggest(command, command, explanation).append(Component.text(" " + explanation, NamedTextColor.GRAY)));
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        boolean administrator = sender.hasPermission("siegebridge.admin");
        List<String> commands = new ArrayList<>(List.of("help", "list", "status", "select", "custody"));
        if (sender instanceof Player && (administrator || canParticipate(sender) || sender.hasPermission("siegebridge.spectate"))) commands.addAll(List.of("enter", "join"));
        if (sender instanceof Player && (administrator || sender.hasPermission("siegebridge.declare"))) commands.add("declare");
        if (administrator) commands.addAll(List.of("region", "retry", "recover", "cancel", "grant", "battle", "effects"));
        if (args.length == 0) return List.of();
        String token = args[args.length - 1], operation = args[0].toLowerCase(java.util.Locale.ROOT);
        if (args.length == 1) return BridgeCommandUi.matching(commands, token);
        if (!commands.contains(operation)) return List.of();
        List<String> values = new ArrayList<>();
        if (args.length == 2 && Set.of("status", "select", "enter", "join", "region", "retry", "recover", "cancel", "grant", "battle").contains(operation)) {
            values.addAll(commandUi.targets(viewer(sender), operation.equals("join") ? "enter" : operation, token));
            if (operation.equals("region")) values.addAll(knownRegions()); // /stb region <region> uses the selected siege.
        } else if (operation.equals("list")) {
            if (args.length == 2) values.add("all");
            if (args.length == 2 || args.length == 3 && args[1].equalsIgnoreCase("all")) {
                int pages = Math.max(1, (commandUi.listed(args[1].equalsIgnoreCase("all")).size() + BridgeCommandUi.PAGE_SIZE - 1) / BridgeCommandUi.PAGE_SIZE);
                for (int page = 1; page <= Math.min(pages, 80); page++) values.add(Integer.toString(page));
            }
        } else if (operation.equals("declare")) {
            if (args.length == 2) values.addAll(completionNames.towns());
            if (args.length == 3) values.addAll(completionNames.nations());
            if (args.length == 4) values.addAll(types.keySet());
        } else if (operation.equals("region") && args.length == 3) values.addAll(knownRegions());
        else if (operation.equals("grant")) {
            if (args.length == 3) values.addAll(completionPlayers());
            if (args.length == 4) values.add("spectator");
        } else if (operation.equals("battle")) {
            if (args.length == 3) values.addAll(List.of("0", "10", "30", "60"));
            if (args.length == 4) values.addAll(List.of("60", "300", "600", "1800"));
            if (args.length >= 5) values.addAll(completionPlayers().stream().filter(name -> java.util.Arrays.stream(args, 4, args.length - 1).noneMatch(name::equalsIgnoreCase)).toList());
        } else if (operation.equals("custody") && administrator) {
            if (args.length == 2) {
                values.addAll(List.of("inspect", "prepare", "commit", "discard-prepare", "discard-commit", "discard-abort"));
                values.addAll(completionNames.players());
            }
            if (args.length == 3 && Set.of("inspect", "prepare", "commit", "discard-prepare", "discard-commit", "discard-abort")
                    .contains(args[1].toLowerCase(java.util.Locale.ROOT))) values.addAll(completionNames.players());
            if (args.length == 4 && args[1].equalsIgnoreCase("inspect")) values.add("raw");
            if (args.length >= 4 && Set.of("prepare", "commit").contains(args[1].toLowerCase(java.util.Locale.ROOT))) {
                try {
                    var hint = recoveryHints.get(playerArgument(args[2]));
                    if (hint != null && hint.view() != null && hint.view().transfer() != null) {
                        if (args.length == 4) values.add(hint.view().transfer().transferId().toString());
                        if (args.length == 5) values.add(Long.toString(hint.view().ownershipEpoch()));
                        if (args.length == 6 && hint.plan() != null && hint.plan().status() == Custody.RecoveryStatus.READY) values.add(hint.plan().planId().toString());
                    }
                } catch (IllegalArgumentException ignored) { }
            }
        }
        return BridgeCommandUi.matching(values, token);
    }
    private List<String> knownRegions() {
        var values = new ArrayList<>(commandUi.regions());
        commandUi.listed(true).stream().map(Protocol.SiegeView::regionId).filter(java.util.Objects::nonNull).forEach(values::add);
        return values;
    }
    private boolean canParticipate(CommandSender sender) {
        return sender.hasPermission("siegebridge.participate") || sender.hasPermission("siegewar.town.siege.battle.points")
                || sender.hasPermission("siegewar.nation.siege.battle.points") || !sideProviders.isEmpty();
    }

    private void custodyCommand(CommandSender sender,String[] args) {
        admin(sender);
        if(args.length<3)throw new IllegalArgumentException("/stb custody inspect <player-uuid> | prepare <player> <transfer> <epoch> | commit <player> <transfer> <epoch> <plan>");
        UUID player=playerArgument(args[2]);
        CompletionStage<Custody.RecoveryInspection> result;
        switch(args[1].toLowerCase(java.util.Locale.ROOT)) {
            case "inspect" -> {
                if(args.length > 4 || args.length == 4 && !args[3].equalsIgnoreCase("raw")) throw new IllegalArgumentException("/stb custody inspect <player|uuid> [raw]");
                result=inspectCustody(sender,player);
            }
            case "prepare" -> {
                if(args.length!=5)throw new IllegalArgumentException("/stb custody prepare <player> <transfer> <ownership-epoch>");
                result=prepareCustodyRecovery(sender,player,UUID.fromString(args[3]),Long.parseLong(args[4]));
            }
            case "commit" -> {
                if(args.length!=6)throw new IllegalArgumentException("/stb custody commit <player> <transfer> <ownership-epoch> <plan>");
                result=commitCustodyRecovery(sender,player,UUID.fromString(args[3]),Long.parseLong(args[4]),UUID.fromString(args[5]));
            }
            case "discard-prepare" -> {
                if (args.length < 7)
                    throw new IllegalArgumentException("/stb custody discard-prepare <player> <transfer> <epoch> <sha256> <reason...>");
                var discard = new Custody.DiscardRequest(player, UUID.fromString(args[3]), Long.parseLong(args[4]),
                        args[5], String.join(" ", java.util.Arrays.copyOfRange(args, 6, args.length)));
                result = recoveryControl(sender, "CUSTODY_DISCARD_PREPARE", discard);
            }
            case "discard-commit", "discard-abort" -> {
                if (args.length != 6)
                    throw new IllegalArgumentException("/stb custody " + args[1] + " <player> <transfer> <epoch> <plan>");
                var discard = new Custody.RecoveryCommit(player, UUID.fromString(args[3]), Long.parseLong(args[4]),
                        UUID.fromString(args[5]));
                result = recoveryControl(sender, args[1].equalsIgnoreCase("discard-abort")
                        ? "CUSTODY_DISCARD_ABORT" : "CUSTODY_DISCARD_COMMIT", discard);
            }
            default -> throw new IllegalArgumentException("Unknown custody operation");
        }
        result.whenComplete((inspection,error) -> onSender(sender,() -> {
            if (error != null) { sender.sendMessage(BridgeCommandUi.error("Custody recovery: " + rootMessage(error))); return; }
            recoveryHints.put(player, inspection);
            if (args[1].equalsIgnoreCase("inspect") && args.length == 4) sender.sendMessage(Protocol.JSON.toJson(inspection));
            else showRecovery(sender, player, inspection);
        }));
    }

    private void showRecovery(CommandSender sender, UUID player, Custody.RecoveryInspection inspection) {
        var view = inspection.view();
        sender.sendMessage(BridgeCommandUi.title("Inventory custody · " + completionNames.playerIds().entrySet().stream()
                .filter(entry -> entry.getValue().equals(player)).map(Map.Entry::getKey).findFirst().orElse(player.toString())));
        sender.sendMessage(BridgeCommandUi.run("Refresh", "/stb custody inspect " + player, "Check current custody and recovery proof")
                .append(Component.space()).append(BridgeCommandUi.copy(player)));
        if (view == null) { sender.sendMessage(Component.text("No inventory transfer is recorded.", NamedTextColor.GRAY)); return; }
        sender.sendMessage(Component.text("Owner: " + BridgeCommandUi.readable(view.owner().kind()) + " · ownership epoch " + view.ownershipEpoch(), NamedTextColor.WHITE));
        if (view.transfer() != null) {
            var transfer = view.transfer();
            sender.sendMessage(Component.text("Transfer: " + BridgeCommandUi.readable(transfer.phase()) + " · " + transfer.transferId(), NamedTextColor.GRAY)
                    .append(Component.space()).append(BridgeCommandUi.copy(transfer.transferId())));
            if (transfer.error() != null && !transfer.error().isBlank()) sender.sendMessage(BridgeCommandUi.error(transfer.error()));
            if (transfer.discard() != null) sender.sendMessage(Component.text("Escrow contents discarded.", NamedTextColor.GREEN));
            if (inspection.heldPhase() != null && (inspection.plan() == null || inspection.plan().discardReason() == null))
                sender.sendMessage(BridgeCommandUi.suggest("Prepare recovery", "/stb custody prepare " + player + " "
                    + transfer.transferId() + " " + view.ownershipEpoch(), "Request verification of the saved inventory image; review before sending"));
        }
        if (inspection.plan() != null) {
            var plan = inspection.plan();
            sender.sendMessage(Component.text((plan.discardReason() == null ? "Recovery: " : "Discard: ")
                            + BridgeCommandUi.readable(plan.status()) + " · " + plan.message(),
                    plan.status() == Custody.RecoveryStatus.READY || plan.status() == Custody.RecoveryStatus.COMMITTED ? NamedTextColor.GREEN : NamedTextColor.YELLOW));
            for (var proof : plan.proofs()) sender.sendMessage(Component.text("  " + BridgeCommandUi.readable(proof.backend().kind()) + ": "
                    + (proof.ready() ? "verified" : "waiting") + " · " + proof.message(), proof.ready() ? NamedTextColor.GREEN : NamedTextColor.GRAY));
            if (plan.discardReason() != null && plan.status() != Custody.RecoveryStatus.COMMITTED)
                sender.sendMessage(BridgeCommandUi.suggest("Abort discard",
                        "/stb custody discard-abort " + player + " " + plan.transferId() + " "
                                + plan.ownershipEpoch() + " " + plan.planId(),
                        "Resume ordinary escrow delivery without changing inventory"));
            if (plan.status() == Custody.RecoveryStatus.READY) {
                boolean discard = plan.discardReason() != null;
                sender.sendMessage(BridgeCommandUi.suggest(discard ? "Commit verified discard" : "Commit verified recovery",
                        (discard ? "/stb custody discard-commit " : "/stb custody commit ") + player
                                + " " + plan.transferId() + " " + plan.ownershipEpoch() + " " + plan.planId(),
                        "Review and send. The coordinator rechecks the exact transfer, epoch and storage proofs."));
            }
        }
    }

    @Override public void onDisable() {
        stopping = true; ready = false;
        entryIo.shutdownNow();
        if (chat != null) chat.close();
        if (invitations != null) invitations.close();
        if (getConfig().getBoolean("transfers.enabled", false) && !Bukkit.isStopping()) {
            getLogger().severe("Inventory custody cannot be hot-disabled; stopping the backend with its recovery guard retained.");
            if (playerCustody != null) playerCustody.failClosed("Inventory custody was hot-disabled");
            Bukkit.shutdown();
        }
        try {
            if (playerCustody != null) playerCustody.close();
            if (returns != null) returns.close();
        } catch (IOException error) { getLogger().log(Level.SEVERE, "Cannot checkpoint player custody", error); }
        getServer().getServicesManager().unregisterAll(this);
        worker.shutdownNow();
        try {
            if (worker.awaitTermination(2, TimeUnit.SECONDS)) {
                if (outbox != null) outbox.close();
                if (effects != null) effects.close();
                if (declarations != null) declarations.close();
                if (roleEvidence != null) roleEvidence.close();
                if (automation != null) automation.close();
                if (legacyBanners != null) legacyBanners.close();
            } else getLogger().severe("Bridge worker has not stopped; durable files remain locked until process exit");
        } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
        catch (IOException error) { getLogger().log(Level.SEVERE, "Cannot close bridge storage", error); }
    }
}
