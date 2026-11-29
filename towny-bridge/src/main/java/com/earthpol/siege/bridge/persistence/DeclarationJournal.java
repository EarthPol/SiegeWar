package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.bridge.api.TownySiegeApi;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** A durable target reservation precedes the live capture, preventing parallel declarations. */
public final class DeclarationJournal implements AutoCloseable {
    public enum Status { CAPTURING, QUEUED, ACCEPTED, REJECTED, COMPLETE, FAILED, RECONCILIATION_REQUIRED }
    public record Job(TownySiegeApi.Declaration intent, String intentHash, TownySiegeApi.TypeDefinition type,
                      Protocol.Actor actor, Status status, Protocol.Definition definition,
                      String artifactPath, String artifactSha, String error, NativeSiegeTerms nativeTerms) {}
    private final AtomicJsonStore<Job> store;
    private final Map<UUID, Job> jobs;
    public DeclarationJournal(Path directory) throws IOException {
        store = new AtomicJsonStore<>(directory, Job.class);
        try {
            jobs = new LinkedHashMap<>(store.loadAll());
            for (Job job : List.copyOf(jobs.values()))
                if (job.status() == Status.CAPTURING) update(job.intent().declarationId(), Status.RECONCILIATION_REQUIRED,
                        "Capture process interrupted; original artifacts retained for operator inspection");
        } catch (IOException | RuntimeException error) { store.close(); throw error; }
    }
    public synchronized Job reserve(TownySiegeApi.Declaration intent, TownySiegeApi.TypeDefinition type, Protocol.Actor actor) throws IOException {
        return reserve(intent, type, actor, null);
    }
    public synchronized Job reserve(TownySiegeApi.Declaration intent, TownySiegeApi.TypeDefinition type,
                                    Protocol.Actor actor, NativeSiegeTerms nativeTerms) throws IOException {
        Job existing = jobs.get(intent.declarationId());
        String hash = Protocol.fingerprint(intent);
        if (existing != null) {
            if (!existing.intentHash().equals(hash)) throw new IllegalArgumentException("Declaration ID already has different intent");
            return existing;
        }
        if (jobs.values().stream().anyMatch(job -> job.intent().townId().equals(intent.townId()) && holdsTarget(job.status())))
            throw new IllegalStateException("Target town already has a pending or active declaration");
        return save(new Job(intent, hash, type, actor, Status.CAPTURING, null, null, null, "", nativeTerms));
    }
    public synchronized Job captured(UUID id, Protocol.Definition definition, Path artifact, String sha) throws IOException {
        Job job = require(id);
        return save(new Job(job.intent(), job.intentHash(), job.type(), job.actor(), Status.QUEUED,
                definition, artifact.toAbsolutePath().toString(), sha, "", job.nativeTerms()));
    }
    public synchronized Job update(UUID id, Status status, String error) throws IOException {
        Job job = require(id);
        return save(new Job(job.intent(), job.intentHash(), job.type(), job.actor(), status,
                job.definition(), job.artifactPath(), job.artifactSha(), error, job.nativeTerms()));
    }
    public synchronized Job get(UUID id) { return jobs.get(id); }
    public synchronized List<Job> all() { return List.copyOf(jobs.values()); }
    private static boolean holdsTarget(Status status) {
        return status != Status.REJECTED && status != Status.COMPLETE && status != Status.FAILED;
    }
    private Job require(UUID id) { Job job = jobs.get(id); if (job == null) throw new IllegalArgumentException("Unknown declaration"); return job; }
    private Job save(Job job) throws IOException { store.save(job.intent().declarationId(), job); jobs.put(job.intent().declarationId(), job); return job; }
    @Override public void close() throws IOException { store.close(); }
}
