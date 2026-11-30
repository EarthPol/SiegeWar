package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Frozen source -> escrow -> saved destination -> ownership commit -> playable destination. */
public final class PaperCustody implements AutoCloseable {
    public record Settings(Custody.Kind kind, String workerId, Path directory, long pollTicks, Set<String> compatibilityAdapters) {
        public Settings {
            Objects.requireNonNull(kind); Objects.requireNonNull(directory);
            compatibilityAdapters=Set.copyOf(compatibilityAdapters);
            if (pollTicks<1 || kind==Custody.Kind.ESCROW || kind==Custody.Kind.WORKER && (workerId==null || !workerId.matches("[A-Za-z0-9_-]{1,64}")))
                throw new IllegalArgumentException("Invalid custody backend settings");
        }
    }
    public interface Hooks {
        boolean validateEntry(Player player, UUID siegeId);
        Location entryLocation(Player player, UUID siegeId);
        Location returnLocation(Player player, Custody.Reason reason);
        default Location returnLocation(Player player, Custody.Transfer transfer) {return returnLocation(player,transfer.reason());}
        default CompletionStage<Location> entryLocationAsync(Player player,UUID siegeId) {
            if(BackendScheduler.regionized())return CompletableFuture.failedFuture(new IOException("Region-threaded instance arrival requires an ownership-aware location resolver"));
            return CompletableFuture.completedFuture(entryLocation(player,siegeId));
        }
        default CompletionStage<Location> returnLocationAsync(Player player,Custody.Transfer transfer) {
            if(BackendScheduler.regionized())return CompletableFuture.failedFuture(new IOException("Region-threaded return requires an ownership-aware location resolver"));
            return CompletableFuture.completedFuture(returnLocation(player,transfer));
        }
        void activated(Player player, UUID siegeId);
        void deactivated(Player player, UUID siegeId);
        default void beforeExport(Player player, Custody.Reason reason, UUID siegeId) { }
        /** Opt out only when beforeExport changes private player state without world/container/entity writes. */
        default boolean exportMutatesWorld() { return true; }
        default void afterImport(Player player, UUID siegeId) { }
        /** Opt out only when afterImport changes private player state without world/container/entity writes. */
        default boolean importMutatesWorld() { return true; }
        default void death(Player player, UUID deathId, UUID siegeId) { }
        /** The final uncancelled death, after its positive native before-image receipt. */
        default void death(PlayerDeathEvent event, UUID deathId, UUID siegeId) {
            death(event.getEntity(), deathId, siegeId);
        }
        default CompletionStage<Void> checkpoint(Player player) {return CompletableFuture.completedFuture(null);}
    }
    /** Register before start; matching IDs must represent matching implementations/configuration on both backends. */
    public interface StateAdapter {
        String id();
        String capture(Player player) throws IOException;
        /** Explicit opt-in for a detached, disk-loaded player with no network connection or login events. */
        default String captureOffline(Player player) throws IOException {
            throw new IOException("State adapter does not support offline closure: " + id());
        }
        void apply(Player player, String value) throws IOException;
    }
    private final JavaPlugin plugin;
    private final Settings settings;
    private final ControlClient client;
    private final Hooks hooks;
    private final String minecraftVersion;
    private final int dataVersion;
    private final CustodyJournal journal;
    private BootGuard guard;
    private final NamespacedKey receiptKey;
    private final NamespacedKey deathKey;
    private final Map<String,StateAdapter> adapters=new LinkedHashMap<>();
    private final Map<UUID,Custody.View> views=new ConcurrentHashMap<>();
    private final Set<UUID> active=ConcurrentHashMap.newKeySet(), frozen=ConcurrentHashMap.newKeySet(), inFlight=ConcurrentHashMap.newKeySet(), internalMove=ConcurrentHashMap.newKeySet();
    private final Set<UUID> closingSieges=ConcurrentHashMap.newKeySet();
    private final Map<UUID,CompletableFuture<Void>> requests=new ConcurrentHashMap<>();
    private final ExecutorService io=Executors.newSingleThreadExecutor(r -> {Thread t=new Thread(r,"siege-custody-io");t.setDaemon(true);return t;});
    private final OrderedJournalIo journalIo=new OrderedJournalIo();
    private final ScheduledExecutorService checkpointRetries=Executors.newSingleThreadScheduledExecutor(r -> {Thread t=new Thread(r,"siege-custody-checkpoint-retry");t.setDaemon(true);return t;});
    private final Set<CompletableFuture<String>> pendingCheckpoints=ConcurrentHashMap.newKeySet();
    private final CustodyListener listener;
    private ScheduledTask task;
    private PlayerCodec codec;
    private DurabilityAdapter durability;
    private DurabilityAdapter.Recovery recoveryProof;
    private final Map<UUID,Custody.Payload> recoveryImages=new ConcurrentHashMap<>();
    private final Set<UUID> recoveryChecked=ConcurrentHashMap.newKeySet();
    private final Map<UUID,Long> recoveryAttempts=new ConcurrentHashMap<>();
    private final Map<UUID,UUID> preparedDeaths=new ConcurrentHashMap<>();
    private final Set<UUID> replayingDeaths=ConcurrentHashMap.newKeySet();
    private volatile boolean started,closed,polling;
    private volatile boolean failed;
    private long capabilityAt;
    private final long startedAtMillis=System.currentTimeMillis();
    private String lastWarning;

    public PaperCustody(JavaPlugin plugin, Settings settings, ControlClient client, Hooks hooks) throws IOException {
        this.plugin=Objects.requireNonNull(plugin); this.settings=settings; this.client=client; this.hooks=hooks;
        minecraftVersion=Bukkit.getMinecraftVersion();dataVersion=Bukkit.getUnsafe().getDataVersion();
        journal=new CustodyJournal(settings.directory().resolve("players"));
        guard=new BootGuard(settings.directory().resolve("backend"));
        receiptKey=new NamespacedKey(plugin,"custody_import_receipt"); deathKey=new NamespacedKey(plugin,"custody_death_id");
        listener=new CustodyListener(this,plugin);
    }
    public void registerAdapter(StateAdapter adapter) {
        if (started || PlayerCodec.STANDARD.equals(adapter.id()) || !adapter.id().matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                || adapters.putIfAbsent(adapter.id(),adapter)!=null) throw new IllegalArgumentException("Invalid or already registered player adapter");
    }
    public void registerDurabilityAdapter(DurabilityAdapter adapter) {
        Objects.requireNonNull(adapter);
        if(started || durability!=null || adapter.compatibilityId()==null || adapter.compatibilityId().isBlank()
                || adapter.compatibilityId().length()>112 || adapter.compatibilityId().chars().anyMatch(Character::isWhitespace))
            throw new IllegalArgumentException("Invalid or already registered durability adapter");
        if(IdleScopeMigration.COMPATIBILITY.equals(adapter.compatibilityId()))try {
            Path selected=IdleScopeMigration.select(settings.directory(),settings,journal);
            BootGuard replacement=new BootGuard(selected);guard.close();guard=replacement;
        }catch(IOException error){throw new java.io.UncheckedIOException("Native scope migration was not authorized",error);}
        durability=adapter;
    }
    public void start() {
        PaperCheckpoint.main();
        Set<String> actual=new HashSet<>(adapters.keySet()); actual.add(PlayerCodec.STANDARD);
        if (!actual.equals(settings.compatibilityAdapters())) throw new IllegalStateException("Every configured state adapter must be installed, with paper:standard-v1");
        codec=new PlayerCodec(actual,adapters); started=true;
        if(guard.quarantined() && durability!=null)try{
            recoveryProof=guard.recover(durability).orElse(null);
        }catch(IOException | RuntimeException error){warning("Storage recovery proof is unavailable; the backend remains quarantined.");}
        if(!journal.settled() && recoveryProof==null && !guard.quarantined())try{guard.begin();failed=true;}catch(IOException error){throw new java.io.UncheckedIOException(error);}
        if(durability!=null && !guard.quarantined())try{guard.begin();}catch(IOException error){throw new java.io.UncheckedIOException(error);}
        Bukkit.getPluginManager().registerEvents(listener,plugin);
        for (Player player:Bukkit.getOnlinePlayers()) BackendScheduler.player(plugin,player,()->joined(player),()->{});
        task=BackendScheduler.periodicGlobal(plugin,this::poll,1,settings.pollTicks());
        if (quarantined()) {
            warning("Custody backend quarantined after an unclean stop. A verified storage checkpoint and player ownership evidence are required; admission is blocked.");
            var unavailable=capability(false);
            io.execute(() -> {try{client.call(request("CUSTODY_CAPABILITY",null,unavailable));}catch(Exception ignored){}});
        }
        else if(recoveryProof!=null)warning("Previous storage checkpoint verified. Each returning player remains frozen until its saved image and coordinator ownership agree.");
        else if(durability==null)warning("Real-item transfers are unavailable until a storage DurabilityAdapter supplies positive write receipts.");
    }
    public boolean quarantined() {return guard.quarantined() || failed;}
    public void failClosed(String reason) {PaperCheckpoint.main();quarantine(Objects.requireNonNull(reason));}
    /** Called only after an epoch-fenced cleanup permit and an empty, unloaded world. */
    public String retireWorld(UUID siegeId, Path directory) throws IOException {
        PaperCheckpoint.main();
        if (!started || closed || quarantined() || durability == null || settings.kind() != Custody.Kind.WORKER)
            throw new IOException("Custody storage is unavailable for instance retirement");
        for (Custody.View view : views.values()) {
            if (ClosureEscrow.secured(view)) {
                if (ours(view.transfer().source())) releaseOffline(view);
                continue;
            }
            if (ours(view.owner()) && siegeId.equals(view.owner().siegeId())
                    || view.transfer() != null && siegeId.equals(view.transfer().siegeId())
                    && view.transfer().phase() != Custody.Phase.COMPLETE)
                throw new IOException("Local custody has not confirmed all instance returns");
        }
        try {
            durability.checkHealth();
            String receipt = durability.retireWorld(siegeId, directory);
            if (receipt == null || receipt.isBlank() || receipt.length() > 256)
                throw new IOException("Instance retirement receipt is missing");
            return receipt;
        } catch (IOException | RuntimeException error) {
            quarantine("Instance storage retirement failed; backend custody quarantined.");
            throw error;
        }
    }
    public CompletionStage<String> retireWorldAsync(UUID siegeId,Path directory) {
        if(!BackendScheduler.regionized())try{return CompletableFuture.completedFuture(retireWorld(siegeId,directory));}
        catch(IOException|RuntimeException error){return CompletableFuture.failedFuture(error);}
        try {
            PaperCheckpoint.main();
            if(!started || closed || quarantined() || durability==null || settings.kind()!=Custody.Kind.WORKER)
                throw new IOException("Custody storage is unavailable for instance retirement");
            for(var view:views.values()) {
                if(ClosureEscrow.secured(view)){if(ours(view.transfer().source()))releaseOffline(view);continue;}
                if(ours(view.owner()) && siegeId.equals(view.owner().siegeId()) || view.transfer()!=null
                        && siegeId.equals(view.transfer().siegeId()) && view.transfer().phase()!=Custody.Phase.COMPLETE)
                    throw new IOException("Local custody has not confirmed all instance returns");
            }
            return retryCheckpoint(()->globalTask(()->durability.retireWorldAsync(siegeId,directory)).thenCompose(stage->stage),()->!closed,"instance retirement "+siegeId).thenApply(receipt->{
                if(receipt==null || receipt.isBlank() || receipt.length()>256)throw new CompletionException(new IOException("Instance retirement receipt is missing"));return receipt;
            }).whenComplete((receipt,error)->{if(error!=null && !closed && !CheckpointRetry.busy(error))quarantine("Instance storage retirement failed; backend custody quarantined.");});
        }catch(IOException|RuntimeException error){return CompletableFuture.failedFuture(error);}
    }
    public boolean active(Player player) {return !quarantined() && active.contains(player.getUniqueId()) && !frozen.contains(player.getUniqueId());}
    public boolean frozen(Player player) {return quarantined() || !active(player);}
    /** Reapply terminal closure after restart; online owners return and offline owners enter durable escrow. */
    public void closeSiege(UUID siegeId) {
        PaperCheckpoint.main();
        if(settings.kind()!=Custody.Kind.WORKER)throw new IllegalStateException("Only a siege worker closes instances");
        closingSieges.add(Objects.requireNonNull(siegeId));
        for(Player player:Bukkit.getOnlinePlayers()) {
            Custody.View view=views.get(player.getUniqueId());
            if(view!=null && ClosingReturns.belongs(view,settings.workerId(),siegeId)) {
                freeze(player);BackendScheduler.player(plugin,player,()->{player.closeInventory();if(!inFlight.contains(player.getUniqueId()))process(view);},()->{});
            }
        }
        for (Custody.View view : List.copyOf(views.values()))
            if (Bukkit.getPlayer(view.playerId()) == null && !inFlight.contains(view.playerId())) processOffline(view);
    }
    public boolean closingSiege(UUID siegeId) {return closingSieges.contains(siegeId);}
    /** An already escrowed, coordinator-authorized entry may finish frozen while its instance closes. */
    public boolean receiving(Player player,UUID siegeId) {
        return settings.kind()==Custody.Kind.WORKER && ClosingReturns.receiving(views.get(player.getUniqueId()),settings.workerId(),siegeId);
    }
    /** Internal destination teleport only; consumers should still enforce snapshot boundaries. */
    public boolean moving(Player player) {return internalMove.contains(player.getUniqueId());}
    public Optional<UUID> siege(Player player) {
        Custody.View view=views.get(player.getUniqueId());
        if(view==null)return Optional.empty();
        var transfer=view.transfer();
        Custody.Backend backend=transfer!=null && ours(transfer.destination()) ? transfer.destination() : view.owner();
        return ours(backend) ? Optional.ofNullable(backend.siegeId()) : Optional.empty();
    }
    public Optional<UUID> deathId(Player player) {
        String value=player.getPersistentDataContainer().get(deathKey,PersistentDataType.STRING);
        try{return value==null?Optional.empty():Optional.of(UUID.fromString(value));}catch(IllegalArgumentException e){return Optional.empty();}
    }
    public CompletionStage<Void> enter(Player player,UUID siegeId,long assignmentEpoch,UUID grantId) {
        PaperCheckpoint.playerThread(player);
        if(settings.kind()!=Custody.Kind.TOWNY || !active(player) || !hooks.validateEntry(player,siegeId))
            return CompletableFuture.failedFuture(new IllegalStateException("Player is not eligible for siege entry"));
        return begin(player,siegeId,Custody.Reason.ENTRY,assignmentEpoch,grantId,null);
    }
    public CompletionStage<Void> leave(Player player) {
        PaperCheckpoint.playerThread(player);
        if(settings.kind()!=Custody.Kind.WORKER || !active(player))
            return CompletableFuture.failedFuture(new IllegalStateException("Player is not active in a siege instance"));
        Custody.View view=views.get(player.getUniqueId());
        return begin(player,view.owner().siegeId(),Custody.Reason.RETURN,view.owner().assignmentEpoch(),null,null);
    }
    private CompletionStage<Void> begin(Player player,UUID siege,Custody.Reason reason,long assignmentEpoch,UUID grantId,UUID deathId) {
        UUID playerId=player.getUniqueId();
        if(closed || quarantined() || durability==null || inFlight.contains(playerId))return CompletableFuture.failedFuture(new IllegalStateException("Custody is unavailable without a verified storage adapter"));
        Custody.View view=views.get(playerId);
        if(view==null || !ours(view.owner()))return CompletableFuture.failedFuture(new IllegalStateException("Current player ownership is unverified"));
        freeze(player);
        CompletableFuture<Void> completion=new CompletableFuture<>();requests.put(playerId,completion);
        UUID transferId=deathId==null?UUID.randomUUID():deathId;
        call(playerId,"CUSTODY_BEGIN",siege,new Custody.Begin(transferId,playerId,siege,reason,view.ownershipEpoch(),assignmentEpoch,grantId,true,deathId),this::process);
        return completion;
    }
    private boolean ours(Custody.Backend backend) {
        return backend!=null && backend.kind()==settings.kind() && (settings.kind()==Custody.Kind.TOWNY || Objects.equals(settings.workerId(),backend.workerId()));
    }
    void joined(Player player) {
        freeze(player);
        if(quarantined()) {player.kick(SiegeMessages.prefix(net.kyori.adventure.text.Component.text("This backend is awaiting custody recovery.",net.kyori.adventure.text.format.NamedTextColor.RED)));return;}
        if(recoveryProof!=null && !recoveryChecked.contains(player.getUniqueId()))try{
            recoveryImages.put(player.getUniqueId(),codec.capture(player));
        }catch(IOException | RuntimeException error){quarantine("Recovered player state could not be inspected; custody backend quarantined.");return;}
        query(player.getUniqueId());
    }
    void quit(Player player) {active.remove(player.getUniqueId());frozen.add(player.getUniqueId());}
    private void freeze(Player player) {active.remove(player.getUniqueId());frozen.add(player.getUniqueId());}
    private void query(UUID player) {if(!inFlight.contains(player))call(player,"CUSTODY_GET",null,new Custody.Player(player),this::process);}
    private void poll() {
        if(closed || quarantined())return;
        try{if(durability!=null)durability.checkHealth();}
        catch(IOException | RuntimeException error){quarantine("Storage provider observed an asynchronous write failure; custody backend quarantined.");return;}
        if(polling)return;
        polling=true;
        io.execute(() -> {
            try {
                if(System.currentTimeMillis()>=capabilityAt) {
                    var capability=capability(!quarantined() && durability!=null);
                    Protocol.Response advertised=client.call(request("CUSTODY_CAPABILITY",null,capability));
                    if(!advertised.accepted())throw new IOException("Custody capability was rejected");
                    capabilityAt=System.currentTimeMillis()+30_000;
                }
                Protocol.Response response=client.call(request("CUSTODY_POLL",null,Map.of()));
                if(!response.accepted())throw new IOException(response.code()+": "+response.message());
                Custody.Views result=Protocol.read(response,Custody.Views.class);
                main(() -> {polling=false;Set<UUID> observed=new HashSet<>();for(Custody.View view:result.players()){observed.add(view.playerId());if(!inFlight.contains(view.playerId()))process(view);}
                    for(var plan:result.recoveryPlans())observeRecovery(plan);
                    for(Player player:Bukkit.getOnlinePlayers())if(!observed.contains(player.getUniqueId()) && (!views.containsKey(player.getUniqueId()) || frozen(player)) && !inFlight.contains(player.getUniqueId()))query(player.getUniqueId());});
            }catch(Exception error){main(() -> {polling=false;warning("Custody coordinator unavailable; pending players remain frozen.");});}
        });
    }
    private void process(Custody.View view) {
        Player ownerPlayer=Bukkit.getPlayer(view.playerId());
        if(ownerPlayer!=null && !BackendScheduler.owns(ownerPlayer)) {BackendScheduler.player(plugin,ownerPlayer,()->process(view),()->main(()->process(view)));return;}
        if(ownerPlayer==null && !BackendScheduler.globalThread()){main(()->process(view));return;}
        if(closed || quarantined() || inFlight.contains(view.playerId()))return;
        Custody.View previous=views.get(view.playerId());
        if(previous!=null) {
            if(view.ownershipEpoch()<previous.ownershipEpoch())return;
            if(view.ownershipEpoch()==previous.ownershipEpoch() && previous.transfer()!=null && view.transfer()!=null) {
                if(previous.transfer().transferId().equals(view.transfer().transferId())
                        && previous.transfer().phase()!=Custody.Phase.RECONCILIATION_REQUIRED
                        && view.transfer().phase().ordinal()<previous.transfer().phase().ordinal())return;
                if(!previous.transfer().transferId().equals(view.transfer().transferId())
                        && view.transfer().createdAtMillis()<previous.transfer().createdAtMillis())return;
            }
        }
        views.put(view.playerId(),view);
        // A completed source handoff can be observed after Velocity has already disconnected the player.
        // Finish the entry command on its positive escrow acknowledgment, without waiting for a source-side rejoin.
        var observedTransfer=view.transfer();
        if(observedTransfer!=null && observedTransfer.reason()==Custody.Reason.ENTRY && ours(observedTransfer.source())
                && observedTransfer.phase()!=Custody.Phase.RECONCILIATION_REQUIRED
                && observedTransfer.phase().ordinal()>=Custody.Phase.ESCROWED.ordinal()) {
            var completion=requests.remove(view.playerId());if(completion!=null)completion.complete(null);
        }
        Player player=Bukkit.getPlayer(view.playerId());
        if(player==null){processOffline(view);return;}
        Custody.Transfer transfer=view.transfer();
        if(transfer!=null && transfer.phase()==Custody.Phase.RECONCILIATION_REQUIRED){freeze(player);return;}
        try {
            var local=journal.get(view.playerId()).orElse(null);
            if (transfer != null && transfer.discard() != null && ours(view.owner())
                    && (local == null || local.stage() != CustodyJournal.Stage.DISCARD_READY)) {
                freeze(player);
                var baseline = local;
                if (BackendScheduler.regionized()) {
                    awaitPlayer(player, view, () -> journalIo.submit(() -> publishDiscard(view, baseline)),
                            saved -> process(view));
                    return;
                }
                local = publishDiscard(view, baseline);
            }
            if(recoveryProof!=null && !recoveryChecked.contains(view.playerId())) {
                if(local==null) {
                    if(settings.kind()==Custody.Kind.WORKER && transfer!=null && ours(transfer.destination())) {
                        // A new Towny-owned admission created after this boot is not an interrupted old import.
                        // Its first empty destination still goes through the ordinary write-ahead/staging protocol.
                        if(!UnstagedRecovery.freshArrival(view,transfer.destination(),recoveryImages.get(view.playerId()),startedAtMillis,
                                !player.getPersistentDataContainer().has(receiptKey),!player.getPersistentDataContainer().has(deathKey)))
                            throw new IOException("First arrival does not identify a fresh Towny-owned escrow and empty destination");
                        if(!journal.hasNoPlayerHistory(view.playerId()))throw new IOException("First arrival has existing custody history");
                    } else if(settings.kind()!=Custody.Kind.TOWNY || transfer!=null || !ours(view.owner()))
                        throw new IOException("Recovered ownership has no local inventory journal");
                } else {
                    if(settings.kind()==Custody.Kind.WORKER && local.stage()==CustodyJournal.Stage.RELEASED
                            && transfer!=null && transfer.reason()==Custody.Reason.ENTRY
                            && !local.transferId().equals(transfer.transferId()) && ours(transfer.destination())) {
                        verifyColdPlayer(player,local,view);
                        String stamp=player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING);
                        UUID imported=UnstagedRecovery.importedTransfer(stamp),savedDeath=deathId(player).orElse(null);
                        var released=local;var baseline=recoveryImages.get(view.playerId());
                        boolean covered=recoveryProof.boundary()==DurabilityAdapter.Boundary.CLEAN_SHUTDOWN
                                && durability.recoveryCovers(view.playerId());
                        awaitPlayer(player,view,()->journalIo.submit(()-> {
                            var history=imported==null?null:journal.history(imported).orElseThrow(()->new IOException("Previous completed import history is missing"));
                            UnstagedRecovery.freshReturning(released,history,view,transfer.destination(),baseline,
                                    startedAtMillis,stamp,savedDeath,covered);
                            return true;
                        }),ignored->{recoveryChecked.add(view.playerId());recoveryImages.remove(view.playerId());process(view);});
                        return;
                    }
                    if(local.stage()==CustodyJournal.Stage.DEATH_SAVED
                            && !Objects.equals(deathId(player).orElse(null),local.deathId()))
                        throw new IOException("Recovered post-respawn image has no matching saved death identity");
                    Custody.Backend backend=settings.kind()==Custody.Kind.TOWNY?Custody.Backend.towny():
                            transfer!=null && ours(transfer.source())?transfer.source():
                            transfer!=null && ours(transfer.destination())?transfer.destination():view.owner();
                    verifyColdPlayer(player,local,view);
                    var verified=CheckpointRecovery.verify(local,view,backend,recoveryImages.get(view.playerId()),recoveryProof,
                            !player.getPersistentDataContainer().has(receiptKey),!player.getPersistentDataContainer().has(deathKey));
                    if(!local.durability().containsKey(verified.boundary())) {
                        if(BackendScheduler.regionized()) {
                            var recovered=local;
                            awaitPlayer(player,view,()->journalIo.submit(()->journal.acknowledge(view.playerId(),recovered.transferId(),verified.boundary(),verified.receipt())),saved->process(view));
                            return;
                        }
                        local=journal.acknowledge(view.playerId(),local.transferId(),verified.boundary(),verified.receipt());
                    }
                }
                recoveryChecked.add(view.playerId());recoveryImages.remove(view.playerId());
            }
            if(local!=null && (local.stage()==CustodyJournal.Stage.DEATH_INTENT || local.stage()==CustodyJournal.Stage.DEATH_SAVED)
                    && (transfer==null || !transfer.transferId().equals(local.transferId()))) {
                freeze(player);
                if(settings.kind()!=Custody.Kind.WORKER || !ours(view.owner()) || view.owner().kind()!=Custody.Kind.WORKER
                        || local.deathId()==null || !deathId(player).filter(local.deathId()::equals).isPresent()
                        || transfer!=null && transfer.phase()!=Custody.Phase.COMPLETE)
                    throw new IOException("Pending death does not match current player ownership");
                // Same-boot reconnect: vanilla has already created the drops. Resume the current player state only.
                if(player.isDead())player.spigot().respawn();else respawned(player);
                return;
            }
            if(transfer==null) {
                if(ours(view.owner()) && settings.kind()==Custody.Kind.TOWNY) activate(player,view);
                else freeze(player);
                return;
            }
            if(transfer.phase()==Custody.Phase.RECONCILIATION_REQUIRED){freeze(player);return;}
            if(transfer.phase()==Custody.Phase.COMPLETE) {
                if(ours(view.owner())) activate(player,view); else freeze(player);
                return;
            }
            freeze(player);
            if(ours(transfer.source())) {
                if(transfer.phase()==Custody.Phase.REQUESTED)export(player,view);
                else if(transfer.phase()==Custody.Phase.SOURCE_FROZEN) {
                    var entry=requiredEntry(player,transfer);
                    advance(view,Custody.Phase.ESCROWED,entry.receipt(),null);
                } else {
                    var entry=journal.get(view.playerId());
                    if(entry.isPresent() && entry.get().transferId().equals(transfer.transferId()) && entry.get().stage()==CustodyJournal.Stage.EXPORTED) {
                        if(BackendScheduler.regionized()) {
                            awaitPlayer(player,view,()->journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.RELEASED,entry.get().before(),entry.get().payload(),transfer.deathId())),saved->process(view));
                            return;
                        }
                        journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.RELEASED,entry.get().before(),entry.get().payload(),transfer.deathId());
                    }
                    CompletableFuture<Void> completion=requests.remove(view.playerId());if(completion!=null)completion.complete(null);
                }
            }
            if(ours(transfer.destination())) {
                if(transfer.phase()==Custody.Phase.ESCROWED && transfer.payload()==null){query(view.playerId());return;}
                switch(transfer.phase()) {
                    case ESCROWED -> stage(player,view);
                    case DESTINATION_STAGED -> {
                        var entry=requiredEntry(player,transfer);
                        if(entry.stage()!=CustodyJournal.Stage.STAGED || !entry.receipt().equals(transfer.receipts().get(Custody.Phase.DESTINATION_STAGED)))
                            throw new IOException("Destination save receipt does not match coordinator staging");
                        advance(view,Custody.Phase.OWNERSHIP_COMMITTED,entry.receipt(),null);
                    }
                    case OWNERSHIP_COMMITTED -> {
                        var entry=requiredEntry(player,transfer);
                        if(entry.stage()!=CustodyJournal.Stage.STAGED && entry.stage()!=CustodyJournal.Stage.ACTIVATED)throw new IOException("Destination activation has no saved inventory image");
                        if(BackendScheduler.regionized()) {
                            var activation=entry;awaitPlayer(player,view,()->journalIo.submit(()->activation.stage()==CustodyJournal.Stage.ACTIVATED?activation:
                                            journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.ACTIVATED,activation.before(),activation.payload(),transfer.deathId()))
                                    .thenCompose(saved->durableAsync(player,saved,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED,
                                            saved.before(),saved.after()==null?saved.payload():saved.after())),saved->advance(view,Custody.Phase.ACTIVATED,saved.receipt(),null));
                        } else {
                            if(entry.stage()!=CustodyJournal.Stage.ACTIVATED)entry=journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.ACTIVATED,entry.before(),entry.payload(),transfer.deathId());
                            entry=durable(player,entry,DurabilityAdapter.Boundary.DESTINATION_ACTIVATED,entry.before(),entry.after()==null?entry.payload():entry.after());
                            advance(view,Custody.Phase.ACTIVATED,entry.receipt(),null);}
                    }
                    case ACTIVATED -> {
                        var entry=requiredEntry(player,transfer);
                        if(entry.stage()!=CustodyJournal.Stage.ACTIVATED)throw new IOException("Activation receipt is missing");
                        advance(view,Custody.Phase.COMPLETE,entry.receipt(),null);
                    }
                    default -> { }
                }
            }
        }catch(Exception error){
            if(recoveryProof!=null && !recoveryChecked.contains(view.playerId())) {
                freeze(player);quarantine("Recovered inventory or ownership differs from the checkpoint; custody backend quarantined.");
            } else reconcile(player,view,"Local custody save or inventory validation failed: "+safeFailure(error));
        }
    }
    private void processOffline(Custody.View view) {
        if (settings.kind()!=Custody.Kind.WORKER || durability==null || closed || quarantined()
                || inFlight.contains(view.playerId()) || Bukkit.getPlayer(view.playerId())!=null) return;
        var transfer=view.transfer();
        try {
            if (ClosureEscrow.secured(view)) {
                releaseOffline(view); return;
            }
            if (ours(view.owner()) && closingSieges.contains(view.owner().siegeId())
                    && (transfer==null || transfer.phase()==Custody.Phase.COMPLETE)) {
                var local=journal.get(view.playerId()).orElseThrow(() -> new IOException("Offline owner has no custody journal"));
                if (local.stage()==CustodyJournal.Stage.DEATH_INTENT || local.stage()==CustodyJournal.Stage.DEATH_SAVED)
                    return; // Preserve the existing unique death; never turn possible drops into carried loot.
                // Unsupported adapters or unreadable final data leave the ordinary return path available.
                // Probe before creating a new transfer; this lease never writes or changes ownership.
                try (var lease=durability.openOffline(view.playerId())) {
                    if (lease.player().isDead() || deathId(lease.player()).isPresent()) return;
                    var saved=codec.captureOffline(lease.player());
                    if (recoveryProof!=null && !recoveryChecked.contains(view.playerId())) {
                        verifyColdPlayer(lease.player(),local,view);
                        var verified=CheckpointRecovery.verify(local,view,view.owner(),saved,recoveryProof);
                        if(!local.durability().containsKey(verified.boundary()))
                            journal.acknowledge(view.playerId(),local.transferId(),verified.boundary(),verified.receipt());
                        recoveryChecked.add(view.playerId());
                    }
                }catch(IOException | RuntimeException error) {
                    if (recoveryProof!=null && !recoveryChecked.contains(view.playerId())) throw error;
                    String message="Offline closure preparation is unavailable for "+view.playerId()+": "+error.getMessage();
                    if (!Objects.equals(lastWarning,message)) {
                        lastWarning=message;plugin.getLogger().log(java.util.logging.Level.WARNING,message,error);
                    }
                    return;
                }
                UUID id=UUID.nameUUIDFromBytes(("closure:"+settings.workerId()+":"+view.owner().siegeId()+":"
                        +view.playerId()+":"+view.ownershipEpoch()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                call(view.playerId(),"CUSTODY_BEGIN",view.owner().siegeId(),new Custody.Begin(id,view.playerId(),view.owner().siegeId(),
                        Custody.Reason.CLOSURE_RETURN,view.ownershipEpoch(),view.owner().assignmentEpoch(),null,true,null),this::process);
                return;
            }
            if (transfer==null || transfer.reason()!=Custody.Reason.CLOSURE_RETURN || !ours(transfer.source())
                    || !closingSieges.contains(transfer.siegeId())) return;
            if (transfer.phase()==Custody.Phase.REQUESTED) exportOffline(view);
            else if (transfer.phase()==Custody.Phase.SOURCE_FROZEN) {
                var entry=journal.get(view.playerId()).orElseThrow(() -> new IOException("Offline drain journal missing"));
                if(!entry.transferId().equals(transfer.transferId()) || entry.stage()!=CustodyJournal.Stage.EXPORTED
                        || !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED))
                    throw new IOException("Offline source has no positive drain receipt");
                advance(view,Custody.Phase.ESCROWED,entry.receipt(),null);
            }
        } catch(Exception error) {
            if(recoveryProof!=null && !recoveryChecked.contains(view.playerId()))
                quarantine("Offline recovered custody differs from its recorded storage proof.");
            else reconcileOffline(view,"Offline closure held: "+error.getClass().getSimpleName());
        }
    }

    private void exportOffline(Custody.View view) throws IOException {
        if(BackendScheduler.regionized()){exportOfflineRegion(view);return;}
        var transfer=view.transfer();
        var entry=journal.get(view.playerId()).filter(value -> value.transferId().equals(transfer.transferId())).orElse(null);
        if(entry==null || entry.stage()==CustodyJournal.Stage.EXPORT_READY) {
            try(var lease=durability.openOffline(view.playerId())) {
                Player player=lease.player();
                if(player.isDead() || deathId(player).isPresent())throw new IOException("Offline death requires its existing respawn handoff");
                if(!player.getWorld().getName().equals("siege_"+transfer.siegeId()))
                    throw new IOException("Offline player does not belong to the sealed battlefield");
                hooks.beforeExport(player,Custody.Reason.CLOSURE_RETURN,transfer.siegeId());
                lease.refresh();
                var image=codec.captureOffline(player);
                entry=journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORT_INTENT,image,image,null);
                entry=durable(player,entry,DurabilityAdapter.Boundary.SOURCE_BEFORE,image,image);
                PlayerCodec.clearOffline(player);lease.refresh();
                entry=journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORTED,image,image,null);
                entry=durable(player,entry,DurabilityAdapter.Boundary.SOURCE_DRAINED,image,codec.captureOffline(player));
                hooks.deactivated(player,transfer.siegeId());
            }
        }
        if(entry.stage()!=CustodyJournal.Stage.EXPORTED || !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED))
            throw new IOException("Interrupted offline mutation requires evidence-based recovery");
        advance(view,Custody.Phase.SOURCE_FROZEN,entry.receipt(),entry.payload());
    }

    private void releaseOffline(Custody.View view) throws IOException {
        var entry=journal.get(view.playerId()).orElseThrow(() -> new IOException("Escrow source release journal is missing"));
        if(!entry.transferId().equals(view.transfer().transferId())
                || !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || entry.stage()!=CustodyJournal.Stage.EXPORTED && entry.stage()!=CustodyJournal.Stage.RELEASED)
            throw new IOException("Escrow source has no matching acknowledged drain and release");
        if(entry.stage()==CustodyJournal.Stage.RELEASED)return;
        try {
            journal.record(view.playerId(),entry.transferId(),CustodyJournal.Stage.RELEASED,entry.before(),entry.payload(),entry.deathId());
        }catch(IOException error){quarantine("Escrow source release could not be journaled; backend custody quarantined.");throw error;}
    }

    private void reconcileOffline(Custody.View view,String reason) {
        warning(reason);
        var transfer=view.transfer();
        if(transfer==null)return;
        call(view.playerId(),"CUSTODY_RECONCILE",transfer.siegeId(),new Custody.Evidence(view.playerId(),transfer.transferId(),reason),
                value -> views.put(value.playerId(),value));
    }

    @FunctionalInterface private interface CheckedSupplier<T>{T get()throws Exception;}
    @FunctionalInterface private interface CheckedConsumer<T>{void accept(T value)throws Exception;}
    private <T> CompletableFuture<T> ownerTask(Player player,CheckedSupplier<T> operation) {
        var result=new CompletableFuture<T>();
        try{if(BackendScheduler.player(plugin,player,()->{try{result.complete(operation.get());}catch(Throwable error){result.completeExceptionally(error);}},
                ()->result.completeExceptionally(new IOException("Player disconnected during the frozen custody operation")))==null)
            result.completeExceptionally(new IOException("Player scheduler retired before custody continuation"));}
        catch(Throwable error){result.completeExceptionally(error);}return result;
    }
    private <T> CompletableFuture<T> globalTask(CheckedSupplier<T> operation) {
        var result=new CompletableFuture<T>();try{BackendScheduler.global(plugin,()->{try{result.complete(operation.get());}catch(Throwable error){result.completeExceptionally(error);}});}
        catch(Throwable error){result.completeExceptionally(error);}return result;
    }
    private <T> void awaitPlayer(Player player,Custody.View view,Supplier<CompletionStage<T>> operation,CheckedConsumer<T> completed) {
        UUID id=player.getUniqueId();if(!inFlight.add(id))return;
        CompletionStage<T> pending;try{pending=operation.get();}catch(Throwable error){pending=CompletableFuture.failedFuture(error);}
        pending.whenComplete((value,error)->ownerTask(player,()-> {
            inFlight.remove(id);if(closed)return null;
            if(error!=null && CheckpointRetry.busy(error)) {
                freeze(player);warning("Storage checkpoint is still held for "+id+"; its durable intent is retained.");
                CompletableFuture<Void> completion=requests.remove(id);if(completion!=null)completion.completeExceptionally(error);
                return null;
            }
            try{if(error!=null)throw new IOException("Frozen custody boundary was not completed",error);completed.accept(value);}
            catch(Exception failure){internalMove.remove(id);Throwable cause=failure;while(cause.getCause()!=null && cause.getCause()!=cause)cause=cause.getCause();reconcile(player,view,"Region custody held: "+safeFailure(cause));}
            return null;
        }).exceptionally(retired->{inFlight.remove(id);internalMove.remove(id);return null;}));
    }
    private CompletionStage<CustodyJournal.Entry> durableAsync(Player player,CustodyJournal.Entry entry,DurabilityAdapter.Boundary boundary,
                                                               Custody.Payload before,Custody.Payload after) {
        return durableAsync(player,entry,boundary,before,after,false);
    }
    private CompletionStage<CustodyJournal.Entry> durableAsync(Player player,CustodyJournal.Entry entry,DurabilityAdapter.Boundary boundary,
                                                               Custody.Payload before,Custody.Payload after,boolean detachedLease) {
        if(entry.durability().containsKey(boundary))return CompletableFuture.completedFuture(entry);
        try {
            if(durability==null)throw new IOException("Positive storage adapter is missing");
            return journalIo.submit(()->journal.afterImage(entry.playerId(),entry.transferId(),after))
                    .thenCompose(saved->retryCheckpoint(()->durability.checkpointAsync(new DurabilityAdapter.Checkpoint(boundary,player,entry.transferId(),before,after,
                                    CustodyWorldObservation.playerOnlyMutation(boundary,!hooks.importMutatesWorld(),!hooks.exportMutatesWorld()))),
                            ()->!closed && (detachedLease || player.isOnline()),"boundary="+boundary+" player="+player.getUniqueId()+" transfer="+entry.transferId()))
                    .thenCompose(receipt->journalIo.submit(()->journal.acknowledge(entry.playerId(),entry.transferId(),boundary,receipt)))
                    .whenComplete((saved,error)->{if(error!=null && !closed && !CheckpointRetry.busy(error))quarantine("Region storage checkpoint failed; backend custody quarantined.");});
        }catch(IOException|RuntimeException error){quarantine("Region storage checkpoint preparation failed; backend custody quarantined.");return CompletableFuture.failedFuture(error);}
    }
    private CompletableFuture<String> retryCheckpoint(Supplier<CompletionStage<String>> operation,
                                                       java.util.function.BooleanSupplier available,String identity) {
        var pending=CheckpointRetry.run(operation,available,
                (retry,delay)->checkpointRetries.schedule(retry,delay,TimeUnit.MILLISECONDS),
                ()->warning("Storage checkpoint waiting for affected gameplay to settle: "+identity+". Other players remain active."));
        pendingCheckpoints.add(pending);
        pending.whenComplete((ignored,error)->pendingCheckpoints.remove(pending));
        return pending;
    }
    private void exportRegion(Player player,Custody.View view)throws IOException {
        var transfer=view.transfer();var entry=journal.get(view.playerId()).filter(value->value.transferId().equals(transfer.transferId())).orElse(null);
        if(entry!=null && entry.stage()==CustodyJournal.Stage.EXPORTED) {
            var saved=entry;checkpoint(player,()->advance(view,Custody.Phase.SOURCE_FROZEN,saved.receipt(),saved.payload()));return;
        }
        if(entry!=null && entry.stage()!=CustodyJournal.Stage.DEATH_SAVED && entry.stage()!=CustodyJournal.Stage.EXPORT_READY)
            throw new IOException("Ambiguous region source export requires recovery");
        if(player.isDead() || player.isInsideVehicle())throw new IOException("Transfer requires a living unmounted player");
        player.closeInventory();hooks.beforeExport(player,transfer.reason(),transfer.siegeId());
        ForcedSourceMode.restoreIfNeeded(player,settings,entry,view,codec,plugin.getLogger());
        var image=codec.capture(player);var before=entry==null?image:entry.before();
        awaitPlayer(player,view,()->journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORT_INTENT,before,image,transfer.deathId(),image))
                .thenCompose(intent->durableAsync(player,intent,DurabilityAdapter.Boundary.SOURCE_BEFORE,before,image))
                .thenCompose(ignored->ownerTask(player,()->{PlayerCodec.clear(player);return codec.capture(player);}))
                .thenCompose(after->journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORTED,before,image,transfer.deathId(),after)))
                .thenCompose(drained->durableAsync(player,drained,DurabilityAdapter.Boundary.SOURCE_DRAINED,image,drained.after())),saved->{
            hooks.deactivated(player,transfer.source().siegeId());checkpoint(player,()->advance(view,Custody.Phase.SOURCE_FROZEN,saved.receipt(),saved.payload()));
        });
    }
    private static String safeFailure(Throwable error) {
        while((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause()!=null)error=error.getCause();
        String text=error.getClass().getSimpleName()+": "+Objects.toString(error.getMessage(),"No detail");
        text=text.replaceAll("[\\p{Cntrl}]"," ");return text.substring(0,Math.min(320,text.length()));
    }
    private void stageRegion(Player player,Custody.View view)throws IOException {
        var transfer=view.transfer();var existing=journal.get(view.playerId()).filter(value->value.transferId().equals(transfer.transferId())).orElse(null);
        if(existing!=null && existing.stage()==CustodyJournal.Stage.IMPORT_READY) {
            UnstagedRecovery.baseline(existing,transfer,codec.capture(player));
            if(!existing.durability().containsKey(DurabilityAdapter.Boundary.RECOVERY_OBSERVED)
                    || player.getPersistentDataContainer().has(receiptKey)
                    || player.getPersistentDataContainer().has(deathKey))
                throw new IOException("Never-imported destination lacks its positive unstaged storage observation");
        } else if(existing!=null) {
            if(existing.stage()!=CustodyJournal.Stage.STAGED || !Objects.equals(existing.fingerprint(),Protocol.fingerprint(transfer.payload()))
                    || !Objects.equals(player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING),transfer.transferId()+":"+existing.fingerprint()))
                throw new IOException("Region import is ambiguous; refusing payload replay");
            advance(view,Custody.Phase.DESTINATION_STAGED,existing.receipt(),null);return;
        }
        UUID siege=transfer.destination().siegeId();
        if(siege!=null && !hooks.validateEntry(player,siege))throw new IOException("Destination admission policy rejected the player");
        codec.validate(transfer.payload());
        player.closeInventory();
        var before=codec.capture(player);
        awaitPlayer(player,view,()->journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.IMPORT_INTENT,before,transfer.payload(),transfer.deathId()))
                .thenCompose(intent->ownerTask(player,()-> {
                    internalMove.add(player.getUniqueId());
                    try{codec.apply(player,transfer.payload());hooks.afterImport(player,siege);}finally{internalMove.remove(player.getUniqueId());}
                    return siege==null?hooks.returnLocationAsync(player,transfer):hooks.entryLocationAsync(player,siege);
                }).thenCompose(value->value))
                .thenCompose(location->ownerTask(player,()-> {
                    if(location==null || location.getWorld()==null)throw new IOException("No safe region destination location");
                    internalMove.add(player.getUniqueId());return player.teleportAsync(location);
                }).thenCompose(value->value))
                .thenCompose(moved->ownerTask(player,()-> {
                    internalMove.remove(player.getUniqueId());if(!moved)throw new IOException("Destination asynchronous teleport was rejected");
                    player.getPersistentDataContainer().set(receiptKey,PersistentDataType.STRING,transfer.transferId()+":"+Protocol.fingerprint(transfer.payload()));
                    player.getPersistentDataContainer().remove(deathKey);
                    return codec.capture(player);
                })).thenCompose(after->journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.STAGED,before,transfer.payload(),transfer.deathId(),after)))
                .thenCompose(staged->durableAsync(player,staged,DurabilityAdapter.Boundary.DESTINATION_STAGED,before,staged.after())),
                staged->advance(view,Custody.Phase.DESTINATION_STAGED,staged.receipt(),null));
    }
    private void exportOfflineRegion(Custody.View view)throws IOException {
        if(!inFlight.add(view.playerId()))return;
        var transfer=view.transfer();DurabilityAdapter.OfflinePlayer lease=null;
        try {
            var existing=journal.get(view.playerId()).filter(value->value.transferId().equals(transfer.transferId())).orElse(null);
            if(existing!=null && existing.stage()==CustodyJournal.Stage.EXPORTED) {inFlight.remove(view.playerId());advance(view,Custody.Phase.SOURCE_FROZEN,existing.receipt(),existing.payload());return;}
            if(existing!=null && existing.stage()!=CustodyJournal.Stage.EXPORT_READY)throw new IOException("Interrupted offline mutation requires exact recovery");
            lease=durability.openOffline(view.playerId());var held=lease;Player player=lease.player();
            if(player.isDead() || deathId(player).isPresent() || !player.getWorld().getName().equals("siege_"+transfer.siegeId()))throw new IOException("Offline source does not identify a surviving sealed battlefield player");
            hooks.beforeExport(player,Custody.Reason.CLOSURE_RETURN,transfer.siegeId());lease.refresh();var image=codec.captureOffline(player);
            journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORT_INTENT,image,image,null,image))
                    .thenCompose(intent->durableAsync(player,intent,DurabilityAdapter.Boundary.SOURCE_BEFORE,image,image,true)).thenCompose(saved->globalTask(()-> {
                PlayerCodec.clearOffline(player);held.refresh();return codec.captureOffline(player);
            })).thenCompose(after->journalIo.submit(()->journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORTED,image,image,null,after)))
                    .thenCompose(drained->durableAsync(player,drained,DurabilityAdapter.Boundary.SOURCE_DRAINED,image,drained.after(),true))
                    .whenComplete((saved,error)->globalTask(()-> {
                        held.close();inFlight.remove(view.playerId());
                        if(error!=null)reconcileOffline(view,"Region offline source checkpoint remains held");
                        else {hooks.deactivated(player,transfer.siegeId());advance(view,Custody.Phase.SOURCE_FROZEN,saved.receipt(),saved.payload());}return null;
                    }));
        }catch(Exception error){if(lease!=null)lease.close();inFlight.remove(view.playerId());throw error instanceof IOException io?io:new IOException(error);}
    }

    private void export(Player player,Custody.View view) throws IOException {
        if(BackendScheduler.regionized()){exportRegion(player,view);return;}
        Custody.Transfer transfer=view.transfer();
        var found=journal.get(view.playerId());
        CustodyJournal.Entry entry=found.filter(e -> e.transferId().equals(transfer.transferId())).orElse(null);
        if(entry==null || entry.stage()==CustodyJournal.Stage.DEATH_SAVED || entry.stage()==CustodyJournal.Stage.EXPORT_READY) {
            if(player.isDead() || player.isInsideVehicle())throw new IOException("Transfer requires a living unmounted player");
            player.closeInventory();
            hooks.beforeExport(player,transfer.reason(),transfer.siegeId());
            Custody.Payload image=codec.capture(player);
            Custody.Payload before=entry==null?image:entry.before();
            entry=journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORT_INTENT,before,image,transfer.deathId());
            entry=durable(player,entry,DurabilityAdapter.Boundary.SOURCE_BEFORE,before,image);
            PlayerCodec.clear(player);PaperCheckpoint.player(player);
            entry=journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.EXPORTED,before,image,transfer.deathId());
            entry=durable(player,entry,DurabilityAdapter.Boundary.SOURCE_DRAINED,image,codec.capture(player));
            hooks.deactivated(player,transfer.source().siegeId());
        }
        if(entry.stage()!=CustodyJournal.Stage.EXPORTED)throw new IOException("Ambiguous source export requires reconciliation");
        CustodyJournal.Entry saved=entry;
        checkpoint(player,() -> advance(view,Custody.Phase.SOURCE_FROZEN,saved.receipt(),saved.payload()));
    }
    private void stage(Player player,Custody.View view) throws IOException {
        if(BackendScheduler.regionized()){stageRegion(player,view);return;}
        Custody.Transfer transfer=view.transfer();
        var found=journal.get(view.playerId()).filter(e -> e.transferId().equals(transfer.transferId()));
        CustodyJournal.Entry entry=found.orElse(null);
        if(entry==null) {
            UUID siege=transfer.destination().siegeId();
            if(siege!=null && !hooks.validateEntry(player,siege))throw new IOException("Destination admission policy rejected the player");
            codec.validate(transfer.payload());
            player.closeInventory();
            Custody.Payload before=codec.capture(player);
            journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.IMPORT_INTENT,before,transfer.payload(),transfer.deathId());
            internalMove.add(player.getUniqueId());
            try {
                codec.apply(player,transfer.payload());
                hooks.afterImport(player,siege);
                Location location=siege==null?hooks.returnLocation(player,transfer):hooks.entryLocation(player,siege);
                if(location==null || location.getWorld()==null)throw new IOException("No safe destination location");
                if(!player.teleport(location))throw new IOException("Destination teleport was rejected");
            }
            finally {internalMove.remove(player.getUniqueId());}
            player.getPersistentDataContainer().set(receiptKey,PersistentDataType.STRING,transfer.transferId()+":"+Protocol.fingerprint(transfer.payload()));
            player.getPersistentDataContainer().remove(deathKey);
            PaperCheckpoint.player(player);
            entry=journal.record(view.playerId(),transfer.transferId(),CustodyJournal.Stage.STAGED,before,transfer.payload(),transfer.deathId());
            entry=durable(player,entry,DurabilityAdapter.Boundary.DESTINATION_STAGED,before,codec.capture(player));
        }
        if(entry.stage()!=CustodyJournal.Stage.STAGED || !Objects.equals(entry.fingerprint(),Protocol.fingerprint(transfer.payload())))
            throw new IOException("Import is ambiguous or was already activated; refusing stale payload replay");
        String stamp=player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING);
        if(!Objects.equals(stamp,transfer.transferId()+":"+entry.fingerprint()))throw new IOException("Saved player inventory receipt is missing");
        advance(view,Custody.Phase.DESTINATION_STAGED,entry.receipt(),null);
    }
    private CustodyJournal.Entry requiredEntry(Player player,Custody.Transfer transfer) throws IOException {
        var entry=journal.get(player.getUniqueId()).orElseThrow(() -> new IOException("Local custody image is missing"));
        if(!entry.transferId().equals(transfer.transferId()))throw new IOException("Local image belongs to another transfer");
        return entry;
    }
    private CustodyJournal.Entry publishDiscard(Custody.View view, CustodyJournal.Entry baseline) throws IOException {
        var witness = journal.history(view.transfer().transferId())
                .orElseThrow(() -> new IOException("The committed discard's native journal is missing"));
        EscrowDiscard.verifyTerminal(witness, view, Custody.Backend.towny());
        return journal.publishDiscard(baseline, witness);
    }

    private void activate(Player player,Custody.View view) throws IOException {
        if(settings.kind()==Custody.Kind.WORKER && durability==null){freeze(player);return;}
        Custody.Transfer transfer=view.transfer();
        if(transfer!=null) {
            var entry=requiredEntry(player,transfer);
            if (transfer.discard() != null) EscrowDiscard.verifyTerminal(entry, view, Custody.Backend.towny());
            else if (entry.stage() != CustodyJournal.Stage.ACTIVATED)
                throw new IOException("Coordinator ownership has no durable local activation receipt");
        }
        if(settings.kind()==Custody.Kind.WORKER && closingSieges.contains(view.owner().siegeId())) {
            freeze(player);
            // Keep the current saved inventory. Never restore the original entry payload or manufacture death drops.
            if(!player.isDead() && !inFlight.contains(player.getUniqueId())) {
                if(player.isInsideVehicle())player.leaveVehicle();
                begin(player,view.owner().siegeId(),Custody.Reason.RETURN,view.owner().assignmentEpoch(),null,null);
            }
            return;
        }
        if(active.add(player.getUniqueId())) {
            hooks.activated(player,view.owner().siegeId());
            if(transfer!=null)plugin.getLogger().info("[siege-transfer] playable player="+view.playerId()+" transfer="+transfer.transferId()
                    +" reason="+transfer.reason()+" elapsedMs="+Math.max(0,System.currentTimeMillis()-transfer.createdAtMillis()));
        }
        frozen.remove(player.getUniqueId());
    }
    private void advance(Custody.View view,Custody.Phase phase,String receipt,Custody.Payload payload) {
        Custody.Transfer transfer=view.transfer();
        call(view.playerId(),"CUSTODY_ADVANCE",transfer.siegeId(),new Custody.Advance(transfer.transferId(),view.playerId(),view.ownershipEpoch(),phase,receipt,payload),this::process);
    }
    private Protocol.Request request(String type,UUID siege,Object payload) {
        return Protocol.request(UUID.randomUUID(),type,siege,-1,Protocol.Actor.system(settings.kind()==Custody.Kind.TOWNY?"towny":"worker:"+settings.workerId()),payload);
    }
    private void observeRecovery(Custody.RecoveryPlan plan) {
        if(closed || quarantined() || durability==null || inFlight.contains(plan.playerId()))return;
        long now=System.currentTimeMillis();
        if(recoveryAttempts.getOrDefault(plan.planId(),0L)>now-30_000)return;
        recoveryAttempts.put(plan.planId(),now);inFlight.add(plan.playerId());
        io.execute(()-> {
            try {
                var response=client.call(request("CUSTODY_GET",null,new Custody.Player(plan.playerId())));
                if(!response.accepted())throw new IOException("Recovery current ownership query was rejected");
                var view=Protocol.read(response,Custody.View.class);
                main(()->observeRecovery(plan,view));
            }catch(Exception error){main(()->inFlight.remove(plan.playerId()));}
        });
    }
    private void observeRecovery(Custody.RecoveryPlan plan,Custody.View view) {
        if(BackendScheduler.regionized()){observeRecoveryRegion(plan,view);return;}
        Custody.Backend backend=plan.requiredBackends().stream().filter(this::ours).findFirst().orElse(null);
        if(backend==null || closed || quarantined()){inFlight.remove(plan.playerId());return;}
        Custody.RecoveryProof proof;
        try {
            durability.checkHealth();
            Player player=Bukkit.getPlayer(plan.playerId());
            if(player==null)try(var lease=durability.openOffline(plan.playerId())) {
                proof=observeRecovery(plan,view,backend,lease.player(),true);
            }
            else {freeze(player);player.closeInventory();proof=observeRecovery(plan,view,backend,player,false);}
        }catch(Exception error) {
            String message=error.getMessage()==null?error.getClass().getSimpleName():error.getMessage();
            if(message.length()>400)message=message.substring(0,400);
            proof=new Custody.RecoveryProof(plan.planId(),plan.playerId(),plan.transferId(),plan.ownershipEpoch(),backend,
                    false,null,null,null,null,null,null,message,System.currentTimeMillis());
        }
        Custody.RecoveryProof observed=proof;
        io.execute(()-> {
            try {
                var response=client.call(request("CUSTODY_RECOVERY_PROVE",view.transfer()==null?null:view.transfer().siegeId(),observed));
                main(()->{inFlight.remove(plan.playerId());if(response.accepted())process(Protocol.read(response,Custody.View.class));});
            }catch(Exception error){main(()->inFlight.remove(plan.playerId()));}
        });
    }
    private record RegionObservation(Player player,boolean offline,DurabilityAdapter.OfflinePlayer lease,
                                     CustodyJournal.Entry entry,RecoveryObservation.Verified verified,Custody.Payload current){}
    private void verifyColdPlayer(Player player,CustodyJournal.Entry entry,Custody.View view)throws IOException {
        if(recoveryProof==null || recoveryProof.boundary()!=DurabilityAdapter.Boundary.CLEAN_SHUTDOWN)return;
        if(!durability.recoveryCovers(view.playerId()))throw new IOException("Final native checkpoint does not cover this exact player file");
        var transfer=view.transfer();
        if(entry.stage()==CustodyJournal.Stage.ACTIVATED && transfer!=null && transfer.phase()==Custody.Phase.COMPLETE
                && !Objects.equals(player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING),
                transfer.transferId()+":"+entry.fingerprint()))
            throw new IOException("Recovered active inventory has no matching committed import stamp");
        if(settings.kind()==Custody.Kind.WORKER && transfer!=null && transfer.reason()==Custody.Reason.DEATH && ours(transfer.source())
                && !Objects.equals(deathId(player).orElse(null),entry.deathId()))
            throw new IOException("Recovered post-respawn inventory has no matching unique death stamp");
    }
    private RecoveryObservation.Verified verifyDiscardObservation(Custody.RecoveryPlan plan, Custody.View view,
            Custody.Backend backend, CustodyJournal.Entry entry, Custody.Payload current, boolean offline,
            boolean hasImportStamp, String importStamp, boolean hasDeathStamp) throws IOException {
        EscrowDiscard.verifyObservation(plan, view, backend, entry, current, offline);
        if (hasDeathStamp || hasImportStamp && importStamp == null)
            throw new IOException("Towny save has an unresolved or malformed custody marker");
        UUID imported = UnstagedRecovery.importedTransfer(importStamp);
        EscrowDiscard.verifyOldImport(view, importStamp, imported == null ? null : journal.history(imported).orElse(null));
        return new RecoveryObservation.Verified("DISCARD_READY", current, false);
    }

    private CompletionStage<RegionObservation> prepareObservation(Custody.RecoveryPlan plan,Custody.View view,Custody.Backend backend,
                                                                  Player player,DurabilityAdapter.OfflinePlayer lease)throws IOException {
        if(lease==null){freeze(player);player.closeInventory();}
        var local=journal.get(plan.playerId()).orElse(null);var current=lease==null?codec.capture(player):codec.captureOffline(player);
        if(local!=null)verifyColdPlayer(player,local,view);
        if(view.transfer().reason()==Custody.Reason.DEATH && (local==null
                || !Objects.equals(deathId(player).orElse(null),local.deathId())))
            throw new IOException("Held death return has no matching saved unique death identity");
        boolean noImportStamp=!player.getPersistentDataContainer().has(receiptKey),noDeathStamp=!player.getPersistentDataContainer().has(deathKey);
        String importStamp=player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING);
        UUID savedDeath=deathId(player).orElse(null);
        boolean coldCovered=recoveryProof!=null && recoveryProof.boundary()==DurabilityAdapter.Boundary.CLEAN_SHUTDOWN && durability.recoveryCovers(plan.playerId());
        if(view.transfer().payload()!=null)codec.validate(view.transfer().payload());
        CompletionStage<RegionObservation> prepared=journalIo.submit(()-> {
            if (plan.discardReason() != null) {
                var verified = verifyDiscardObservation(plan, view, backend, local, current, lease != null,
                        !noImportStamp, importStamp, !noDeathStamp);
                return new RegionObservation(player, true, lease, local, verified, current);
            }
            var entry=local;RecoveryObservation.Verified verified;
            boolean returning=entry!=null && backend.equals(view.transfer().destination()) && backend.kind()==Custody.Kind.WORKER
                    && view.transfer().reason()==Custody.Reason.ENTRY && (entry.stage()==CustodyJournal.Stage.RELEASED
                    && !entry.transferId().equals(plan.transferId()) || entry.stage()==CustodyJournal.Stage.IMPORT_READY && (!noImportStamp || !noDeathStamp));
            if(returning) {
                if(!noImportStamp && importStamp==null || !noDeathStamp && savedDeath==null)throw new IOException("Previous returning destination marker is malformed");
                UUID imported=UnstagedRecovery.importedTransfer(importStamp);
                var history=imported==null?null:journal.history(imported).orElseThrow(()->new IOException("Previous completed import history is missing"));
                if(entry.stage()==CustodyJournal.Stage.RELEASED) {
                    UnstagedRecovery.returningRecovery(entry,history,plan,view,backend,current,importStamp,savedDeath,coldCovered);
                    entry=journal.record(plan.playerId(),plan.transferId(),CustodyJournal.Stage.IMPORT_READY,current,view.transfer().payload(),null,current);
                } else {
                    var death=savedDeath==null?null:journal.history(savedDeath).orElseThrow(()->new IOException("Previous completed death history is missing"));
                    UnstagedRecovery.returningReady(entry,history,death,plan,view,backend,current,importStamp,savedDeath,coldCovered);
                }
                verified=new RecoveryObservation.Verified("UNSTAGED",current,false);
            } else if(entry==null || entry.stage()==CustodyJournal.Stage.IMPORT_READY) {
                UnstagedRecovery.verify(plan,view,backend,current,noImportStamp,noDeathStamp);
                if(entry==null) {
                    if(!journal.hasNoPlayerHistory(plan.playerId()))throw new IOException("Destination has existing or uncertain custody history");
                    entry=journal.record(plan.playerId(),plan.transferId(),CustodyJournal.Stage.IMPORT_READY,current,view.transfer().payload(),null,current);
                } else UnstagedRecovery.baseline(entry,view.transfer(),current);
                verified=new RecoveryObservation.Verified("UNSTAGED",current,false);
            } else verified=RecoveryObservation.verify(entry,plan,view,backend,current);
            if(entry.stage()!=CustodyJournal.Stage.IMPORT_READY && entry.transferId().equals(plan.transferId()) && !backend.equals(view.transfer().source())
                    && !Objects.equals(importStamp,plan.transferId()+":"+entry.fingerprint()))
                throw new IOException("Saved destination inventory stamp is missing");
            return new RegionObservation(player,lease!=null,lease,entry,verified,current);
        });
        prepared=prepared.thenCompose(context->{
            if(context.entry().stage()!=CustodyJournal.Stage.IMPORT_READY || noImportStamp&&noDeathStamp)return CompletableFuture.completedFuture(context);
            CheckedSupplier<RegionObservation> clear=()-> {
                if(noImportStamp==player.getPersistentDataContainer().has(receiptKey) || noDeathStamp==player.getPersistentDataContainer().has(deathKey)
                        || !Objects.equals(importStamp,player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING))
                        || !Objects.equals(savedDeath,deathId(player).orElse(null)))throw new IOException("Returning destination markers changed before observation");
                // The new IMPORT_READY WAL is durable before any resolved old marker is removed.
                player.getPersistentDataContainer().remove(receiptKey);player.getPersistentDataContainer().remove(deathKey);return context;
            };
            return lease==null?ownerTask(player,clear):globalTask(clear);
        });
        if(lease==null)return prepared;
        return prepared.exceptionallyCompose(error->globalTask(()-> {lease.close();throw new CompletionException(error);}));
    }
    private void observeRecoveryRegion(Custody.RecoveryPlan plan,Custody.View view) {
        var backend=plan.requiredBackends().stream().filter(this::ours).findFirst().orElse(null);
        if(backend==null || closed || quarantined()){inFlight.remove(plan.playerId());return;}
        Player online=Bukkit.getPlayer(plan.playerId());
        CompletionStage<RegionObservation> prepared=online==null?globalTask(()-> {
            var lease=durability.openOffline(plan.playerId());try{return prepareObservation(plan,view,backend,lease.player(),lease);}
            catch(Exception error){lease.close();throw error;}
        }).thenCompose(value->value):ownerTask(online,()->prepareObservation(plan,view,backend,online,null)).thenCompose(value->value);
        prepared.thenCompose(context-> {
            CompletionStage<String> checkpoint;
            DurabilityAdapter.Boundary observedBoundary=context.verified().sourceBefore()
                    ?DurabilityAdapter.Boundary.SOURCE_BEFORE:DurabilityAdapter.Boundary.RECOVERY_OBSERVED;
            try {checkpoint=retryCheckpoint(()->durability.checkpointAsync(new DurabilityAdapter.Checkpoint(observedBoundary,
                    context.player(),plan.transferId(),context.verified().expected(),context.current())),
                    ()->!closed && (context.offline() || context.player().isOnline()),"recovery="+plan.planId()+" player="+plan.playerId());}
            catch(Throwable error){checkpoint=CompletableFuture.failedFuture(error);}
            CompletionStage<Custody.RecoveryProof> observed=checkpoint.whenComplete((receipt,error)-> {
                if(error!=null && !closed && !CheckpointRetry.busy(error))quarantine("Region recovery checkpoint failed; backend custody quarantined.");
            }).thenCompose(receipt-> {
                CheckedSupplier<Custody.Payload> capture=()-> {
                    var after=context.offline()?codec.captureOffline(context.player()):codec.capture(context.player());
                    if(!Protocol.fingerprint(after).equals(Protocol.fingerprint(context.current())))throw new IOException("Recorded inventory changed during storage observation");
                    return after;
                };
                CompletionStage<Custody.Payload> captured=context.offline()?globalTask(capture):ownerTask(context.player(),capture);
                return captured.thenCompose(after->journalIo.submit(()-> {
                    if(context.verified().sourceBefore())journal.acknowledge(plan.playerId(),plan.transferId(),DurabilityAdapter.Boundary.SOURCE_BEFORE,receipt);
                    var entry=context.verified().retryExport()?journal.retryUnstartedExport(plan.playerId(),plan.transferId(),context.current()):context.entry();
                    if (plan.discardReason() != null) {
                        entry = journal.observeDiscard(plan.playerId(), plan.transferId(), entry, after, receipt);
                    } else if (entry.stage() == CustodyJournal.Stage.IMPORT_READY
                            && !entry.durability().containsKey(DurabilityAdapter.Boundary.RECOVERY_OBSERVED)) {
                        entry = journal.acknowledge(plan.playerId(), plan.transferId(), DurabilityAdapter.Boundary.RECOVERY_OBSERVED, receipt);
                    }
                    return new Custody.RecoveryProof(plan.planId(),plan.playerId(),plan.transferId(),plan.ownershipEpoch(),backend,true,context.verified().stage(),entry.receipt(),receipt,
                            Protocol.fingerprint(context.verified().expected()),Protocol.fingerprint(after),view.transfer().payload()==null?null:Protocol.fingerprint(view.transfer().payload()),
                            "Recorded inventory and positive Canvas storage checkpoint agree",System.currentTimeMillis());
                }));
            });
            return observed.handle((proof,error)-> {
                CheckedSupplier<Custody.RecoveryProof> finish=()-> {
                    try {
                        if(error!=null)throw new CompletionException(error);
                        recoveryChecked.add(plan.playerId());recoveryImages.remove(plan.playerId());return proof;
                    }finally{if(context.lease()!=null)context.lease().close();}
                };
                return context.offline()?globalTask(finish):ownerTask(context.player(),finish);
            }).thenCompose(value->value);
        }).whenComplete((proof,error)-> {
            if(error!=null)proof=new Custody.RecoveryProof(plan.planId(),plan.playerId(),plan.transferId(),plan.ownershipEpoch(),backend,false,
                    null,null,null,null,null,null,"Exact region inventory or storage evidence is unavailable: "+safeFailure(error),System.currentTimeMillis());
            var observed=proof;io.execute(()-> {
                try{var response=client.call(request("CUSTODY_RECOVERY_PROVE",view.transfer().siegeId(),observed));
                    main(()->{inFlight.remove(plan.playerId());if(response.accepted())process(Protocol.read(response,Custody.View.class));});}
                catch(Exception failure){main(()->inFlight.remove(plan.playerId()));}
            });
        });
    }
    private Custody.RecoveryProof observeRecovery(Custody.RecoveryPlan plan,Custody.View view,Custody.Backend backend,
                                                  Player player,boolean offline)throws IOException {
        var entry=journal.get(plan.playerId()).orElse(null);
        var current=offline?codec.captureOffline(player):codec.capture(player);
        boolean discard = plan.discardReason() != null;
        var verified = discard ? verifyDiscardObservation(plan, view, backend, entry, current, offline,
                player.getPersistentDataContainer().has(receiptKey),
                player.getPersistentDataContainer().get(receiptKey, PersistentDataType.STRING),
                player.getPersistentDataContainer().has(deathKey))
                : RecoveryObservation.verify(entry, plan, view, backend, current);
        if(view.transfer().payload()!=null)codec.validate(view.transfer().payload());
        if(!discard && entry.transferId().equals(plan.transferId()) && !backend.equals(view.transfer().source())) {
            String stamp=player.getPersistentDataContainer().get(receiptKey,PersistentDataType.STRING);
            if(!Objects.equals(stamp,plan.transferId()+":"+entry.fingerprint()))throw new IOException("Saved destination inventory stamp is missing");
        }
        String receipt;
        try {
            receipt=durability.checkpoint(new DurabilityAdapter.Checkpoint(DurabilityAdapter.Boundary.RECOVERY_OBSERVED,
                    player,plan.transferId(),verified.expected(),current));
        }catch(IOException|RuntimeException error){quarantine("Recovery storage checkpoint failed; backend remains quarantined.");throw error;}
        var after=offline?codec.captureOffline(player):codec.capture(player);
        if(!Protocol.fingerprint(current).equals(Protocol.fingerprint(after)))throw new IOException("Inventory changed during recovery storage observation");
        if (discard) entry = journal.observeDiscard(plan.playerId(), plan.transferId(), entry, after, receipt);
        else if (verified.retryExport()) entry = journal.retryUnstartedExport(plan.playerId(), plan.transferId(), current);
        recoveryChecked.add(plan.playerId());recoveryImages.remove(plan.playerId());
        return new Custody.RecoveryProof(plan.planId(),plan.playerId(),plan.transferId(),plan.ownershipEpoch(),backend,true,
                verified.stage(),entry.receipt(),receipt,Protocol.fingerprint(verified.expected()),Protocol.fingerprint(after),
                view.transfer().payload()==null?null:Protocol.fingerprint(view.transfer().payload()),"Recorded inventory and positive storage checkpoint agree",System.currentTimeMillis());
    }
    private void call(UUID playerId,String type,UUID siege,Object payload,java.util.function.Consumer<Custody.View> success) {
        if(!inFlight.add(playerId))return;
        Player owner=Bukkit.getPlayer(playerId);
        io.execute(() -> {
            try {
                Protocol.Response response=client.call(request(type,siege,payload));
                if(!response.accepted())throw new IOException(response.code()+": "+response.message());
                Custody.View view=Protocol.read(response,Custody.View.class);
                CustodyDispatch.deliver(owner==null?null:(action,retired)->BackendScheduler.player(plugin,owner,action,retired)!=null,
                        this::main,()->{if(!closed){inFlight.remove(playerId);success.accept(view);}});
            }catch(Exception error){main(() -> {
                inFlight.remove(playerId);warning("Custody operation is pending; the player remains frozen. "+error.getClass().getSimpleName());
                CompletableFuture<Void> completion=requests.remove(playerId);if(completion!=null)completion.completeExceptionally(error);
            });}
        });
    }
    private void reconcile(Player player,Custody.View view,String reason) {
        freeze(player);warning(reason);
        Custody.Transfer transfer=view.transfer();
        call(view.playerId(),"CUSTODY_RECONCILE",transfer==null?null:transfer.siegeId(),new Custody.Evidence(view.playerId(),transfer==null?null:transfer.transferId(),reason),v -> views.put(v.playerId(),v));
    }
    void death(PlayerDeathEvent event) {
        Player player=event.getEntity();
        if(settings.kind()!=Custody.Kind.WORKER || !active(player))return;
        Custody.View view=views.get(player.getUniqueId()); UUID deathId=UUID.randomUUID();
        try {
            freeze(player);
            player.getPersistentDataContainer().set(deathKey,PersistentDataType.STRING,deathId.toString());
            Custody.Payload image=codec.capture(player);
            var entry=journal.record(player.getUniqueId(),deathId,CustodyJournal.Stage.DEATH_INTENT,image,image,deathId);
            PaperCheckpoint.player(player);
            durable(player,entry,DurabilityAdapter.Boundary.DEATH_BEFORE,image,image);
            hooks.death(event,deathId,view.owner().siegeId());
        }catch(Exception error){holdFailedDeath(event,"Death intent or policy could not be completed; backend quarantined.");}
    }
    boolean deathPrepared(Player player){return replayingDeaths.contains(player.getUniqueId()) && preparedDeaths.containsKey(player.getUniqueId());}
    /** Canvas cancels the first native death until its before-image has a positive region storage receipt. */
    void prepareRegionDeath(Player player) {
        if(!worker() || !active(player) || preparedDeaths.containsKey(player.getUniqueId()))return;
        var view=views.get(player.getUniqueId());UUID deathId=UUID.randomUUID();
        try {
            freeze(player);preparedDeaths.put(player.getUniqueId(),deathId);
            player.getPersistentDataContainer().set(deathKey,PersistentDataType.STRING,deathId.toString());
            var image=codec.capture(player);
            awaitPlayer(player,view,()->journalIo.submit(()->journal.record(player.getUniqueId(),deathId,CustodyJournal.Stage.DEATH_INTENT,image,image,deathId,image))
                    .thenCompose(intent->durableAsync(player,intent,DurabilityAdapter.Boundary.DEATH_BEFORE,image,image)),saved->{
                replayingDeaths.add(player.getUniqueId());player.setHealth(0);
                if(replayingDeaths.remove(player.getUniqueId()))warning("Prepared native death was cancelled; its unique death image remains held.");
            });
        }catch(IOException|RuntimeException error){quarantine("Native death preparation is uncertain; backend custody quarantined.");}
    }
    void completeRegionDeath(PlayerDeathEvent event) {
        Player player=event.getEntity();
        UUID id=preparedDeaths.remove(player.getUniqueId());replayingDeaths.remove(player.getUniqueId());
        var view=views.get(player.getUniqueId());
        if(id==null || view==null || !deathId(player).filter(id::equals).isPresent()){
            holdFailedDeath(event,"Prepared death identity differs from its durable intent.");
            return;
        }
        try {hooks.death(event,id,view.owner().siegeId());}
        catch(RuntimeException error){holdFailedDeath(event,"Prepared death policy could not be completed; backend quarantined.");}
    }
    private void holdFailedDeath(PlayerDeathEvent event,String reason) {
        event.setCancelled(true);
        event.setReviveHealth(1);
        quarantine(reason);
    }
    void respawned(Player player) {
        UUID deathId=deathId(player).orElse(null); if(deathId==null || quarantined())return;
        Custody.View view=views.get(player.getUniqueId());
        if(view==null || !ours(view.owner()) || view.owner().kind()!=Custody.Kind.WORKER)return;
        if(BackendScheduler.regionized()) {
            try {
                var before=journal.get(player.getUniqueId()).orElseThrow();
                var after=codec.capture(player);
                awaitPlayer(player,view,()->journalIo.submit(()->journal.record(player.getUniqueId(),deathId,CustodyJournal.Stage.DEATH_SAVED,before.before(),before.payload(),deathId,after))
                        .thenCompose(entry->durableAsync(player,entry,DurabilityAdapter.Boundary.DEATH_AFTER,before.before(),after)),saved->
                        checkpoint(player,()->begin(player,view.owner().siegeId(),Custody.Reason.DEATH,view.owner().assignmentEpoch(),null,deathId)));
            }catch(IOException|RuntimeException error){quarantine("Native respawn checkpoint is uncertain; backend custody quarantined.");}
            return;
        }
        try {
            var before=journal.get(player.getUniqueId()).orElseThrow();
            var entry=journal.record(player.getUniqueId(),deathId,CustodyJournal.Stage.DEATH_SAVED,before.before(),before.payload(),deathId);
            durable(player,entry,DurabilityAdapter.Boundary.DEATH_AFTER,before.before(),codec.capture(player));
            checkpoint(player,() -> begin(player,view.owner().siegeId(),Custody.Reason.DEATH,view.owner().assignmentEpoch(),null,deathId));
        }catch(Exception error){failed=true;warning("Death drops or respawn checkpoint is uncertain; backend quarantined.");}
    }
    boolean worker() {return settings.kind()==Custody.Kind.WORKER;}
    private Custody.Capability capability(boolean ready) {
        TreeSet<String> compatibility=new TreeSet<>(settings.compatibilityAdapters());
        if(durability!=null)compatibility.add("durability:"+durability.compatibilityId());
        return new Custody.Capability(PlayerCodec.CODEC,minecraftVersion,dataVersion,
                new ArrayList<>(compatibility),ready,System.currentTimeMillis()+90_000);
    }
    private CustodyJournal.Entry durable(Player player,CustodyJournal.Entry entry,DurabilityAdapter.Boundary boundary,
                                         Custody.Payload before,Custody.Payload after) throws IOException {
        if(entry.durability().containsKey(boundary))return entry;
        if(durability==null)throw new IOException("Positive storage checkpoint adapter is missing");
        try {
            entry=journal.afterImage(player.getUniqueId(),entry.transferId(),after);
            PaperCheckpoint.backend();
            String receipt=durability.checkpoint(new DurabilityAdapter.Checkpoint(boundary,player,entry.transferId(),before,after));
            return journal.acknowledge(player.getUniqueId(),entry.transferId(),boundary,receipt);
        }catch(IOException | RuntimeException error){quarantine("Storage checkpoint failed; the entire custody backend is quarantined.");throw error;}
    }
    private void quarantine(String reason) {
        failed=true;warning(reason);
        var unavailable=capability(false);
        if(!closed)io.execute(() -> {try{client.call(request("CUSTODY_CAPABILITY",null,unavailable));}catch(Exception ignored){}});
    }
    private void checkpoint(Player player,Runnable next) {
        UUID id=player.getUniqueId();
        if(!inFlight.add(id))return;
        try {
            hooks.checkpoint(player).whenComplete((ignored,error) -> ownerTask(player,() -> {
                inFlight.remove(id);
                if(error!=null){quarantine("Gameplay checkpoint failed; custody backend quarantined.");}
                else next.run();
                return null;
            }).exceptionally(retired->{inFlight.remove(id);return null;}));
        }catch(Exception error){inFlight.remove(id);quarantine("Gameplay checkpoint failed; custody backend quarantined.");}
    }
    void noteAffected(Player player) {
        if(closed || durability==null)return;
        try {durability.noteAffected(player);}
        catch(IOException | RuntimeException error){quarantine("Affected native storage could not be tracked; custody backend quarantined.");}
    }
    private static boolean emptyDefaultView(org.bukkit.inventory.InventoryView view) {
        boolean top=Arrays.stream(view.getTopInventory().getContents()).allMatch(item->item==null || item.getType().isAir());
        var cursor=view.getCursor();
        return CustodyWorldObservation.emptyDefaultView(view.getType().name(),top,cursor==null || cursor.getType().isAir());
    }
    private boolean drainedSource(Player player) {
        if(quarantined() || !frozen(player))return false;
        var view=views.get(player.getUniqueId());
        if(view==null || view.transfer()==null || !ours(view.transfer().source()))return false;
        try{return CustodyWorldObservation.drainedSource(view,journal.get(player.getUniqueId()).orElse(null),codec.capture(player),frozen(player),true);}
        catch(IOException | RuntimeException error){return false;}
    }
    void observedClose(Player player,org.bukkit.inventory.InventoryView view) {
        // Closing a default view with no crafting contents or cursor cannot publish world items.
        // Earlier real container/drop/pickup observations remain recorded until their durable checkpoint.
        if(emptyDefaultView(view))return;
        noteAffected(player);
    }
    void observedQuit(Player player) {if(!drainedSource(player))noteAffected(player);}
    void checkpointFailure(String reason) {quarantine(reason);}
    private void main(Runnable action) {if(!closed)BackendScheduler.global(plugin,() -> {if(!closed)action.run();});}
    private void warning(String value) {if(!Objects.equals(lastWarning,value)){lastWarning=value;plugin.getLogger().warning(value);}}
    @Override public void close() throws IOException {
        if(!Bukkit.isStopping())PaperCheckpoint.main();if(closed)return;
        if(task!=null)task.cancel();
        for(Player player:Bukkit.getOnlinePlayers())freeze(player);
        boolean settled=Bukkit.isStopping() && inFlight.isEmpty() && journalIo.idle() && journal.settled() && !quarantined();
        // Stop background messages before checkpointing. A queued or uncertain request retains the dirty guard.
        closed=true;checkpointRetries.shutdownNow();
        for(var checkpoint:pendingCheckpoints)checkpoint.completeExceptionally(new DurabilityAdapter.CheckpointBusy("Backend stopped; durable checkpoint intent retained"));
        io.shutdownNow();HandlerList.unregisterAll(listener);
        // Never release storage locks while an accepted write is forcing bytes. A failed drain retains the dirty guard.
        try {journalIo.close();}
        catch(IOException error){guard.close();throw error;}
        boolean deferred=false;
        try {
            if(durability!=null && BackendScheduler.regionized()) {
                if(settled) {
                    var acknowledgment=guard.prepareCleanCheckpoint(true);
                    deferred=durability.deferCleanShutdown(receipt->{try{acknowledgment.acknowledge(receipt);guard.close();}
                        catch(IOException error){plugin.getLogger().warning("Final native storage acknowledgment could not close custody cleanly: "+error.getClass().getName()+": "+error.getMessage());}});
                }else {
                    // A truthful final native receipt permits exact recovery next boot; custody stays dirty.
                    deferred=durability.deferCleanShutdown(receipt->{});
                }
                if(!deferred)throw new IOException("No positive final native shutdown checkpoint is available");
                return;
            }
            if(settled && durability!=null) {
                PaperCheckpoint.backend();
                String receipt=durability.checkpoint(new DurabilityAdapter.Checkpoint(DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,null,null,null,null));
                if(receipt==null || receipt.isBlank() || receipt.length()>256)throw new IOException("Clean shutdown storage receipt is missing");
                guard.cleanCheckpoint(true,receipt);
            }
        }finally {journal.close();if(!deferred || !settled)guard.close();}
    }
}
