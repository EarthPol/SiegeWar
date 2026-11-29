package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** The exact command identity, actor and payload survive every delivery retry. */
public final class CommandOutbox implements AutoCloseable {
    public enum Status { PENDING, ACCEPTED, REJECTED }
    public record Entry(Protocol.Request request, long sequence, String artifactPath, String artifactSha,
                        Status status, String detail) {}
    private final AtomicJsonStore<Entry> store;
    private final Map<UUID, Entry> entries;
    private long sequence;

    public CommandOutbox(Path directory) throws IOException {
        store = new AtomicJsonStore<>(directory, Entry.class);
        try { entries = new java.util.LinkedHashMap<>(store.loadAll()); sequence = entries.values().stream().mapToLong(Entry::sequence).max().orElse(0); }
        catch (IOException | RuntimeException error) { store.close(); throw error; }
    }
    public synchronized Entry enqueue(Protocol.Request request, Path artifact, String sha) throws IOException {
        Entry previous = entries.get(request.commandId());
        if (previous != null) {
            if (!Protocol.matchesFingerprint(request, Protocol.fingerprint(previous.request())))
                throw new IllegalArgumentException("Command ID already has different contents");
            return previous;
        }
        Entry added = save(new Entry(request, Math.addExact(sequence, 1), artifact == null ? null : artifact.toAbsolutePath().toString(), sha, Status.PENDING, ""));
        sequence = added.sequence();
        return added;
    }
    public synchronized Entry delivered(UUID id, Protocol.Response response) throws IOException {
        Entry entry = entries.get(id);
        if (entry == null) throw new IllegalArgumentException("Unknown command");
        return save(new Entry(entry.request(), entry.sequence(), entry.artifactPath(), entry.artifactSha(),
                response.accepted() ? Status.ACCEPTED : Status.REJECTED, response.code() + ": " + response.message()));
    }
    public synchronized List<Entry> all() { return entries.values().stream().sorted(java.util.Comparator.comparingLong(Entry::sequence)).toList(); }
    public synchronized Entry get(UUID id) { return entries.get(id); }
    private Entry save(Entry entry) throws IOException {
        store.save(entry.request().commandId(), entry);
        entries.put(entry.request().commandId(), entry);
        return entry;
    }
    @Override public void close() throws IOException { store.close(); }
}
