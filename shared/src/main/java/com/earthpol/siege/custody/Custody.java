package com.earthpol.siege.custody;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Inventory custody messages. Only a committed owner may expose a player's inventory to gameplay. */
public final class Custody {
    private Custody() { }
    public static final int MAX_ITEMS_BYTES = 512 * 1024;
    public static final int MAX_STATE_BYTES = 64 * 1024;
    public enum Kind { TOWNY, WORKER, ESCROW }
    public enum Reason { ENTRY, RETURN, DEATH, CLOSURE_RETURN }
    public enum Phase { REQUESTED, SOURCE_FROZEN, ESCROWED, DESTINATION_STAGED, OWNERSHIP_COMMITTED,
        ACTIVATED, COMPLETE, RECONCILIATION_REQUIRED }

    public record Backend(Kind kind, String workerId, UUID siegeId, long assignmentEpoch) {
        public Backend {
            Objects.requireNonNull(kind);
            if (kind == Kind.TOWNY && (workerId != null || siegeId != null || assignmentEpoch != 0)
                    || kind != Kind.TOWNY && (workerId == null || !workerId.matches("[A-Za-z0-9_-]{1,64}")
                    || siegeId == null || assignmentEpoch <= 0)) throw new IllegalArgumentException("Invalid custody backend");
        }
        public static Backend towny() { return new Backend(Kind.TOWNY, null, null, 0); }
        public static Backend escrow(Backend source) {
            if (source.kind() != Kind.WORKER) throw new IllegalArgumentException("Escrow requires its source worker assignment");
            return new Backend(Kind.ESCROW, source.workerId(), source.siegeId(), source.assignmentEpoch());
        }
    }

    /** itemsBase64 contains the complete opaque Paper inventory encoding, including equipped and nested items. */
    public record Payload(String codec, String minecraftVersion, int dataVersion, String itemsBase64,
                          Map<String, String> state) {
        public Payload {
            if (codec == null || codec.isBlank() || codec.length() > 128 || minecraftVersion == null
                    || minecraftVersion.isBlank() || minecraftVersion.length() > 128 || dataVersion < 0
                    || itemsBase64 == null || itemsBase64.length() > (MAX_ITEMS_BYTES + 2L) / 3 * 4)
                throw new IllegalArgumentException("Invalid inventory payload descriptor");
            if (Base64.getDecoder().decode(itemsBase64).length > MAX_ITEMS_BYTES)
                throw new IllegalArgumentException("Inventory payload exceeds limit");
            state = Map.copyOf(state);
            long bytes = 0;
            for (var entry : state.entrySet()) {
                bytes += entry.getKey().getBytes(StandardCharsets.UTF_8).length;
                bytes += entry.getValue().getBytes(StandardCharsets.UTF_8).length;
                if (bytes > MAX_STATE_BYTES) throw new IllegalArgumentException("Player state exceeds limit");
            }
        }
    }
    public record Player(UUID playerId) { public Player { Objects.requireNonNull(playerId); } }
    /** Advertisement is short-lived and reports actual adapter initialization and quarantine state. */
    public record Capability(String codec, String minecraftVersion, int dataVersion, List<String> adapters,
                             boolean ready, long expiresAtMillis) {
        public Capability {
            if (codec == null || codec.isBlank() || codec.length() > 128 || minecraftVersion == null
                    || minecraftVersion.isBlank() || minecraftVersion.length() > 128 || dataVersion < 0
                    || expiresAtMillis < 0 || adapters.size() > 64) throw new IllegalArgumentException("Invalid backend capability");
            adapters = adapters.stream().sorted().distinct().toList();
            if (adapters.stream().anyMatch(id -> id == null || id.isBlank() || id.length() > 128))
                throw new IllegalArgumentException("Invalid inventory adapter identity");
        }
    }
    public record Begin(UUID transferId, UUID playerId, UUID siegeId, Reason reason, long expectedOwnershipEpoch,
                        long assignmentEpoch, UUID grantId, boolean policyAllowed, UUID deathId) {
        public Begin {
            Objects.requireNonNull(transferId); Objects.requireNonNull(playerId); Objects.requireNonNull(siegeId);
            Objects.requireNonNull(reason);
            if (expectedOwnershipEpoch < 0 || assignmentEpoch <= 0 || reason == Reason.DEATH && deathId == null
                    || reason != Reason.DEATH && deathId != null) throw new IllegalArgumentException("Invalid transfer identity");
        }
    }
    public record Advance(UUID transferId, UUID playerId, long expectedOwnershipEpoch, Phase phase,
                          String receipt, Payload payload) {
        public Advance {
            Objects.requireNonNull(transferId); Objects.requireNonNull(playerId); Objects.requireNonNull(phase);
            if (expectedOwnershipEpoch < 0 || receipt == null || receipt.isBlank() || receipt.length() > 256)
                throw new IllegalArgumentException("Invalid custody receipt");
        }
    }
    public record Evidence(UUID playerId, UUID transferId, String reason) {
        public Evidence {
            Objects.requireNonNull(playerId);
            if (reason == null || reason.isBlank() || reason.length() > 512) throw new IllegalArgumentException("Recovery evidence required");
        }
    }
    public record Transfer(UUID transferId, UUID playerId, UUID siegeId, Reason reason, UUID deathId,
                           Backend source, Backend destination, long sourceEpoch, long destinationEpoch,
                           Phase phase, Payload payload, Map<Phase, String> receipts, long createdAtMillis, String error,
                           DiscardAudit discard) {
        public Transfer(UUID transferId, UUID playerId, UUID siegeId, Reason reason, UUID deathId, Backend source,
                        Backend destination, long sourceEpoch, long destinationEpoch, Phase phase, Payload payload,
                        Map<Phase, String> receipts, long createdAtMillis, String error) {
            this(transferId, playerId, siegeId, reason, deathId, source, destination, sourceEpoch, destinationEpoch,
                    phase, payload, receipts, createdAtMillis, error, null);
        }
        public Transfer {
            Objects.requireNonNull(transferId); Objects.requireNonNull(playerId); Objects.requireNonNull(siegeId);
            Objects.requireNonNull(reason); Objects.requireNonNull(source); Objects.requireNonNull(destination);
            Objects.requireNonNull(phase); receipts = Map.copyOf(receipts);
        }
    }
    public record View(UUID playerId, Backend owner, long ownershipEpoch, Transfer transfer) { }
    public record Views(List<View> players,List<RecoveryPlan> recoveryPlans) {
        public Views(List<View> players){this(players,List.of());}
        public Views { players = List.copyOf(players);recoveryPlans=recoveryPlans==null?List.of():List.copyOf(recoveryPlans); }
    }
    public enum RecoveryStatus { WAITING, READY, COMMITTED }
    public record RecoveryAudit(String actorId,UUID commandId,long atMillis) { }
    public record RecoveryRequest(UUID playerId,UUID transferId,long expectedOwnershipEpoch) {
        public RecoveryRequest { Objects.requireNonNull(playerId);Objects.requireNonNull(transferId);
            if(expectedOwnershipEpoch<0)throw new IllegalArgumentException("Invalid recovery ownership epoch"); }
    }
    public record RecoveryCommit(UUID playerId,UUID transferId,long expectedOwnershipEpoch,UUID planId) {
        public RecoveryCommit { Objects.requireNonNull(playerId);Objects.requireNonNull(transferId);Objects.requireNonNull(planId);
            if(expectedOwnershipEpoch<0)throw new IllegalArgumentException("Invalid recovery ownership epoch"); }
    }
    public record DiscardRequest(UUID playerId, UUID transferId, long expectedOwnershipEpoch,
                                 String payloadFingerprint, String reason) {
        public DiscardRequest {
            Objects.requireNonNull(playerId);
            Objects.requireNonNull(transferId);
            if (expectedOwnershipEpoch < 0 || payloadFingerprint == null || !payloadFingerprint.matches("[a-f0-9]{64}")
                    || reason == null || reason.isBlank() || reason.length() > 300)
                throw new IllegalArgumentException("Discard requires an exact escrow fingerprint and administrator reason");
        }
    }
    public record DiscardAbort(RecoveryPlan plan, RecoveryAudit abortedBy) { }

    /** Terminal closure disposition. Contains evidence digests and audit identities, never item bytes. */
    public record DiscardAudit(UUID planId, String payloadFingerprint, String reason, RecoveryProof observation,
                               RecoveryAudit requestedBy, RecoveryAudit committedBy) {
        public DiscardAudit {
            Objects.requireNonNull(requestedBy);
            Objects.requireNonNull(committedBy);
            if (planId == null || payloadFingerprint == null || !payloadFingerprint.matches("[a-f0-9]{64}")
                    || reason == null || reason.isBlank() || observation == null || !observation.ready()
                    || !planId.equals(observation.planId()) || !payloadFingerprint.equals(observation.payloadFingerprint())
                    || !"DISCARD_READY".equals(observation.journalStage()) || !Backend.towny().equals(observation.backend()))
                throw new IllegalArgumentException("Incomplete escrow discard audit");
        }
    }
    /** Backend-authenticated exact journal/image observation; it never contains item bytes. */
    public record RecoveryProof(UUID planId,UUID playerId,UUID transferId,long ownershipEpoch,Backend backend,
                                boolean ready,String journalStage,String journalReceipt,String storageReceipt,
                                String expectedFingerprint,String observedFingerprint,String payloadFingerprint,
                                String message,long observedAtMillis) {
        public RecoveryProof { Objects.requireNonNull(planId);Objects.requireNonNull(playerId);Objects.requireNonNull(transferId);
            Objects.requireNonNull(backend);
            if(ownershipEpoch<0 || observedAtMillis<0 || message==null || message.length()>512
                    || journalStage!=null && journalStage.length()>64 || journalReceipt!=null && journalReceipt.length()>256
                    || storageReceipt!=null && storageReceipt.length()>256)throw new IllegalArgumentException("Invalid recovery observation");
        }
    }
    public record RecoveryPlan(UUID planId,UUID playerId,UUID transferId,long ownershipEpoch,Phase resumePhase,
                               List<Backend> requiredBackends,List<RecoveryProof> proofs,RecoveryStatus status,
                               String message,long createdAtMillis,RecoveryAudit requestedBy,RecoveryAudit committedBy,
                               String discardReason) {
        public RecoveryPlan(UUID planId, UUID playerId, UUID transferId, long ownershipEpoch, Phase resumePhase,
                            List<Backend> requiredBackends, List<RecoveryProof> proofs, RecoveryStatus status,
                            String message, long createdAtMillis, RecoveryAudit requestedBy, RecoveryAudit committedBy) {
            this(planId, playerId, transferId, ownershipEpoch, resumePhase, requiredBackends, proofs, status,
                    message, createdAtMillis, requestedBy, committedBy, null);
        }
        public RecoveryPlan(UUID planId,UUID playerId,UUID transferId,long ownershipEpoch,Phase resumePhase,
                            List<Backend> requiredBackends,List<RecoveryProof> proofs,RecoveryStatus status,String message,long createdAtMillis) {
            this(planId,playerId,transferId,ownershipEpoch,resumePhase,requiredBackends,proofs,status,message,createdAtMillis,null,null);
        }
        public RecoveryPlan { requiredBackends=List.copyOf(requiredBackends);proofs=List.copyOf(proofs); }
    }
    /** Compact ledger state only. The full immutable inventory image is never exposed by administrator inspection. */
    public record RecoveryInspection(View view,Phase heldPhase,String payloadFingerprint,RecoveryPlan plan) { }
    /** Deliberately excludes payloads. A route authorizes only a frozen join until the backend verifies ownership. */
    public record Route(UUID playerId, String serverName, UUID transferId, long ownershipEpoch,
                        long assignmentEpoch, Phase phase, boolean allowed, long expiresAtMillis, String reason) { }
    public record Routes(List<Route> routes) { public Routes { routes = List.copyOf(routes); } }
}
