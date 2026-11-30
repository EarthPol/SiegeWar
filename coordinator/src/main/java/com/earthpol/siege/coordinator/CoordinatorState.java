package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import com.earthpol.siege.towny.TownyContext;
import com.google.gson.JsonParseException;
import com.google.gson.annotations.SerializedName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Every mutation and its idempotency receipt commit in the same atomically replaced ledger. */
final class CoordinatorState implements AutoCloseable {
    private static final UUID LEDGER_ID = UUID.fromString("094d4b24-5b4a-41d2-a2c5-4a5c712c1bb8");
    private final AtomicJsonStore<Ledger> store;
    private final ArtifactStore artifacts;
    private final CustodyState custody;
    private final Map<String, CoordinatorConfig.Worker> regions = new LinkedHashMap<>();
    // Published records are immutable after commit; writers mutate only their private copy.
    private volatile Ledger ledger;

    CoordinatorState(CoordinatorConfig config, ArtifactStore artifacts) throws IOException {
        this.artifacts = artifacts;
        config.workers().forEach(worker -> regions.put(worker.region(), worker));
        this.store = new AtomicJsonStore<>(config.dataDirectory().resolve("ledger"), Ledger.class,
                AtomicJsonStore.Validation.EXCLUSIVE_OWNER);
        try {
            this.ledger = store.load(LEDGER_ID).orElseGet(Ledger::new);
            if (ledger.sieges == null || ledger.receipts == null || ledger.queue == null) {
                throw new IOException("Coordinator ledger is incomplete; recovery is required");
            }
            // Legacy queue payloads are JsonElements, so typed Projection adapters cannot reach them.
            // Normalize once after checksum validation, retaining command IDs, facts and ACKs.
            boolean migration = ledger.receipts.values().stream().anyMatch(receipt -> receipt.snapshot().legacy())
                    || ledger.sieges.values().stream().anyMatch(siege -> siege.lastReportReceipt != null
                    && siege.lastReportReceipt.snapshot().legacy());
            for (var queued : ledger.queue.entrySet()) {
                QueueEntry entry = queued.getValue();
                Protocol.WorkerCommand command = entry.command;
                var payload = Protocol.compactProjections(command.payload()).getAsJsonObject();
                if (!payload.equals(command.payload())) migration = true;
                QueueEntry compact = new QueueEntry(entry.workerId, new Protocol.WorkerCommand(command.commandId(),
                        command.siegeId(), command.epoch(), command.type(), payload));
                compact.acknowledgment = entry.acknowledgment;
                queued.setValue(compact);
            }
            // Format-only migration is durable before accepting traffic, including all-closed ledgers.
            // It retains command IDs, response JSON and siege revisions; no gameplay RPC is invented.
            if (migration) store.save(LEDGER_ID, ledger);
            this.custody = new CustodyState(config);
        } catch (IOException | RuntimeException exception) {
            store.close();
            throw exception;
        }
    }

    Protocol.Response handle(ControlAuth.Principal principal, Protocol.Request request) throws IOException {
        if (request.type().equals("CUSTODY_ROUTE")) return custody.route(principal, request);
        // BEGIN checks gameplay grants. Discard checks an immutable closed siege under the same lock.
        // Other ownership phases do not wait for unrelated gameplay-ledger writes.
        if (request.type().startsWith("CUSTODY_") && !request.type().equals("CUSTODY_BEGIN")
                && !request.type().equals("CUSTODY_DISCARD_PREPARE") && !request.type().equals("CUSTODY_DISCARD_COMMIT")
                && !request.type().equals("CUSTODY_DISCARD_ABORT"))
            return custody.handle(principal, request, null);
        if (List.of("LIST", "GET", "GET_RUNTIME", "GET_ADMISSION", "POLL", "REGIONS").contains(request.type())) {
            if (principal.role() == ControlAuth.Role.PROXY)
                return Protocol.Response.error("FORBIDDEN", "Proxy credentials only authorize custody route queries", 0);
            Ledger observed = ledger;
            try {
                return query(observed, principal, request);
            } catch (Rejection rejection) {
                return Protocol.Response.error(rejection.code, rejection.getMessage(), revision(observed, request.siegeId()));
            } catch (IllegalArgumentException | JsonParseException | NullPointerException exception) {
                return Protocol.Response.error("INVALID", "Query body is invalid for this operation", revision(observed, request.siegeId()));
            }
        }
        return mutate(principal, request);
    }

    private synchronized Protocol.Response mutate(ControlAuth.Principal principal, Protocol.Request request) throws IOException {
        if (request.type().equals("CUSTODY_DISCARD_PREPARE") || request.type().equals("CUSTODY_DISCARD_COMMIT")
                || request.type().equals("CUSTODY_DISCARD_ABORT"))
            return custody.handle(principal, request, id -> {
                SiegeRecord siege = ledger.sieges.get(id);
                return siege == null ? null : new CustodyState.SiegeAccess(siege.view(), List.of());
            });
        if (request.type().equals("CUSTODY_BEGIN")) return custody.handle(principal, request, id -> {
            SiegeRecord siege = ledger.sieges.get(id);
            if (siege == null) return null;
            List<SiegeEngine.Grant> grants = new ArrayList<>();
            siege.authorizedBattles.values().forEach(battle -> grants.addAll(battle.grants()));
            ledger.queue.values().stream().filter(entry -> entry.command.siegeId().equals(id)).forEach(entry -> {
                if (entry.command.type().equals("GRANT")) grants.add(entry.command.body(Protocol.GrantUpdate.class).grant());
                else if (entry.command.type().equals("ADMIT")) grants.addAll(entry.command.body(Protocol.Admission.class).grants());
            });
            return new CustodyState.SiegeAccess(siege.view(), grants);
        });
        if (principal.role() == ControlAuth.Role.PROXY)
            return Protocol.Response.error("FORBIDDEN", "Proxy credentials only authorize custody route queries", 0);
        if (request.type().equals("REPORT") || request.type().equals("REPORT_DECISION")) {
            return report(principal, request);
        }
        String principalId = principal.role() == ControlAuth.Role.TOWNY ? "towny" : "worker:" + principal.workerId();
        String key = principalId + ":" + request.commandId();
        CommandReceipt prior = ledger.receipts.get(key);
        if (prior != null) {
            return Protocol.matchesFingerprint(request, prior.fingerprint()) ? prior.response()
                    : Protocol.Response.error("CONFLICT", "Command identity was already used with different content",
                    revision(request.siegeId()));
        }
        Protocol.Response pendingCleanup = pendingCleanup(principal, request);
        if (pendingCleanup != null) return pendingCleanup;
        String fingerprint = Protocol.fingerprint(request);
        Ledger next = copyLedger();
        Protocol.Response response;
        try {
            response = apply(next, principal, request);
        } catch (Rejection rejection) {
            next = copyLedger();
            response = Protocol.Response.error(rejection.code, rejection.getMessage(), revision(request.siegeId()));
        } catch (IllegalArgumentException | JsonParseException | NullPointerException exception) {
            next = copyLedger();
            response = Protocol.Response.error("INVALID", "Command body is invalid for this operation",
                    revision(request.siegeId()));
        }
        next.receipts.put(key, new CommandReceipt(fingerprint, response));
        store.save(LEDGER_ID, next);
        ledger = next;
        return response;
    }

    /** Expected worker polling is an observation, not another permanent receipt and ledger rewrite. */
    private Protocol.Response pendingCleanup(ControlAuth.Principal principal, Protocol.Request request) throws IOException {
        if (!request.type().equals("CLEANUP_REQUEST")) return null;
        try {
            if (request.expectedRevision() < -1) return null;
            SiegeRecord siege = requireSiege(ledger, request.siegeId());
            checkVisibility(principal, siege);
            if (request.expectedRevision() >= 0 && request.expectedRevision() != siege.revision) return null;
            requireRole(principal, ControlAuth.Role.WORKER);
            Protocol.CleanupRequest cleanup = Protocol.body(request, Protocol.CleanupRequest.class);
            requireAssignment(principal, siege, cleanup.epoch());
            if (siege.cleanupStatus() == Protocol.CleanupStatus.DELETED) return null;
            // Called only from mutate(), under the same writer monitor as permit issuance.
            // apply() retains its final check and atomic accepted-command receipt.
            requireCleanupReady(siege);
        } catch (Rejection rejection) {
            if (rejection.code.equals("SETTLEMENT_PENDING") || rejection.code.equals("CUSTODY_PENDING"))
                return Protocol.Response.error(rejection.code, rejection.getMessage(), revision(request.siegeId()));
        } catch (IllegalArgumentException | JsonParseException | NullPointerException invalid) {
            // Preserve normal validation and durable rejection semantics for malformed or unauthorized requests.
        }
        return null;
    }

    private Protocol.Response report(ControlAuth.Principal principal, Protocol.Request request) throws IOException {
        try {
            requireRole(principal, ControlAuth.Role.WORKER);
            SiegeRecord current = requireSiege(ledger, request.siegeId());
            Protocol.VictoryReport decisionReport = request.type().equals("REPORT_DECISION")
                    ? Protocol.body(request, Protocol.VictoryReport.class) : null;
            Protocol.WorkerReport report = decisionReport == null
                    ? Protocol.body(request, Protocol.WorkerReport.class) : decisionReport.report();
            requireAssignment(principal, current, report.epoch());
            if (current.cleanupStatus() == Protocol.CleanupStatus.DELETION_PENDING
                    || current.cleanupStatus() == Protocol.CleanupStatus.DELETED) {
                throw reject("CLOSED", "Cleanup authorization cannot be reversed by runtime reports");
            }
            if (request.expectedRevision() < -1) throw reject("INVALID", "Invalid expected revision");
            UUID reportedDecision = decisionReport == null ? null : decisionReport.decisionId();
            if (reportedDecision != null && (current.victoryDecision == null
                    || !current.victoryDecision.decisionId().equals(reportedDecision)
                    || report.status() != Protocol.RuntimeStatus.RETURN_ONLY
                    || !decisionAcknowledged(ledger, current)))
                throw reject("INVALID", "Sealed victory report does not match the acknowledged Towny decision");
            if (reportedDecision == null && current.victoryDecision != null && decisionAcknowledged(ledger, current)
                    && report.status() == Protocol.RuntimeStatus.RETURN_ONLY)
                throw reject("INVALID", "Terminal report must identify the acknowledged victory decision");
            long runtimeRevision = report.state() != null ? report.state().revision()
                    : current.runtimeState != null ? current.runtimeState.revision() : -1;
            ReportReceipt previous = current.lastReportReceipt;
            if (previous != null && previous.epoch() == report.epoch() && previous.runtimeRevision() == runtimeRevision
                    && previous.status() == report.status()) {
                // State equality respects set semantics after a different JVM orders UUIDs/scopes differently.
                boolean identical = Objects.equals(previous.error(), report.error())
                        && previous.stateSupplied() == (report.state() != null)
                        && (report.state() == null || report.state().equals(current.runtimeState));
                return identical ? previous.response()
                        : Protocol.Response.error("CONFLICT", "Runtime report conflicts at its existing revision", current.revision);
            }
            if (request.expectedRevision() >= 0 && request.expectedRevision() != current.revision) {
                throw reject("REVISION_CONFLICT", "Siege revision changed; observe the current record");
            }
            Ledger next = copyLedger();
            SiegeRecord siege = requireSiege(next, request.siegeId());
            applyReport(siege, report, reportedDecision);
            siege.revision++;
            Protocol.Response response = Protocol.Response.ok(siege.revision,
                    new Protocol.RuntimeView(siege.epoch, siege.lifecycle, siege.runtimeState));
            siege.lastReportReceipt = new ReportReceipt(report.epoch(), runtimeRevision, report.status(), report.error(),
                    report.state() != null, response);
            store.save(LEDGER_ID, next);
            ledger = next;
            return response;
        } catch (Rejection rejection) {
            return Protocol.Response.error(rejection.code, rejection.getMessage(), revision(request.siegeId()));
        } catch (IllegalArgumentException | JsonParseException | NullPointerException exception) {
            return Protocol.Response.error("INVALID", "Runtime report body is invalid", revision(request.siegeId()));
        }
    }

    synchronized boolean mayDownload(ControlAuth.Principal principal, String hash) {
        return principal.role() == ControlAuth.Role.TOWNY || principal.role() == ControlAuth.Role.WORKER && ledger.sieges.values().stream()
                .anyMatch(siege -> principal.workerId().equals(siege.workerId)
                        && siege.cleanupStatus() != Protocol.CleanupStatus.DELETION_PENDING
                        && siege.cleanupStatus() != Protocol.CleanupStatus.DELETED
                        && hash.equals(siege.definition.snapshot().sha256()));
    }

    ChatRelay.Owner chatOwner(UUID playerId) { return custody.chatOwner(playerId); }

    private Protocol.Response query(Ledger observed, ControlAuth.Principal principal, Protocol.Request request) {
        return switch (request.type()) {
            case "REGIONS" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                yield Protocol.Response.ok(0, new Protocol.Regions(List.copyOf(regions.keySet())));
            }
            case "LIST" -> Protocol.Response.ok(0, new Protocol.SiegeViews(observed.sieges.values().stream()
                    .filter(siege -> principal.role() == ControlAuth.Role.TOWNY || principal.workerId().equals(siege.workerId))
                    .map(SiegeRecord::view).toList()));
            case "GET", "GET_RUNTIME" -> {
                SiegeRecord siege = requireSiege(observed, request.siegeId());
                checkVisibility(principal, siege);
                yield Protocol.Response.ok(siege.revision, request.type().equals("GET_RUNTIME")
                        ? new Protocol.RuntimeView(siege.epoch, siege.lifecycle, siege.runtimeState) : siege.view());
            }
            case "GET_ADMISSION" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                SiegeRecord siege = requireSiege(observed, request.siegeId());
                Protocol.AdmissionQuery query = Protocol.body(request, Protocol.AdmissionQuery.class);
                if (query.epoch() != siege.epoch) throw reject("STALE_ASSIGNMENT", "Admission assignment epoch changed");
                QueueEntry entry = observed.queue.get(query.commandId());
                if (entry == null || !entry.command.siegeId().equals(request.siegeId()))
                    throw reject("NOT_FOUND", "Admission command was not found for this siege");
                if (!entry.command.type().equals("ADMIT")) throw reject("INVALID", "Command is not an admission");
                if (entry.command.epoch() != siege.epoch || !Objects.equals(entry.workerId, siege.workerId))
                    throw reject("STALE_ASSIGNMENT", "Admission no longer belongs to this worker assignment");
                // Read only the grant IDs. Parsing the full immutable context would put metadata work back on entry.
                List<UUID> grants = entry.command.payload().getAsJsonArray("grants").asList().stream()
                        .map(value -> UUID.fromString(value.getAsJsonObject().get("grantId").getAsString())).toList();
                Protocol.WorkerAck acknowledgment = entry.acknowledgment;
                yield Protocol.Response.ok(siege.revision, new Protocol.AdmissionStatus(siege.epoch, siege.lifecycle,
                        acknowledgment != null, acknowledgment != null && acknowledgment.succeeded(),
                        acknowledgment == null ? null : acknowledgment.error(), grants));
            }
            case "POLL" -> {
                requireRole(principal, ControlAuth.Role.WORKER);
                yield Protocol.Response.ok(0, new Protocol.WorkerCommands(observed.queue.values().stream()
                        .filter(entry -> entry.acknowledgment == null && principal.workerId().equals(entry.workerId))
                        .filter(entry -> deliverable(observed, entry))
                        .map(entry -> entry.command).toList()));
            }
            default -> throw reject("INVALID", "Unsupported query");
        };
    }

    private Protocol.Response apply(Ledger next, ControlAuth.Principal principal, Protocol.Request request) throws IOException {
        if (request.expectedRevision() < -1) {
            throw reject("INVALID", "Expected revision must be nonnegative or -1 for observation-based validation");
        }
        if (request.type().equals("DECLARE")) {
            requireRole(principal, ControlAuth.Role.TOWNY);
            Protocol.Definition definition = Protocol.body(request, Protocol.Definition.class);
            if (!Objects.equals(request.siegeId(), definition.siegeId())) {
                throw reject("INVALID", "Declared siege identity does not match its command");
            }
            if (next.sieges.containsKey(definition.siegeId())) {
                throw reject("CONFLICT", "Siege was already declared");
            }
            if (request.expectedRevision() > 0) {
                throw reject("REVISION_CONFLICT", "An undeclared siege has revision zero");
            }
            Path artifact;
            try {
                artifact = artifacts.require(definition.snapshot().sha256());
            } catch (ArtifactStore.ArtifactException exception) {
                if (exception.status() == 404) {
                    throw reject("INVALID", "Declaration requires an uploaded immutable snapshot artifact");
                }
                throw exception;
            }
            if (Files.size(artifact) != definition.snapshot().byteLength()) {
                throw reject("INVALID", "Snapshot length differs from the uploaded immutable artifact");
            }
            SiegeRecord created = new SiegeRecord(definition);
            next.sieges.put(definition.siegeId(), created);
            return Protocol.Response.ok(created.revision, created.view());
        }
        SiegeRecord siege = requireSiege(next, request.siegeId());
        checkVisibility(principal, siege);
        if (request.expectedRevision() >= 0 && request.expectedRevision() != siege.revision) {
            throw reject("REVISION_CONFLICT", "Siege revision changed; observe the current record");
        }
        switch (request.type()) {
            case "CONTEXT" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                if (request.expectedRevision() < 0)
                    throw reject("REVISION_CONFLICT", "Towny context updates require the observed siege revision");
                if (siege.lifecycle == Protocol.Lifecycle.CANCEL_REQUESTED
                        || siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED || siege.lifecycle == Protocol.Lifecycle.CLOSED)
                    throw reject("CLOSED", "Terminal siege context cannot change");
                TownyContext.Projection context = Protocol.body(request, TownyContext.Projection.class);
                if (!updateContext(siege, context)) {
                    QueueEntry previous = next.queue.get(siege.latestContextCommand);
                    if (siege.workerId == null || previous == null || previous.command.epoch() != siege.epoch
                            || !previous.command.body(TownyContext.Projection.class).equals(context)
                            || previous.acknowledgment == null || previous.acknowledgment.succeeded())
                        return Protocol.Response.ok(siege.revision, siege.view());
                }
                if (siege.workerId != null) {
                    siege.latestContextCommand = request.commandId();
                    queue(next, siege, request.commandId(), "CONTEXT", context);
                }
            }
            case "CANCEL" -> {
                requireTownyAdmin(principal, request);
                if (siege.victoryDecision != null)
                    throw reject("CONFLICT", "An accepted victory decision cannot be replaced with administrative cancellation");
                Protocol.Cancel cancel = Protocol.body(request, Protocol.Cancel.class);
                if (siege.cancellation != null) {
                    if (!siege.cancellation.reason().equals(cancel.reason())) throw reject("CONFLICT", "Cancellation reason is immutable");
                    QueueEntry pending = next.queue.get(siege.latestCancellationCommand);
                    if (siege.lifecycle != Protocol.Lifecycle.CANCEL_REQUESTED || pending != null
                            && (pending.acknowledgment == null || pending.acknowledgment.succeeded()))
                        return Protocol.Response.ok(siege.revision, siege.view());
                } else {
                    if (siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED || siege.lifecycle == Protocol.Lifecycle.CLOSED
                            || siege.results.stream().anyMatch(SiegeEngine.Result::terminal))
                        throw reject("CONFLICT", "Accepted completed outcome cannot be cancelled");
                    siege.cancellation = new Protocol.Cancellation(request.commandId(),
                            Protocol.cancellationOutcomeId(siege.definition.siegeId(), request.commandId()), cancel.reason(),
                            request.actor(), System.currentTimeMillis(), siege.revision);
                    siege.lifecycle = Protocol.Lifecycle.CANCEL_REQUESTED;
                    siege.cleanupStatus = Protocol.CleanupStatus.NOT_READY;
                    siege.error = null;
                }
                if (siege.workerId == null) {
                    recordCancellationOutcome(siege);
                } else {
                    siege.latestCancellationCommand = request.commandId();
                    queue(next, siege, request.commandId(), "CANCEL", new Protocol.CancellationCommand(siege.assignment(), siege.cancellation));
                }
            }
            case "DECIDE" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                Protocol.DecideVictory intent = Protocol.body(request, Protocol.DecideVictory.class);
                if (intent.reason() != Protocol.VictoryReason.CUSTOM)
                    UUID.fromString(request.actor().id());
                if (siege.victoryDecision != null) {
                    if (!siege.victoryDecision.intent().equals(intent))
                        throw reject("CONFLICT", "An existing siege victory decision cannot be changed");
                    QueueEntry pending = next.queue.get(siege.latestDecisionCommand);
                    if (siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED || siege.lifecycle == Protocol.Lifecycle.CLOSED
                            || siege.workerId == null
                            || pending != null && (pending.acknowledgment == null || pending.acknowledgment.succeeded()))
                        return Protocol.Response.ok(siege.revision, siege.view());
                } else {
                    if (siege.cancellation != null || siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED || siege.lifecycle == Protocol.Lifecycle.CLOSED)
                        throw reject("CONFLICT", "An accepted terminal outcome cannot be replaced with a victory decision");
                    siege.victoryDecision = new Protocol.VictoryDecision(request.commandId(), intent.reason(), intent.winner(),
                            intent.victoryId(), intent.victoryName(), request.actor(), System.currentTimeMillis());
                }
                if (siege.workerId == null) {
                    if (siege.victoryDecision.immediate()) recordEarlyVictory(siege, null);
                } else {
                    queueDecision(next, siege, request.commandId());
                }
            }
            case "CLEANUP_REQUEST" -> {
                requireRole(principal, ControlAuth.Role.WORKER);
                Protocol.CleanupRequest cleanup = Protocol.body(request, Protocol.CleanupRequest.class);
                requireAssignment(principal, siege, cleanup.epoch());
                if (siege.cleanupStatus() == Protocol.CleanupStatus.DELETED) {
                    return Protocol.Response.ok(siege.revision, siege.view());
                }
                requireCleanupReady(siege);
                QueueEntry pending = next.queue.get(siege.latestCleanupCommand);
                if (pending != null && pending.acknowledgment == null) {
                    return Protocol.Response.ok(siege.revision, siege.view());
                }
                siege.cleanupStatus = Protocol.CleanupStatus.DELETION_PENDING;
                siege.latestCleanupCommand = request.commandId();
                siege.error = null;
                queue(next, siege, request.commandId(), "CLEANUP",
                        new Protocol.CleanupTicket(siege.settlement.outcomeId(), siege.epoch));
            }
            case "REGION" -> {
                requireTownyAdmin(principal, request);
                Protocol.RegionChoice choice = Protocol.body(request, Protocol.RegionChoice.class);
                if (Objects.equals(siege.regionId, choice.regionId())) {
                    if (siege.cleanupStatus() == Protocol.CleanupStatus.DELETION_PENDING
                            || siege.cleanupStatus() == Protocol.CleanupStatus.DELETED) {
                        throw reject("CLOSED", "Closed siege assignments cannot be reused");
                    }
                    return Protocol.Response.ok(siege.revision, siege.view());
                }
                if (siege.lifecycle != Protocol.Lifecycle.DECLARED) {
                    throw reject("CONFLICT", "An assigned siege cannot change its region without a fenced recovery");
                }
                CoordinatorConfig.Worker worker = regions.get(choice.regionId());
                if (worker == null) {
                    throw reject("INVALID", "Region has no configured worker");
                }
                siege.regionId = choice.regionId();
                siege.workerId = worker.id();
                siege.epoch = 1;
                siege.lifecycle = Protocol.Lifecycle.PROVISIONING;
                siege.latestProvisionCommand = request.commandId();
                queue(next, siege, request.commandId(), "PROVISION", siege.assignment());
                if (siege.victoryDecision != null) queueDecision(next, siege, siege.victoryDecision.decisionId());
            }
            case "RETRY" -> {
                requireTownyAdmin(principal, request);
                if (siege.lifecycle != Protocol.Lifecycle.PROVISIONING_FAILED) {
                    throw reject("CONFLICT", "Only failed initial provisioning may be retried");
                }
                siege.lifecycle = Protocol.Lifecycle.PROVISIONING;
                siege.error = null;
                siege.lastReportReceipt = null;
                siege.latestProvisionCommand = request.commandId();
                queue(next, siege, request.commandId(), "PROVISION", siege.assignment());
                if (siege.victoryDecision != null && !siege.victoryDecision.immediate())
                    queueDecision(next, siege, UUID.nameUUIDFromBytes(("victory-worker-retry:" + request.commandId())
                            .getBytes(StandardCharsets.UTF_8)));
            }
            case "GRANT" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                requirePlayable(siege);
                Protocol.GrantUpdate update = Protocol.body(request, Protocol.GrantUpdate.class);
                if (update.grant().battleId() != null && !siege.authorizedBattles.containsKey(update.grant().battleId())) {
                    throw reject("INVALID", "Grant references a battle Towny has not authorized");
                }
                if (update.context() != null) updateContext(siege, update.context());
                queue(next, siege, request.commandId(), "GRANT", update);
            }
            case "ADMIT" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                requirePlayable(siege);
                Protocol.Admission admission = Protocol.body(request, Protocol.Admission.class);
                if (admission.grants().isEmpty() || admission.grants().size() > 2
                        || admission.grants().stream().map(SiegeEngine.Grant::grantId).distinct().count() != admission.grants().size()
                        || admission.grants().stream().map(SiegeEngine.Grant::playerId).distinct().count() != 1)
                    throw reject("INVALID", "Admission requires one player's distinct preparation and battle grants");
                for (SiegeEngine.Grant grant : admission.grants()) {
                    if (grant.battleId() != null && !siege.authorizedBattles.containsKey(grant.battleId()))
                        throw reject("INVALID", "Grant references a battle Towny has not authorized");
                }
                if (admission.context() != null) updateContext(siege, admission.context());
                queue(next, siege, request.commandId(), "ADMIT", admission);
            }
            case "RECOVER" -> {
                requireTownyAdmin(principal, request);
                if (siege.cancellationTerminalConflict) {
                    if (!realTerminalState(siege, siege.runtimeState))
                        throw reject("CONFLICT", "Retained cancellation conflict has no exact completed worker outcome");
                    if (siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED || siege.lifecycle == Protocol.Lifecycle.CLOSED)
                        return Protocol.Response.ok(siege.revision, siege.view());
                    if (siege.lifecycle != Protocol.Lifecycle.RECOVERY_REQUIRED)
                        throw reject("CONFLICT", "Cancellation conflict is not awaiting explicit recovery");
                    siege.latestRecoveryCommand = request.commandId();
                    siege.cancellationConflictRecoveredBy = request.actor();
                    siege.cancellationConflictRecoveredAtMillis = System.currentTimeMillis();
                    siege.recoveryApproved = false;
                    siege.lifecycle = Protocol.Lifecycle.OUTCOME_RECORDED;
                    siege.cleanupStatus = Protocol.CleanupStatus.DRAINING;
                    siege.error = null;
                    SiegeEngine.Result result = siege.runtimeState.results().getLast();
                    siege.settlement = new Protocol.SettlementReceipt(Protocol.outcomeId(siege.definition.siegeId(), result.resultId()),
                            Protocol.SettlementStatus.PENDING, List.of(), null);
                    break;
                }
                if (siege.lifecycle != Protocol.Lifecycle.RECOVERY_REQUIRED) {
                    throw reject("CONFLICT", "Only the existing owner of a recovery-required instance may resume");
                }
                QueueEntry pending = next.queue.get(siege.latestRecoveryCommand);
                if (pending != null && pending.acknowledgment == null) {
                    throw reject("CONFLICT", "An explicit recovery command is already pending");
                }
                siege.latestRecoveryCommand = request.commandId();
                siege.recoveryApproved = false;
                queue(next, siege, request.commandId(), "RECOVER", Map.of());
            }
            case "AUTHORIZE" -> {
                requireTownyAdmin(principal, request);
                requirePlayable(siege);
                Protocol.BattleAuthorization authorization = Protocol.body(request, Protocol.BattleAuthorization.class);
                Protocol.BattleAuthorization prior = siege.authorizedBattles.get(authorization.plan().battleId());
                if (prior != null) {
                    if (!prior.equals(authorization)) {
                        throw reject("CONFLICT", "Battle identity already has different authorization");
                    }
                    return Protocol.Response.ok(siege.revision, siege.view());
                }
                boolean unfinished = siege.authorizedBattles.keySet().stream()
                        .filter(id -> !siege.missedBattles.contains(id))
                        .anyMatch(id -> siege.results.stream().noneMatch(result -> result.battleId().equals(id)));
                if (unfinished) {
                    throw reject("CONFLICT", "An authorized battle has not finished");
                }
                new SiegeEngine(new SiegeEngine.Spec(siege.definition.siegeId(), siege.definition.snapshot().snapshotId(),
                        siege.definition.rules())).authorize(authorization.plan(), authorization.grants());
                if (authorization.context() != null) updateContext(siege, authorization.context());
                siege.authorizedBattles.put(authorization.plan().battleId(), authorization);
                queue(next, siege, request.commandId(), "AUTHORIZE", authorization);
            }
            case "ACK" -> {
                requireRole(principal, ControlAuth.Role.WORKER);
                Protocol.WorkerAck acknowledgment = Protocol.body(request, Protocol.WorkerAck.class);
                requireAssignment(principal, siege, acknowledgment.epoch());
                QueueEntry entry = next.queue.get(acknowledgment.commandId());
                if (entry == null || !entry.command.siegeId().equals(siege.definition.siegeId())
                        || !entry.workerId.equals(principal.workerId()) || entry.command.epoch() != acknowledgment.epoch()) {
                    throw reject("FORBIDDEN", "Acknowledgment does not identify this worker's assigned command");
                }
                if (entry.acknowledgment != null) {
                    if (!entry.acknowledgment.equals(acknowledgment)) {
                        throw reject("CONFLICT", "Command already has a different acknowledgment");
                    }
                    return Protocol.Response.ok(siege.revision,
                            new Protocol.RuntimeView(siege.epoch, siege.lifecycle, siege.runtimeState));
                }
                if (entry.command.type().equals("CLEANUP")) {
                    if (siege.cleanupStatus() != Protocol.CleanupStatus.DELETION_PENDING
                            || !entry.command.commandId().equals(siege.latestCleanupCommand)
                            || !entry.command.body(Protocol.CleanupTicket.class).equals(
                            new Protocol.CleanupTicket(siege.settlement.outcomeId(), siege.epoch))) {
                        throw reject("STALE", "Cleanup acknowledgment does not identify the authorized deletion");
                    }
                    requireCleanupReady(siege);
                    entry.acknowledgment = acknowledgment;
                    if (acknowledgment.succeeded()) {
                        siege.cleanupStatus = Protocol.CleanupStatus.DELETED;
                        siege.lifecycle = Protocol.Lifecycle.CLOSED;
                        siege.error = null;
                    } else siege.error = safeError(acknowledgment.error());
                    break;
                }
                if (entry.command.type().equals("CANCEL")) {
                    if (siege.cancellation == null || !entry.command.body(Protocol.CancellationCommand.class).cancellation().equals(siege.cancellation))
                        throw reject("STALE", "Cancellation acknowledgment differs from its durable audit");
                    entry.acknowledgment = acknowledgment;
                    siege.error = acknowledgment.succeeded() ? null : safeError(acknowledgment.error());
                    break;
                }
                if (entry.command.type().equals("DECIDE")) {
                    if (siege.victoryDecision != null && !entry.command.body(Protocol.VictoryCommand.class).decision().equals(siege.victoryDecision))
                        throw reject("STALE", "Victory acknowledgment differs from its durable audit");
                    entry.acknowledgment = acknowledgment;
                    siege.error = acknowledgment.succeeded() ? null : safeError(acknowledgment.error());
                    break;
                }
                if (siege.lifecycle == Protocol.Lifecycle.CANCEL_REQUESTED) {
                    throw reject("CANCELLING", "Superseded gameplay acknowledgments cannot reopen a cancelled siege");
                }
                if (siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED || siege.lifecycle == Protocol.Lifecycle.CLOSED) {
                    throw reject("CLOSED", "Gameplay acknowledgments cannot change a terminal siege");
                }
                entry.acknowledgment = acknowledgment;
                if (entry.command.type().equals("PROVISION")
                        && entry.command.commandId().equals(siege.latestProvisionCommand)) {
                    if (siege.lifecycle == Protocol.Lifecycle.PROVISIONING) {
                        siege.lifecycle = acknowledgment.succeeded() ? Protocol.Lifecycle.READY : Protocol.Lifecycle.PROVISIONING_FAILED;
                        siege.error = acknowledgment.succeeded() ? null : safeError(acknowledgment.error());
                    } else if (!acknowledgment.succeeded() && siege.lifecycle != Protocol.Lifecycle.PROVISIONING_FAILED) {
                        siege.lifecycle = Protocol.Lifecycle.RECOVERY_REQUIRED;
                        siege.error = safeError(acknowledgment.error());
                    }
                } else if (!acknowledgment.succeeded()) {
                    siege.error = safeError(acknowledgment.error());
                }
                if (entry.command.type().equals("RECOVER")
                        && entry.command.commandId().equals(siege.latestRecoveryCommand)) {
                    siege.recoveryApproved = acknowledgment.succeeded();
                    siege.error = acknowledgment.succeeded() ? null : safeError(acknowledgment.error());
                }
            }
            case "SETTLEMENT" -> {
                requireRole(principal, ControlAuth.Role.TOWNY);
                Protocol.SettlementReceipt receipt = Protocol.body(request, Protocol.SettlementReceipt.class);
                validateSettlement(siege, receipt);
                if (receipt.equals(siege.settlement)) {
                    return Protocol.Response.ok(siege.revision, siege.view());
                }
                siege.settlement = receipt;
                if (siege.workerId == null && (siege.cancellation != null || siege.decidedResult != null)
                        && receipt.status() == Protocol.SettlementStatus.APPLIED) {
                    requireCleanupReady(siege);
                    siege.cleanupStatus = Protocol.CleanupStatus.DELETED;
                    siege.lifecycle = Protocol.Lifecycle.CLOSED;
                }
            }
            default -> throw reject("INVALID", "Unsupported control command");
        }
        siege.revision++;
        if (request.type().equals("ADMIT")) {
            Protocol.Admission admission = Protocol.body(request, Protocol.Admission.class);
            return Protocol.Response.ok(siege.revision, new Protocol.AdmissionReceipt(siege.epoch, siege.lifecycle,
                    admission.grants().stream().map(SiegeEngine.Grant::grantId).toList()));
        }
        if (request.type().equals("ACK")) return Protocol.Response.ok(siege.revision,
                new Protocol.RuntimeView(siege.epoch, siege.lifecycle, siege.runtimeState));
        return Protocol.Response.ok(siege.revision, siege.view());
    }

    private static void applyReport(SiegeRecord siege, Protocol.WorkerReport report, UUID reportedDecision) {
        SiegeEngine.State state = report.state();
        if (state != null) {
            SiegeEngine.Spec expected = new SiegeEngine.Spec(siege.definition.siegeId(),
                    siege.definition.snapshot().snapshotId(), siege.definition.rules());
            if (!expected.equals(state.spec())) {
                throw reject("INVALID", "Worker state does not match its immutable siege definition");
            }
            if (siege.runtimeState != null && (state.revision() < siege.runtimeState.revision()
                    || state.revision() == siege.runtimeState.revision() && !state.equals(siege.runtimeState))) {
                throw reject("CONFLICT", "Runtime state is stale or conflicts at an existing revision");
            }
            if (siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED && !state.equals(siege.runtimeState)) {
                throw reject("CONFLICT", "Terminal runtime state cannot be replaced");
            }
            validateResults(siege, state);
            if (state.cancellationId() != null && (siege.cancellation == null
                    || !state.cancellationId().equals(siege.cancellation.cancellationId())))
                throw reject("INVALID", "Runtime cancellation is not authorized by the accepted audit");
        } else if (report.status() != Protocol.RuntimeStatus.FAILED && report.status() != Protocol.RuntimeStatus.PROVISIONING) {
            throw reject("INVALID", "Playable or terminal reports require their durable runtime state");
        }
        if (siege.cancellationTerminalConflict) {
            if (report.status() != Protocol.RuntimeStatus.RETURN_ONLY || !Objects.equals(state, siege.runtimeState))
                throw reject("CONFLICT", "Retained completed worker outcome cannot be replaced during cancellation recovery");
            return;
        }
        if (siege.lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED) {
            if (report.status() != Protocol.RuntimeStatus.RETURN_ONLY) {
                throw reject("CONFLICT", "A terminal siege cannot resume gameplay");
            }
            return;
        }
        if (reportedDecision != null) {
            if (state == null || state.phase() != SiegeEngine.Phase.RETURN_ONLY || state.cancellationId() != null)
                throw reject("INVALID", "A sealed victory requires a return-only runtime state");
            if (siege.victoryDecision.immediate()) {
                if (state.results().stream().anyMatch(SiegeEngine.Result::terminal)
                        || state.battle() != null && !authorizedBattle(siege, state.battle()))
                    throw reject("INVALID", "An early victory must preserve authorized battle history");
                recordEarlyVictory(siege, state);
                return;
            }
            if (!realTerminalState(siege, state))
                throw reject("INVALID", "White banner victory requires the final scheduled battle");
            var result = state.results().getLast();
            if (result.winner() != siege.victoryDecision.winner() || result.attackerPoints() != 0
                    || result.defenderPoints() != 0 || result.balanceAdjustment() != 0)
                throw reject("INVALID", "White banner victory must match the authorized winner and final scheduled battle");
        } else if (siege.victoryDecision != null && report.status() == Protocol.RuntimeStatus.RETURN_ONLY && realTerminalState(siege, state)) {
            // The worker completed the final session before it could implement Towny's decision.
            siege.victoryDecision = null;
        }
        if (siege.lifecycle == Protocol.Lifecycle.CANCEL_REQUESTED) {
            if (report.status() == Protocol.RuntimeStatus.RETURN_ONLY && realTerminalState(siege, state)) {
                siege.runtimeState = state;
                siege.results = new ArrayList<>(state.results());
                siege.cancellationTerminalConflict = true;
                siege.lifecycle = Protocol.Lifecycle.RECOVERY_REQUIRED;
                siege.cleanupStatus = Protocol.CleanupStatus.NOT_READY;
                siege.recoveryApproved = false;
                siege.error = "Worker completed its real battle outcome before cancellation; administrator recovery must accept this retained result";
                return;
            }
            if (state == null || report.status() != Protocol.RuntimeStatus.RETURN_ONLY || state.phase() != SiegeEngine.Phase.RETURN_ONLY
                    || !siege.cancellation.cancellationId().equals(state.cancellationId())
                    || state.results().stream().anyMatch(SiegeEngine.Result::terminal))
                throw reject("CANCELLING", "Cancellation requires the existing worker's sealed cancellation checkpoint");
            siege.runtimeState = state;
            siege.results = new ArrayList<>(state.results());
            recordCancellationOutcome(siege);
            return;
        }
        switch (report.status()) {
            case PROVISIONING -> {
                if (siege.lifecycle != Protocol.Lifecycle.PROVISIONING) {
                    throw reject("CONFLICT", "Provisioning progress cannot reset an existing instance");
                }
            }
            case FAILED -> {
                siege.lifecycle = siege.lifecycle == Protocol.Lifecycle.PROVISIONING
                        ? Protocol.Lifecycle.PROVISIONING_FAILED : Protocol.Lifecycle.RECOVERY_REQUIRED;
                siege.recoveryApproved = false;
                siege.error = safeError(report.error());
            }
            case RECOVERY_REQUIRED -> {
                siege.lifecycle = Protocol.Lifecycle.RECOVERY_REQUIRED;
                siege.error = safeError(report.error());
            }
            case READY, ACTIVE, RETURN_ONLY -> {
                if (siege.lifecycle == Protocol.Lifecycle.DECLARED || siege.lifecycle == Protocol.Lifecycle.PROVISIONING_FAILED
                        || siege.lifecycle == Protocol.Lifecycle.RECOVERY_REQUIRED && !siege.recoveryApproved) {
                    throw reject("CONFLICT", "Instance requires explicit provisioning retry or recovery");
                }
                if (report.status() == Protocol.RuntimeStatus.ACTIVE && state.phase() != SiegeEngine.Phase.BATTLE
                        && state.phase() != SiegeEngine.Phase.INTERMISSION
                        || report.status() == Protocol.RuntimeStatus.RETURN_ONLY && state.phase() != SiegeEngine.Phase.RETURN_ONLY
                        || report.status() == Protocol.RuntimeStatus.READY
                        && state.phase() != SiegeEngine.Phase.PREPARATION && state.phase() != SiegeEngine.Phase.INTERMISSION) {
                    throw reject("INVALID", "Runtime status conflicts with its gameplay phase");
                }
                if (state.phase() != SiegeEngine.Phase.PREPARATION && state.battle() == null
                        || state.battle() != null && (!siege.authorizedBattles.containsKey(state.battle().battleId())
                        || !siege.authorizedBattles.get(state.battle().battleId()).plan().equals(state.battle()))) {
                    throw reject("INVALID", "Runtime references an unauthorized battle");
                }
                if (state.missedBattle()) {
                    SiegeEngine.State prior = siege.runtimeState;
                    if (prior != null && state.battle().equals(prior.battle())
                            && (prior.phase() == SiegeEngine.Phase.BATTLE || prior.phase() == SiegeEngine.Phase.RECOVERY_REQUIRED))
                        throw reject("INVALID", "A started battle cannot be recorded as missed");
                    siege.missedBattles.add(state.battle().battleId());
                } else if (state.battle() != null && siege.missedBattles.contains(state.battle().battleId())) {
                    throw reject("INVALID", "A missed battle cannot resume");
                }
                boolean terminal = !state.results().isEmpty() && state.results().getLast().terminal();
                if (report.status() == Protocol.RuntimeStatus.RETURN_ONLY && !terminal) {
                    throw reject("INVALID", "Terminal report has no terminal battle result");
                }
                siege.lifecycle = terminal ? Protocol.Lifecycle.OUTCOME_RECORDED
                        : report.status() == Protocol.RuntimeStatus.ACTIVE || state.battlesCompleted() > 0
                        || siege.lifecycle == Protocol.Lifecycle.ACTIVE ? Protocol.Lifecycle.ACTIVE : Protocol.Lifecycle.READY;
                siege.error = null;
                siege.recoveryApproved = false;
            }
        }
        if (state != null) {
            siege.runtimeState = state;
            siege.results = new ArrayList<>(state.results());
            if (!state.results().isEmpty() && state.results().getLast().terminal()) {
                if (state.phase() != SiegeEngine.Phase.RETURN_ONLY) {
                    throw reject("INVALID", "Terminal battle result requires return-only gameplay");
                }
                UUID outcomeId = Protocol.outcomeId(siege.definition.siegeId(), state.results().getLast().resultId());
                if (siege.settlement == null) {
                    siege.settlement = new Protocol.SettlementReceipt(outcomeId, Protocol.SettlementStatus.PENDING, List.of(), null);
                }
                siege.lifecycle = Protocol.Lifecycle.OUTCOME_RECORDED;
                siege.cleanupStatus = Protocol.CleanupStatus.DRAINING;
            }
        }
    }

    private static void validateResults(SiegeRecord siege, SiegeEngine.State state) {
        if (state.results().size() < siege.results.size() || state.battlesCompleted() != state.results().size()) {
            throw reject("INVALID", "Runtime result history is incomplete");
        }
        for (int index = 0; index < state.results().size(); index++) {
            SiegeEngine.Result result = state.results().get(index);
            Protocol.BattleAuthorization authorization = siege.authorizedBattles.get(result.battleId());
            UUID expectedId = UUID.nameUUIDFromBytes((siege.definition.siegeId() + ":" + result.battleId())
                    .getBytes(StandardCharsets.UTF_8));
            if (authorization == null || siege.missedBattles.contains(result.battleId())
                    || !siege.definition.siegeId().equals(result.siegeId())
                    || !expectedId.equals(result.resultId()) || result.battlesCompleted() != index + 1
                    || result.endedAtMillis() != authorization.plan().endsAtMillis()
                    || result.attackerPoints() < 0 || result.defenderPoints() < 0 || result.winner() == null
                    || result.terminal() != (index + 1 >= siege.definition.rules().requiredBattleSessions())
                    || result.terminal() && index != state.results().size() - 1
                    || state.results().subList(0, index).stream().anyMatch(previous -> previous.battleId().equals(result.battleId()))) {
                throw reject("INVALID", "Battle result does not match its authorized battle and result identity");
            }
            if (index < siege.results.size() && !siege.results.get(index).equals(result)) {
                throw reject("CONFLICT", "Accepted battle results cannot change");
            }
        }
        if (!state.results().isEmpty() && state.results().getLast().siegeBalance() != state.siegeBalance()) {
            throw reject("INVALID", "Runtime balance conflicts with its accepted result history");
        }
    }

    private static void recordCancellationOutcome(SiegeRecord siege) {
        siege.lifecycle = Protocol.Lifecycle.OUTCOME_RECORDED;
        siege.cleanupStatus = Protocol.CleanupStatus.DRAINING;
        siege.error = null;
        siege.settlement = new Protocol.SettlementReceipt(siege.cancellation.outcomeId(), Protocol.SettlementStatus.PENDING, List.of(), null);
    }

    private static void recordEarlyVictory(SiegeRecord siege, SiegeEngine.State state) {
        siege.runtimeState = state;
        siege.results = state == null ? new ArrayList<>() : new ArrayList<>(state.results());
        siege.decidedResult = siege.victoryDecision.earlyResult(siege.definition.siegeId(), state);
        siege.lifecycle = Protocol.Lifecycle.OUTCOME_RECORDED;
        siege.cleanupStatus = Protocol.CleanupStatus.DRAINING;
        siege.error = null;
        siege.settlement = new Protocol.SettlementReceipt(Protocol.outcomeId(siege.definition.siegeId(), siege.decidedResult.resultId()),
                Protocol.SettlementStatus.PENDING, List.of(), null);
    }

    private static boolean authorizedBattle(SiegeRecord siege, SiegeEngine.BattlePlan battle) {
        Protocol.BattleAuthorization authorization = siege.authorizedBattles.get(battle.battleId());
        return authorization != null && authorization.plan().equals(battle);
    }

    private static boolean decisionAcknowledged(Ledger ledger, SiegeRecord siege) {
        QueueEntry entry = ledger.queue.get(siege.latestDecisionCommand);
        return entry != null && entry.acknowledgment != null && entry.acknowledgment.succeeded();
    }

    private static boolean realTerminalState(SiegeRecord siege, SiegeEngine.State state) {
        return state != null && state.phase() == SiegeEngine.Phase.RETURN_ONLY && state.cancellationId() == null
                && !state.results().isEmpty() && state.results().getLast().terminal() && state.battle() != null
                && state.results().getLast().battleId().equals(state.battle().battleId())
                && siege.authorizedBattles.containsKey(state.battle().battleId())
                && siege.authorizedBattles.get(state.battle().battleId()).plan().equals(state.battle());
    }

    private static void validateSettlement(SiegeRecord siege, Protocol.SettlementReceipt receipt) {
        if (siege.settlement != null && siege.settlement.equals(receipt)) return;
        if (siege.lifecycle != Protocol.Lifecycle.OUTCOME_RECORDED || siege.settlement == null
                || !siege.settlement.outcomeId().equals(receipt.outcomeId())) {
            throw reject("CONFLICT", "Settlement does not identify the accepted terminal outcome");
        }
        if (siege.settlement.status() == Protocol.SettlementStatus.APPLIED && !siege.settlement.equals(receipt)) {
            throw reject("CONFLICT", "Applied settlement cannot be rewritten");
        }
        Map<String, Protocol.EffectReceipt> effects = new LinkedHashMap<>();
        for (Protocol.EffectReceipt effect : receipt.effects()) {
            if (effects.put(effect.effectId(), effect) != null) {
                throw reject("INVALID", "Settlement repeats an effect identity");
            }
        }
        for (Protocol.EffectReceipt prior : siege.settlement.effects()) {
            Protocol.EffectReceipt next = effects.get(prior.effectId());
            if (next == null || !prior.type().equals(next.type())
                    || prior.status() == Protocol.EffectStatus.APPLIED && !prior.equals(next)) {
                throw reject("CONFLICT", "Settlement cannot remove or replay an applied effect");
            }
        }
        if (receipt.status() == Protocol.SettlementStatus.APPLIED
                && receipt.effects().stream().anyMatch(effect -> effect.status() != Protocol.EffectStatus.APPLIED)) {
            throw reject("INVALID", "Applied settlement still contains unresolved effects");
        }
    }

    private static void requirePlayable(SiegeRecord siege) {
        if (siege.lifecycle != Protocol.Lifecycle.READY && siege.lifecycle != Protocol.Lifecycle.ACTIVE
                || siege.victoryDecision != null && siege.victoryDecision.immediate()) {
            throw reject("CONFLICT", "Instance is not available for preparation or battle authorization");
        }
    }

    private void requireCleanupReady(SiegeRecord siege) throws IOException {
        if (siege.lifecycle != Protocol.Lifecycle.OUTCOME_RECORDED || siege.settlement == null
                || siege.settlement.status() != Protocol.SettlementStatus.APPLIED) {
            throw reject("SETTLEMENT_PENDING", "Accepted terminal outcome must be fully settled before deletion");
        }
        if (!custody.cleanupBlockers(siege.definition.siegeId()).isEmpty()) {
            throw reject("CUSTODY_PENDING", "Instance inventories or unfinished handoffs still require safe return");
        }
    }

    private static boolean deliverable(Ledger ledger, QueueEntry entry) {
        SiegeRecord siege = ledger.sieges.get(entry.command.siegeId());
        if (siege == null || siege.lifecycle == Protocol.Lifecycle.CLOSED) return false;
        if (entry.command.type().equals("CLEANUP")) return siege.cleanupStatus() == Protocol.CleanupStatus.DELETION_PENDING
                && entry.command.commandId().equals(siege.latestCleanupCommand);
        if (entry.command.type().equals("CANCEL")) return siege.lifecycle == Protocol.Lifecycle.CANCEL_REQUESTED
                && entry.command.commandId().equals(siege.latestCancellationCommand);
        if (entry.command.type().equals("DECIDE")) return siege.lifecycle != Protocol.Lifecycle.OUTCOME_RECORDED
                && entry.command.commandId().equals(siege.latestDecisionCommand);
        if (siege.victoryDecision != null && siege.victoryDecision.immediate() && !entry.command.type().equals("RECOVER")) return false;
        if (siege.lifecycle == Protocol.Lifecycle.CANCEL_REQUESTED) return false;
        return siege.lifecycle != Protocol.Lifecycle.OUTCOME_RECORDED;
    }

    private static void queue(Ledger next, SiegeRecord siege, UUID id, String type, Object payload) {
        if (next.queue.containsKey(id)) {
            throw reject("CONFLICT", "Worker command identity already exists");
        }
        next.queue.put(id, new QueueEntry(siege.workerId,
                Protocol.WorkerCommand.of(id, siege.definition.siegeId(), siege.epoch, type, payload)));
    }

    private static void queueDecision(Ledger next, SiegeRecord siege, UUID id) {
        siege.latestDecisionCommand = id;
        queue(next, siege, id, "DECIDE", new Protocol.VictoryCommand(siege.assignment(), siege.victoryDecision));
    }

    /** Affiliation revisions never rewrite the declaration's land/protection boundary or existing grants. */
    private static boolean updateContext(SiegeRecord siege, TownyContext.Projection context) {
        Objects.requireNonNull(context);
        if (!siege.definition.siegeId().equals(context.siegeId()))
            throw reject("INVALID", "Towny context identifies another siege");
        List<Protocol.Claim> declaredClaims = siege.definition.snapshot().claims();
        List<Protocol.Claim> incomingClaims = context.claims().stream().map(claim -> new Protocol.Claim(claim.townId(),
                claim.minX(), claim.minZ(), claim.size(), claim.peaceful(), claim.pvp())).toList();
        if (!new java.util.HashSet<>(declaredClaims).equals(new java.util.HashSet<>(incomingClaims))
                || declaredClaims.size() != incomingClaims.size())
            throw reject("CONFLICT", "Towny context cannot alter the declaration claim mask");
        TownyContext.Projection current = siege.context != null ? siege.context : siege.definition.context();
        if (current != null) {
            if (!current.sameProtection(context))
                throw reject("CONFLICT", "Declaration claim and protection facts are immutable");
            if (context.revision() < current.revision())
                throw reject("REVISION_CONFLICT", "Towny context revision is stale");
            if (context.revision() == current.revision()) {
                if (!current.equals(context)) throw reject("CONFLICT", "Towny context revision already has different facts");
                return false;
            }
        }
        siege.context = context;
        return true;
    }

    private static SiegeRecord requireSiege(Ledger ledger, UUID siegeId) {
        SiegeRecord siege = ledger.sieges.get(siegeId);
        if (siege == null) throw reject("NOT_FOUND", "Siege record is unavailable");
        return siege;
    }

    private static void checkVisibility(ControlAuth.Principal principal, SiegeRecord siege) {
        if (principal.role() == ControlAuth.Role.WORKER && !principal.workerId().equals(siege.workerId)) {
            throw reject("FORBIDDEN", "Worker is not assigned to this siege");
        }
    }

    private static void requireAssignment(ControlAuth.Principal principal, SiegeRecord siege, long epoch) {
        if (!principal.workerId().equals(siege.workerId) || epoch != siege.epoch) {
            throw reject("FORBIDDEN", "Worker or assignment epoch does not match this siege");
        }
    }

    private static void requireRole(ControlAuth.Principal principal, ControlAuth.Role role) {
        if (principal.role() != role) throw reject("FORBIDDEN", "Credential role cannot perform this operation");
    }

    private static void requireTownyAdmin(ControlAuth.Principal principal, Protocol.Request request) {
        requireRole(principal, ControlAuth.Role.TOWNY);
        if (!request.actor().administrator()) throw reject("FORBIDDEN", "Towny administrator authorization is required");
    }

    private Ledger copyLedger() {
        Ledger next = new Ledger();
        ledger.sieges.forEach((id, siege) -> next.sieges.put(id, new SiegeRecord(siege)));
        // Receipt JSON and command payloads are privately owned snapshots: handlers only read them.
        // Rebuilding their full Towny contexts through Gson multiplied large-town memory per command.
        next.receipts.putAll(ledger.receipts);
        ledger.queue.forEach((id, entry) -> {
            QueueEntry copied = new QueueEntry(entry.workerId, entry.command);
            copied.acknowledgment = entry.acknowledgment;
            next.queue.put(id, copied);
        });
        return next;
    }
    private long revision(UUID id) { return revision(ledger, id); }
    private static long revision(Ledger observed, UUID id) {
        SiegeRecord siege = observed.sieges.get(id);
        return siege == null ? 0 : siege.revision;
    }
    private static String safeError(String error) { return error == null ? "Operation failed" : error.substring(0, Math.min(512, error.length())); }
    private static Rejection reject(String code, String message) { return new Rejection(code, message); }
    @Override public synchronized void close() throws IOException {
        try { custody.close(); } finally { store.close(); }
    }

    private static final class Rejection extends RuntimeException {
        final String code;
        Rejection(String code, String message) { super(message); this.code = code; }
    }
    private record CommandReceipt(String fingerprint, @SerializedName("response") ResponseSnapshot snapshot) {
        CommandReceipt(String fingerprint, Protocol.Response response) throws IOException {
            this(fingerprint, ResponseSnapshot.capture(response));
        }
        Protocol.Response response() throws IOException { return snapshot.response(); }
    }
    private record ReportReceipt(long epoch, long runtimeRevision, Protocol.RuntimeStatus status,
                                 String error, boolean stateSupplied, @SerializedName("response") ResponseSnapshot snapshot) {
        ReportReceipt(long epoch, long runtimeRevision, Protocol.RuntimeStatus status, String error,
                      boolean stateSupplied, Protocol.Response response) throws IOException {
            this(epoch, runtimeRevision, status, error, stateSupplied, ResponseSnapshot.capture(response));
        }
        Protocol.Response response() throws IOException { return snapshot.response(); }
    }
    private static final class Ledger {
        Map<UUID, SiegeRecord> sieges = new LinkedHashMap<>();
        Map<String, CommandReceipt> receipts = new LinkedHashMap<>();
        Map<UUID, QueueEntry> queue = new LinkedHashMap<>();
    }
    private static final class QueueEntry {
        String workerId;
        Protocol.WorkerCommand command;
        Protocol.WorkerAck acknowledgment;
        QueueEntry(String workerId, Protocol.WorkerCommand command) { this.workerId = workerId; this.command = command; }
    }
    private static final class SiegeRecord {
        Protocol.Definition definition;
        TownyContext.Projection context;
        String regionId;
        String workerId;
        long epoch;
        Protocol.Lifecycle lifecycle = Protocol.Lifecycle.DECLARED;
        UUID latestProvisionCommand;
        UUID latestRecoveryCommand;
        UUID latestCleanupCommand;
        UUID latestCancellationCommand;
        UUID latestDecisionCommand;
        UUID latestContextCommand;
        Protocol.Cancellation cancellation;
        Protocol.VictoryDecision victoryDecision;
        SiegeEngine.Result decidedResult;
        boolean cancellationTerminalConflict;
        Protocol.Actor cancellationConflictRecoveredBy;
        long cancellationConflictRecoveredAtMillis;
        Protocol.CleanupStatus cleanupStatus;
        boolean recoveryApproved;
        long revision = 1;
        SiegeEngine.State runtimeState;
        List<SiegeEngine.Result> results = new ArrayList<>();
        Map<UUID, Protocol.BattleAuthorization> authorizedBattles = new LinkedHashMap<>();
        Set<UUID> missedBattles = new LinkedHashSet<>();
        Protocol.SettlementReceipt settlement;
        ReportReceipt lastReportReceipt;
        String error;
        SiegeRecord(Protocol.Definition definition) { this.definition = definition; this.context = definition.context(); }
        SiegeRecord(SiegeRecord original) {
            definition = original.definition;
            context = original.context;
            regionId = original.regionId;
            workerId = original.workerId;
            epoch = original.epoch;
            lifecycle = original.lifecycle;
            latestProvisionCommand = original.latestProvisionCommand;
            latestRecoveryCommand = original.latestRecoveryCommand;
            latestCleanupCommand = original.latestCleanupCommand;
            latestCancellationCommand = original.latestCancellationCommand;
            latestDecisionCommand = original.latestDecisionCommand;
            latestContextCommand = original.latestContextCommand;
            cancellation = original.cancellation;
            victoryDecision = original.victoryDecision;
            decidedResult = original.decidedResult;
            cancellationTerminalConflict = original.cancellationTerminalConflict;
            cancellationConflictRecoveredBy = original.cancellationConflictRecoveredBy;
            cancellationConflictRecoveredAtMillis = original.cancellationConflictRecoveredAtMillis;
            cleanupStatus = original.cleanupStatus;
            recoveryApproved = original.recoveryApproved;
            revision = original.revision;
            runtimeState = original.runtimeState;
            results = new ArrayList<>(original.results);
            authorizedBattles = new LinkedHashMap<>(original.authorizedBattles);
            if (original.missedBattles != null) missedBattles.addAll(original.missedBattles);
            settlement = original.settlement;
            lastReportReceipt = original.lastReportReceipt;
            error = original.error;
        }
        Protocol.CleanupStatus cleanupStatus() {
            return cleanupStatus == null ? lifecycle == Protocol.Lifecycle.CLOSED ? Protocol.CleanupStatus.DELETED
                    : lifecycle == Protocol.Lifecycle.OUTCOME_RECORDED ? Protocol.CleanupStatus.DRAINING
                    : Protocol.CleanupStatus.NOT_READY : cleanupStatus;
        }
        Protocol.Assignment assignment() { return new Protocol.Assignment(definition, regionId, workerId, epoch, context != null ? context : definition.context()); }
        Protocol.SiegeView view() { return new Protocol.SiegeView(definition, regionId, workerId, epoch, lifecycle,
                revision, runtimeState, results, settlement, error, cleanupStatus(), cancellation, context != null ? context : definition.context(),
                victoryDecision, decidedResult); }
    }
}
