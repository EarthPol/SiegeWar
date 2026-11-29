package com.earthpol.siege.runtime.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Deterministic, single-owner siege state. The adapter owns thread confinement and persistence. */
public final class SiegeEngine {
    public enum Phase { PREPARATION, INTERMISSION, BATTLE, RETURN_ONLY, RECOVERY_REQUIRED }
    public enum Side { ATTACKERS, DEFENDERS, NONE }
    public enum Scope { ENTER, PREPARE, FIGHT, CAPTURE }
    public enum Aggregation { NET, WINNER_TAKES_ALL }

    public record Rules(long captureDurationMillis, long controlIntervalMillis,
                        int attackerControlPoints, int defenderControlPoints,
                        int attackerDeathPoints, int defenderDeathPoints,
                        boolean reversalBonusEnabled, double reversalBonusFactor,
                        Aggregation aggregation, int requiredBattleSessions) {
        public Rules {
            Objects.requireNonNull(aggregation, "aggregation");
            if (captureDurationMillis <= 0 || controlIntervalMillis <= 0 || requiredBattleSessions <= 0
                    || attackerControlPoints < 0 || defenderControlPoints < 0
                    || attackerDeathPoints < 0 || defenderDeathPoints < 0
                    || !Double.isFinite(reversalBonusFactor) || reversalBonusFactor < 0
                    || (reversalBonusEnabled && reversalBonusFactor == 0))
                throw new IllegalArgumentException("Invalid siege rules");
        }
    }

    public record Spec(UUID siegeId, UUID snapshotId, Rules rules) {
        public Spec {
            Objects.requireNonNull(siegeId, "siegeId");
            Objects.requireNonNull(snapshotId, "snapshotId");
            Objects.requireNonNull(rules, "rules");
        }
    }

    public record BattlePlan(UUID battleId, long startsAtMillis, long endsAtMillis) {
        public BattlePlan {
            Objects.requireNonNull(battleId, "battleId");
            if (startsAtMillis < 0 || endsAtMillis <= startsAtMillis)
                throw new IllegalArgumentException("Invalid battle window");
        }
    }

    /** A null battleId denotes preparation access; battle grants last until their battle ends. */
    public record Grant(UUID grantId, UUID playerId, Side side, Set<Scope> scopes,
                        UUID battleId, long validFromMillis, long expiresAtMillis) {
        public Grant {
            Objects.requireNonNull(grantId, "grantId");
            Objects.requireNonNull(playerId, "playerId");
            Objects.requireNonNull(side, "side");
            scopes = Set.copyOf(scopes);
            if (validFromMillis < 0 || expiresAtMillis <= validFromMillis)
                throw new IllegalArgumentException("Invalid grant validity");
            if (side == Side.NONE && (scopes.contains(Scope.FIGHT) || scopes.contains(Scope.CAPTURE)
                    || scopes.contains(Scope.PREPARE)))
                throw new IllegalArgumentException("Spectators may only enter");
            if (battleId == null && (scopes.contains(Scope.FIGHT) || scopes.contains(Scope.CAPTURE)))
                throw new IllegalArgumentException("Combat requires a battle grant");
        }
    }

    public record Presence(UUID playerId, boolean online, boolean alive, boolean captureEligible) {
        public Presence { Objects.requireNonNull(playerId, "playerId"); }
    }
    public record Capture(UUID playerId, Side side, long startedAtMillis, long completesAtMillis) {}
    public record Controller(UUID playerId, Side side) {}
    public record Result(UUID resultId, UUID siegeId, UUID battleId, int attackerPoints,
                         int defenderPoints, int balanceAdjustment, int siegeBalance,
                         int battlesCompleted, boolean terminal, Side winner, long endedAtMillis) {}
    public record State(Spec spec, Phase phase, long revision, BattlePlan battle,
                        List<Grant> grants, List<Capture> captures, List<Controller> controllers,
                        Side controllingSide, int reversals, int attackerPoints, int defenderPoints,
                        int siegeBalance, int battlesCompleted, List<Result> results,
                        Set<UUID> deathIds, long nextControlAtMillis, long lastTickMillis, UUID cancellationId) {
        public State(Spec spec, Phase phase, long revision, BattlePlan battle, List<Grant> grants,
                     List<Capture> captures, List<Controller> controllers, Side controllingSide, int reversals,
                     int attackerPoints, int defenderPoints, int siegeBalance, int battlesCompleted, List<Result> results,
                     Set<UUID> deathIds, long nextControlAtMillis, long lastTickMillis) {
            this(spec,phase,revision,battle,grants,captures,controllers,controllingSide,reversals,attackerPoints,
                    defenderPoints,siegeBalance,battlesCompleted,results,deathIds,nextControlAtMillis,lastTickMillis,null);
        }
        public State {
            Objects.requireNonNull(spec, "spec");
            Objects.requireNonNull(phase, "phase");
            Objects.requireNonNull(controllingSide, "controllingSide");
            grants = List.copyOf(grants);
            captures = List.copyOf(captures);
            controllers = List.copyOf(controllers);
            results = List.copyOf(results);
            deathIds = Set.copyOf(deathIds);
            if (cancellationId != null && (phase != Phase.RETURN_ONLY || results.stream().anyMatch(Result::terminal)))
                throw new IllegalArgumentException("Cancellation cannot replace a completed result");
        }

        public int pendingBalanceAdjustment() {
            return phase == Phase.BATTLE ? battleAdjustment(spec.rules(), attackerPoints, defenderPoints) : 0;
        }

        /** The worker observed this window expire before it entered battle. */
        public boolean missedBattle() {
            return SiegeEngine.missedBattle(phase, battle, lastTickMillis, results);
        }
    }

    private final Spec spec;
    private final NativeBattleRules nativeRules;
    private Phase phase = Phase.PREPARATION;
    private long revision;
    private BattlePlan battle;
    private final List<Grant> grants = new ArrayList<>();
    private final Map<UUID, Capture> captures = new LinkedHashMap<>();
    private final Map<UUID, Controller> controllers = new LinkedHashMap<>();
    private Side controllingSide = Side.NONE;
    private int reversals;
    private int attackerPoints;
    private int defenderPoints;
    private int siegeBalance;
    private int battlesCompleted;
    private final List<Result> results = new ArrayList<>();
    private final Set<UUID> deathIds = new HashSet<>();
    private long nextControlAtMillis;
    private long lastTickMillis;
    private UUID cancellationId;
    private Side decidedWinner;

    public SiegeEngine(Spec spec) { this(spec, null); }

    public SiegeEngine(Spec spec, NativeBattleRules nativeRules) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.nativeRules = nativeRules;
        if (nativeRules != null) siegeBalance = nativeRules.initialSiegeBalance();
    }

    /** Restoring an executing battle requires explicit operator recovery before any further play. */
    public static SiegeEngine restore(State state) {
        return restore(state, null);
    }

    public static SiegeEngine restore(State state, NativeBattleRules nativeRules) {
        return restore(state, nativeRules, null);
    }

    public static SiegeEngine restore(State state, NativeBattleRules nativeRules, Side decidedWinner) {
        Objects.requireNonNull(state, "state");
        SiegeEngine engine = new SiegeEngine(state.spec(), nativeRules);
        engine.phase = state.phase() == Phase.BATTLE ? Phase.RECOVERY_REQUIRED : state.phase();
        engine.revision = state.revision() + (state.phase() == Phase.BATTLE ? 1 : 0);
        engine.battle = state.battle();
        engine.grants.addAll(state.grants());
        state.captures().forEach(c -> engine.captures.put(c.playerId(), c));
        state.controllers().forEach(c -> engine.controllers.put(c.playerId(), c));
        engine.controllingSide = state.controllingSide();
        engine.reversals = state.reversals();
        engine.attackerPoints = state.attackerPoints();
        engine.defenderPoints = state.defenderPoints();
        engine.siegeBalance = state.siegeBalance();
        engine.battlesCompleted = state.battlesCompleted();
        engine.results.addAll(state.results());
        engine.deathIds.addAll(state.deathIds());
        engine.nextControlAtMillis = state.nextControlAtMillis();
        engine.lastTickMillis = state.lastTickMillis();
        engine.cancellationId = state.cancellationId();
        engine.decidedWinner = decidedWinner;
        return engine;
    }

    public synchronized State snapshot() {
        return new State(spec, phase, revision, battle, grants, new ArrayList<>(captures.values()),
                new ArrayList<>(controllers.values()), controllingSide, reversals, attackerPoints,
                defenderPoints, siegeBalance, battlesCompleted, results, deathIds,
                nextControlAtMillis, lastTickMillis, cancellationId);
    }

    public synchronized Phase phase() { return phase; }
    /** Constant-time identity for owner-thread protection queries; no full checkpoint allocation. */
    public synchronized UUID activeBattleId() { return phase==Phase.BATTLE&&battle!=null?battle.battleId():null; }

    /** Seals current play without finishing its battle or inventing a political winner. */
    public synchronized void cancel(UUID id) {
        Objects.requireNonNull(id);
        if (cancellationId != null) {
            if (!cancellationId.equals(id)) throw new IllegalStateException("Cancellation identity cannot change");
            return;
        }
        if (results.stream().anyMatch(Result::terminal) || phase == Phase.RETURN_ONLY)
            throw new IllegalStateException("Completed siege cannot be recast as cancelled");
        cancellationId = id;
        captures.clear(); controllers.clear(); controllingSide = Side.NONE;
        phase = Phase.RETURN_ONLY; revision++;
    }

    /** White banners pause scoring for the remaining sessions. Custom outcomes seal immediately. */
    public synchronized void decideVictory(Side winner, boolean immediate) {
        Objects.requireNonNull(winner);
        if (phase == Phase.RETURN_ONLY || decidedWinner != null || !immediate && winner == Side.NONE)
            throw new IllegalStateException("The siege cannot accept another victory decision");
        decidedWinner = winner;
        captures.clear();
        controllers.clear();
        controllingSide = Side.NONE;
        reversals = 0;
        attackerPoints = 0;
        defenderPoints = 0;
        if (immediate) phase = Phase.RETURN_ONLY;
        revision++;
    }

    public synchronized void grant(Grant grant) {
        Objects.requireNonNull(grant, "grant");
        if (phase == Phase.RETURN_ONLY) throw new IllegalStateException("Siege is complete");
        Grant existing = grants.stream().filter(g -> sameGrantSlot(g, grant)).findFirst().orElse(null);
        if (grant.equals(existing)) return;
        if (grants.stream().anyMatch(g -> g.grantId().equals(grant.grantId()) && !g.equals(grant)))
            throw new IllegalArgumentException("Grant ID already has different contents");
        grants.removeIf(g -> sameGrantSlot(g, grant));
        grants.add(grant);
        if (nativeRules == null) {
            removeParticipation(grant.playerId());
        } else if (battle != null && battle.battleId().equals(grant.battleId())) {
            Capture capture = captures.get(grant.playerId());
            Controller controller = controllers.get(grant.playerId());
            if (!grant.scopes().contains(Scope.CAPTURE) || capture != null && capture.side() != grant.side()
                    || controller != null && controller.side() != grant.side()) removeParticipation(grant.playerId());
        }
        revision++;
    }

    /** Validate the whole admission before changing any grant or participation state. */
    public synchronized void grantAll(Collection<Grant> supplied) {
        List<Grant> incoming = List.copyOf(supplied);
        if (phase == Phase.RETURN_ONLY) throw new IllegalStateException("Siege is complete");
        for (int index = 0; index < incoming.size(); index++) {
            Grant grant = incoming.get(index);
            if (grants.stream().anyMatch(existing -> existing.grantId().equals(grant.grantId()) && !existing.equals(grant)))
                throw new IllegalArgumentException("Grant ID already has different contents");
            for (int earlier = 0; earlier < index; earlier++)
                if (incoming.get(earlier).grantId().equals(grant.grantId()) || sameGrantSlot(incoming.get(earlier), grant))
                    throw new IllegalArgumentException("Admission contains duplicate grants");
        }
        incoming.forEach(this::grant);
    }

    private static boolean sameGrantSlot(Grant first, Grant second) {
        return first.playerId().equals(second.playerId()) && Objects.equals(first.battleId(), second.battleId());
    }

    public synchronized void authorize(BattlePlan plan, Collection<Grant> battleGrants) {
        List<Grant> supplied = List.copyOf(battleGrants);
        validateAuthorization(plan, supplied);
        if (results.stream().anyMatch(r -> r.battleId().equals(plan.battleId()))) return;
        if (missedBattle(phase, battle, lastTickMillis, results)) {
            if (battle.equals(plan)) return;
            UUID expiredId = battle.battleId();
            grants.removeIf(grant -> expiredId.equals(grant.battleId()));
        }
        battle = plan;
        supplied.forEach(this::grant);
        if (phase != Phase.BATTLE) phase = Phase.INTERMISSION;
        revision++;
    }

    /** Validate before persisting external battle facts; this never changes gameplay state. */
    public synchronized void validateAuthorization(BattlePlan plan, Collection<Grant> battleGrants) {
        Objects.requireNonNull(plan, "plan");
        List<Grant> supplied = List.copyOf(battleGrants);
        if (phase == Phase.RETURN_ONLY || phase == Phase.RECOVERY_REQUIRED)
            throw new IllegalStateException("Cannot authorize in " + phase);
        if (results.stream().anyMatch(r -> r.battleId().equals(plan.battleId()))) {
            if (Objects.equals(battle, plan)) return;
            throw new IllegalArgumentException("Battle already completed");
        }
        if (battle != null && !battle.equals(plan)
                && (battle.battleId().equals(plan.battleId())
                    || !missedBattle(phase, battle, lastTickMillis, results)
                    && results.stream().noneMatch(r -> r.battleId().equals(battle.battleId()))))
            throw new IllegalStateException("Another battle is authorized");
        Set<UUID> players = new HashSet<>();
        Set<UUID> ids = new HashSet<>();
        for (Grant grant : supplied) {
            if (!plan.battleId().equals(grant.battleId()) || grant.validFromMillis() > plan.startsAtMillis()
                    || grant.expiresAtMillis() <= plan.startsAtMillis()
                    || !players.add(grant.playerId()) || !ids.add(grant.grantId()))
                throw new IllegalArgumentException("Invalid or duplicate battle grant");
            if (grants.stream().anyMatch(g -> g.grantId().equals(grant.grantId()) && !g.equals(grant)))
                throw new IllegalArgumentException("Grant ID already has different contents");
        }
    }

    public synchronized Side side(UUID playerId, long nowMillis) {
        Grant active = effectiveGrant(playerId, nowMillis);
        return active == null ? Side.NONE : active.side();
    }

    public synchronized boolean allowed(UUID playerId, Scope scope, long nowMillis) {
        Objects.requireNonNull(scope, "scope");
        Grant active = effectiveGrant(playerId, nowMillis);
        if (active == null || !active.scopes().contains(scope)) return false;
        return (scope != Scope.FIGHT && scope != Scope.CAPTURE)
                || (phase == Phase.BATTLE && Objects.equals(active.battleId(), battle.battleId()));
    }

    private Grant effectiveGrant(UUID playerId, long nowMillis) {
        if (phase == Phase.RETURN_ONLY || phase == Phase.RECOVERY_REQUIRED) return null;
        if (phase == Phase.BATTLE && battle != null) {
            if (nowMillis < battle.startsAtMillis() || nowMillis >= battle.endsAtMillis()) return null;
            for (Grant grant : grants)
                if (grant.playerId().equals(playerId) && battle.battleId().equals(grant.battleId())
                        && grant.validFromMillis() <= nowMillis && grant.expiresAtMillis() > battle.startsAtMillis())
                    return grant;
        }
        for (Grant grant : grants)
            if (grant.playerId().equals(playerId) && grant.battleId() == null
                    && grant.validFromMillis() <= nowMillis && nowMillis < grant.expiresAtMillis())
                return grant;
        if (phase == Phase.INTERMISSION && battle != null && nowMillis < battle.startsAtMillis()
                && lastTickMillis < battle.endsAtMillis()
                && results.stream().noneMatch(result -> result.battleId().equals(battle.battleId()))) {
            for (Grant grant : grants)
                if (grant.playerId().equals(playerId) && battle.battleId().equals(grant.battleId())
                        && grant.validFromMillis() <= nowMillis && nowMillis < grant.expiresAtMillis())
                    return grant;
        }
        return null;
    }

    public synchronized void tick(long nowMillis, Collection<Presence> presence) {
        Objects.requireNonNull(presence, "presence");
        if (nowMillis < lastTickMillis) throw new IllegalArgumentException("Time cannot move backwards");
        if (phase == Phase.RETURN_ONLY || phase == Phase.RECOVERY_REQUIRED) return;
        if (phase == Phase.INTERMISSION && battle != null
                && results.stream().noneMatch(r -> r.battleId().equals(battle.battleId()))
                && nowMillis >= battle.startsAtMillis() && nowMillis < battle.endsAtMillis()) {
            phase = Phase.BATTLE;
            nextControlAtMillis = nativeRules == null ? nowMillis + spec.rules().controlIntervalMillis() : nowMillis;
        }
        lastTickMillis = nowMillis;
        if (phase != Phase.BATTLE) { revision++; return; }
        if (nowMillis >= battle.endsAtMillis()) { finishBattle(); return; }

        if (decidedWinner == null) {
            Map<UUID, Presence> present = new LinkedHashMap<>();
            presence.forEach(p -> present.put(p.playerId(), p));
            if (nativeRules == null) legacyCaptureTick(nowMillis, present);
            else nativeCaptureTick(nowMillis, present);
        }
        revision++;
    }

    private static boolean missedBattle(Phase phase, BattlePlan battle, long lastTickMillis, List<Result> results) {
        return phase == Phase.INTERMISSION && battle != null && lastTickMillis >= battle.endsAtMillis()
                && results.stream().noneMatch(result -> result.battleId().equals(battle.battleId()));
    }

    private void legacyCaptureTick(long nowMillis, Map<UUID, Presence> present) {
        Set<UUID> participating = new HashSet<>(captures.keySet());
        participating.addAll(controllers.keySet());
        for (UUID playerId : participating) {
            Presence current = present.get(playerId);
            if (current == null || !current.online() || !current.alive()
                    || !allowed(playerId, Scope.CAPTURE, nowMillis)) removeParticipation(playerId);
        }
        for (Presence current : present.values()) {
            UUID playerId = current.playerId();
            if (!current.online() || !current.alive() || !current.captureEligible()
                    || !allowed(playerId, Scope.CAPTURE, nowMillis)) {
                captures.remove(playerId);
                continue;
            }
            if (controllers.containsKey(playerId)) continue;
            Capture capture = captures.get(playerId);
            if (capture == null) {
                beginCapture(playerId, nowMillis);
            } else if (nowMillis >= capture.completesAtMillis()) {
                completeCapture(capture);
            }
        }
        if (nowMillis >= nextControlAtMillis) {
            awardControlPoints();
            // One observation can award one interval only; never catch up missed server ticks.
            nextControlAtMillis = nowMillis + spec.rules().controlIntervalMillis();
        }
    }

    private void nativeCaptureTick(long nowMillis, Map<UUID, Presence> present) {
        if (nowMillis < nextControlAtMillis) return;
        // The native short timer scores existing controllers before finishing or starting captures.
        awardControlPoints();
        for (Capture capture : List.copyOf(captures.values())) {
            UUID player = capture.playerId();
            if (!canCapture(present.get(player), nowMillis) || side(player, nowMillis) != capture.side()) {
                captures.remove(player);
            } else if (nowMillis / 1_000 >= capture.completesAtMillis() / 1_000) {
                completeCapture(capture);
            }
        }
        for (Presence current : present.values()) {
            UUID player = current.playerId();
            if (!controllers.containsKey(player) && !captures.containsKey(player) && canCapture(current, nowMillis))
                beginCapture(player, nowMillis);
        }
        // Keep the cadence when observations arrive late. One observation can award one interval.
        long interval = spec.rules().controlIntervalMillis();
        nextControlAtMillis = nowMillis + (interval - (nowMillis - nextControlAtMillis) % interval);
    }

    private boolean canCapture(Presence current, long nowMillis) {
        return current != null && current.online() && current.alive() && current.captureEligible()
                && allowed(current.playerId(), Scope.CAPTURE, nowMillis);
    }

    private void beginCapture(UUID playerId, long nowMillis) {
        captures.put(playerId, new Capture(playerId, side(playerId, nowMillis), nowMillis,
                nowMillis + spec.rules().captureDurationMillis()));
    }

    private void completeCapture(Capture capture) {
        captures.remove(capture.playerId());
        if (controllingSide != capture.side()) {
            if (controllingSide != Side.NONE && spec.rules().reversalBonusEnabled()) reversals++;
            controllers.clear();
            controllingSide = capture.side();
        }
        controllers.put(capture.playerId(), new Controller(capture.playerId(), capture.side()));
    }

    private void awardControlPoints() {
        Rules rules = spec.rules();
        int base = controllingSide == Side.ATTACKERS ? rules.attackerControlPoints() : rules.defenderControlPoints();
        int points = controllers.size() * base;
        if (rules.reversalBonusEnabled() && reversals > 0) points = (int) (points * reversals * rules.reversalBonusFactor());
        if (controllingSide == Side.ATTACKERS) attackerPoints += points;
        else if (controllingSide == Side.DEFENDERS) defenderPoints += points;
    }

    /** Returns true only when this death was newly scored in the current battle. */
    public synchronized boolean recordDeath(UUID deathId, UUID playerId, long nowMillis) {
        return recordDeath(deathId, playerId, nowMillis, nativeRules == null);
    }

    public synchronized boolean recordDeath(UUID deathId, UUID playerId, long nowMillis, boolean inSiegeZone) {
        Objects.requireNonNull(deathId, "deathId");
        Objects.requireNonNull(playerId, "playerId");
        if (phase != Phase.BATTLE || decidedWinner != null || nativeRules != null && !inSiegeZone
                || !allowed(playerId, Scope.FIGHT, nowMillis) || deathIds.contains(deathId))
            return false;
        Side side = side(playerId, nowMillis);
        if (side == Side.NONE) return false;
        deathIds.add(deathId);
        int points = side == Side.ATTACKERS ? spec.rules().attackerDeathPoints() : spec.rules().defenderDeathPoints();
        if (nativeRules != null && nativeRules.counterattackEnabled() && controllingSide == side)
            points += (int) ((double) points * controllers.size() / 100 * nativeRules.extraDeathPointsPerControllerPercent());
        if (side == Side.ATTACKERS) defenderPoints += points;
        else attackerPoints += points;
        playerDeparted(playerId);
        revision++;
        return true;
    }

    public synchronized void removePlayer(UUID playerId) {
        Objects.requireNonNull(playerId, "playerId");
        if (playerDeparted(playerId)) revision++;
    }

    private boolean playerDeparted(UUID playerId) {
        // A completed native capture belongs to the side until a reversal or battle end.
        return nativeRules == null ? removeParticipation(playerId) : captures.remove(playerId) != null;
    }

    private boolean removeParticipation(UUID playerId) {
        boolean removed = captures.remove(playerId) != null;
        return (controllers.remove(playerId) != null) || removed;
    }

    public synchronized void recover(long nowMillis) {
        if (phase != Phase.RECOVERY_REQUIRED) throw new IllegalStateException("Recovery is not required");
        if (nowMillis < lastTickMillis) throw new IllegalArgumentException("Time cannot move backwards");
        captures.clear();
        phase = Phase.BATTLE;
        lastTickMillis = nowMillis;
        nextControlAtMillis = nowMillis + spec.rules().controlIntervalMillis();
        if (nowMillis >= battle.endsAtMillis()) finishBattle();
        else revision++;
    }

    /** Native SiegeWar losing-defender rules include the current battle score and balance cap. */
    public synchronized int projectedSiegeBalance() {
        int projected = siegeBalance + battleAdjustment(spec.rules(), attackerPoints, defenderPoints);
        return nativeRules == null || nativeRules.siegeBalanceCap() == -1
                ? projected : Math.min(projected, nativeRules.siegeBalanceCap());
    }

    private static int battleAdjustment(Rules rules, int attackerPoints, int defenderPoints) {
        if (rules.aggregation() == Aggregation.WINNER_TAKES_ALL)
            return attackerPoints > defenderPoints ? attackerPoints : attackerPoints < defenderPoints ? -defenderPoints : 0;
        return attackerPoints - defenderPoints;
    }

    private void finishBattle() {
        if (results.stream().anyMatch(r -> r.battleId().equals(battle.battleId()))) return;
        int adjustment = battleAdjustment(spec.rules(), attackerPoints, defenderPoints);
        siegeBalance += adjustment;
        if (nativeRules != null && nativeRules.siegeBalanceCap() != -1 && (attackerPoints > 0 || defenderPoints > 0))
            siegeBalance = Math.min(siegeBalance, nativeRules.siegeBalanceCap());
        battlesCompleted++;
        boolean terminal = battlesCompleted >= spec.rules().requiredBattleSessions();
        Side winner = terminal ? (decidedWinner != null ? decidedWinner : siegeBalance > 0 ? Side.ATTACKERS : Side.DEFENDERS)
                : (attackerPoints > defenderPoints ? Side.ATTACKERS : attackerPoints < defenderPoints ? Side.DEFENDERS : Side.NONE);
        UUID resultId = UUID.nameUUIDFromBytes((spec.siegeId() + ":" + battle.battleId()).getBytes(StandardCharsets.UTF_8));
        results.add(new Result(resultId, spec.siegeId(), battle.battleId(), attackerPoints, defenderPoints,
                adjustment, siegeBalance, battlesCompleted, terminal, winner, battle.endsAtMillis()));
        captures.clear();
        controllers.clear();
        controllingSide = Side.NONE;
        reversals = 0;
        attackerPoints = 0;
        defenderPoints = 0;
        phase = terminal ? Phase.RETURN_ONLY : Phase.INTERMISSION;
        revision++;
    }
}
