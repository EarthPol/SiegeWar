package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.NativeBattleRules;
import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import com.earthpol.siege.runtime.persistence.SnapshotFiles;
import com.earthpol.siege.runtime.persistence.FinishedInstanceFiles;
import com.earthpol.siege.runtime.persistence.RegionSnapshotBundle;
import com.earthpol.siege.storage.CanvasRegionExport;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import io.papermc.paper.block.TileStateInventoryHolder;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.GameRule;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.block.BlockState;
import org.bukkit.block.Campfire;
import org.bukkit.block.BrushableBlock;
import org.bukkit.block.Jukebox;
import org.bukkit.entity.Player;
import org.bukkit.block.structure.Mirror;
import org.bukkit.block.structure.StructureRotation;
import org.bukkit.structure.Structure;
import org.bukkit.inventory.ItemStack;
import org.bukkit.loot.Lootable;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Random;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;

/** Global lifecycle state, entity-owned observations and region-owned terrain; one durable record writer. */
public final class InstanceManager implements AutoCloseable, com.earthpol.siege.runtime.api.TownyInstanceApi {
    private final JavaPlugin plugin;
    private final Map<UUID, Managed> instances = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Managed> worlds = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID, Protocol.Definition> definitions = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<UUID,TownyView> declarationViews = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile TownyContextStore townyContexts;
    private final ExecutorService storage = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "siege-runtime-storage");
        thread.setDaemon(true);
        return thread;
    });
    private final Path snapshotsPath;
    private final Path worldContainer;
    private Path canvasLevelDirectory;
    private int dataVersion;
    private final NamespacedKey sanitized;
    private AtomicJsonStore<InstanceRecord> store;
    private AtomicJsonStore<StructureReceipt> structureStore;
    private final Map<UUID, StructureReceipt> structureReceipts = new LinkedHashMap<>();
    private final Map<UUID, CompletableFuture<Managed>> provisioning = new LinkedHashMap<>();
    private final Map<UUID, CompletableFuture<Void>> deletions = new LinkedHashMap<>();
    private SnapshotFiles snapshots;
    private SandboxSessions sessions;
    private volatile BooleanSupplier executionReady = () -> true;
    private com.earthpol.siege.transfer.paper.PaperCustody custody;
    private volatile boolean ready;
    private volatile boolean closed;
    private long ticks;

    public InstanceManager(JavaPlugin plugin) {
        this.plugin = plugin;
        this.snapshotsPath = plugin.getDataFolder().toPath().resolve("snapshots").toAbsolutePath().normalize();
        this.worldContainer = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        this.sanitized = new NamespacedKey(plugin, "sanitized-instance");
    }

    public void sessions(SandboxSessions sessions) { this.sessions = sessions; }
    public void custody(com.earthpol.siege.transfer.paper.PaperCustody custody) { this.custody = custody; }
    public void executionReady(BooleanSupplier gate) { this.executionReady = gate; }
    public boolean executionReady() { return executionReady.getAsBoolean(); }

    public void start() {
        mainThread();
        try {
            if (BackendScheduler.regionized()) canvasLevelDirectory = WorldOperations.levelDirectory();
            dataVersion = Bukkit.getUnsafe().getDataVersion();
        } catch (IOException error) {
            plugin.getLogger().log(Level.SEVERE, "Cannot resolve native instance storage", error);
            plugin.getServer().getPluginManager().disablePlugin(plugin);
            return;
        }
        CompletableFuture.supplyAsync(() -> {
            try {
                store = new AtomicJsonStore<>(plugin.getDataFolder().toPath().resolve("instances"), InstanceRecord.class);
                structureStore = new AtomicJsonStore<>(plugin.getDataFolder().toPath().resolve("structure-receipts"), StructureReceipt.class);
                townyContexts = new TownyContextStore(plugin.getDataFolder().toPath().resolve("towny-context"));
                snapshots = new SnapshotFiles(snapshotsPath, worldContainer);
                var records = store.loadAll();
                var nativeImports = new LinkedHashMap<UUID, NativeRegionImport.Receipt>();
                for (var entry : records.entrySet()) {
                    NativeRegionImport.Receipt receipt = NativeRegionImport.read(instanceDirectory(entry.getKey()));
                    if (receipt != null) {
                        if (!receipt.siegeId().equals(entry.getKey())
                                || !receipt.snapshotId().equals(entry.getValue().state().spec().snapshotId())
                                || !receipt.sha256().equals(entry.getValue().snapshotHash()) || receipt.dataVersion() != dataVersion)
                            throw new IOException("Native import receipt differs from its sealed instance");
                        nativeImports.put(entry.getKey(), receipt);
                    }
                }
                return new Loaded(records, structureStore.loadAll(), nativeImports);
            } catch (IOException exception) {
                throw new java.util.concurrent.CompletionException(exception);
            }
        }, storage).whenComplete((loaded, error) -> onMain(() -> {
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE, "Cannot load instance storage; existing files retained", error);
                plugin.getServer().getPluginManager().disablePlugin(plugin);
                return;
            }
            structureReceipts.putAll(loaded.receipts());
            var restoring = new ArrayList<CompletableFuture<Void>>();
            loaded.records().forEach((id, record) -> {
                if (!id.equals(record.instanceId())) throw new IllegalStateException("Instance identity mismatch");
                Managed managed = new Managed(record, SiegeEngine.restore(record.state(), record.nativeBattleRules(),
                        record.victoryDecision() == null ? null : record.victoryDecision().winner()));
                managed.nativeImport = loaded.nativeImports().get(id);
                instances.put(id, managed);
                boolean pendingCleanup = false;
                try {
                    pendingCleanup = BackendScheduler.regionized() && record.provisioning() == InstanceRecord.Provisioning.DELETION_PENDING
                            && Files.exists(instanceDirectory(id), LinkOption.NOFOLLOW_LINKS);
                } catch (IOException failure) { freeze(managed, failure); }
                if (record.provisioning() == InstanceRecord.Provisioning.READY || pendingCleanup) {
                    try { restoring.add(loadWorld(managed).thenCompose(ignored -> changed(managed)).handle((ignored, failure) -> {
                        if (failure != null) freeze(managed, failure);
                        return null;
                    })); }
                    catch (RuntimeException exception) { freeze(managed, exception); }
                }
            });
            CompletableFuture.allOf(restoring.toArray(CompletableFuture[]::new)).whenComplete((ignored, failure) -> onMain(() -> {
                ready = true;
                if (sessions != null) Bukkit.getOnlinePlayers().forEach(player ->
                        BackendScheduler.player(plugin, player, () -> sessions.reconcile(player), () -> { }));
                plugin.getLogger().info("Loaded " + instances.size() + " persistent siege instance records");
            }));
        }));
    }

    public Collection<Managed> instances() { return List.copyOf(instances.values()); }
    public boolean ready() { return ready && !closed; }
    public Optional<Managed> byWorld(World world) { return Optional.ofNullable(worlds.get(world.getName())); }

    public Managed find(String value) {
        requireReady();
        List<Managed> matches = instances.values().stream().filter(m -> m.id().toString().startsWith(value)).toList();
        if (matches.size() != 1) throw new IllegalArgumentException("Use one unambiguous instance UUID or prefix");
        return matches.getFirst();
    }

    public Optional<Managed> byId(UUID id) { return Optional.ofNullable(instances.get(id)); }

    public boolean networkEligible(Managed managed) {
        return managed.world != null && managed.world.getPersistentDataContainer().has(
                new NamespacedKey(plugin, "network_custody_world"), PersistentDataType.BYTE);
    }

    public void definition(Protocol.Definition definition) {
        mainThread();
        Managed managed = instances.get(definition.siegeId());
        if (managed != null && managed.nativeImport != null
                && (!managed.nativeImport.sha256().equals(definition.snapshot().sha256())
                || !managed.nativeImport.bounds().equals(definition.snapshot().bounds())))
            throw new IllegalArgumentException("Native world differs from the immutable declaration");
        if (managed != null && (!java.util.Objects.equals(managed.metadata.nativeBattleRules(), nativeRules(definition))
                || !java.util.Objects.equals(combatRules(managed), combatRules(definition))))
            throw new IllegalArgumentException("Native battle or combat rules differ from the immutable declaration");
        Protocol.Definition existing = definitions.get(definition.siegeId());
        if (existing != null && !existing.equals(definition))
            throw new IllegalArgumentException("Declaration definition cannot be replaced");
        definitions.put(definition.siegeId(), definition);
        if(definition.context()!=null)declarationViews.putIfAbsent(definition.siegeId(),new TownyView(definition.context()));
    }

    public Protocol.Definition definition(Managed managed){return definitions.get(managed.id());}

    private static NativeBattleRules nativeRules(Protocol.Definition definition) {
        return definition == null ? null : NativeBattleRules.read(definition.customData()).orElse(null);
    }

    NativeCombatRules combatRules(Managed managed) {
        return managed.metadata.nativeCombatRules();
    }

    private static NativeCombatRules combatRules(Protocol.Definition definition) {
        return definition == null ? null : NativeCombatRules.read(definition.customData()).orElse(null);
    }

    TownyView townyView(Managed managed) {
        UUID battle=managed.engine().activeBattleId();
        TownyView view=townyContexts==null?null:townyContexts.view(managed.id(),battle);
        return view==null&&battle==null?declarationViews.get(managed.id()):view;
    }
    public CompletableFuture<Void> context(com.earthpol.siege.towny.TownyContext.Projection projection,UUID battleId) {
        mainThread();
        if(projection==null||townyContexts==null)return CompletableFuture.failedFuture(new IllegalStateException("The worker requires the original Towny claim and membership context"));
        return CompletableFuture.runAsync(()->{try{townyContexts.apply(projection,battleId);}catch(IOException error){throw new java.util.concurrent.CompletionException(error);}},storage);
    }
    @Override public Optional<com.earthpol.siege.towny.TownyContext.Projection> townyContext(UUID siegeId) {
        return byId(siegeId).map(this::townyView).map(view->view.projection);
    }
    @Override public Optional<com.earthpol.siege.towny.TownyContext.Claim> townyClaim(UUID siegeId,int x,int z) {
        return byId(siegeId).map(this::townyView).map(view->view.claim(x,z));
    }
    @Override public boolean townyAllows(UUID siegeId,UUID playerId,com.earthpol.siege.towny.TownyContext.Action action,int x,int z) {
        return byId(siegeId).map(this::townyView).map(view->view.allows(playerId,action,x,z,null)).orElse(false);
    }

    public boolean withinSnapshot(Managed managed, org.bukkit.Location location) {
        Protocol.Bounds bounds = snapshotBounds(managed);
        if (bounds != null) return bounds.contains(location.getBlockX(), location.getBlockY(), location.getBlockZ());
        StructureReceipt receipt = structureReceipts.get(managed.id());
        if (receipt != null) return receipt.contains(location.getBlockX(), location.getBlockY(), location.getBlockZ());
        return !managed.metadata.snapshotName().startsWith("structure:");
    }

    private Protocol.Bounds snapshotBounds(Managed managed) {
        Protocol.Definition definition = definitions.get(managed.id());
        return definition != null ? definition.snapshot().bounds() : managed.nativeImport != null ? managed.nativeImport.bounds() : null;
    }

    private boolean captureAllowed(Managed managed, org.bukkit.Location location) {
        if (!withinSnapshot(managed, location)) return false;
        Protocol.Definition definition = definitions.get(managed.id());
        if (definition == null || !definition.requireWildernessCapture()) return true;
        TownyView declaration = declarationViews.get(managed.id());
        if (declaration != null) return declaration.claim(location.getBlockX(), location.getBlockZ()) == null;
        return definition.snapshot().claims().stream().noneMatch(claim -> claim.contains(location.getX(), location.getZ()));
    }

    boolean deathScoresAt(Managed managed, org.bukkit.Location location) {
        InstanceRecord record = managed.metadata;
        NativeBattleRules rules = record.nativeBattleRules();
        return rules == null || location.getWorld().equals(managed.world)
                && NativeBattleGeometry.withinHorizontalRadius(location.getX(), location.getZ(),
                        record.bannerX(), record.bannerZ(), rules.deathRadius());
    }

    boolean allowsSiegePlotPvp(Managed managed, com.earthpol.siege.towny.TownyContext.Claim claim) {
        InstanceRecord record = managed.metadata;
        NativeBattleRules rules = record.nativeBattleRules();
        return rules == null || claim != null && NativeBattleGeometry.withinHorizontalRadius(
                claim.minX() + claim.size() / 2, claim.minZ() + claim.size() / 2, record.bannerX(), record.bannerZ(),
                rules.deathRadius());
    }

    /** A retry of a completed import only verifies/reuses the existing world. */
    public CompletableFuture<Managed> provision(StructureProvision request) {
        requireReady();
        if (request.volume() > plugin.getConfig().getLong("worker.maximum-snapshot-blocks", 4_000_000))
            throw new IllegalArgumentException("Structure exceeds worker snapshot volume limit");
        Managed existing = instances.get(request.siegeId());
        if (existing != null) {
            InstanceRecord metadata = existing.metadata;
            if (metadata.provisioning() == InstanceRecord.Provisioning.DELETION_PENDING
                    || metadata.provisioning() == InstanceRecord.Provisioning.DELETED
                    || metadata.provisioning() == InstanceRecord.Provisioning.CANCELLED || metadata.state().cancellationId() != null)
                return CompletableFuture.failedFuture(new IllegalStateException("Finished instance cannot be provisioned again"));
            if (!metadata.snapshotName().equals("structure:" + request.snapshotId())
                    || !metadata.snapshotHash().equals(request.sha256())
                    || !metadata.state().spec().snapshotId().equals(request.snapshotId())
                    || !existing.engine.snapshot().spec().rules().equals(request.rules())
                    || metadata.bannerX() != request.bannerX() || metadata.bannerY() != request.bannerY()
                    || metadata.bannerZ() != request.bannerZ()
                    || metadata.captureRadius() != request.captureRadius()
                    || metadata.minimumHeightOffset() != request.minimumHeightOffset()
                    || metadata.worldSize() != request.worldSize())
                throw new IllegalArgumentException("Existing instance has a different immutable declaration");
            StructureReceipt receipt = structureReceipts.get(existing.id());
            if (receipt != null && !receipt.matches(request))
                throw new IllegalArgumentException("Structure bounds or artifact identity changed");
            if (metadata.provisioning() == InstanceRecord.Provisioning.READY) {
                if (existing.failed || existing.world == null)
                    return CompletableFuture.failedFuture(new IllegalStateException("Existing gameplay requires recovery"));
                return CompletableFuture.completedFuture(existing);
            }
        } else {
            try {
                if (Files.exists(instanceDirectory(request.siegeId()), LinkOption.NOFOLLOW_LINKS))
                    throw new IllegalStateException("Unowned world directory exists; reconciliation required");
            } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        }
        CompletableFuture<Managed> running = provisioning.get(request.siegeId());
        if (running != null) return running;
        Protocol.Definition definition = definitions.get(request.siegeId());
        NativeBattleRules nativeRules = nativeRules(definition);
        SiegeEngine engine = new SiegeEngine(new Spec(request.siegeId(), request.snapshotId(), request.rules()), nativeRules);
        InstanceRecord initial = new InstanceRecord(request.siegeId(), "structure:" + request.snapshotId(),
                request.sha256(), "siege_" + request.siegeId(), request.bannerX(), request.bannerY(), request.bannerZ(),
                request.captureRadius(), request.minimumHeightOffset(), request.worldSize(),
                InstanceRecord.Provisioning.PROVISIONING, engine.snapshot(), null, 0, null, nativeRules, null, combatRules(definition));
        Managed managed = existing == null ? new Managed(initial, engine) : existing;
        managed.metadata = record(managed, InstanceRecord.Provisioning.PROVISIONING);
        instances.put(managed.id(), managed);
        CompletableFuture<Managed> result = new CompletableFuture<>();
        provisioning.put(managed.id(), result);
        boolean importedBefore = structureReceipts.containsKey(managed.id());
        Path directory;
        try { directory = instanceDirectory(request.siegeId()); }
        catch (IOException error) { failProvision(managed, result, error); return result; }
        boolean nativeSupported = BackendScheduler.regionized() && CanvasRegionExport.supported();
        CompletableFuture.supplyAsync(() -> {
            try {
                validateArtifact(request);
                store.save(managed.id(), initial);
                if (importedBefore) return null;
                if (RegionSnapshotBundle.detect(request.artifact())) {
                    if (!nativeSupported || definition == null)
                        throw new IOException("Native region imports require the pinned Canvas worker and original declaration bounds");
                    Protocol.Bounds bounds = definition.snapshot().bounds();
                    if (bounds.minX() != request.minX() || bounds.minY() != request.minY() || bounds.minZ() != request.minZ()
                            || (long) bounds.minX() + bounds.sizeX() - 1 != request.maxX()
                            || (long) bounds.minY() + bounds.sizeY() - 1 != request.maxY()
                            || (long) bounds.minZ() + bounds.sizeZ() - 1 != request.maxZ())
                        throw new IOException("Native region bounds differ from the immutable declaration");
                    managed.nativeImport = NativeRegionImport.prepare(request.artifact(), directory, request.siegeId(),
                            request.snapshotId(), request.sha256(), bounds, dataVersion,
                            plugin.getConfig().getLong("worker.maximum-artifact-bytes", 67_108_864), request.bannerX(), request.bannerZ());
                    return null;
                }
                return PreparedStructure.read(request.artifact(),
                        request.minX(), request.minZ(), Math.addExact(Math.subtractExact(request.maxX(), request.minX()), 1),
                        Math.addExact(Math.subtractExact(request.maxY(), request.minY()), 1),
                        Math.addExact(Math.subtractExact(request.maxZ(), request.minZ()), 1),
                        plugin.getConfig().getLong("worker.maximum-artifact-bytes", 67_108_864));
            } catch (Exception exception) { throw new java.util.concurrent.CompletionException(exception); }
        }, storage).whenComplete((structure, error) -> onMain(() -> {
            if (error != null) { failProvision(managed, result, error); return; }
            try {
                CompletableFuture<Void> imported = importedBefore
                        ? loadWorld(managed) : managed.nativeImport != null ? importNative(managed, request) : importStructure(managed, request, structure);
                imported.thenCompose(done -> onGlobal(() -> WorldOperations.save(plugin, managed.world)))
                        .whenComplete((done, terrainError) -> onMain(() -> {
                    if (terrainError != null) { failProvision(managed, result, terrainError); return; }
                    StructureReceipt receipt = StructureReceipt.of(request, managed.nativeImport);
                    InstanceRecord readyRecord = record(managed, InstanceRecord.Provisioning.READY);
                    CompletableFuture.runAsync(() -> {
                        try {
                            structureStore.save(managed.id(), receipt);
                            store.save(managed.id(), readyRecord);
                        } catch (IOException exception) { throw new java.util.concurrent.CompletionException(exception); }
                    }, storage).whenComplete((saved, saveError) -> onMain(() -> {
                        if (saveError != null) { failProvision(managed, result, saveError); return; }
                        structureReceipts.put(managed.id(), receipt);
                        managed.metadata = readyRecord;
                        managed.failed = false;
                        provisioning.remove(managed.id());
                        result.complete(managed);
                    }));
                }));
            } catch (Exception exception) { failProvision(managed, result, exception); }
        }));
        return result;
    }

    private void validateArtifact(StructureProvision request) throws Exception {
        Path artifact = request.artifact().toAbsolutePath().normalize();
        if (Files.isSymbolicLink(artifact) || !Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)
                || Files.size(artifact) > plugin.getConfig().getLong("worker.maximum-artifact-bytes", 67_108_864))
            throw new IOException("Invalid or oversized structure artifact");
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(artifact)) {
            byte[] buffer = new byte[65_536];
            for (int read; (read = input.read(buffer)) != -1;) hash.update(buffer, 0, read);
        }
        if (!HexFormat.of().formatHex(hash.digest()).equals(request.sha256()))
            throw new IOException("Structure artifact hash mismatch");
    }

    private CompletableFuture<Void> importStructure(Managed managed, StructureProvision request,
                                                   PreparedStructure structure) throws IOException {
        mainThread();
        worlds.put(managed.metadata.worldName(), managed);
        World world = Bukkit.createWorld(new WorldCreator(managed.metadata.worldName())
                .generator(new VoidGenerator(request.bannerX(), request.bannerY(), request.bannerZ()))
                .keepSpawnLoaded(net.kyori.adventure.util.TriState.FALSE).generateStructures(false));
        if (world == null) throw new IllegalStateException("Cannot create isolated structure world");
        managed.world = world;
        if (!world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(instanceDirectory(managed.id())))
            throw new IllegalStateException("Native instance path differs from its sealed siege identity");
        if (request.minY() < world.getMinHeight() || request.maxY() >= world.getMaxHeight())
            throw new IllegalArgumentException("Declaration bounds exceed worker world height");
        if (plugin.getConfig().getBoolean("transfers.enabled", false) && !plugin.getConfig().getBoolean("development-mode", false))
            world.getPersistentDataContainer().set(new NamespacedKey(plugin, "network_custody_world"), PersistentDataType.BYTE, (byte) 1);
        var chunks = new LinkedHashMap<Long, List<PreparedStructure.Piece>>();
        for (var fragment : structure.pieces()) {
            int x = (request.minX() + fragment.x()) >> 4, z = (request.minZ() + fragment.z()) >> 4;
            chunks.computeIfAbsent(((long) x << 32) | (z & 0xffffffffL), ignored -> new ArrayList<>()).add(fragment);
        }
        var pending = new java.util.concurrent.ConcurrentLinkedQueue<>(chunks.values());
        // At most two owner-chunk lanes are active; each 16-block-high piece yields to its next region tick.
        CompletableFuture<Void> first = placeNextChunk(world, request, structure, pending);
        CompletableFuture<Void> second = placeNextChunk(world, request, structure, pending);
        return CompletableFuture.allOf(first, second).thenCompose(done -> onGlobal(() -> configureWorld(managed)));
    }

    private CompletableFuture<Void> importNative(Managed managed, StructureProvision request) throws IOException {
        mainThread();
        worlds.put(managed.metadata.worldName(), managed);
        World world = Bukkit.createWorld(new WorldCreator(managed.metadata.worldName())
                .generator(new VoidGenerator(request.bannerX(), request.bannerY(), request.bannerZ()))
                .keepSpawnLoaded(net.kyori.adventure.util.TriState.FALSE).generateStructures(false));
        if (world == null) throw new IllegalStateException("Cannot load the staged native siege world");
        managed.world = world;
        if (!world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(instanceDirectory(managed.id())))
            throw new IllegalStateException("Native instance path differs from its sealed siege identity");
        if (request.minY() < world.getMinHeight() || request.maxY() >= world.getMaxHeight())
            throw new IllegalArgumentException("Declaration bounds exceed worker world height");
        CanvasRegionExport.registerImportedFiles(world, managed.nativeImport.files());
        if (plugin.getConfig().getBoolean("transfers.enabled", false) && !plugin.getConfig().getBoolean("development-mode", false))
            world.getPersistentDataContainer().set(new NamespacedKey(plugin, "network_custody_world"), PersistentDataType.BYTE, (byte) 1);
        return configureWorld(managed);
    }

    private CompletableFuture<Void> placeNextChunk(World world, StructureProvision request, PreparedStructure structure,
            java.util.Queue<List<PreparedStructure.Piece>> pending) {
        List<PreparedStructure.Piece> pieces = pending.poll();
        if (pieces == null) return CompletableFuture.completedFuture(null);
        CompletableFuture<Void> placed = CompletableFuture.completedFuture(null);
        for (var fragment : pieces) {
            var location = new org.bukkit.Location(world, request.minX() + fragment.x(),
                    request.minY() + fragment.y(), request.minZ() + fragment.z());
            placed = placed.thenCompose(ignored -> CompletableFuture.supplyAsync(() -> {
                try { return structure.load(fragment); }
                catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
            }, storage).thenCompose(payload -> inRegion(location, () -> {
                Structure piece = Bukkit.getStructureManager().loadStructure(new java.io.ByteArrayInputStream(payload.bytes()));
                piece.place(location, false, StructureRotation.NONE, Mirror.NONE, 0, 1.0f, new Random(0));
                return null;
            })));
        }
        var first = pieces.getFirst();
        var anchor = new org.bukkit.Location(world, request.minX() + first.x(), request.minY(), request.minZ() + first.z());
        return placed.thenCompose(ignored -> inRegion(anchor, () -> {
            Chunk chunk = anchor.getChunk();
            chunk.getPersistentDataContainer().remove(sanitized);
            sanitize(chunk);
            for (var entity : chunk.getEntities()) if (!(entity instanceof Player)) entity.remove();
            return null;
        })).thenCompose(ignored -> placeNextChunk(world, request, structure, pending));
    }

    private void failProvision(Managed managed, CompletableFuture<Managed> result, Throwable error) {
        managed.metadata = record(managed, InstanceRecord.Provisioning.FAILED);
        changed(managed);
        provisioning.remove(managed.id());
        result.completeExceptionally(error);
    }

    public void create(String template, int x, int y, int z, Consumer<String> reply) {
        requireReady();
        Path source = snapshotsPath.resolve(template).normalize();
        if (!source.getParent().equals(snapshotsPath) || Bukkit.getWorlds().stream()
                .anyMatch(world -> world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(source)))
            throw new IllegalArgumentException("Use an offline prepared snapshot inside the snapshots directory");
        Rules rules = configuredRules();
        double radius = plugin.getConfig().getDouble("capture-radius", 16);
        double offset = plugin.getConfig().getDouble("capture-minimum-height-offset", -0.5);
        double worldSize = plugin.getConfig().getDouble("world-size", 512);
        UUID id = UUID.randomUUID();
        reply.accept("Preparing instance " + id + "; the original template will be retained.");
        CompletableFuture.supplyAsync(() -> {
            InstanceRecord record = null;
            try {
                var descriptor = snapshots.inspect(template);
                UUID snapshotId = UUID.nameUUIDFromBytes(descriptor.contentSha256().getBytes(StandardCharsets.UTF_8));
                record = new InstanceRecord(id, template, descriptor.contentSha256(), "siege_" + id,
                        x, y, z, radius, offset, worldSize, InstanceRecord.Provisioning.PROVISIONING,
                        new SiegeEngine(new Spec(id, snapshotId, rules)).snapshot());
                store.save(id, record);
                snapshots.prepare(template, id, record.snapshotHash());
                return new Attempt(record, null);
            } catch (Exception exception) { return new Attempt(record, exception); }
        }, storage).thenAccept(attempt -> onMain(() -> {
            if (attempt.record() == null) {
                reply.accept("Snapshot validation failed: " + message(attempt.error()));
                return;
            }
            Managed managed = new Managed(attempt.record(), new SiegeEngine(attempt.record().state().spec()));
            instances.put(id, managed);
            finishProvision(managed, attempt.error(), reply);
        }));
    }

    public void retry(Managed managed, Consumer<String> reply) {
        requireReady();
        if (managed.metadata.provisioning() == InstanceRecord.Provisioning.DELETION_PENDING
                || managed.metadata.provisioning() == InstanceRecord.Provisioning.DELETED
                || managed.metadata.provisioning() == InstanceRecord.Provisioning.CANCELLED || managed.engine.snapshot().cancellationId() != null)
            throw new IllegalStateException("Finished instance cannot be provisioned again");
        if (managed.metadata().provisioning() == InstanceRecord.Provisioning.READY)
            throw new IllegalStateException("Existing gameplay requires recovery, not initial provisioning");
        managed.metadata = record(managed, InstanceRecord.Provisioning.PROVISIONING);
        InstanceRecord pending = managed.metadata;
        CompletableFuture.runAsync(() -> {
            try {
                store.save(pending.instanceId(), pending);
                snapshots.prepare(pending.snapshotName(), pending.instanceId(), pending.snapshotHash());
            } catch (IOException exception) { throw new java.util.concurrent.CompletionException(exception); }
        }, storage).whenComplete((ignored, error) -> onMain(() -> finishProvision(managed, error, reply)));
    }

    private void finishProvision(Managed managed, Throwable error, Consumer<String> reply) {
        if (error != null) {
            managed.metadata = record(managed, InstanceRecord.Provisioning.FAILED);
            changed(managed);
            reply.accept("Provisioning failed for " + managed.id() + ": " + message(error) + ". Use /sr retry " + managed.id());
        } else {
            try {
                loadWorld(managed).whenComplete((done, loadError) -> onMain(() -> {
                    if (loadError != null) { finishProvision(managed, loadError, reply); return; }
                    managed.metadata = record(managed, InstanceRecord.Provisioning.READY);
                    changed(managed).thenRun(() -> onMain(() -> reply.accept("Instance ready: " + managed.id())));
                }));
            } catch (RuntimeException failure) { finishProvision(managed, failure, reply); }
        }
    }

    private CompletableFuture<Void> loadWorld(Managed managed) {
        mainThread();
        Path container = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        Path directory;
        try { directory = instanceDirectory(managed.id()); }
        catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
        boolean structure = managed.metadata.snapshotName().startsWith("structure:");
        StructureReceipt receipt = structureReceipts.get(managed.id());
        if ((!BackendScheduler.regionized() && !directory.getParent().equals(container)) || Files.isSymbolicLink(directory)
                || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !BackendScheduler.regionized() && !Files.isRegularFile(directory.resolve("level.dat"), LinkOption.NOFOLLOW_LINKS)
                || (structure ? receipt == null || !receipt.siegeId().equals(managed.id())
                || !receipt.snapshotId().equals(managed.engine.snapshot().spec().snapshotId())
                || !receipt.sha256().equals(managed.metadata.snapshotHash())
                : !Files.isRegularFile(directory.resolve(SnapshotFiles.RECEIPT_FILE), LinkOption.NOFOLLOW_LINKS)))
            throw new IllegalStateException("Prepared world is missing; refusing to generate a replacement");
        if (receipt != null && !receipt.matchesNative(managed.nativeImport))
            throw new IllegalStateException("Native import seal is missing or differs; refusing to clear persistent supplies");
        worlds.put(managed.metadata.worldName(), managed);
        WorldCreator creator = new WorldCreator(managed.metadata.worldName()).generateStructures(false);
        if (structure) creator.generator(new VoidGenerator(managed.metadata.bannerX(), managed.metadata.bannerY(), managed.metadata.bannerZ()))
                .keepSpawnLoaded(net.kyori.adventure.util.TriState.FALSE);
        World world = Bukkit.createWorld(creator);
        if (world == null) throw new IllegalStateException("World could not be loaded");
        managed.world = world;
        if (!world.getWorldFolder().toPath().toAbsolutePath().normalize().equals(directory))
            throw new IllegalStateException("Restored instance path differs from its sealed siege identity");
        if (managed.metadata.provisioning() == InstanceRecord.Provisioning.DELETION_PENDING)
            return CompletableFuture.completedFuture(null); // Re-observe the owned native root; no admission or objective mutation.
        return configureWorld(managed);
    }

    private CompletableFuture<Void> configureWorld(Managed managed) {
        World world = managed.world;
        int y = managed.metadata.bannerY();
        if (y < world.getMinHeight() + 1 || y >= world.getMaxHeight() - 1)
            throw new IllegalArgumentException("Banner height is outside this world's build limits");
        int x = managed.metadata.bannerX(), z = managed.metadata.bannerZ();
        Border border = snapshotBorder(snapshotBounds(managed),x,z,managed.metadata.worldSize());
        world.getWorldBorder().setCenter(border.centerX(),border.centerZ());
        world.getWorldBorder().setSize(border.size());
        world.setGameRule(GameRule.DO_MOB_SPAWNING, false);
        world.setGameRule(GameRule.DO_TRADER_SPAWNING, false);
        world.setGameRule(GameRule.DO_MOB_LOOT, false);
        world.setGameRule(GameRule.KEEP_INVENTORY, false);
        world.setAutoSave(true);
        var work = new ArrayList<CompletableFuture<Void>>();
        work.add(inRegion(new org.bukkit.Location(world, x, y, z), () -> {
            if (!world.getBlockAt(x, y - 1, z).getType().isSolid())
                throw new IllegalArgumentException("Banner must stand on a solid block in the snapshot");
            if (managed.metadata.provisioning() != InstanceRecord.Provisioning.READY)
                world.getBlockAt(x, y, z).setType(Material.WHITE_BANNER, false);
            else if (!world.getBlockAt(x, y, z).getType().name().endsWith("_BANNER"))
                throw new IllegalStateException("Persistent objective is missing; recovery required");
            return null;
        }));
        for (Chunk chunk : world.getLoadedChunks())
            work.add(inRegion(new org.bukkit.Location(world, chunk.getX() << 4, y, chunk.getZ() << 4), () -> {
                sanitize(chunk); return null;
            }));
        return CompletableFuture.allOf(work.toArray(CompletableFuture[]::new)).thenCompose(ignored ->
                BackendScheduler.regionized() && managed.engine.phase()!=Phase.RETURN_ONLY && managed.engine.phase()!=Phase.RECOVERY_REQUIRED
                        ? prewarmArrival(world,x,z) : CompletableFuture.completedFuture(null));
    }

    record Border(double centerX,double centerZ,double size) { }
    static Border snapshotBorder(Protocol.Bounds bounds,int bannerX,int bannerZ,double worldSize) {
        return bounds == null ? new Border(bannerX+.5,bannerZ+.5,worldSize)
                : new Border(bounds.minX()+bounds.sizeX()/2.0,bounds.minZ()+bounds.sizeZ()/2.0,
                Math.max(bounds.sizeX(),bounds.sizeZ()));
    }

    /** Canvas's initial teleport needs a radius-three chunk area; load that exact area before READY. */
    static CompletableFuture<Void> prewarmArrival(World world,int bannerX,int bannerZ) {
        // RuntimeTransfers arrives at bannerX+2.5, bannerZ+.5. No chunk enumeration or permanent tickets.
        int centerX=Math.floorDiv(Math.addExact(bannerX,2),16),centerZ=Math.floorDiv(bannerZ,16);
        var loads=new ArrayList<CompletableFuture<Chunk>>(49);
        for(int z=-3;z<=3;z++)for(int x=-3;x<=3;x++)loads.add(world.getChunkAtAsync(centerX+x,centerZ+z,true));
        return CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new));
    }

    /** Snapshot inventories are cleared exactly once per instance/chunk, including later lazy loads. */
    public void sanitize(Chunk chunk) {
        if (BackendScheduler.regionized() && !Bukkit.isOwnedByCurrentRegion(chunk.getWorld(), chunk.getX(), chunk.getZ()))
            throw new IllegalStateException("Snapshot sanitization requires its owning chunk region");
        Managed managed = worlds.get(chunk.getWorld().getName());
        if (managed == null || sanitationMarker(managed).equals(chunk.getPersistentDataContainer()
                .get(sanitized, PersistentDataType.STRING))) return;
        for (BlockState block : chunk.getTileEntities()) {
            if (block instanceof TileStateInventoryHolder holder) holder.getSnapshotInventory().clear();
            if (block instanceof Lootable lootable) lootable.setLootTable(null);
            if (block instanceof BrushableBlock brushable) brushable.setItem(new ItemStack(Material.AIR));
            if (block instanceof Jukebox jukebox) jukebox.setRecord(new ItemStack(Material.AIR));
            if (block instanceof Campfire campfire)
                for (int slot = 0; slot < campfire.getSize(); slot++) campfire.setItem(slot, null);
            block.update(true, false);
        }
        chunk.getPersistentDataContainer().set(sanitized, PersistentDataType.STRING, sanitationMarker(managed));
    }

    private static String sanitationMarker(Managed managed) {
        return managed.nativeImport == null ? managed.id().toString() : managed.nativeImport.marker();
    }

    /** Event-time fence: never expose copied storage while its owner-region sanitation is pending. */
    public boolean sanitizeAccess(org.bukkit.Location location) {
        Managed managed = worlds.get(location.getWorld().getName());
        if (managed == null) return true;
        if (!withinSnapshot(managed, location)) return false;
        int x = location.getBlockX() >> 4, z = location.getBlockZ() >> 4;
        if (!location.getWorld().isChunkLoaded(x, z)
                || BackendScheduler.regionized() && !Bukkit.isOwnedByCurrentRegion(location.getWorld(), x, z)) return false;
        sanitize(location.getWorld().getChunkAt(x, z));
        return true;
    }

    public void tick() {
        mainThread();
        if (!ready || sessions == null || !executionReady.getAsBoolean()) return;
        ticks++;
        for (Managed managed : instances.values()) {
            closeSessions(managed);
            if (managed.failed || managed.world == null || managed.metadata.provisioning() != InstanceRecord.Provisioning.READY) continue;
            if (!managed.observing.compareAndSet(false, true)) continue;
            long revision = managed.engine.snapshot().revision();
            var observations = new ArrayList<CompletableFuture<Presence>>();
            for (Player player : managed.world.getPlayers()) {
                var observed = new CompletableFuture<Presence>();
                observations.add(observed);
                BackendScheduler.player(plugin, player, () -> {
                    try { observed.complete(presence(managed, player)); }
                    catch (RuntimeException error) { observed.completeExceptionally(error); }
                }, () -> observed.complete(null));
            }
            CompletableFuture.allOf(observations.toArray(CompletableFuture[]::new)).orTimeout(5, TimeUnit.SECONDS)
                    .whenComplete((ignored, error) -> onMain(() -> {
                managed.observing.set(false);
                if (error != null) { freeze(managed, error); return; }
                if (managed.failed || managed.engine.snapshot().revision() != revision || !executionReady()) return;
                applyTick(managed, observations.stream().map(CompletableFuture::join).filter(java.util.Objects::nonNull).toList());
            }));
        }
    }

    private Presence presence(Managed managed, Player player) {
        if (!player.getWorld().equals(managed.world) || !sessions.active(player)) return null;
        var location = player.getLocation();
        InstanceRecord record = managed.metadata;
        NativeBattleRules rules = record.nativeBattleRules();
        GameMode mode = player.getGameMode();
        boolean eligible = !player.isFlying() && !player.isGliding()
                && (rules == null ? mode == GameMode.SURVIVAL || mode == GameMode.ADVENTURE : mode != GameMode.SPECTATOR)
                && withinCaptureRadius(record, location)
                && captureAllowed(managed, location);
        return new Presence(player.getUniqueId(), player.isOnline(), !player.isDead(), eligible);
    }

    private static boolean withinCaptureRadius(InstanceRecord record, org.bukkit.Location location) {
        NativeBattleRules rules = record.nativeBattleRules();
        if (rules != null) return NativeBattleGeometry.withinCaptureRadius(location.getX(), location.getY(),
                location.getZ(), record.bannerX(), record.bannerY(), record.bannerZ(), record.captureRadius(),
                rules.restrictCaptureAltitude());
        double dx = location.getX() - record.bannerX() - 0.5;
        double dz = location.getZ() - record.bannerZ() - 0.5;
        return dx * dx + dz * dz <= record.captureRadius() * record.captureRadius()
                && location.getY() >= record.bannerY() + record.minimumHeightOffset();
    }

    private void applyTick(Managed managed, List<Presence> presence) {
            long now = System.currentTimeMillis();
            long checkpointPeriod = Math.max(1, plugin.getConfig().getLong("checkpoint-interval-seconds", 5));
            try {
                State previousState = managed.engine.snapshot();
                Phase previous = previousState.phase();
                managed.engine.tick(now, presence);
                closeSessions(managed);
                State state = managed.engine.snapshot();
                if (previous != state.phase()) {
                    changed(managed);
                } else if (ticks % checkpointPeriod == 0) changed(managed);
                for (Player player : managed.world.getPlayers()) {
                    BackendScheduler.player(plugin, player, () -> {
                    if (!player.getWorld().equals(managed.world)) return;
                    Protocol.Definition definition=definition(managed);
                    if(definition!=null)BattlePresentation.update(player,definition,townyContext(managed.id()).orElse(null),previousState,state,now);
                    }, () -> { });
                }
            } catch (RuntimeException exception) { freeze(managed, exception); }
    }

    public CompletableFuture<Void> changed(Managed managed) {
        if (!BackendScheduler.globalThread()) return onGlobal(() -> changed(managed));
        mainThread();
        if (closed || managed.failed) return CompletableFuture.failedFuture(new IllegalStateException("Instance storage unavailable"));
        if (managed.metadata.provisioning() == InstanceRecord.Provisioning.DELETION_PENDING
                || managed.metadata.provisioning() == InstanceRecord.Provisioning.DELETED)
            return CompletableFuture.completedFuture(null);
        InstanceRecord checkpoint = record(managed, managed.metadata.provisioning());
        CompletableFuture<Void> saved = CompletableFuture.runAsync(() -> {
            try { store.save(managed.id(), checkpoint); }
            catch (IOException exception) { throw new java.util.concurrent.CompletionException(exception); }
        }, storage);
        saved.whenComplete((ignored, error) -> { if (error != null) onMain(() -> freeze(managed, error)); });
        return saved;
    }

    private InstanceRecord record(Managed managed, InstanceRecord.Provisioning status) {
        InstanceRecord previous = managed.metadata;
        return new InstanceRecord(previous.instanceId(), previous.snapshotName(), previous.snapshotHash(), previous.worldName(),
                previous.bannerX(), previous.bannerY(), previous.bannerZ(), previous.captureRadius(), previous.minimumHeightOffset(),
                previous.worldSize(), status, managed.engine.snapshot(), previous.cleanupOutcomeId(), previous.cleanupEpoch(),
                previous.retirementReceipt(), previous.nativeBattleRules(), managed.victoryDecision, previous.nativeCombatRules());
    }

    private void closeSessions(Managed managed) {
        if (managed.engine.phase() != Phase.RETURN_ONLY) return;
        if (sessions instanceof NetworkSessions network) network.closeSiege(managed.id());
        else if (managed.world != null) List.copyOf(managed.world.getPlayers()).forEach(player ->
                BackendScheduler.player(plugin, player, () -> sessions.reconcile(player), () -> { }));
    }

    /** Apply only the coordinator's durable, assignment-fenced victory decision. */
    public CompletableFuture<Void> decide(Protocol.VictoryCommand command) {
        requireReady();
        Protocol.Definition definition = command.assignment().definition();
        definition(definition);
        Protocol.VictoryDecision decision = command.decision();
        Managed managed = instances.get(definition.siegeId());
        if (managed == null) {
            if (!decision.immediate())
                return CompletableFuture.failedFuture(new IllegalStateException("White banner decision requires its assigned instance"));
            try {
                if (Files.exists(instanceDirectory(definition.siegeId()), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("Unowned instance directory requires reconciliation");
            } catch (IOException error) {
                return CompletableFuture.failedFuture(error);
            }
            NativeBattleRules nativeRules = nativeRules(definition);
            var engine = new SiegeEngine(new Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()), nativeRules);
            engine.decideVictory(decision.winner(), true);
            var record = new InstanceRecord(definition.siegeId(), "structure:" + definition.snapshot().snapshotId(),
                    definition.snapshot().sha256(), "siege_" + definition.siegeId(), definition.bannerX(), definition.bannerY(),
                    definition.bannerZ(), definition.captureRadius(), definition.minimumHeightOffset(), definition.worldSize(),
                    InstanceRecord.Provisioning.CANCELLED, engine.snapshot(), null, 0, null, nativeRules, decision, combatRules(definition));
            managed = new Managed(record, engine);
            instances.put(managed.id(), managed);
        } else {
            if (!managed.engine.snapshot().spec().equals(new Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules())))
                return CompletableFuture.failedFuture(new IllegalArgumentException("Decision assignment differs from the existing instance"));
            if (managed.victoryDecision == null) {
                InstanceRecord.Provisioning current = managed.metadata.provisioning();
                boolean canSealFailedProvisioning = decision.immediate() && current == InstanceRecord.Provisioning.FAILED;
                if (provisioning.containsKey(managed.id()) || !canSealFailedProvisioning
                        && (managed.failed || current != InstanceRecord.Provisioning.READY))
                    return CompletableFuture.failedFuture(new IllegalStateException("Instance requires verified provisioning or recovery first"));
                managed.engine.decideVictory(decision.winner(), decision.immediate());
                managed.victoryDecision = decision;
                if (canSealFailedProvisioning) {
                    managed.metadata = record(managed, managed.world == null
                            ? InstanceRecord.Provisioning.CANCELLED : InstanceRecord.Provisioning.READY);
                    managed.failed = false;
                }
            } else if (!managed.victoryDecision.equals(decision)) {
                return CompletableFuture.failedFuture(new IllegalStateException("A different victory decision is already sealed"));
            }
        }
        closeSessions(managed);
        return changed(managed);
    }

    /** Only WorkerControl may call this with the coordinator's persisted, assignment-fenced permit. */
    public CompletableFuture<Void> cancel(Protocol.CancellationCommand command) {
        requireReady();
        Protocol.Assignment assignment = command.assignment();
        Protocol.Definition definition = assignment.definition();
        definition(definition);
        Protocol.Cancellation cancellation = command.cancellation();
        if (!Protocol.cancellationOutcomeId(definition.siegeId(), cancellation.cancellationId()).equals(cancellation.outcomeId()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Cancellation outcome identity differs"));
        Managed managed = instances.get(definition.siegeId());
        if (managed == null) {
            Path directory;
            try { directory = instanceDirectory(definition.siegeId()); }
            catch (IOException failure) { return CompletableFuture.failedFuture(failure); }
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
                return CompletableFuture.failedFuture(new IllegalStateException("Unowned instance directory requires reconciliation"));
            NativeBattleRules nativeRules = nativeRules(definition);
            SiegeEngine engine = new SiegeEngine(new Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules()), nativeRules);
            engine.cancel(cancellation.cancellationId());
            InstanceRecord initial = new InstanceRecord(definition.siegeId(), "structure:" + definition.snapshot().snapshotId(),
                    definition.snapshot().sha256(), "siege_" + definition.siegeId(), definition.bannerX(), definition.bannerY(),
                    definition.bannerZ(), definition.captureRadius(), definition.minimumHeightOffset(), definition.worldSize(),
                    InstanceRecord.Provisioning.CANCELLED, engine.snapshot(), null, 0, null, nativeRules, null, combatRules(definition));
            managed = new Managed(initial, engine);
            instances.put(managed.id(), managed);
        } else {
            if (provisioning.containsKey(managed.id()))
                return CompletableFuture.failedFuture(new IllegalStateException("Provisioning must finish before cancellation can seal its current world"));
            if (!managed.engine.snapshot().spec().equals(new Spec(definition.siegeId(), definition.snapshot().snapshotId(), definition.rules())))
                return CompletableFuture.failedFuture(new IllegalStateException("Cancellation assignment differs from the existing instance"));
            if (managed.failed && managed.metadata.provisioning() != InstanceRecord.Provisioning.FAILED)
                return CompletableFuture.failedFuture(new IllegalStateException("Frozen instance storage requires verified recovery before cancellation"));
            managed.engine.cancel(cancellation.cancellationId());
            if (managed.metadata.provisioning() == InstanceRecord.Provisioning.FAILED
                    || managed.metadata.provisioning() == InstanceRecord.Provisioning.PROVISIONING) {
                managed.metadata = record(managed, managed.world == null ? InstanceRecord.Provisioning.CANCELLED : InstanceRecord.Provisioning.READY);
                managed.failed = false;
            }
        }
        Managed sealed = managed;
        sealed.metadata = record(sealed, sealed.metadata.provisioning());
        closeSessions(sealed);
        return changed(sealed);
    }

    public CompletableFuture<Void> deleteFinished(UUID siegeId, Protocol.CleanupTicket ticket) {
        requireReady();
        Managed managed = byId(siegeId).orElseThrow(() -> new IllegalStateException("Assigned instance is missing"));
        if (custody == null || !executionReady() || managed.failed || managed.engine.phase() != Phase.RETURN_ONLY)
            return CompletableFuture.failedFuture(new IllegalStateException("Finished instance custody is unavailable"));
        UUID outcome = cleanupOutcome(managed.engine.snapshot(), managed.victoryDecision);
        if (!outcome.equals(ticket.outcomeId()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Cleanup outcome differs from terminal result"));
        InstanceRecord before = managed.metadata;
        if (before.cleanupOutcomeId() != null && (!before.cleanupOutcomeId().equals(ticket.outcomeId()) || before.cleanupEpoch() != ticket.epoch()))
            return CompletableFuture.failedFuture(new IllegalArgumentException("Cleanup identity cannot change"));
        if (before.provisioning() == InstanceRecord.Provisioning.DELETED) return CompletableFuture.completedFuture(null);
        CompletableFuture<Void> running = deletions.get(siegeId);
        if (running != null) return running;
        if (managed.world != null && !managed.world.getPlayers().isEmpty())
            return CompletableFuture.failedFuture(new IllegalStateException("Players are still leaving the instance"));
        CompletableFuture<Void> result = new CompletableFuture<>();
        deletions.put(siegeId, result);
        managed.metadata = cleanupRecord(managed, InstanceRecord.Provisioning.DELETION_PENDING, ticket, before.retirementReceipt());
        InstanceRecord intent = managed.metadata;
        CompletableFuture.runAsync(() -> saveCleanup(siegeId, intent), storage).whenComplete((ignored, error) -> onMain(() -> {
            if (error != null) { finishDeletion(siegeId, result, error); return; }
            try {
                if (!executionReady()) throw new IllegalStateException("Custody became unavailable during cleanup");
                CompletableFuture<Void> unloaded = CompletableFuture.completedFuture(null);
                if (managed.world != null) {
                    if (!managed.world.getPlayers().isEmpty()) throw new IllegalStateException("Instance is not empty");
                    unloaded = WorldOperations.unload(managed.world);
                }
                unloaded.thenCompose(done -> onGlobal(() -> {
                    worlds.remove(managed.metadata.worldName());
                    managed.world = null;
                    try {
                        Path directory = instanceDirectory(siegeId);
                        return custody.retireWorldAsync(siegeId, directory);
                    } catch (IOException failure) { return CompletableFuture.failedFuture(failure); }
                })).whenComplete((receipt, retirementError) -> onMain(() -> {
                if (retirementError != null) { finishDeletion(siegeId, result, retirementError); return; }
                try {
                if (Bukkit.getWorld(managed.metadata.worldName()) != null)
                    throw new IllegalStateException("Instance was loaded again during cleanup");
                managed.metadata = cleanupRecord(managed, InstanceRecord.Provisioning.DELETION_PENDING, ticket, receipt);
                InstanceRecord retired = managed.metadata;
                InstanceRecord deleted = cleanupRecord(managed, InstanceRecord.Provisioning.DELETED, ticket, receipt);
                CompletableFuture.runAsync(() -> {
                    saveCleanup(siegeId, retired);
                    try {
                        if (BackendScheduler.regionized()) FinishedInstanceFiles.deleteCanvas(WorldOperations.levelDirectory(), siegeId);
                        else FinishedInstanceFiles.delete(worldContainer, siegeId);
                    }
                    catch (IOException failure) { throw new java.util.concurrent.CompletionException(failure); }
                    saveCleanup(siegeId, deleted);
                }, storage).whenComplete((removed, deletionError) -> onMain(() -> {
                    if (deletionError == null) managed.metadata = deleted;
                    finishDeletion(siegeId, result, deletionError);
                }));
                } catch (Exception failure) { finishDeletion(siegeId, result, failure); }
                }));
            } catch (Exception failure) { finishDeletion(siegeId, result, failure); }
        }));
        return result;
    }

    private InstanceRecord cleanupRecord(Managed managed, InstanceRecord.Provisioning status, Protocol.CleanupTicket ticket, String receipt) {
        InstanceRecord previous = managed.metadata;
        return new InstanceRecord(previous.instanceId(), previous.snapshotName(), previous.snapshotHash(), previous.worldName(),
                previous.bannerX(), previous.bannerY(), previous.bannerZ(), previous.captureRadius(), previous.minimumHeightOffset(),
                previous.worldSize(), status, managed.engine.snapshot(), ticket.outcomeId(), ticket.epoch(), receipt,
                previous.nativeBattleRules(), managed.victoryDecision, previous.nativeCombatRules());
    }

    static UUID cleanupOutcome(State state, Protocol.VictoryDecision decision) {
        UUID siegeId = state.spec().siegeId();
        if (state.cancellationId() != null) return Protocol.cancellationOutcomeId(siegeId, state.cancellationId());
        if (decision != null && decision.immediate()) return Protocol.outcomeId(siegeId, decision.decisionId());
        UUID resultId = state.results().stream().filter(Result::terminal).findFirst()
                .orElseThrow(() -> new IllegalStateException("Finished instance has no recognized terminal outcome")).resultId();
        return Protocol.outcomeId(siegeId, resultId);
    }

    private void saveCleanup(UUID siegeId, InstanceRecord checkpoint) {
        try { store.save(siegeId, checkpoint); }
        catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
    }

    private Path instanceDirectory(UUID siegeId) throws IOException {
        return BackendScheduler.regionized() ? FinishedInstanceFiles.canvasDirectory(canvasLevelDirectory, siegeId)
                : FinishedInstanceFiles.directory(worldContainer, siegeId);
    }

    private void finishDeletion(UUID siegeId, CompletableFuture<Void> result, Throwable error) {
        deletions.remove(siegeId);
        if (error == null) result.complete(null); else result.completeExceptionally(error);
    }

    private Rules configuredRules() {
        var config = plugin.getConfig();
        return new Rules(Math.multiplyExact(config.getLong("rules.capture-seconds"), 1000),
                Math.multiplyExact(config.getLong("rules.control-interval-seconds"), 1000),
                config.getInt("rules.attacker-control-points"), config.getInt("rules.defender-control-points"),
                config.getInt("rules.attacker-death-points"), config.getInt("rules.defender-death-points"),
                config.getBoolean("rules.reversal-bonus-enabled"), config.getDouble("rules.reversal-bonus-factor"),
                Aggregation.valueOf(config.getString("rules.aggregation", "NET")), config.getInt("rules.required-battle-sessions"));
    }

    private void requireReady() { mainThread(); if (!ready || closed) throw new IllegalStateException("Instance storage is not ready"); }
    private static void mainThread() { BackendScheduler.requireGlobal(); }
    private void onMain(Runnable task) { if (!closed && plugin.isEnabled()) BackendScheduler.global(plugin, task); }
    private <T> CompletableFuture<T> onGlobal(java.util.function.Supplier<? extends java.util.concurrent.CompletionStage<T>> action) {
        var result = new CompletableFuture<T>();
        Runnable run = () -> {
            try { action.get().whenComplete((value, error) -> {
                if (error == null) result.complete(value); else result.completeExceptionally(error);
            }); } catch (Exception error) { result.completeExceptionally(error); }
        };
        if (closed) result.completeExceptionally(new IllegalStateException("Instance manager is closed"));
        else if (BackendScheduler.globalThread()) run.run();
        else onMain(run);
        return result;
    }
    private <T> CompletableFuture<T> inRegion(org.bukkit.Location location, java.util.concurrent.Callable<T> action) {
        var result = new CompletableFuture<T>();
        location.getWorld().getChunkAtAsync(location.getBlockX() >> 4, location.getBlockZ() >> 4, true)
                .whenComplete((chunk, error) -> {
            if (error != null) { result.completeExceptionally(error); return; }
            try { BackendScheduler.region(plugin, location, () -> {
                try { result.complete(action.call()); } catch (Exception failure) { result.completeExceptionally(failure); }
            }); } catch (RuntimeException failure) { result.completeExceptionally(failure); }
        });
        return result.orTimeout(60, TimeUnit.SECONDS);
    }
    private void freeze(Managed managed, Throwable error) {
        managed.failed = true;
        plugin.getLogger().log(Level.SEVERE, "Instance " + managed.id() + " frozen; retained state requires recovery", error);
    }
    private static String message(Throwable error) {
        while (error != null && error.getCause() != null) error = error.getCause();
        return error == null ? "unknown failure" : String.valueOf(error.getMessage());
    }

    @Override public void close() {
        if (!Bukkit.isStopping()) mainThread();
        if (closed) return;
        closed = true;
        for (Managed managed : instances.values()) {
            if (managed.world != null && !BackendScheduler.regionized()) managed.world.save();
            if (!managed.failed && store != null && managed.metadata.provisioning() != InstanceRecord.Provisioning.DELETION_PENDING
                    && managed.metadata.provisioning() != InstanceRecord.Provisioning.DELETED) {
                InstanceRecord checkpoint = record(managed, managed.metadata.provisioning());
                storage.execute(() -> {
                    try { store.save(managed.id(), checkpoint); }
                    catch (IOException exception) { plugin.getLogger().log(Level.SEVERE, "Final checkpoint failed", exception); }
                });
            }
        }
        storage.execute(() -> {
            if (store != null) try { store.close(); }
            catch (IOException exception) { plugin.getLogger().log(Level.SEVERE, "Cannot close instance store", exception); }
            if (structureStore != null) try { structureStore.close(); }
            catch (IOException exception) { plugin.getLogger().log(Level.SEVERE, "Cannot close structure store", exception); }
            if(townyContexts!=null)try{townyContexts.close();}
            catch(IOException exception){plugin.getLogger().log(Level.SEVERE,"Cannot close Towny context store",exception);}
        });
        storage.shutdown();
        try {
            if (!storage.awaitTermination(10, TimeUnit.SECONDS)) plugin.getLogger().severe("Instance writes did not finish within shutdown deadline");
        } catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
    }

    public static final class Managed {
        private volatile InstanceRecord metadata;
        private final SiegeEngine engine;
        private volatile World world;
        private volatile boolean failed;
        private volatile NativeRegionImport.Receipt nativeImport;
        private final java.util.concurrent.atomic.AtomicBoolean observing = new java.util.concurrent.atomic.AtomicBoolean();
        private Protocol.VictoryDecision victoryDecision;
        private Managed(InstanceRecord metadata, SiegeEngine engine) {
            this.metadata = metadata; this.engine = engine; this.victoryDecision = metadata.victoryDecision();
        }
        public Protocol.VictoryDecision victoryDecision() { return victoryDecision; }
        public UUID id() { return metadata.instanceId(); }
        public SiegeEngine engine() { return engine; }
        public World world() { return world; }
        public boolean failed() { return failed; }
        public InstanceRecord metadata() { return metadata; }
    }

    private record Attempt(InstanceRecord record, Throwable error) {}
    private record Loaded(Map<UUID, InstanceRecord> records, Map<UUID, StructureReceipt> receipts,
                          Map<UUID, NativeRegionImport.Receipt> nativeImports) {}
    private record StructureReceipt(UUID siegeId, UUID snapshotId, String sha256,
                                    int minX, int minY, int minZ, int maxX, int maxY, int maxZ, UUID sanitationToken) {
        static StructureReceipt of(StructureProvision request, NativeRegionImport.Receipt nativeImport) {
            return new StructureReceipt(request.siegeId(), request.snapshotId(), request.sha256(),
                    request.minX(), request.minY(), request.minZ(), request.maxX(), request.maxY(), request.maxZ(),
                    nativeImport == null ? null : nativeImport.sanitationToken());
        }
        boolean matches(StructureProvision request) {
            return siegeId.equals(request.siegeId()) && snapshotId.equals(request.snapshotId()) && sha256.equals(request.sha256())
                    && minX == request.minX() && minY == request.minY() && minZ == request.minZ()
                    && maxX == request.maxX() && maxY == request.maxY() && maxZ == request.maxZ();
        }
        boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }
        boolean matchesNative(NativeRegionImport.Receipt receipt) {
            if (receipt == null) return sanitationToken == null;
            Protocol.Bounds bounds = receipt.bounds();
            return receipt.sanitationToken().equals(sanitationToken) && receipt.siegeId().equals(siegeId)
                    && receipt.snapshotId().equals(snapshotId) && receipt.sha256().equals(sha256)
                    && bounds.minX() == minX && bounds.minY() == minY && bounds.minZ() == minZ
                    && (long) bounds.minX() + bounds.sizeX() - 1 == maxX
                    && (long) bounds.minY() + bounds.sizeY() - 1 == maxY
                    && (long) bounds.minZ() + bounds.sizeZ() - 1 == maxZ;
        }
    }
}
