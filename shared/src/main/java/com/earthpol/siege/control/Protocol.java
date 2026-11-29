package com.earthpol.siege.control;

import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.towny.TownyContext;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonNull;
import com.google.gson.Strictness;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.HexFormat;
import java.util.TreeMap;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Shared control-plane values. No Minecraft or Towny objects cross the wire. */
public final class Protocol {
    public static final int VERSION = 1;
    public static final Gson JSON = new GsonBuilder().serializeNulls().setStrictness(Strictness.STRICT).create();
    private Protocol() {}

    public enum Lifecycle { DECLARED, PROVISIONING, PROVISIONING_FAILED, READY, ACTIVE, OUTCOME_RECORDED, RECOVERY_REQUIRED, CANCEL_REQUESTED, CLOSED }
    public enum CleanupStatus { NOT_READY, DRAINING, DELETION_PENDING, DELETED }
    public enum RuntimeStatus { PROVISIONING, READY, FAILED, ACTIVE, RETURN_ONLY, RECOVERY_REQUIRED }
    public enum SettlementStatus { PENDING, APPLYING, APPLIED, RECONCILIATION_REQUIRED }
    public enum EffectStatus { PENDING, APPLYING, APPLIED, RECONCILIATION_REQUIRED }

    /** Administrator status is asserted by the authenticated Towny service after its local permission check. */
    public record Actor(String id, boolean administrator) {
        public Actor { if (id == null || id.isBlank()) throw new IllegalArgumentException("Actor identity required"); }
        public static Actor system(String id) { return new Actor(id, false); }
    }

    public record Request(int schemaVersion, UUID commandId, String type, UUID siegeId,
                          long expectedRevision, Actor actor, JsonObject payload) {
        public Request {
            Objects.requireNonNull(commandId); Objects.requireNonNull(type); Objects.requireNonNull(actor);
            Objects.requireNonNull(payload);
            if (schemaVersion != VERSION) throw new IllegalArgumentException("Unsupported protocol version");
        }
    }

    public record Response(boolean accepted, String code, String message, long revision, JsonElement data) {
        public static Response ok(long revision, Object data) {
            return new Response(true, "OK", "", revision, data == null ? JsonNull.INSTANCE : JSON.toJsonTree(data));
        }
        public static Response error(String code, String message, long revision) {
            return new Response(false, code, message, revision, JsonNull.INSTANCE);
        }
    }

    public static Request request(UUID commandId, String type, UUID siegeId, long expectedRevision, Actor actor, Object payload) {
        JsonObject body = payload == null ? new JsonObject() : JSON.toJsonTree(payload).getAsJsonObject();
        return new Request(VERSION, commandId, type, siegeId, expectedRevision, actor, body);
    }

    public static <T> T read(Response response, Class<T> type) { return JSON.fromJson(response.data(), type); }
    public static <T> T body(Request request, Class<T> type) { return JSON.fromJson(request.payload(), type); }

    /** Object-key ordering must not change an idempotency identity after a process restart. */
    public static String fingerprint(Object value) {
        return fingerprintJson(JSON.toJsonTree(value));
    }

    /** Old persisted identities are expanded only on a retry whose compact identity did not match. */
    public static boolean matchesFingerprint(Object value, String expected) {
        JsonElement json = JSON.toJsonTree(value);
        return fingerprintJson(json).equals(expected) || fingerprintJson(legacyProjections(json)).equals(expected);
    }

    private static String fingerprintJson(JsonElement value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(JSON.toJson(canonical(value)).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }

    private static JsonElement legacyProjections(JsonElement value) {
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            if (object.has("claimFormat") && object.has("claimProfiles") && object.has("siegeId")
                    && object.has("claims") && object.has("settings") && object.has("towns")
                    && object.has("nations") && object.has("residents") && object.has("messages"))
                return com.earthpol.siege.towny.TownyProjectionAdapter.legacyJson(
                        JSON.fromJson(object, TownyContext.Projection.class), JSON);
            JsonObject expanded = new JsonObject();
            object.entrySet().forEach(entry -> expanded.add(entry.getKey(), legacyProjections(entry.getValue())));
            return expanded;
        }
        if (value.isJsonArray()) {
            var expanded = new com.google.gson.JsonArray();
            value.getAsJsonArray().forEach(child -> expanded.add(legacyProjections(child)));
            return expanded;
        }
        return value;
    }

    /** One-time upgrade of retained commands, without changing their logical identity or policy facts. */
    public static JsonElement compactProjections(JsonElement value) {
        if (value.isJsonObject()) {
            JsonObject object = value.getAsJsonObject();
            if (object.has("siegeId") && object.has("revision") && object.has("capturedAtMillis")
                    && object.has("claims") && object.has("settings") && object.has("towns")
                    && object.has("nations") && object.has("residents") && object.has("messages"))
                return JSON.toJsonTree(JSON.fromJson(object, TownyContext.Projection.class));
            JsonObject compact = new JsonObject();
            object.entrySet().forEach(entry -> compact.add(entry.getKey(), compactProjections(entry.getValue())));
            return compact;
        }
        if (value.isJsonArray()) {
            var compact = new com.google.gson.JsonArray();
            value.getAsJsonArray().forEach(child -> compact.add(compactProjections(child)));
            return compact;
        }
        return value;
    }

    private static JsonElement canonical(JsonElement value) {
        if (value.isJsonObject()) {
            JsonObject sorted = new JsonObject();
            new TreeMap<>(value.getAsJsonObject().asMap()).forEach((key, child) -> sorted.add(key, canonical(child)));
            return sorted;
        }
        if (value.isJsonArray()) {
            var array = new com.google.gson.JsonArray();
            value.getAsJsonArray().forEach(child -> array.add(canonical(child)));
            return array;
        }
        return value;
    }

    public record Bounds(UUID worldId, int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ) {
        public Bounds {
            Objects.requireNonNull(worldId);
            if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) throw new IllegalArgumentException("Invalid snapshot bounds");
            Math.addExact(minX, sizeX); Math.addExact(minY, sizeY); Math.addExact(minZ, sizeZ);
        }
        public long blocks() { return Math.multiplyExact(Math.multiplyExact((long) sizeX, sizeY), sizeZ); }
        public boolean contains(int x, int y, int z) {
            return x >= minX && x < (long) minX + sizeX && y >= minY && y < (long) minY + sizeY
                    && z >= minZ && z < (long) minZ + sizeZ;
        }
    }

    public record Claim(UUID townId, int minX, int minZ, int size, boolean peaceful, boolean pvp) {
        public Claim { Objects.requireNonNull(townId); if (size <= 0) throw new IllegalArgumentException("Invalid claim size"); }
        public boolean contains(double x, double z) { return x >= minX && x < (long) minX + size && z >= minZ && z < (long) minZ + size; }
    }

    /** sha256 identifies opaque compressed Structure NBT, not a live world directory or an archive. */
    public record Snapshot(UUID snapshotId, String sha256, long byteLength, Bounds bounds,
                           List<Claim> claims, long capturedAtMillis) {
        public Snapshot {
            Objects.requireNonNull(snapshotId); Objects.requireNonNull(bounds);
            if (sha256 == null || !sha256.matches("[a-f0-9]{64}") || byteLength <= 0 || capturedAtMillis < 0)
                throw new IllegalArgumentException("Invalid snapshot descriptor");
            claims = List.copyOf(claims);
        }
    }

    public record Definition(UUID siegeId, UUID townId, UUID attackingNationId, UUID defendingNationId,
                             String townName, String attackerName, String modeId, Snapshot snapshot,
                             int bannerX, int bannerY, int bannerZ, double captureRadius,
                             double minimumHeightOffset, double worldSize, SiegeEngine.Rules rules,
                             long warChestMinor, long immunityMillis, boolean requireWildernessCapture,
                             String politicalProviderId, Map<String, String> customData, TownyContext.Projection context) {
        public Definition {
            Objects.requireNonNull(siegeId); Objects.requireNonNull(townId); Objects.requireNonNull(attackingNationId);
            Objects.requireNonNull(townName); Objects.requireNonNull(attackerName); Objects.requireNonNull(modeId);
            Objects.requireNonNull(snapshot); Objects.requireNonNull(rules);
            if (politicalProviderId == null || !politicalProviderId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+"))
                throw new IllegalArgumentException("Invalid political provider identity");
            if (!snapshot.bounds().contains(bannerX, bannerY, bannerZ) || !Double.isFinite(captureRadius) || captureRadius <= 0
                    || !Double.isFinite(minimumHeightOffset) || !Double.isFinite(worldSize) || worldSize < captureRadius * 2 + 2
                    || warChestMinor < 0 || immunityMillis < 0) throw new IllegalArgumentException("Invalid siege definition");
            customData = Map.copyOf(customData);
            requireContext(siegeId, context);
            if (context != null) {
                List<Claim> projectedClaims = context.claims().stream().map(claim -> new Claim(claim.townId(),
                        claim.minX(), claim.minZ(), claim.size(), claim.peaceful(), claim.pvp())).toList();
                if (!new java.util.HashSet<>(snapshot.claims()).equals(new java.util.HashSet<>(projectedClaims))
                        || snapshot.claims().size() != projectedClaims.size())
                    throw new IllegalArgumentException("Towny context differs from the declaration claim mask");
            }
        }
        public Definition(UUID siegeId, UUID townId, UUID attackingNationId, UUID defendingNationId,
                          String townName, String attackerName, String modeId, Snapshot snapshot,
                          int bannerX, int bannerY, int bannerZ, double captureRadius,
                          double minimumHeightOffset, double worldSize, SiegeEngine.Rules rules,
                          long warChestMinor, long immunityMillis, boolean requireWildernessCapture,
                          String politicalProviderId, Map<String, String> customData) {
            this(siegeId, townId, attackingNationId, defendingNationId, townName, attackerName, modeId, snapshot,
                    bannerX, bannerY, bannerZ, captureRadius, minimumHeightOffset, worldSize, rules,
                    warChestMinor, immunityMillis, requireWildernessCapture, politicalProviderId, customData, null);
        }
    }

    public record RegionChoice(String regionId) {
        public RegionChoice { if (regionId == null || !regionId.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid region"); }
    }
    public record Regions(List<String> regions) { public Regions { regions = List.copyOf(regions); } }
    public record Assignment(Definition definition, String regionId, String workerId, long epoch, TownyContext.Projection context) {
        public Assignment { Objects.requireNonNull(definition); Objects.requireNonNull(regionId); Objects.requireNonNull(workerId); if (epoch <= 0) throw new IllegalArgumentException("Invalid assignment epoch"); requireContext(definition.siegeId(), context); }
        public Assignment(Definition definition, String regionId, String workerId, long epoch) {
            this(definition, regionId, workerId, epoch, definition.context());
        }
    }
    public record BattleAuthorization(SiegeEngine.BattlePlan plan, List<SiegeEngine.Grant> grants, TownyContext.Projection context) {
        public BattleAuthorization { Objects.requireNonNull(plan); grants = List.copyOf(grants); }
        public BattleAuthorization(SiegeEngine.BattlePlan plan, List<SiegeEngine.Grant> grants) { this(plan, grants, null); }
    }
    public record GrantUpdate(SiegeEngine.Grant grant, TownyContext.Projection context) {
        public GrantUpdate { Objects.requireNonNull(grant); }
        public GrantUpdate(SiegeEngine.Grant grant) { this(grant, null); }
    }
    /** One durable admission and one worker checkpoint for a player's preparation and combat grants. */
    public record Admission(List<SiegeEngine.Grant> grants, TownyContext.Projection context) {
        public Admission {
            grants = List.copyOf(grants);
            if (grants.isEmpty() || grants.size() > 2
                    || grants.stream().map(SiegeEngine.Grant::playerId).distinct().count() != 1
                    || grants.stream().map(SiegeEngine.Grant::side).distinct().count() != 1
                    || grants.stream().map(SiegeEngine.Grant::grantId).distinct().count() != grants.size()
                    || grants.stream().map(SiegeEngine.Grant::battleId).distinct().count() != grants.size()
                    || grants.stream().filter(grant -> grant.battleId() == null).count() != 1
                    || grants.stream().anyMatch(grant -> !grant.scopes().contains(SiegeEngine.Scope.ENTER)))
                throw new IllegalArgumentException("Admission requires unique preparation/combat grants for one player");
        }
    }
    public record AdmissionReceipt(long epoch, Lifecycle lifecycle, List<UUID> grantIds) {
        public AdmissionReceipt { grantIds = List.copyOf(grantIds); }
    }
    public record AdmissionQuery(UUID commandId, long epoch) {
        public AdmissionQuery {
            Objects.requireNonNull(commandId);
            if (epoch <= 0) throw new IllegalArgumentException("Admission query requires a positive assignment epoch");
        }
    }
    /** The positive acknowledgment follows both the worker's durable admission and the coordinator's durable ACK. */
    public record AdmissionStatus(long epoch, Lifecycle lifecycle, boolean acknowledged, boolean succeeded,
                                  String error, List<UUID> grantIds) {
        public AdmissionStatus { Objects.requireNonNull(lifecycle); grantIds = List.copyOf(grantIds); }
    }
    public record WorkerCommand(UUID commandId, UUID siegeId, long epoch, String type, JsonObject payload) {
        public WorkerCommand { Objects.requireNonNull(commandId); Objects.requireNonNull(siegeId); Objects.requireNonNull(type); Objects.requireNonNull(payload); if (epoch <= 0) throw new IllegalArgumentException("Invalid epoch"); }
        public static WorkerCommand of(UUID id, UUID siegeId, long epoch, String type, Object value) {
            return new WorkerCommand(id, siegeId, epoch, type, JSON.toJsonTree(value).getAsJsonObject());
        }
        public <T> T body(Class<T> type) { return JSON.fromJson(payload, type); }
    }
    public record WorkerCommands(List<WorkerCommand> commands) { public WorkerCommands { commands = List.copyOf(commands); } }
    public record WorkerAck(UUID commandId, long epoch, boolean succeeded, String error) { public WorkerAck { Objects.requireNonNull(commandId); } }
    public record WorkerReport(long epoch, RuntimeStatus status, String error, SiegeEngine.State state) {
        public WorkerReport { Objects.requireNonNull(status); if (epoch <= 0) throw new IllegalArgumentException("Invalid epoch"); }
    }
    public record CleanupRequest(long epoch) {
        public CleanupRequest { if (epoch <= 0) throw new IllegalArgumentException("Invalid cleanup epoch"); }
    }
    public record Cancel(String reason) {
        public Cancel { if (reason == null || reason.isBlank() || reason.length() > 512) throw new IllegalArgumentException("Cancellation reason required"); reason = reason.strip(); }
    }
    public record Cancellation(UUID cancellationId, UUID outcomeId, String reason, Actor actor,
                               long requestedAtMillis, long requestedRevision) {
        public Cancellation {
            Objects.requireNonNull(cancellationId); Objects.requireNonNull(outcomeId); Objects.requireNonNull(actor);
            reason = new Cancel(reason).reason();
            if (requestedAtMillis < 0 || requestedRevision <= 0) throw new IllegalArgumentException("Invalid cancellation audit");
        }
    }
    public record CancellationCommand(Assignment assignment, Cancellation cancellation) {
        public CancellationCommand { Objects.requireNonNull(assignment); Objects.requireNonNull(cancellation); }
    }
    public enum VictoryReason { ATTACKER_ABANDON, DEFENDER_SURRENDER, CUSTOM }
    public record DecideVictory(VictoryReason reason, SiegeEngine.Side winner, String victoryId, String victoryName) {
        public DecideVictory {
            Objects.requireNonNull(reason);
            Objects.requireNonNull(winner);
            if (reason == VictoryReason.ATTACKER_ABANDON && winner != SiegeEngine.Side.DEFENDERS
                    || reason == VictoryReason.DEFENDER_SURRENDER && winner != SiegeEngine.Side.ATTACKERS)
                throw new IllegalArgumentException("The winner must be the opposing siege side");
            if ((victoryId == null) != (victoryName == null)
                    || victoryId != null && (reason != VictoryReason.CUSTOM || !victoryId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                            || victoryId.length() > 128 || victoryName.isBlank() || victoryName.length() > 512))
                throw new IllegalArgumentException("Custom victory ID and name are invalid");
        }
    }
    public record VictoryDecision(UUID decisionId, VictoryReason reason, SiegeEngine.Side winner,
                                  String victoryId, String victoryName, Actor actor, long requestedAtMillis) {
        public VictoryDecision {
            Objects.requireNonNull(decisionId);
            Objects.requireNonNull(actor);
            new DecideVictory(reason, winner, victoryId, victoryName);
            if (requestedAtMillis < 0) throw new IllegalArgumentException("Invalid victory decision time");
        }
        public boolean immediate() { return reason == VictoryReason.CUSTOM; }
        public DecideVictory intent() { return new DecideVictory(reason, winner, victoryId, victoryName); }
        public SiegeEngine.Result earlyResult(UUID siegeId, SiegeEngine.State state) {
            if (!immediate()) throw new IllegalStateException("White banner decisions retain the actual battle result");
            return new SiegeEngine.Result(decisionId, siegeId, decisionId, 0, 0, 0, state == null ? 0 : state.siegeBalance(),
                    state == null ? 0 : state.battlesCompleted(), true, winner, requestedAtMillis);
        }
    }
    public record VictoryCommand(Assignment assignment, VictoryDecision decision) {
        public VictoryCommand { Objects.requireNonNull(assignment); Objects.requireNonNull(decision); }
    }
    /** A sealed victory report identifies the exact decision implemented by the assignment's worker. */
    public record VictoryReport(UUID decisionId, WorkerReport report) {
        public VictoryReport { Objects.requireNonNull(decisionId); Objects.requireNonNull(report); }
    }
    /** Destruction is authorized only for this accepted outcome and its existing assignment. */
    public record CleanupTicket(UUID outcomeId, long epoch) {
        public CleanupTicket { Objects.requireNonNull(outcomeId); if (epoch <= 0) throw new IllegalArgumentException("Invalid cleanup epoch"); }
    }
    public record EffectReceipt(String effectId, String type, EffectStatus status, String reference) {
        public EffectReceipt { Objects.requireNonNull(effectId); Objects.requireNonNull(type); Objects.requireNonNull(status); }
    }
    public record SettlementReceipt(UUID outcomeId, SettlementStatus status, List<EffectReceipt> effects, String error) {
        public SettlementReceipt { Objects.requireNonNull(outcomeId); Objects.requireNonNull(status); effects = List.copyOf(effects); }
    }
    public record SiegeView(Definition definition, String regionId, String workerId, long epoch,
                            Lifecycle lifecycle, long revision, SiegeEngine.State runtimeState,
                            List<SiegeEngine.Result> results, SettlementReceipt settlement, String error,
                            CleanupStatus cleanupStatus, Cancellation cancellation, TownyContext.Projection context,
                            VictoryDecision victoryDecision, SiegeEngine.Result decidedResult) {
        public SiegeView { Objects.requireNonNull(definition); Objects.requireNonNull(lifecycle); results = List.copyOf(results);
            cleanupStatus = cleanupStatus == null ? lifecycle == Lifecycle.CLOSED ? CleanupStatus.DELETED
                    : lifecycle == Lifecycle.OUTCOME_RECORDED ? CleanupStatus.DRAINING : CleanupStatus.NOT_READY : cleanupStatus;
            requireContext(definition.siegeId(), context); }
        public SiegeView(Definition definition, String regionId, String workerId, long epoch,
                         Lifecycle lifecycle, long revision, SiegeEngine.State runtimeState,
                         List<SiegeEngine.Result> results, SettlementReceipt settlement, String error,
                         CleanupStatus cleanupStatus, Cancellation cancellation, TownyContext.Projection context) {
            this(definition, regionId, workerId, epoch, lifecycle, revision, runtimeState, results, settlement, error,
                    cleanupStatus, cancellation, context, null, null);
        }
        public SiegeView(Definition definition, String regionId, String workerId, long epoch, Lifecycle lifecycle,
                         long revision, SiegeEngine.State runtimeState, List<SiegeEngine.Result> results,
                         SettlementReceipt settlement, String error, CleanupStatus cleanupStatus, Cancellation cancellation) {
            this(definition, regionId, workerId, epoch, lifecycle, revision, runtimeState, results, settlement, error,
                    cleanupStatus, cancellation, definition.context());
        }
        public SiegeView(Definition definition, String regionId, String workerId, long epoch, Lifecycle lifecycle,
                         long revision, SiegeEngine.State runtimeState, List<SiegeEngine.Result> results,
                         SettlementReceipt settlement, String error) {
            this(definition, regionId, workerId, epoch, lifecycle, revision, runtimeState, results, settlement, error, null, null);
        }
        public SiegeView(Definition definition, String regionId, String workerId, long epoch, Lifecycle lifecycle,
                         long revision, SiegeEngine.State runtimeState, List<SiegeEngine.Result> results,
                         SettlementReceipt settlement, String error, CleanupStatus cleanupStatus) {
            this(definition, regionId, workerId, epoch, lifecycle, revision, runtimeState, results, settlement, error, cleanupStatus, null);
        }
        public SiegeEngine.Result terminalResult() {
            if (decidedResult != null) return decidedResult;
            return results.isEmpty() || !results.getLast().terminal() ? null : results.getLast();
        }
    }
    /** Admission acknowledgement without declaration or current Towny metadata. */
    public record RuntimeView(long epoch, Lifecycle lifecycle, SiegeEngine.State runtimeState) {
        public RuntimeView { Objects.requireNonNull(lifecycle); }
    }
    public record SiegeViews(List<SiegeView> sieges) { public SiegeViews { sieges = List.copyOf(sieges); } }

    private static void requireContext(UUID siegeId, TownyContext.Projection context) {
        if (context != null && !siegeId.equals(context.siegeId()))
            throw new IllegalArgumentException("Towny context identifies a different siege");
    }

    public static UUID outcomeId(UUID siegeId, UUID terminalResultId) {
        return UUID.nameUUIDFromBytes(("outcome:" + siegeId + ":" + terminalResultId).getBytes(StandardCharsets.UTF_8));
    }
    public static UUID cancellationOutcomeId(UUID siegeId, UUID cancellationId) {
        return UUID.nameUUIDFromBytes(("cancellation-outcome:" + siegeId + ":" + cancellationId).getBytes(StandardCharsets.UTF_8));
    }
}
