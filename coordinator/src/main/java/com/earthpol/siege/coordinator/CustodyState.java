package com.earthpol.siege.coordinator;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;
import com.google.gson.JsonParseException;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** A durable custody ledger, separate from gameplay checkpoints and never rolled back on transport failure. */
final class CustodyState implements AutoCloseable {
    private static final UUID ID = UUID.fromString("17086d90-f419-43d9-b296-9f023edbf762");
    interface SiegeLookup { SiegeAccess get(UUID siegeId); }
    record SiegeAccess(Protocol.SiegeView view, List<SiegeEngine.Grant> grants) { }
    private final AtomicJsonStore<Ledger> store;
    private final AtomicJsonStore<Custody.Payload> payloads;
    private final Map<String, String> serverNames = new LinkedHashMap<>();
    private final String mainServerName;
    private Ledger ledger;
    private record ChatOwner(ChatRelay.Owner owner, long expiresAtMillis) { }
    private volatile Map<UUID, ChatOwner> chatOwners = Map.of();

    CustodyState(CoordinatorConfig config) throws IOException {
        mainServerName = config.mainServerName();
        config.workers().forEach(worker -> serverNames.put(worker.id(), worker.serverName()));
        store = new AtomicJsonStore<>(config.dataDirectory().resolve("custody"), Ledger.class);
        AtomicJsonStore<Custody.Payload> openedPayloads = null;
        try {
            var loaded = store.load(ID);
            Path marker = config.dataDirectory().resolve("custody.initialized");
            boolean initialized = Files.exists(marker, LinkOption.NOFOLLOW_LINKS);
            if (initialized && (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                    || !Files.readString(marker).equals("siege-custody-v1\n")))
                throw new IOException("Custody initialization marker is invalid");
            if (initialized && loaded.isEmpty()) throw new IOException("Custody ledger is missing; ownership cannot be reset");
            ledger = loaded.orElseGet(Ledger::new);
            if (ledger.players == null || ledger.transfers == null || ledger.deaths == null)
                throw new IOException("Custody ledger is incomplete; reconciliation is required");
            for (Record record : ledger.transfers.values()) {
                if (record.abortedDiscards == null) record.abortedDiscards = new java.util.ArrayList<>();
                if (record.payloadFingerprint == null && record.phase != Custody.Phase.REQUESTED
                        && record.phase != Custody.Phase.RECONCILIATION_REQUIRED)
                    throw new IOException("Custody ledger lacks an immutable inventory image reference");
                if (record.payloadFingerprint != null && !record.payloadFingerprint.matches("[a-f0-9]{64}"))
                    throw new IOException("Custody inventory image fingerprint is invalid");
                if (record.discard != null && (record.phase != Custody.Phase.COMPLETE || !record.closure()
                        || !Objects.equals(record.payloadFingerprint, record.discard.payloadFingerprint())
                        || !record.begin.playerId().equals(record.discard.observation().playerId())
                        || !record.begin.transferId().equals(record.discard.observation().transferId())
                        || record.sourceEpoch + 1 != record.discard.observation().ownershipEpoch()))
                    throw new IOException("Custody discard audit contradicts its terminal transfer");
            }
            if (ledger.capabilities == null) ledger.capabilities = new LinkedHashMap<>();
            openedPayloads = new AtomicJsonStore<>(config.dataDirectory().resolve("custody-payloads"), Custody.Payload.class);
            for (Record record : ledger.transfers.values()) {
                if (record.discard == null) continue;
                store.forcePublication();
                removeDiscardedPayload(openedPayloads, record);
            }
            if (loaded.isEmpty()) store.save(ID, ledger);
            if (!initialized) {
                try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                    ByteBuffer bytes = ByteBuffer.wrap("siege-custody-v1\n".getBytes(StandardCharsets.UTF_8));
                    while (bytes.hasRemaining()) channel.write(bytes);
                    channel.force(true);
                }
            }
        } catch (IOException | RuntimeException exception) {
            if (openedPayloads != null) openedPayloads.close();
            store.close(); throw exception;
        }
        payloads = openedPayloads;
        publishChatOwners();
    }

    /** Routing reads committed custody without acquiring the unrelated siege-ledger writer monitor. */
    synchronized Protocol.Response route(ControlAuth.Principal principal, Protocol.Request request) throws IOException {
        if (!request.type().equals("CUSTODY_ROUTE"))
            return Protocol.Response.error("INVALID", "Expected a custody route query", 0);
        return handle(principal, request, null); // This exact read-only branch never invokes SiegeLookup.
    }

    synchronized Protocol.Response handle(ControlAuth.Principal principal, Protocol.Request request, SiegeLookup lookup) throws IOException {
        try {
            if (request.type().equals("CUSTODY_ROUTE")) {
                UUID playerId = Protocol.body(request, Custody.Player.class).playerId();
                Custody.View view = view(ledger, playerId);
                if (principal.role() != ControlAuth.Role.PROXY) visible(principal, view);
                return Protocol.Response.ok(view.ownershipEpoch(), route(view));
            }
            if (request.type().equals("CUSTODY_POLL")) {
                if (principal.role() == ControlAuth.Role.PROXY)
                    return Protocol.Response.ok(0, new Custody.Routes(ledger.players.keySet().stream()
                            .map(id -> route(view(ledger, id))).toList()));
                return Protocol.Response.ok(0, new Custody.Views(ledger.players.keySet().stream()
                        .map(id -> view(ledger, id)).filter(item -> isVisible(principal, item)).map(CustodyState::compact).toList(), recoveryPlans(principal)));
            }
            if (principal.role() == ControlAuth.Role.PROXY) throw fail("FORBIDDEN", "Proxy credentials only authorize route queries");
            if(request.type().equals("CUSTODY_INSPECT")) {
                requireAdmin(principal,request);var inspection=inspection(ledger,Protocol.body(request,Custody.Player.class).playerId());
                return Protocol.Response.ok(inspection.view().ownershipEpoch(),inspection);
            }
            if(request.type().equals("CUSTODY_RECOVERY_POLL"))return Protocol.Response.ok(0,recoveryPlans(principal));
            if (request.type().equals("CUSTODY_GET")) {
                Custody.View view = view(ledger, Protocol.body(request, Custody.Player.class).playerId());
                visible(principal, view);
                return Protocol.Response.ok(view.ownershipEpoch(), hydrate(view));
            }
            Ledger next = Protocol.JSON.fromJson(Protocol.JSON.toJson(ledger), Ledger.class);
            UUID playerId;
            switch (request.type()) {
                case "CUSTODY_RECOVERY_PREPARE" -> {
                    requireAdmin(principal,request);var recovery=Protocol.body(request,Custody.RecoveryRequest.class);playerId=recovery.playerId();
                    prepareRecovery(next,recovery,request);
                }
                case "CUSTODY_RECOVERY_PROVE" -> {
                    var proof=Protocol.body(request,Custody.RecoveryProof.class);playerId=proof.playerId();proveRecovery(next,principal,proof);
                }
                case "CUSTODY_RECOVERY_COMMIT" -> {
                    requireAdmin(principal,request);var recovery=Protocol.body(request,Custody.RecoveryCommit.class);playerId=recovery.playerId();
                    commitRecovery(next,recovery,request);
                }
                case "CUSTODY_DISCARD_PREPARE" -> {
                    requireAdmin(principal, request);
                    var discard = Protocol.body(request, Custody.DiscardRequest.class);
                    playerId = discard.playerId();
                    prepareDiscard(next, discard, request, lookup);
                }
                case "CUSTODY_DISCARD_COMMIT" -> {
                    requireAdmin(principal, request);
                    var discard = Protocol.body(request, Custody.RecoveryCommit.class);
                    playerId = discard.playerId();
                    commitDiscard(next, discard, request, lookup);
                }
                case "CUSTODY_DISCARD_ABORT" -> {
                    requireAdmin(principal, request);
                    var discard = Protocol.body(request, Custody.RecoveryCommit.class);
                    playerId = discard.playerId();
                    abortDiscard(next, discard, request, lookup);
                }
                case "CUSTODY_BEGIN" -> {
                    Custody.Begin begin = Protocol.body(request, Custody.Begin.class);
                    playerId = begin.playerId(); begin(next, principal, begin, lookup);
                }
                case "CUSTODY_ADVANCE" -> {
                    Custody.Advance advance = Protocol.body(request, Custody.Advance.class);
                    playerId = advance.playerId(); advance(next, principal, advance);
                }
                case "CUSTODY_RECONCILE" -> {
                    Custody.Evidence evidence = Protocol.body(request, Custody.Evidence.class);
                    playerId = evidence.playerId(); reconcile(next, principal, evidence);
                }
                case "CUSTODY_CAPABILITY" -> {
                    Custody.Capability capability = Protocol.body(request, Custody.Capability.class);
                    long now = System.currentTimeMillis();
                    if (capability.expiresAtMillis() > now + 120_000 || capability.ready() && capability.expiresAtMillis() <= now)
                        throw fail("INVALID", "Capability lifetime must be positive and no longer than two minutes");
                    next.capabilities.put(backendKey(principal), capability);
                    store.save(ID, next); ledger = next; publishChatOwners();
                    return Protocol.Response.ok(0, capability);
                }
                default -> throw fail("INVALID", "Unsupported custody command");
            }
            // Idempotent replays do not rewrite or flush an unchanged ledger.
            if (!Protocol.fingerprint(next).equals(Protocol.fingerprint(ledger))) {
                store.save(ID, next); ledger = next; publishChatOwners();
            }
            Custody.View view = view(ledger, playerId);
            if (request.type().equals("CUSTODY_DISCARD_COMMIT")) {
                Record record = ledger.transfers.get(view.transfer().transferId());
                store.forcePublication();
                removeDiscardedPayload(payloads, record);
            }
            if (request.type().equals("CUSTODY_RECOVERY_PREPARE") || request.type().equals("CUSTODY_RECOVERY_COMMIT")
                    || request.type().equals("CUSTODY_DISCARD_PREPARE") || request.type().equals("CUSTODY_DISCARD_COMMIT")
                    || request.type().equals("CUSTODY_DISCARD_ABORT"))
                return Protocol.Response.ok(view.ownershipEpoch(), inspection(ledger, playerId));
            return Protocol.Response.ok(view.ownershipEpoch(), hydrate(view));
        } catch (Rejected exception) {
            return Protocol.Response.error(exception.code, exception.getMessage(), 0);
        } catch (IllegalArgumentException | JsonParseException | NullPointerException exception) {
            return Protocol.Response.error("INVALID", "Invalid custody command body", 0);
        }
    }

    /** Includes disconnected owners and both sides of unfinished transfers; online presence is irrelevant. */
    synchronized List<UUID> cleanupBlockers(UUID siegeId) throws IOException {
        var blockers = new java.util.LinkedHashSet<UUID>();
        for (var entry : ledger.players.entrySet()) {
            Player player = entry.getValue();
            if (siegeId.equals(player.owner.siegeId()) && (player.owner.kind() == Custody.Kind.WORKER
                    || player.owner.kind() == Custody.Kind.ESCROW
                    && !verifiedClosureEscrow(ledger, ledger.transfers.get(player.transferId)))) blockers.add(entry.getKey());
        }
        for (Record transfer : ledger.transfers.values()) {
            if (siegeId.equals(transfer.begin.siegeId()) && transfer.phase != Custody.Phase.COMPLETE
                    && !verifiedClosureEscrow(ledger, transfer)) blockers.add(transfer.begin.playerId());
        }
        return List.copyOf(blockers);
    }

    private void begin(Ledger next, ControlAuth.Principal principal, Custody.Begin begin, SiegeLookup lookup) {
        Record historical = next.transfers.get(begin.transferId());
        Player owner = next.players.get(begin.playerId());
        if (historical != null) {
            if (!historical.begin.equals(begin)) throw fail("CONFLICT", "Transfer identity already describes another intent");
            if (owner == null || !begin.transferId().equals(owner.transferId)) throw fail("STALE", "A newer custody transfer owns this player");
            requireBackend(principal, historical.source); return;
        }
        if (owner == null) {
            if (principal.role() != ControlAuth.Role.TOWNY || begin.reason() != Custody.Reason.ENTRY)
                throw fail("FORBIDDEN", "Initial ownership may only originate on Towny");
            owner = new Player(); next.players.put(begin.playerId(), owner);
        }
        requireBackend(principal, owner.owner);
        if (begin.expectedOwnershipEpoch() != owner.epoch) throw fail("OWNERSHIP_CONFLICT", "Player ownership epoch changed");
        if (owner.epoch > Long.MAX_VALUE - (begin.reason() == Custody.Reason.CLOSURE_RETURN ? 2 : 1))
            throw fail("OWNERSHIP_CONFLICT", "Ownership epoch is exhausted");
        Record previous = next.transfers.get(owner.transferId);
        if (previous != null && previous.phase != Custody.Phase.COMPLETE)
            throw fail("CONFLICT", "The current transfer must finish or remain quarantined for reconciliation");
        SiegeAccess access = lookup.get(begin.siegeId());
        if (access == null) throw fail("NOT_FOUND", "Siege is not available");
        Protocol.SiegeView siege = access.view();
        if (siege.workerId() == null || siege.epoch() != begin.assignmentEpoch())
            throw fail("ASSIGNMENT_CONFLICT", "Siege assignment epoch changed");
        Custody.Backend worker = new Custody.Backend(Custody.Kind.WORKER, siege.workerId(), begin.siegeId(), siege.epoch());
        Custody.Backend destination;
        if (begin.reason() == Custody.Reason.ENTRY) {
            if (principal.role() != ControlAuth.Role.TOWNY || !owner.owner.equals(Custody.Backend.towny())
                    || !begin.policyAllowed()) throw fail("FORBIDDEN", "Towny must authorize entry from its owned inventory");
            if (siege.lifecycle() != Protocol.Lifecycle.READY && siege.lifecycle() != Protocol.Lifecycle.ACTIVE
                    || siege.victoryDecision() != null && siege.victoryDecision().immediate())
                throw fail("CONFLICT", "Siege is not admitting participants");
            long now = System.currentTimeMillis();
            boolean permitted = access.grants().stream().anyMatch(grant -> grant.grantId().equals(begin.grantId())
                    && grant.playerId().equals(begin.playerId()) && grant.scopes().contains(SiegeEngine.Scope.ENTER)
                    && grant.validFromMillis() <= now && grant.expiresAtMillis() > now);
            if (!permitted) throw fail("FORBIDDEN", "Entry requires an accepted, unexpired Towny ENTER grant");
            destination = worker;
        } else {
            if (principal.role() != ControlAuth.Role.WORKER || !owner.owner.equals(worker))
                throw fail("FORBIDDEN", "Only the assigned owning instance may return inventory");
            destination = Custody.Backend.towny();
            if (begin.reason() == Custody.Reason.CLOSURE_RETURN && siege.lifecycle() != Protocol.Lifecycle.OUTCOME_RECORDED)
                throw fail("CONFLICT", "Durable closure escrow requires an accepted terminal outcome");
        }
        Custody.Capability sourceCapability = readyCapability(next, owner.owner);
        if (begin.reason() != Custody.Reason.CLOSURE_RETURN && !compatible(sourceCapability, readyCapability(next, destination)))
            throw fail("INCOMPATIBLE", "Source and destination inventory codecs or adapters differ");
        if (begin.deathId() != null && next.deaths.containsKey(begin.deathId()))
            throw fail("CONFLICT", "Death identity already produced a custody transfer");
        Record transfer = new Record(begin, owner.owner, destination, owner.epoch);
        if (begin.reason() == Custody.Reason.CLOSURE_RETURN) transfer.exportCapability = sourceCapability;
        next.transfers.put(begin.transferId(), transfer);
        owner.transferId = begin.transferId();
        if (begin.deathId() != null) next.deaths.put(begin.deathId(), begin.transferId());
    }

    private void advance(Ledger next, ControlAuth.Principal principal, Custody.Advance advance) throws IOException {
        Player player = next.players.get(advance.playerId());
        Record transfer = next.transfers.get(advance.transferId());
        if (player == null || transfer == null || !advance.transferId().equals(player.transferId)
                || !transfer.begin.playerId().equals(advance.playerId())) throw fail("STALE", "Transfer is not the player's current custody operation");
        boolean sourcePhase = advance.phase() == Custody.Phase.SOURCE_FROZEN || advance.phase() == Custody.Phase.ESCROWED;
        requireBackend(principal, sourcePhase ? transfer.source : transfer.destination);
        if (transfer.discard != null) throw fail("DISCARDED", "This transfer has been discarded");
        if (transfer.phase == Custody.Phase.RECONCILIATION_REQUIRED) throw fail("RECONCILIATION_REQUIRED", "Uncertain custody requires evidence-based reconciliation");
        if (transfer.payloadFingerprint != null) loadPayload(transfer);
        String fingerprint = Protocol.fingerprint(advance);
        String prior = transfer.fingerprints.get(advance.phase());
        if (prior != null) {
            if (!prior.equals(fingerprint)) throw fail("CONFLICT", "Custody phase already has a different durable receipt");
            return;
        }
        if (advance.expectedOwnershipEpoch() != player.epoch) throw fail("OWNERSHIP_CONFLICT", "Player ownership epoch changed");
        Custody.Phase expected = switch (transfer.phase) {
            case REQUESTED -> Custody.Phase.SOURCE_FROZEN;
            case SOURCE_FROZEN -> Custody.Phase.ESCROWED;
            case ESCROWED -> Custody.Phase.DESTINATION_STAGED;
            case DESTINATION_STAGED -> Custody.Phase.OWNERSHIP_COMMITTED;
            case OWNERSHIP_COMMITTED -> Custody.Phase.ACTIVATED;
            case ACTIVATED -> Custody.Phase.COMPLETE;
            default -> throw fail("CONFLICT", "Custody transfer is already finished");
        };
        if (advance.phase() != expected) throw fail("CONFLICT", "Custody phases must advance in order");
        if (advance.phase() == Custody.Phase.SOURCE_FROZEN) {
            if (advance.payload() == null) throw fail("INVALID", "Source freeze requires the full immutable inventory payload");
            Custody.Capability capability = transfer.closure() ? transfer.exportCapability : next.capabilities.get(backendKey(transfer.source));
            if (capability == null || !capability.codec().equals(advance.payload().codec())
                    || !capability.minecraftVersion().equals(advance.payload().minecraftVersion())
                    || capability.dataVersion() != advance.payload().dataVersion())
                throw fail("INCOMPATIBLE", "Export payload differs from the source inventory codec advertisement");
            String payloadFingerprint = Protocol.fingerprint(advance.payload());
            var saved = payloads.load(advance.transferId());
            if (saved.isPresent()) {
                if (!Protocol.fingerprint(saved.get()).equals(payloadFingerprint))
                    throw fail("CONFLICT", "Transfer already has a different immutable inventory image");
            } else {
                // Publish the immutable image before any ledger reference can become durable.
                payloads.save(advance.transferId(), advance.payload());
            }
            transfer.payloadFingerprint = payloadFingerprint;
        } else if (advance.payload() != null) throw fail("INVALID", "Payload may only be supplied when the source is frozen");
        if (transfer.closure() && advance.phase() == Custody.Phase.ESCROWED) {
            if (!player.owner.equals(transfer.source) || player.epoch != transfer.sourceEpoch
                    || transfer.payloadFingerprint == null || !transfer.receipts.containsKey(Custody.Phase.SOURCE_FROZEN))
                throw fail("OWNERSHIP_CONFLICT", "Closure escrow requires its exact frozen source inventory");
            player.owner = Custody.Backend.escrow(transfer.source);
            player.epoch = transfer.sourceEpoch + 1;
        }
        if (transfer.closure() && advance.phase() == Custody.Phase.DESTINATION_STAGED) {
            if (!verifiedClosureEscrow(next, transfer)) throw fail("OWNERSHIP_CONFLICT", "Closure inventory is not durably escrowed");
            if (!compatible(transfer.exportCapability, readyCapability(next, transfer.destination)))
                throw fail("INCOMPATIBLE", "Main inventory adapters differ from the durable closure escrow");
        }
        if (advance.phase() == Custody.Phase.OWNERSHIP_COMMITTED) {
            if (!advance.receipt().equals(transfer.receipts.get(Custody.Phase.DESTINATION_STAGED)))
                throw fail("CONFLICT", "Ownership commit must bind the exact destination staging receipt");
            Custody.Backend expectedOwner = transfer.closure() ? Custody.Backend.escrow(transfer.source) : transfer.source;
            long expectedEpoch = transfer.sourceEpoch + (transfer.closure() ? 1 : 0);
            if (!player.owner.equals(expectedOwner) || player.epoch != expectedEpoch)
                throw fail("OWNERSHIP_CONFLICT", "Source no longer owns this custody epoch");
            player.owner = transfer.destination; player.epoch = transfer.destinationEpoch();
        }
        transfer.phase = advance.phase();
        transfer.receipts.put(advance.phase(), advance.receipt());
        transfer.fingerprints.put(advance.phase(), fingerprint);
    }

    private static void reconcile(Ledger next, ControlAuth.Principal principal, Custody.Evidence evidence) {
        Custody.View current = view(next, evidence.playerId()); visible(principal, current);
        if (current.transfer() == null || !current.transfer().transferId().equals(evidence.transferId()))
            throw fail("STALE", "Recovery evidence does not identify the current transfer");
        Record transfer = next.transfers.get(evidence.transferId());
        if (transfer.discard != null || discardPending(transfer))
            throw fail("CONFLICT", "A discard operation already controls this transfer");
        if(transfer.phase!=Custody.Phase.RECONCILIATION_REQUIRED) {transfer.heldPhase=transfer.phase;transfer.recovery=null;}
        else if(!Objects.equals(transfer.error,evidence.reason()))transfer.recovery=null;
        transfer.phase = Custody.Phase.RECONCILIATION_REQUIRED; transfer.error = evidence.reason();
    }

    private static void requireAdmin(ControlAuth.Principal principal,Protocol.Request request) {
        if(principal.role()!=ControlAuth.Role.TOWNY || !request.actor().administrator())
            throw fail("FORBIDDEN","Administrator recovery requires an authorized Towny administrator");
    }
    private Custody.RecoveryInspection inspection(Ledger state,UUID playerId)throws IOException {
        Custody.View current=view(state,playerId);Record transfer=current.transfer()==null?null:state.transfers.get(current.transfer().transferId());
        if (transfer != null && transfer.discard == null && transfer.payloadFingerprint != null) loadPayload(transfer);
        return new Custody.RecoveryInspection(compact(current),transfer==null?null:transfer.heldPhase,
                transfer==null?null:transfer.payloadFingerprint,transfer==null?null:transfer.recovery);
    }
    private List<Custody.RecoveryPlan> recoveryPlans(ControlAuth.Principal principal) {
        return ledger.transfers.values().stream().filter(record->record.recovery!=null
                && record.phase==Custody.Phase.RECONCILIATION_REQUIRED && record.recovery.status()!=Custody.RecoveryStatus.COMMITTED
                && record.recovery.requiredBackends().stream().anyMatch(backend->matches(principal,backend)))
                .map(record->record.recovery).toList();
    }
    private static Record recoveryRecord(Ledger state,UUID playerId,UUID transferId,long epoch) {
        Player player=state.players.get(playerId);Record record=state.transfers.get(transferId);
        if(player==null || record==null || !transferId.equals(player.transferId) || !playerId.equals(record.begin.playerId()))
            throw fail("STALE","Recovery does not identify the player's current transfer");
        if(player.epoch!=epoch)throw fail("OWNERSHIP_CONFLICT","Recovery ownership epoch changed");return record;
    }
    private void prepareRecovery(Ledger next,Custody.RecoveryRequest request,Protocol.Request command)throws IOException {
        Record record=recoveryRecord(next,request.playerId(),request.transferId(),request.expectedOwnershipEpoch());
        if (discardPending(record)) throw fail("CONFLICT", "A discard operation already controls this transfer");
        if(record.phase==Custody.Phase.COMPLETE)throw fail("CONFLICT","Completed transfers need no recovery");
        if(record.phase!=Custody.Phase.RECONCILIATION_REQUIRED) {
            record.heldPhase=record.phase;record.phase=Custody.Phase.RECONCILIATION_REQUIRED;record.error="Administrator requested exact-image recovery observations";
        }
        if(record.heldPhase==null || record.heldPhase==Custody.Phase.RECONCILIATION_REQUIRED || record.heldPhase==Custody.Phase.COMPLETE)
            throw fail("NO_SAFE_PHASE","Historical reconciliation did not retain a resumable phase; it must remain held");
        if(record.payloadFingerprint!=null)loadPayload(record);
        if(record.recovery!=null && record.recovery.status()!=Custody.RecoveryStatus.COMMITTED
                && record.recovery.createdAtMillis()>=System.currentTimeMillis()-120_000)return;
        List<Custody.Backend> required=switch(record.heldPhase) {
            case REQUESTED,SOURCE_FROZEN -> List.of(record.source);
            case ESCROWED -> record.closure() && verifiedClosureEscrow(next,record,record.heldPhase)
                    ?List.of(record.destination):List.of(record.source,record.destination);
            case DESTINATION_STAGED,OWNERSHIP_COMMITTED,ACTIVATED -> {
                if(record.closure() && !verifiedClosureEscrow(next,record,record.heldPhase))throw fail("UNPROVEN_ESCROW","Closure source escrow evidence is incomplete");
                yield List.of(record.destination);
            }
            default -> throw fail("NO_SAFE_PHASE","This held phase cannot resume automatically");
        };
        record.recovery=new Custody.RecoveryPlan(UUID.randomUUID(),request.playerId(),request.transferId(),request.expectedOwnershipEpoch(),
                record.heldPhase,required,List.of(),Custody.RecoveryStatus.WAITING,"Waiting for exact backend journal and storage observations",System.currentTimeMillis(),
                new Custody.RecoveryAudit(command.actor().id(),command.commandId(),System.currentTimeMillis()),null);
    }
    private void proveRecovery(Ledger next,ControlAuth.Principal principal,Custody.RecoveryProof proof)throws IOException {
        Record record=recoveryRecord(next,proof.playerId(),proof.transferId(),proof.ownershipEpoch());var plan=record.recovery;
        if(record.phase!=Custody.Phase.RECONCILIATION_REQUIRED || plan==null || !plan.planId().equals(proof.planId())
                || plan.resumePhase()!=record.heldPhase)throw fail("STALE","Recovery observation belongs to a different held plan");
        requireBackend(principal,proof.backend());
        if(!plan.requiredBackends().contains(proof.backend()))throw fail("FORBIDDEN","This backend is not required by the recovery plan");
        long now=System.currentTimeMillis();
        if(proof.observedAtMillis()>now+5_000 || proof.observedAtMillis()<now-120_000)throw fail("STALE","Recovery observation is expired");
        if(proof.ready()) {
            if(proof.expectedFingerprint()==null || !proof.expectedFingerprint().matches("[a-f0-9]{64}")
                    || !proof.expectedFingerprint().equals(proof.observedFingerprint()) || proof.storageReceipt()==null || proof.storageReceipt().isBlank()
                    || proof.journalReceipt()==null || proof.journalReceipt().isBlank() || proof.journalStage()==null
                    || !(discardPending(record) ? proof.backend().equals(record.destination) && proof.journalStage().equals("DISCARD_READY")
                    : validRecoveryStage(record, proof)) || !Objects.equals(record.payloadFingerprint,proof.payloadFingerprint()))
                throw fail("UNPROVEN","Recovery lacks matching durable inventory evidence");
            readyCapability(next,proof.backend());
            if(record.payloadFingerprint!=null)loadPayload(record);
        }
        var proofs=new java.util.ArrayList<>(plan.proofs());proofs.removeIf(value->value.backend().equals(proof.backend()));proofs.add(proof);
        boolean ready=plan.requiredBackends().stream().allMatch(backend->proofs.stream().anyMatch(value->value.backend().equals(backend) && value.ready()));
        record.recovery=new Custody.RecoveryPlan(plan.planId(),plan.playerId(),plan.transferId(),plan.ownershipEpoch(),plan.resumePhase(),
                plan.requiredBackends(),proofs,ready?Custody.RecoveryStatus.READY:Custody.RecoveryStatus.WAITING,
                ready ? (discardPending(record) ? "Empty Towny inventory verified; the discard can be committed"
                        : "Exact saved images and storage checkpoints agree; commit can resume the held phase") : proof.message(),
                plan.createdAtMillis(), plan.requestedBy(), plan.committedBy(), plan.discardReason());
    }
    private static boolean validRecoveryStage(Record record,Custody.RecoveryProof proof) {
        boolean source=proof.backend().equals(record.source);String stage=proof.journalStage();
        return switch(record.heldPhase) {
            case REQUESTED -> source && List.of("EXPORT_READY","EXPORTED").contains(stage);
            case SOURCE_FROZEN -> source && stage.equals("EXPORTED");
            case ESCROWED -> source?List.of("EXPORTED","RELEASED").contains(stage):List.of("UNSTAGED","STAGED").contains(stage);
            case DESTINATION_STAGED -> !source && stage.equals("STAGED");
            case OWNERSHIP_COMMITTED -> !source && List.of("STAGED","ACTIVATED").contains(stage);
            case ACTIVATED -> !source && stage.equals("ACTIVATED");
            default -> false;
        };
    }
    private void commitRecovery(Ledger next,Custody.RecoveryCommit request,Protocol.Request command)throws IOException {
        Record record=recoveryRecord(next,request.playerId(),request.transferId(),request.expectedOwnershipEpoch());var plan=record.recovery;
        if (plan == null || discardPending(record) || !plan.planId().equals(request.planId()))
            throw fail("STALE", "Recovery plan identity changed");
        if(plan.status()==Custody.RecoveryStatus.COMMITTED)return;
        if(record.phase!=Custody.Phase.RECONCILIATION_REQUIRED || record.heldPhase!=plan.resumePhase()
                || plan.status()!=Custody.RecoveryStatus.READY)throw fail("UNPROVEN","Recovery observations are incomplete");
        long now=System.currentTimeMillis();
        for(var backend:plan.requiredBackends()) {
            readyCapability(next,backend);
            if(plan.proofs().stream().noneMatch(proof->proof.backend().equals(backend) && proof.ready() && proof.observedAtMillis()>=now-120_000))
                throw fail("STALE","Recovery observations expired; prepare a fresh plan");
        }
        if(record.payloadFingerprint!=null)loadPayload(record);
        if(record.closure() && record.heldPhase.ordinal()>=Custody.Phase.ESCROWED.ordinal() && !verifiedClosureEscrow(next,record,record.heldPhase))
            throw fail("UNPROVEN_ESCROW","Immutable closure source evidence no longer agrees");
        record.phase=plan.resumePhase();record.error=null;
        record.recovery=new Custody.RecoveryPlan(plan.planId(),plan.playerId(),plan.transferId(),plan.ownershipEpoch(),plan.resumePhase(),
                plan.requiredBackends(),plan.proofs(),Custody.RecoveryStatus.COMMITTED,"Held phase resumed without changing ownership or inventory",plan.createdAtMillis(),
                plan.requestedBy(),new Custody.RecoveryAudit(command.actor().id(),command.commandId(),System.currentTimeMillis()));
    }

    private static boolean discardPending(Record record) {
        return record.recovery != null && record.recovery.discardReason() != null;
    }

    private void prepareDiscard(Ledger next, Custody.DiscardRequest request, Protocol.Request command,
                                SiegeLookup lookup) throws IOException {
        Record record = recoveryRecord(next, request.playerId(), request.transferId(), request.expectedOwnershipEpoch());
        if (!Objects.equals(record.payloadFingerprint, request.payloadFingerprint()))
            throw fail("CONFLICT", "Escrow fingerprint no longer matches");
        if (record.phase != Custody.Phase.ESCROWED
                && !(record.phase == Custody.Phase.RECONCILIATION_REQUIRED && discardPending(record)))
            throw fail("CONFLICT", "Discard requires an unstaged closure escrow");
        requireDiscardable(next, record, lookup);
        if (!compatible(record.exportCapability, readyCapability(next, record.destination)))
            throw fail("INCOMPATIBLE", "Towny is not on the exact escrow inventory version and adapters");
        long now = System.currentTimeMillis();
        if (discardPending(record)) {
            if (!record.recovery.discardReason().equals(request.reason()))
                throw fail("CONFLICT", "An existing discard plan has a different reason");
            if (record.recovery.createdAtMillis() >= now - 120_000) return;
        }
        record.phase = Custody.Phase.RECONCILIATION_REQUIRED;
        record.heldPhase = Custody.Phase.ESCROWED;
        record.error = "Administrator requested a verified escrow discard";
        record.recovery = new Custody.RecoveryPlan(UUID.randomUUID(), request.playerId(), request.transferId(),
                request.expectedOwnershipEpoch(), Custody.Phase.ESCROWED, List.of(record.destination), List.of(),
                Custody.RecoveryStatus.WAITING, "Waiting for a fresh native Towny inventory checkpoint", now,
                new Custody.RecoveryAudit(command.actor().id(), command.commandId(), now), null, request.reason());
    }

    private void commitDiscard(Ledger next, Custody.RecoveryCommit request, Protocol.Request command,
                               SiegeLookup lookup) throws IOException {
        Player player = next.players.get(request.playerId());
        Record record = next.transfers.get(request.transferId());
        if (player == null || record == null || !request.transferId().equals(player.transferId)
                || !request.playerId().equals(record.begin.playerId()))
            throw fail("STALE", "Discard does not identify the player's current transfer");
        if (record.discard != null) {
            if (!record.discard.planId().equals(request.planId()) || request.expectedOwnershipEpoch() != record.sourceEpoch + 1
                    || !player.owner.equals(record.destination) || player.epoch != record.destinationEpoch())
                throw fail("STALE", "Discard replay does not match the committed operation");
            return;
        }
        recoveryRecord(next, request.playerId(), request.transferId(), request.expectedOwnershipEpoch());
        var plan = record.recovery;
        if (!discardPending(record) || !plan.planId().equals(request.planId()) || record.heldPhase != Custody.Phase.ESCROWED
                || record.phase != Custody.Phase.RECONCILIATION_REQUIRED || plan.status() != Custody.RecoveryStatus.READY)
            throw fail("UNPROVEN", "The exact discard plan does not have verified Towny evidence");
        requireDiscardable(next, record, lookup);
        if (!compatible(record.exportCapability, readyCapability(next, record.destination)))
            throw fail("INCOMPATIBLE", "Towny is not on the exact escrow inventory version and adapters");
        long now = System.currentTimeMillis();
        var proof = plan.proofs().stream().filter(candidate -> candidate.ready() && candidate.backend().equals(record.destination)
                        && candidate.journalStage().equals("DISCARD_READY") && candidate.observedAtMillis() >= now - 120_000)
                .findFirst().orElseThrow(() -> fail("STALE", "Discard observations expired; prepare a fresh plan"));
        var audit = new Custody.RecoveryAudit(command.actor().id(), command.commandId(), now);
        record.discard = new Custody.DiscardAudit(plan.planId(), record.payloadFingerprint, plan.discardReason(),
                proof, plan.requestedBy(), audit);
        record.phase = Custody.Phase.COMPLETE;
        record.heldPhase = null;
        record.error = null;
        record.recovery = new Custody.RecoveryPlan(plan.planId(), plan.playerId(), plan.transferId(), plan.ownershipEpoch(),
                plan.resumePhase(), plan.requiredBackends(), plan.proofs(), Custody.RecoveryStatus.COMMITTED,
                "Escrow discarded; Towny ownership restored without delivering escrow contents", plan.createdAtMillis(),
                plan.requestedBy(), audit, plan.discardReason());
        player.owner = record.destination;
        player.epoch = record.destinationEpoch();
    }

    private void abortDiscard(Ledger next, Custody.RecoveryCommit request, Protocol.Request command,
                              SiegeLookup lookup) throws IOException {
        Record record = recoveryRecord(next, request.playerId(), request.transferId(), request.expectedOwnershipEpoch());
        if (record.abortedDiscards.stream().anyMatch(abort -> abort.plan().planId().equals(request.planId()))) return;
        if (record.discard != null || !discardPending(record) || !record.recovery.planId().equals(request.planId())
                || record.phase != Custody.Phase.RECONCILIATION_REQUIRED || record.heldPhase != Custody.Phase.ESCROWED)
            throw fail("STALE", "Abort does not identify a pending closure discard plan");
        requireDiscardable(next, record, lookup);
        record.abortedDiscards.add(new Custody.DiscardAbort(record.recovery,
                new Custody.RecoveryAudit(command.actor().id(), command.commandId(), System.currentTimeMillis())));
        record.phase = Custody.Phase.ESCROWED;
        record.heldPhase = null;
        record.error = null;
        record.recovery = null;
    }

    private void requireDiscardable(Ledger next, Record record, SiegeLookup lookup) throws IOException {
        var source = lookup == null ? null : lookup.get(record.begin.siegeId());
        if (source == null || source.view().lifecycle() != Protocol.Lifecycle.CLOSED
                || source.view().cleanupStatus() != Protocol.CleanupStatus.DELETED
                || !Objects.equals(source.view().workerId(), record.source.workerId())
                || source.view().epoch() != record.source.assignmentEpoch())
            throw fail("CONFLICT", "Discard requires the original closed and retired siege assignment");
        if (record.receipts.containsKey(Custody.Phase.DESTINATION_STAGED)
                || !verifiedClosureEscrow(next, record, Custody.Phase.ESCROWED))
            throw fail("UNPROVEN_ESCROW", "Discard requires a verified source drain and an unstaged closure escrow");
    }

    private static void removeDiscardedPayload(AtomicJsonStore<Custody.Payload> payloadStore, Record record) throws IOException {
        var available = payloadStore.load(record.begin.transferId());
        if (available.isEmpty()) return;
        var payload = available.orElseThrow();
        if (!Protocol.fingerprint(payload).equals(record.payloadFingerprint))
            throw new IOException("Discarded inventory record differs from its audited fingerprint");
        payloadStore.deleteIfMatching(record.begin.transferId(), payload);
    }

    private Custody.Route route(Custody.View view) {
        Custody.Transfer transfer = view.transfer();
        Custody.Backend backend = view.owner();
        boolean allowed = true;
        long epoch = view.ownershipEpoch();
        if (transfer != null && transfer.phase() != Custody.Phase.COMPLETE) {
            if(transfer.phase()==Custody.Phase.REQUESTED || transfer.phase()==Custody.Phase.SOURCE_FROZEN) {
                backend=transfer.source();epoch=transfer.sourceEpoch();
                allowed=backend.equals(view.owner()) && epoch==view.ownershipEpoch();
                if(allowed && transfer.phase()==Custody.Phase.SOURCE_FROZEN)try {
                    Record record=ledger.transfers.get(transfer.transferId());
                    if(record==null || record.payloadFingerprint==null)allowed=false;else loadPayload(record);
                }catch(IOException error){allowed=false;}
            }else {
                allowed = transfer.phase() == Custody.Phase.ESCROWED || transfer.phase() == Custody.Phase.DESTINATION_STAGED
                        || transfer.phase() == Custody.Phase.OWNERSHIP_COMMITTED || transfer.phase() == Custody.Phase.ACTIVATED;
                backend = transfer.destination(); epoch = transfer.destinationEpoch();
            }
        }
        if (view.owner().kind() == Custody.Kind.ESCROW) { backend = Custody.Backend.towny(); allowed = false; }
        if (transfer != null && transfer.reason() == Custody.Reason.CLOSURE_RETURN
                && transfer.phase() != Custody.Phase.COMPLETE) {
            Record record = ledger.transfers.get(transfer.transferId());
            try {
                allowed = verifiedClosureEscrow(ledger, record)
                        && compatible(record.exportCapability, readyCapability(ledger, Custody.Backend.towny()));
            } catch (IOException | Rejected error) { allowed = false; }
            backend = Custody.Backend.towny(); epoch = transfer.destinationEpoch();
        }
        String name = backend.kind() == Custody.Kind.TOWNY ? mainServerName : serverNames.get(backend.workerId());
        if (name == null) allowed = false;
        Custody.Capability capability = ledger.capabilities.get(backendKey(backend));
        if (capability == null || !capability.ready() || capability.expiresAtMillis() <= System.currentTimeMillis()) allowed = false;
        return new Custody.Route(view.playerId(), name, transfer == null ? null : transfer.transferId(), epoch,
                backend.assignmentEpoch(), transfer == null ? null : transfer.phase(), allowed,
                System.currentTimeMillis() + 15_000, allowed ? "" : "Inventory custody is frozen pending recovery");
    }

    private static Custody.View view(Ledger ledger, UUID playerId) {
        Player player = ledger.players.get(playerId);
        if (player == null) return new Custody.View(playerId, Custody.Backend.towny(), 0, null);
        Record transfer = ledger.transfers.get(player.transferId);
        return new Custody.View(playerId, player.owner, player.epoch, transfer == null ? null : transfer.view());
    }
    /** Chat reads this immutable index without acquiring the durable control-plane lock. */
    ChatRelay.Owner chatOwner(UUID playerId) {
        ChatOwner owner = chatOwners.get(playerId);
        return owner != null && owner.expiresAtMillis() > System.currentTimeMillis() ? owner.owner() : null;
    }
    private void publishChatOwners() {
        Map<UUID, ChatOwner> next = new LinkedHashMap<>();
        ledger.players.forEach((id, player) -> {
            Record transfer = ledger.transfers.get(player.transferId);
            Custody.Capability capability = ledger.capabilities.get(backendKey(player.owner));
            if (player.owner.kind() == Custody.Kind.WORKER && transfer != null
                    && transfer.phase == Custody.Phase.COMPLETE && capability != null && capability.ready())
                next.put(id, new ChatOwner(new ChatRelay.Owner(player.owner, player.epoch), capability.expiresAtMillis()));
        });
        chatOwners = Map.copyOf(next);
    }
    private Custody.View hydrate(Custody.View view) throws IOException {
        Custody.Transfer transfer = view.transfer();
        if (transfer == null) return view;
        Record record = ledger.transfers.get(transfer.transferId());
        if (record.payloadFingerprint == null || record.discard != null) return view;
        return new Custody.View(view.playerId(), view.owner(), view.ownershipEpoch(), new Custody.Transfer(
                transfer.transferId(), transfer.playerId(), transfer.siegeId(), transfer.reason(), transfer.deathId(),
                transfer.source(), transfer.destination(), transfer.sourceEpoch(), transfer.destinationEpoch(),
                transfer.phase(), loadPayload(record), transfer.receipts(), transfer.createdAtMillis(), transfer.error()));
    }
    private Custody.Payload loadPayload(Record record) throws IOException {
        Custody.Payload payload = payloads.load(record.begin.transferId())
                .orElseThrow(() -> new IOException("Referenced custody inventory image is missing; reconciliation is required"));
        if (!Protocol.fingerprint(payload).equals(record.payloadFingerprint))
            throw new IOException("Referenced custody inventory image differs; reconciliation is required");
        return payload;
    }
    private static Custody.View compact(Custody.View view) {
        Custody.Transfer transfer = view.transfer();
        if (transfer == null) return view;
        return new Custody.View(view.playerId(), view.owner(), view.ownershipEpoch(), new Custody.Transfer(
                transfer.transferId(), transfer.playerId(), transfer.siegeId(), transfer.reason(), transfer.deathId(),
                transfer.source(), transfer.destination(), transfer.sourceEpoch(), transfer.destinationEpoch(),
                transfer.phase(), null, transfer.receipts(), transfer.createdAtMillis(), transfer.error(), transfer.discard()));
    }
    private static boolean isVisible(ControlAuth.Principal principal, Custody.View view) {
        return principal.role() == ControlAuth.Role.TOWNY || principal.role() == ControlAuth.Role.WORKER
                && (matches(principal, view.owner()) || view.transfer() != null
                && (matches(principal, view.transfer().source()) || matches(principal, view.transfer().destination())));
    }
    private static void visible(ControlAuth.Principal principal, Custody.View view) {
        if (!isVisible(principal, view)) throw fail("FORBIDDEN", "Backend has no custody of this player");
    }
    private static boolean matches(ControlAuth.Principal principal, Custody.Backend backend) {
        return backend.kind() == Custody.Kind.TOWNY ? principal.role() == ControlAuth.Role.TOWNY
                : backend.kind() == Custody.Kind.WORKER && principal.role() == ControlAuth.Role.WORKER
                && backend.workerId().equals(principal.workerId());
    }
    private static void requireBackend(ControlAuth.Principal principal, Custody.Backend backend) {
        if (!matches(principal, backend)) throw fail("FORBIDDEN", "Credential does not own the required backend");
    }
    private static Custody.Capability readyCapability(Ledger ledger, Custody.Backend backend) {
        Custody.Capability capability = ledger.capabilities.get(backendKey(backend));
        if (capability == null || !capability.ready() || capability.expiresAtMillis() <= System.currentTimeMillis())
            throw fail("UNAVAILABLE", "Source or destination inventory backend is unavailable or quarantined");
        return capability;
    }
    private static boolean compatible(Custody.Capability source, Custody.Capability destination) {
        return source != null && destination != null && source.codec().equals(destination.codec())
                && source.minecraftVersion().equals(destination.minecraftVersion())
                && source.dataVersion() == destination.dataVersion() && source.adapters().equals(destination.adapters());
    }

    /** A source-drained immutable image, rather than online presence, permits deleting a finished battlefield. */
    private boolean verifiedClosureEscrow(Ledger state, Record transfer) throws IOException {
        return verifiedClosureEscrow(state,transfer,transfer==null?null:transfer.phase);
    }
    private boolean verifiedClosureEscrow(Ledger state, Record transfer,Custody.Phase phase) throws IOException {
        if (transfer == null || !transfer.closure() || transfer.exportCapability == null
                || !transfer.receipts.containsKey(Custody.Phase.SOURCE_FROZEN)
                || !transfer.receipts.containsKey(Custody.Phase.ESCROWED)
                || transfer.payloadFingerprint == null || transfer.source.kind() != Custody.Kind.WORKER
                || !transfer.source.siegeId().equals(transfer.begin.siegeId())
                || transfer.source.assignmentEpoch() != transfer.begin.assignmentEpoch()
                || !transfer.destination.equals(Custody.Backend.towny())
                || !List.of(Custody.Phase.ESCROWED, Custody.Phase.DESTINATION_STAGED,
                Custody.Phase.OWNERSHIP_COMMITTED, Custody.Phase.ACTIVATED).contains(phase)) return false;
        Player player = state.players.get(transfer.begin.playerId());
        if (player == null || !transfer.begin.transferId().equals(player.transferId)) return false;
        boolean sourceEscrow = (phase == Custody.Phase.ESCROWED || phase == Custody.Phase.DESTINATION_STAGED)
                && player.owner.equals(Custody.Backend.escrow(transfer.source)) && player.epoch == transfer.sourceEpoch + 1;
        boolean mainCommitted = (phase == Custody.Phase.OWNERSHIP_COMMITTED || phase == Custody.Phase.ACTIVATED)
                && player.owner.equals(transfer.destination) && player.epoch == transfer.destinationEpoch();
        if (!sourceEscrow && !mainCommitted) return false;
        Custody.Payload payload = loadPayload(transfer);
        return Protocol.fingerprint(new Custody.Advance(transfer.begin.transferId(), transfer.begin.playerId(), transfer.sourceEpoch,
                Custody.Phase.SOURCE_FROZEN, transfer.receipts.get(Custody.Phase.SOURCE_FROZEN), payload))
                .equals(transfer.fingerprints.get(Custody.Phase.SOURCE_FROZEN))
                && Protocol.fingerprint(new Custody.Advance(transfer.begin.transferId(), transfer.begin.playerId(), transfer.sourceEpoch,
                Custody.Phase.ESCROWED, transfer.receipts.get(Custody.Phase.ESCROWED), null))
                .equals(transfer.fingerprints.get(Custody.Phase.ESCROWED))
                && transfer.exportCapability.codec().equals(payload.codec())
                && transfer.exportCapability.minecraftVersion().equals(payload.minecraftVersion())
                && transfer.exportCapability.dataVersion() == payload.dataVersion();
    }
    private static String backendKey(ControlAuth.Principal principal) {
        return principal.role() == ControlAuth.Role.TOWNY ? "towny" : "worker:" + principal.workerId();
    }
    private static String backendKey(Custody.Backend backend) {
        return backend.kind() == Custody.Kind.TOWNY ? "towny" : "worker:" + backend.workerId();
    }
    private static Rejected fail(String code, String message) { return new Rejected(code, message); }
    @Override public synchronized void close() throws IOException {
        try { payloads.close(); } finally { store.close(); }
    }

    private static final class Rejected extends RuntimeException {
        final String code;
        Rejected(String code, String message) { super(message); this.code = code; }
    }
    private static final class Ledger {
        Map<UUID, Player> players = new LinkedHashMap<>();
        Map<UUID, Record> transfers = new LinkedHashMap<>();
        Map<UUID, UUID> deaths = new LinkedHashMap<>();
        Map<String, Custody.Capability> capabilities = new LinkedHashMap<>();
    }
    private static final class Player {
        Custody.Backend owner = Custody.Backend.towny(); long epoch; UUID transferId;
    }
    private static final class Record {
        Custody.Begin begin; Custody.Backend source; Custody.Backend destination; long sourceEpoch;
        Custody.Phase phase = Custody.Phase.REQUESTED; String payloadFingerprint;
        Custody.Phase heldPhase;Custody.RecoveryPlan recovery;
        Custody.Capability exportCapability;
        Custody.DiscardAudit discard;
        List<Custody.DiscardAbort> abortedDiscards = new java.util.ArrayList<>();
        Map<Custody.Phase, String> receipts = new LinkedHashMap<>();
        Map<Custody.Phase, String> fingerprints = new LinkedHashMap<>();
        long createdAtMillis = System.currentTimeMillis(); String error;
        Record(Custody.Begin begin, Custody.Backend source, Custody.Backend destination, long sourceEpoch) {
            this.begin = begin; this.source = source; this.destination = destination; this.sourceEpoch = sourceEpoch;
        }
        boolean closure() { return begin.reason() == Custody.Reason.CLOSURE_RETURN; }
        long destinationEpoch() { return sourceEpoch + (closure() ? 2 : 1); }
        Custody.Transfer view() { return new Custody.Transfer(begin.transferId(), begin.playerId(), begin.siegeId(),
                begin.reason(), begin.deathId(), source, destination, sourceEpoch, destinationEpoch(), phase, null,
                receipts, createdAtMillis, error, discard); }
    }
}
