package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Local write-ahead images. An import receipt never authorizes replay over a later active inventory. */
public final class CustodyJournal implements AutoCloseable {
    public enum Stage { EXPORT_INTENT, EXPORTED, IMPORT_INTENT, STAGED, ACTIVATED, RELEASED, DEATH_INTENT, DEATH_SAVED,
        EXPORT_READY, IMPORT_READY, DISCARD_READY }
    public record Entry(UUID playerId, UUID transferId, Stage stage, Custody.Payload before,
                        Custody.Payload payload, String fingerprint, String receipt, UUID deathId,
                        Map<DurabilityAdapter.Boundary,String> durability, Custody.Payload after) {}
    private final AtomicJsonStore<Entry> store;
    private final Path directory;
    private final AtomicJsonStore<Entry> history;
    private final Map<UUID, Entry> entries;

    public CustodyJournal(Path directory) throws IOException {
        this.directory=directory;
        store = new AtomicJsonStore<>(directory, Entry.class);
        history = new AtomicJsonStore<>(directory.resolve("history"), Entry.class);
        entries = new java.util.concurrent.ConcurrentHashMap<>(store.loadAll());
    }
    // Readers must never wait behind a writer's disk force. Entries are published only after both saves finish.
    public Optional<Entry> get(UUID playerId) { return Optional.ofNullable(entries.get(playerId)); }
    /** Exact history lookup; callers use the journal I/O executor, never scan history on arrival. */
    synchronized Optional<Entry> history(UUID transferId)throws IOException { return history.load(transferId); }
    public Map<UUID, Entry> entries() { return Map.copyOf(entries); }
    /** Only an exact observed source-before image may retry an export that never drained. */
    public synchronized Entry retryUnstartedExport(UUID player,UUID transfer,Custody.Payload current)throws IOException {
        Entry entry=entries.get(player);
        if(entry==null || !entry.transferId().equals(transfer) || entry.stage()!=Stage.EXPORT_INTENT && entry.stage()!=Stage.EXPORT_READY
                || !entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_BEFORE)
                || entry.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || entry.payload()==null || !Protocol.fingerprint(entry.payload()).equals(Protocol.fingerprint(current)))
            throw new IOException("Source-before image is not an unstarted acknowledged export");
        return record(player,transfer,Stage.EXPORT_READY,entry.before(),entry.payload(),entry.deathId());
    }
    public synchronized Entry record(UUID player, UUID transfer, Stage stage, Custody.Payload before,
                                     Custody.Payload payload, UUID deathId) throws IOException {
        Entry previous=entries.get(player);
        return record(player,transfer,stage,before,payload,deathId,
                previous!=null && transfer.equals(previous.transferId())?previous.after():null);
    }
    /** Persist a stage and its already captured after-image in one write-ahead record. */
    public synchronized Entry record(UUID player, UUID transfer, Stage stage, Custody.Payload before,
                                     Custody.Payload payload, UUID deathId, Custody.Payload after) throws IOException {
        Entry previous = entries.get(player);
        String fingerprint = payload == null ? null : Protocol.fingerprint(payload);
        if (previous != null && transfer.equals(previous.transferId())) {
            if (previous.payload() != null && payload != null && previous.stage()!=Stage.DEATH_SAVED && !previous.fingerprint().equals(fingerprint))
                throw new IOException("A transfer cannot change its inventory image");
            if (previous.stage() == Stage.ACTIVATED && stage == Stage.IMPORT_INTENT)
                throw new IOException("An activated inventory must never be imported again");
        }
        String receipt = Protocol.fingerprint(java.util.List.of(player.toString(), transfer.toString(), stage.name(),
                fingerprint == null ? "" : fingerprint));
        Entry entry = new Entry(player, transfer, stage, before, payload, fingerprint, receipt, deathId,
                previous!=null && transfer.equals(previous.transferId())?previous.durability():Map.of(),
                after);
        history.save(transfer,entry);
        store.save(player, entry);
        entries.put(player, entry);
        return entry;
    }
    /** Persist a fresh native observation without recording or importing the discarded inventory. */
    synchronized Entry observeDiscard(UUID player, UUID transfer, Entry baseline, Custody.Payload current,
                                      String storageReceipt) throws IOException {
        if (!Objects.equals(entries.get(player), baseline) || baseline == null || !baseline.playerId().equals(player)
                || !PlayerCodec.emptyCarried(current) || storageReceipt == null || storageReceipt.isBlank()
                || storageReceipt.length() > 256)
            throw new IOException("Escrow discard lost its exact empty Towny baseline or checkpoint");
        if (baseline.transferId().equals(transfer)) {
            if (baseline.stage() != Stage.DISCARD_READY || !current.equals(baseline.after())
                    || !baseline.durability().containsKey(DurabilityAdapter.Boundary.RECOVERY_OBSERVED))
                throw new IOException("The existing discard journal does not match the unchanged inventory");
            // Keep the first journal receipt stable while administrators refresh expiring observations.
            return baseline;
        }
        if (baseline.stage() != Stage.RELEASED || !baseline.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || !PlayerCodec.emptyCarried(baseline.after()))
            throw new IOException("The Towny journal is not the exact previously drained source");
        var previousObservation = history.load(transfer);
        if (previousObservation.isPresent()) {
            Entry interrupted = previousObservation.orElseThrow();
            if (!interrupted.playerId().equals(player) || !interrupted.transferId().equals(transfer)
                    || interrupted.stage() != Stage.DISCARD_READY || interrupted.payload() != null
                    || !current.equals(interrupted.after())
                    || !interrupted.durability().containsKey(DurabilityAdapter.Boundary.RECOVERY_OBSERVED))
                throw new IOException("The closure already has conflicting historical inventory evidence");
            return interrupted;
        }
        var proof = Map.of(DurabilityAdapter.Boundary.RECOVERY_OBSERVED, storageReceipt);
        String receipt = discardReceipt(player, transfer, current, baseline, storageReceipt);
        Entry ready = new Entry(player, transfer, Stage.DISCARD_READY, current, null, null, receipt, null, proof, current);
        // A prepared discard may still be aborted. Keep the canonical RELEASED journal until terminal commit.
        history.save(transfer, ready);
        return ready;
    }

    synchronized Entry publishDiscard(Entry baseline, Entry witnessed) throws IOException {
        if (baseline == null || baseline.stage() != Stage.RELEASED
                || !Objects.equals(entries.get(baseline.playerId()), baseline)
                || !baseline.playerId().equals(witnessed.playerId()) || baseline.transferId().equals(witnessed.transferId())
                || !baseline.durability().containsKey(DurabilityAdapter.Boundary.SOURCE_DRAINED)
                || !PlayerCodec.emptyCarried(baseline.after()) || witnessed.stage() != Stage.DISCARD_READY
                || !witnessed.receipt().equals(discardReceipt(witnessed.playerId(), witnessed.transferId(),
                        witnessed.after(), baseline, witnessed.durability().get(DurabilityAdapter.Boundary.RECOVERY_OBSERVED))))
            throw new IOException("The committed discard does not match the prior Towny journal");
        store.save(witnessed.playerId(), witnessed);
        entries.put(witnessed.playerId(), witnessed);
        return witnessed;
    }

    private static String discardReceipt(UUID player, UUID transfer, Custody.Payload current, Entry baseline,
                                         String storageReceipt) {
        return Protocol.fingerprint(java.util.List.of(player, transfer, Stage.DISCARD_READY,
                Protocol.fingerprint(current), baseline.receipt(), storageReceipt));
    }

    public synchronized Entry acknowledge(UUID player,UUID transfer,DurabilityAdapter.Boundary boundary,String evidence) throws IOException {
        Entry entry=entries.get(player);
        if(entry==null || !entry.transferId().equals(transfer))throw new IOException("Durability receipt has no current transfer");
        if(evidence==null || evidence.isBlank() || evidence.length()>256)throw new IOException("Invalid durable checkpoint receipt");
        Map<DurabilityAdapter.Boundary,String> receipts=new java.util.TreeMap<>(entry.durability());
        String previous=receipts.putIfAbsent(boundary,evidence);
        if(previous!=null && !previous.equals(evidence))throw new IOException("Durable checkpoint receipt changed");
        Entry updated=new Entry(entry.playerId(),entry.transferId(),entry.stage(),entry.before(),entry.payload(),entry.fingerprint(),
                Protocol.fingerprint(java.util.List.of(entry.playerId(),entry.transferId(),entry.stage(),entry.fingerprint()==null?"":entry.fingerprint(),receipts)),entry.deathId(),Map.copyOf(receipts),entry.after());
        history.save(transfer,updated);store.save(player,updated);entries.put(player,updated);return updated;
    }
    public synchronized Entry afterImage(UUID player,UUID transfer,Custody.Payload image) throws IOException {
        Entry entry=entries.get(player);
        if(entry==null || !entry.transferId().equals(transfer))throw new IOException("After image has no matching transfer");
        if(java.util.Objects.equals(entry.after(),image))return entry;
        Entry updated=new Entry(entry.playerId(),entry.transferId(),entry.stage(),entry.before(),entry.payload(),entry.fingerprint(),entry.receipt(),entry.deathId(),entry.durability(),image);
        history.save(transfer,updated);store.save(player,updated);entries.put(player,updated);return updated;
    }
    synchronized boolean hasNoPlayerHistory(UUID player) throws IOException {
        if(entries.containsKey(player) || store.load(player).isPresent()
                || history.loadAll().values().stream().anyMatch(entry->player.equals(entry.playerId())))return false;
        for(Path path:java.util.List.of(directory,directory.resolve("history")))try(var files=java.nio.file.Files.newDirectoryStream(path)) {
            for(Path file:files) {
                String name=file.getFileName().toString();
                if(name.equals(".store.lock") || path.equals(directory)&&name.equals("history"))continue;
                if(!name.matches("[0-9a-f-]{36}\\.json"))return false;
            }
        }
        return true;
    }
    synchronized boolean neverUsed() throws IOException {
        if(!entries.isEmpty() || !history.loadAll().isEmpty())return false;
        for(Path path:java.util.List.of(directory,directory.resolve("history")))try(var files=java.nio.file.Files.newDirectoryStream(path)) {
            for(Path file:files)if(!file.getFileName().toString().equals(".store.lock")
                    && !(path.equals(directory) && file.getFileName().toString().equals("history")))return false;
        }
        return true;
    }
    public boolean settled() {
        return entries.values().stream().allMatch(e -> e.stage() == Stage.ACTIVATED || e.stage() == Stage.RELEASED
                || e.stage() == Stage.DISCARD_READY && e.durability().containsKey(DurabilityAdapter.Boundary.RECOVERY_OBSERVED));
    }
    @Override public void close() throws IOException {try{store.close();}finally{history.close();}}
}
