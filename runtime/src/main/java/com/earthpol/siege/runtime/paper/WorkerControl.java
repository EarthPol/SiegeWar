package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.control.ReportProgress;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Outbound-only authenticated control; transport failures never end an authorized battle. */
public final class WorkerControl implements AutoCloseable {
    private final JavaPlugin plugin;
    private final InstanceManager manager;
    private final String workerId;
    private final String region;
    private final ControlClient client;
    private final Path artifacts;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "siege-worker-control");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<UUID, WorkerState> states = new ConcurrentHashMap<>();
    // Accessed only by the control I/O executor; a restart must publish a fresh initial report.
    private final Map<UUID, Protocol.WorkerReport> acceptedReports = new LinkedHashMap<>();
    private final Set<CompletableFuture<?>> paperRequests = ConcurrentHashMap.newKeySet();
    private AtomicJsonStore<WorkerState> store;
    private volatile boolean closed;
    private volatile boolean initialized;
    private String lastError;
    private long nextReportAtMillis;

    public WorkerControl(JavaPlugin plugin, InstanceManager manager) {
        this.plugin = plugin;
        this.manager = manager;
        workerId = setting("SIEGE_WORKER_ID", "worker.id");
        region = setting("SIEGE_WORKER_REGION", "worker.region");
        if (!workerId.matches("[A-Za-z0-9_-]{1,64}") || !region.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("Worker identity and region must be configured");
        String tokenVariable = plugin.getConfig().getString("worker.token-environment", "SIEGE_WORKER_TOKEN");
        String token = System.getenv(tokenVariable);
        if (token == null || token.isBlank()) throw new IllegalArgumentException("Worker authentication environment variable is missing");
        client = new ControlClient(URI.create(plugin.getConfig().getString("worker.coordinator-url", "http://127.0.0.1:8081/")), token);
        artifacts = plugin.getDataFolder().toPath().resolve("worker-artifacts").toAbsolutePath().normalize();
    }

    public void start() {
        io.execute(() -> {
            try {
                store = new AtomicJsonStore<>(plugin.getDataFolder().toPath().resolve("worker-control"), WorkerState.class);
                Files.createDirectories(artifacts);
                for (var entry : store.loadAll().entrySet()) {
                    WorkerState state = entry.getValue();
                    if (!entry.getKey().equals(state.siegeId()) || !workerId.equals(state.workerId()) || !region.equals(state.region()))
                        throw new IOException("Persisted worker ownership does not match configured identity/region");
                    states.put(entry.getKey(), state);
                }
                paper(() -> {
                    states.values().forEach(state -> {
                        if (state.assignment() != null) manager.definition(state.assignment().definition());
                    });
                    return CompletableFuture.completedFuture(null);
                }).get();
                initialized = true;
                long millis = Math.max(100, plugin.getConfig().getLong("worker.poll-millis", 250));
                io.scheduleWithFixedDelay(this::poll, 0, millis, TimeUnit.MILLISECONDS);
                plugin.getLogger().info("Coordinator worker enabled: " + workerId + " in " + region);
            } catch (Exception exception) {
                warning("Worker control initialization failed; commands remain blocked: " + reason(exception));
            }
        });
    }

    public boolean controlled(UUID siegeId) {
        WorkerState state = states.get(siegeId);
        return !initialized || state != null && state.assignment() != null;
    }

    public boolean executionReady() { return initialized && !closed; }

    private void poll() {
        if (closed || !initialized) return;
        try {
            if (!paper(() -> CompletableFuture.completedFuture(manager.ready())).get()) return;
            Protocol.Response response = call(Protocol.request(UUID.randomUUID(), "POLL", null, -1,
                    Protocol.Actor.system(workerId), null));
            Protocol.WorkerCommands commands = Protocol.read(response, Protocol.WorkerCommands.class);
            for (Protocol.WorkerCommand command : commands.commands()) {
                if (closed) return;
                process(command);
            }
            long now = System.currentTimeMillis();
            if (!commands.commands().isEmpty() || now >= nextReportAtMillis) {
                nextReportAtMillis = now + 1_000;
                for (WorkerState state : new ArrayList<>(states.values())) {
                    if (closed) return;
                    if (state.assignment() != null) report(state);
                }
            }
            lastError = null;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        } catch (Exception exception) {
            warning("Worker control waiting for retry: " + reason(exception));
        }
    }

    private void process(Protocol.WorkerCommand command) throws Exception {
        String hash = Protocol.fingerprint(command);
        WorkerState previous = states.getOrDefault(command.siegeId(),
                new WorkerState(command.siegeId(), workerId, region, null, Map.of()));
        Processed existing = previous.commands().get(command.commandId());
        if (existing != null) {
            if (!Protocol.matchesFingerprint(command, existing.payloadHash())) {
                acknowledge(command, new Protocol.WorkerAck(command.commandId(), command.epoch(), false, "IDENTITY_CONFLICT"));
                return;
            }
            if (existing.ack() != null) { acknowledge(command, existing.ack()); return; }
        }

        Protocol.Assignment assignment = previous.assignment();
        String validationError = null;
        try {
            if (Set.of("PROVISION", "CANCEL", "DECIDE").contains(command.type())) {
                Protocol.Assignment proposed = switch (command.type()) {
                    case "PROVISION" -> command.body(Protocol.Assignment.class);
                    case "CANCEL" -> command.body(Protocol.CancellationCommand.class).assignment();
                    default -> command.body(Protocol.VictoryCommand.class).assignment();
                };
                if (!command.siegeId().equals(proposed.definition().siegeId()) || command.epoch() != proposed.epoch()
                        || !workerId.equals(proposed.workerId()) || !region.equals(proposed.regionId()))
                    throw new IllegalArgumentException("Assignment identity/region/epoch mismatch");
                if (assignment != null && (!assignment.definition().equals(proposed.definition())
                        || !assignment.regionId().equals(proposed.regionId()) || !assignment.workerId().equals(proposed.workerId())
                        || assignment.epoch()!=proposed.epoch()))
                    throw new IllegalArgumentException("Assignment replacement requires explicit fencing/recovery");
                assignment = proposed;
            } else if (assignment == null || assignment.epoch() != command.epoch()) {
                throw new IllegalArgumentException("No matching persisted assignment epoch");
            }
        } catch (RuntimeException exception) { validationError = reason(exception); }

        Map<UUID, Processed> pending = new LinkedHashMap<>(previous.commands());
        pending.put(command.commandId(), new Processed(hash, null));
        WorkerState current = new WorkerState(command.siegeId(), workerId, region, assignment, pending);
        save(current); // Assignment and command identity are durable before gameplay changes.
        String error = validationError;
        if (error == null) {
            try {
                switch (command.type()) {
                    case "PROVISION" -> provision(current.assignment());
                    case "CANCEL" -> paper(() -> manager.cancel(command.body(Protocol.CancellationCommand.class))).get();
                    case "DECIDE" -> paper(() -> manager.decide(command.body(Protocol.VictoryCommand.class))).get();
                    case "CLEANUP" -> {
                        Protocol.CleanupTicket ticket = command.body(Protocol.CleanupTicket.class);
                        if (ticket.epoch() != command.epoch()) throw new IllegalArgumentException("Cleanup epoch mismatch");
                        paper(() -> manager.deleteFinished(command.siegeId(), ticket)).get();
                    }
                    case "CONTEXT" -> paper(()->manager.context(command.body(com.earthpol.siege.towny.TownyContext.Projection.class),null)).get();
                    case "GRANT" -> {
                        var update=command.body(Protocol.GrantUpdate.class);
                        if(update.context()!=null)paper(()->manager.context(update.context(),null)).get();
                        mutate(command, managed -> managed.engine().grant(update.grant()));
                    }
                    case "ADMIT" -> {
                        var admission = command.body(Protocol.Admission.class);
                        if (admission.context() != null) paper(() -> manager.context(admission.context(), null)).get();
                        mutate(command, managed -> managed.engine().grantAll(admission.grants()));
                    }
                    case "AUTHORIZE" -> {
                        var authorization = command.body(Protocol.BattleAuthorization.class);
                        paper(()->{
                            var managed=manager.byId(command.siegeId()).orElseThrow();
                            managed.engine().validateAuthorization(authorization.plan(),authorization.grants());
                            var context=authorization.context()==null?manager.townyContext(command.siegeId()).orElse(null):authorization.context();
                            return manager.context(context,authorization.plan().battleId());
                        }).get();
                        mutate(command,managed->managed.engine().authorize(authorization.plan(),authorization.grants()));
                    }
                    case "RECOVER" -> mutate(command, managed -> {
                        SiegeEngine.State state = managed.engine().snapshot();
                        if (state.phase() == SiegeEngine.Phase.RECOVERY_REQUIRED)
                            managed.engine().recover(System.currentTimeMillis());
                        else if (state.phase() == SiegeEngine.Phase.PREPARATION || state.phase() == SiegeEngine.Phase.INTERMISSION) {
                            // An explicitly authorized retry may follow a corrected world-load failure.
                            // mutate() already requires its original healthy, loaded READY instance.
                        }
                        else if (existing == null || !(state.phase() == SiegeEngine.Phase.BATTLE
                                || state.phase() == SiegeEngine.Phase.RETURN_ONLY
                                || state.phase() == SiegeEngine.Phase.INTERMISSION && state.battle() != null
                                && state.results().stream().anyMatch(result -> result.battleId().equals(state.battle().battleId()))))
                            throw new IllegalStateException("Instance does not require recovery");
                        // A pending receipt may replay after the recovered checkpoint was saved.
                    });
                    default -> throw new IllegalArgumentException("Unsupported worker command: " + command.type());
                }
            } catch (InterruptedException exception) { throw exception; }
            catch (Exception exception) { error = reason(exception); }
        }
        Protocol.WorkerAck ack = new Protocol.WorkerAck(command.commandId(), command.epoch(), error == null, error);
        Map<UUID, Processed> completed = new LinkedHashMap<>(current.commands());
        completed.put(command.commandId(), new Processed(hash, ack));
        save(new WorkerState(current.siegeId(), workerId, region, current.assignment(), completed));
        acknowledge(command, ack);
    }

    private void provision(Protocol.Assignment assignment) throws Exception {
        var definition = assignment.definition();
        var snapshot = definition.snapshot();
        if (snapshot.byteLength() > plugin.getConfig().getLong("worker.maximum-artifact-bytes", 67_108_864)
                || snapshot.bounds().blocks() > plugin.getConfig().getLong("worker.maximum-snapshot-blocks", 4_000_000))
            throw new IllegalArgumentException("Declaration artifact exceeds worker limits");
        Path artifact = artifacts.resolve(snapshot.snapshotId() + ".nbt");
        client.download(snapshot.sha256(), artifact, snapshot.byteLength());
        if (Files.size(artifact) != snapshot.byteLength()) throw new IOException("Artifact length differs from declaration");
        var bounds = snapshot.bounds();
        StructureProvision request = new StructureProvision(definition.siegeId(), snapshot.snapshotId(), definition.rules(),
                artifact, snapshot.sha256(), bounds.minX(), bounds.minY(), bounds.minZ(),
                Math.addExact(bounds.minX(), bounds.sizeX() - 1), Math.addExact(bounds.minY(), bounds.sizeY() - 1),
                Math.addExact(bounds.minZ(), bounds.sizeZ() - 1), definition.bannerX(), definition.bannerY(), definition.bannerZ(),
                definition.captureRadius(), definition.minimumHeightOffset(), definition.worldSize());
        paper(()->{
            manager.definition(definition);
            var context=assignment.context()==null?definition.context():assignment.context();
            return manager.context(context,null);
        }).get();
        paper(() -> {
            manager.definition(definition);
            return manager.provision(request);
        }).get();
    }

    private void mutate(Protocol.WorkerCommand command, java.util.function.Consumer<InstanceManager.Managed> operation) throws Exception {
        paper(() -> {
            var managed = manager.byId(command.siegeId()).orElseThrow(() -> new IllegalStateException("Assigned instance is missing"));
            if (managed.failed() || managed.world() == null || managed.metadata().provisioning() != InstanceRecord.Provisioning.READY)
                throw new IllegalStateException("Assigned instance is not ready");
            operation.accept(managed);
            return manager.changed(managed);
        }).get();
    }

    private void report(WorkerState state) throws Exception {
        Protocol.WorkerReport baseline = acceptedReports.get(state.siegeId());
        ReportSubmission submission = paper(() -> {
            var managed = manager.byId(state.siegeId()).orElse(null);
            if (managed == null) return CompletableFuture.completedFuture(null);
            if (managed.metadata().provisioning() == InstanceRecord.Provisioning.DELETED)
                return CompletableFuture.completedFuture(null);
            SiegeEngine.State snapshot = managed.engine().snapshot();
            if (managed.metadata().provisioning() == InstanceRecord.Provisioning.DELETION_PENDING)
                return CompletableFuture.completedFuture(new ReportSubmission(null, snapshot.revision(), null));
            Protocol.RuntimeStatus status;
            if (managed.failed() || managed.metadata().provisioning() == InstanceRecord.Provisioning.FAILED)
                status = Protocol.RuntimeStatus.FAILED;
            else if (managed.metadata().provisioning() == InstanceRecord.Provisioning.CANCELLED)
                status = Protocol.RuntimeStatus.RETURN_ONLY;
            else if (managed.metadata().provisioning() != InstanceRecord.Provisioning.READY)
                status = Protocol.RuntimeStatus.PROVISIONING;
            else status = switch (snapshot.phase()) {
                case BATTLE -> Protocol.RuntimeStatus.ACTIVE;
                case RETURN_ONLY -> Protocol.RuntimeStatus.RETURN_ONLY;
                case RECOVERY_REQUIRED -> Protocol.RuntimeStatus.RECOVERY_REQUIRED;
                default -> snapshot.battlesCompleted() > 0 ? Protocol.RuntimeStatus.ACTIVE : Protocol.RuntimeStatus.READY;
            };
            Protocol.WorkerReport value = new Protocol.WorkerReport(state.assignment().epoch(), status,
                    managed.failed() ? "Local instance is frozen; recovery required" : null,
                    status == Protocol.RuntimeStatus.FAILED ? null : snapshot);
            var decision = managed.victoryDecision();
            ReportSubmission submitted = new ReportSubmission(value, snapshot.revision(),
                    decision != null && status == Protocol.RuntimeStatus.RETURN_ONLY ? decision.decisionId() : null);
            if (managed.failed() || !ReportProgress.requiresReport(baseline, value))
                return CompletableFuture.completedFuture(submitted);
            return manager.changed(managed).thenApply(ignored -> submitted);
        }).get();
        if (submission == null) return;
        if (submission.report() == null) { requestCleanup(state); return; }
        Protocol.WorkerReport report = submission.report();
        if (!ReportProgress.requiresReport(acceptedReports.get(state.siegeId()), report)) {
            if (report.status() == Protocol.RuntimeStatus.RETURN_ONLY) requestCleanup(state);
            return;
        }
        String identity = "report:" + workerId + ":" + state.siegeId() + ":" + state.assignment().epoch() + ":"
                + report.status() + ":" + submission.sourceRevision() + ":" + state.commands().size();
        UUID decision = submission.decisionId();
        Protocol.Response response = client.call(Protocol.request(UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)),
                decision == null ? "REPORT" : "REPORT_DECISION", state.siegeId(), -1, Protocol.Actor.system(workerId),
                decision == null ? report : new Protocol.VictoryReport(decision, report)));
        if (!response.accepted()) {
            // A cleanup permit can precede local unload (or survive a worker restart). It seals reports,
            // but a failed attempt must still request another cleanup command rather than get stuck here.
            if (report.status() == Protocol.RuntimeStatus.RETURN_ONLY && response.code().equals("CLOSED")) {
                requestCleanup(state); return;
            }
            throw new IOException(response.code() + ": " + response.message());
        }
        acceptedReports.put(state.siegeId(), report);
        if (report.status() == Protocol.RuntimeStatus.RETURN_ONLY) requestCleanup(state);
    }

    private void requestCleanup(WorkerState state) throws Exception {
        Protocol.Response response = client.call(Protocol.request(UUID.randomUUID(), "CLEANUP_REQUEST", state.siegeId(), -1,
                Protocol.Actor.system(workerId), new Protocol.CleanupRequest(state.assignment().epoch())));
        if (!response.accepted() && !Set.of("CUSTODY_PENDING", "SETTLEMENT_PENDING", "NOT_READY").contains(response.code()))
            throw new IOException(response.code() + ": " + response.message());
    }

    private void acknowledge(Protocol.WorkerCommand command, Protocol.WorkerAck ack) throws Exception {
        call(Protocol.request(UUID.randomUUID(), "ACK", command.siegeId(), -1, Protocol.Actor.system(workerId), ack));
    }

    private Protocol.Response call(Protocol.Request request) throws Exception {
        Protocol.Response response = client.call(request);
        if (!response.accepted()) throw new IOException(response.code() + ": " + response.message());
        return response;
    }

    private void save(WorkerState state) throws IOException {
        store.save(state.siegeId(), state);
        states.put(state.siegeId(), state);
    }

    private <T> CompletableFuture<T> paper(Supplier<CompletableFuture<T>> operation) {
        CompletableFuture<T> result = new CompletableFuture<>();
        paperRequests.add(result);
        if (closed || !plugin.isEnabled()) result.completeExceptionally(new IllegalStateException("Worker is stopping"));
        else com.earthpol.siege.transfer.paper.BackendScheduler.global(plugin, () -> {
            if (closed) { result.completeExceptionally(new IllegalStateException("Worker is stopping")); return; }
            try { operation.get().whenComplete((value, error) -> {
                if (error == null) result.complete(value); else result.completeExceptionally(error);
            }); }
            catch (Exception exception) { result.completeExceptionally(exception); }
        });
        result.whenComplete((ignored, error) -> paperRequests.remove(result));
        return result;
    }

    private String setting(String environment, String key) {
        String value = System.getenv(environment);
        return value == null || value.isBlank() ? plugin.getConfig().getString(key, "") : value;
    }

    private void warning(String message) {
        if (!message.equals(lastError)) { plugin.getLogger().warning(message); lastError = message; }
    }

    private static String reason(Throwable error) {
        while (error.getCause() != null && error.getCause() != error) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    @Override public void close() {
        closed = true;
        paperRequests.forEach(request -> request.completeExceptionally(new IllegalStateException("Worker is stopping")));
        io.shutdownNow();
        try {
            if (!io.awaitTermination(5, TimeUnit.SECONDS)) plugin.getLogger().warning("Worker request remains pending for restart recovery");
            if (store != null) store.close();
        } catch (IOException exception) { plugin.getLogger().warning("Cannot close worker receipts: " + reason(exception)); }
        catch (InterruptedException exception) { Thread.currentThread().interrupt(); }
    }

    private record Processed(String payloadHash, Protocol.WorkerAck ack) {}
    private record ReportSubmission(Protocol.WorkerReport report, long sourceRevision, UUID decisionId) {}
    private record WorkerState(UUID siegeId, String workerId, String region, Protocol.Assignment assignment,
                               Map<UUID, Processed> commands) {
        private WorkerState { commands = Map.copyOf(commands); }
    }
}
