package com.earthpol.siege.bridge.automation;

import com.earthpol.siege.bridge.persistence.CommandOutbox;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.persistence.AtomicJsonStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/** Towny alone chooses windows and participant grants; the worker only executes authorized windows. */
public final class AutomationDriver implements AutoCloseable {
    @FunctionalInterface
    public interface AuthorizationFactory {
        /** Refresh membership, military permissions and preparation grants, including players already on the worker. */
        CompletionStage<Protocol.BattleAuthorization> authorize(Protocol.SiegeView view, SiegeEngine.BattlePlan plan);
    }

    public record PendingBattle(int ordinal, String definitionHash, SiegeEngine.BattlePlan plan, String error, int attempt) {
        public PendingBattle {
            if (ordinal <= 0 || attempt < 0) throw new IllegalArgumentException("Invalid automatic battle ordinal or attempt");
            Objects.requireNonNull(definitionHash); Objects.requireNonNull(plan); Objects.requireNonNull(error);
        }
    }

    private static final Protocol.Actor ACTOR = new Protocol.Actor("towny-automatic-sessions", true);
    private final AtomicJsonStore<PendingBattle> store;
    private final Map<UUID, PendingBattle> pending;
    private final CommandOutbox outbox;
    private final AuthorizationFactory factory;
    private final Consumer<String> warning;
    private final Set<UUID> inFlight = new HashSet<>();
    private final Set<UUID> warned = new HashSet<>();
    private boolean closed;

    public AutomationDriver(Path directory, CommandOutbox outbox, AuthorizationFactory factory,
                            Consumer<String> warning) throws IOException {
        this.outbox = Objects.requireNonNull(outbox);
        this.factory = Objects.requireNonNull(factory);
        this.warning = Objects.requireNonNull(warning);
        store = new AtomicJsonStore<>(directory, PendingBattle.class);
        try { pending = new LinkedHashMap<>(store.loadAll()); }
        catch (IOException | RuntimeException error) { store.close(); throw error; }
    }

    /** Called with accepted coordinator views from the existing bridge I/O pump. */
    public synchronized void advance(List<Protocol.SiegeView> views, long nowMillis) {
        if (closed) return;
        for (Protocol.SiegeView view : views) {
            UUID siegeId = view.definition().siegeId();
            try {
                AutomationPlan schedule = AutomationPlan.read(view.definition().customData()).orElse(null);
                if (schedule == null || view.cancellation() != null) continue;
                if (view.lifecycle() == Protocol.Lifecycle.DECLARED) {
                    UUID regionCommand = commandId(siegeId, "region");
                    if (outbox.get(regionCommand) == null)
                        outbox.enqueue(Protocol.request(regionCommand, "REGION", siegeId, -1, ACTOR,
                                new Protocol.RegionChoice(schedule.region())), null, null);
                    continue;
                }
                if (view.lifecycle() != Protocol.Lifecycle.READY && view.lifecycle() != Protocol.Lifecycle.ACTIVE) continue;
                SiegeEngine.State state = view.runtimeState();
                if (state == null || state.phase() != SiegeEngine.Phase.PREPARATION
                        && state.phase() != SiegeEngine.Phase.INTERMISSION) continue;
                List<SiegeEngine.Result> results = view.results();
                if (results.stream().anyMatch(SiegeEngine.Result::terminal)
                        || results.size() >= view.definition().rules().requiredBattleSessions()) continue;
                boolean missed = state.missedBattle();
                if (state.battle() != null && !missed
                        && results.stream().noneMatch(result -> result.battleId().equals(state.battle().battleId())))
                    continue; // A queued/future window already owns this intermission.
                int ordinal = results.size() + 1;
                if (inFlight.contains(siegeId)) continue;
                PendingBattle next = pending.get(siegeId);
                if (next != null && next.ordinal() != ordinal) next = null;
                UUID command = attemptId(siegeId, "battle", ordinal, next == null ? 0 : next.attempt());
                CommandOutbox.Entry published = outbox.get(command);
                // A possibly delivered command belongs to the worker until it proves that the window never started.
                boolean replace = next != null && ((missed && next.plan().equals(state.battle()))
                        || (published == null && nowMillis >= next.plan().endsAtMillis()));
                if (!replace && published != null) {
                    if (published.status() == CommandOutbox.Status.REJECTED)
                        warnOnce(siegeId, "Automatic battle authorization was rejected; use the existing manual battle/recovery controls: " + published.detail());
                    continue;
                }
                if (!replace && next != null && !next.error().isEmpty()) continue;
                String definitionHash = Protocol.fingerprint(view.definition());
                if (next != null && !next.definitionHash().equals(definitionHash))
                    throw new IllegalStateException("Automatic battle definition differs from its captured declaration");
                if (next == null) {
                    long starts = results.isEmpty() ? nowMillis
                            : Math.addExact(results.getLast().endedAtMillis(), schedule.intermissionMillis());
                    if (Math.addExact(starts, schedule.durationMillis()) <= nowMillis) starts = nowMillis;
                    next = window(siegeId, ordinal, definitionHash, 0, starts, schedule.durationMillis());
                    save(siegeId, next);
                } else if (replace) {
                    next = window(siegeId, ordinal, definitionHash, Math.incrementExact(next.attempt()),
                            Math.max(nowMillis, next.plan().endsAtMillis()), schedule.durationMillis());
                    save(siegeId, next);
                    command = attemptId(siegeId, "battle", ordinal, next.attempt());
                }
                begin(view, next, command);
            } catch (IOException | RuntimeException error) {
                warnOnce(siegeId, "Automatic session scheduling needs attention: " + message(error));
            }
        }
    }

    private void begin(Protocol.SiegeView view, PendingBattle next, UUID command) {
        UUID siegeId = view.definition().siegeId();
        inFlight.add(siegeId);
        try {
            factory.authorize(view, next.plan()).whenComplete((authorization, error) -> {
                synchronized (AutomationDriver.this) {
                    try {
                        if (closed) return;
                        if (error != null) throw new IllegalStateException(message(error), error);
                        if (authorization == null || !next.plan().equals(authorization.plan()))
                            throw new IllegalArgumentException("Authorization factory changed the persisted automatic battle window");
                        outbox.enqueue(Protocol.request(command, "AUTHORIZE", siegeId, -1, ACTOR, authorization), null, null);
                    } catch (IOException | RuntimeException failure) {
                        pause(siegeId, next, failure);
                    } finally { inFlight.remove(siegeId); }
                }
            });
        } catch (RuntimeException error) {
            inFlight.remove(siegeId);
            pause(siegeId, next, error);
        }
    }

    private void pause(UUID siegeId, PendingBattle next, Exception error) {
        try { save(siegeId, new PendingBattle(next.ordinal(), next.definitionHash(), next.plan(), message(error), next.attempt())); }
        catch (IOException failure) { warning.accept("Cannot retain paused automatic session " + siegeId + ": " + message(failure)); }
        warnOnce(siegeId, "Automatic session preparation failed; original declaration and window retained for manual recovery: " + message(error));
    }

    private void save(UUID siegeId, PendingBattle next) throws IOException {
        store.save(siegeId, next); pending.put(siegeId, next);
    }

    private void warnOnce(UUID siegeId, String message) {
        if (warned.add(siegeId)) warning.accept(siegeId + ": " + message);
    }

    private static PendingBattle window(UUID siegeId, int ordinal, String definitionHash, int attempt, long starts, long duration) {
        UUID battleId = attemptId(siegeId, "window", ordinal, attempt);
        return new PendingBattle(ordinal, definitionHash,
                new SiegeEngine.BattlePlan(battleId, starts, Math.addExact(starts, duration)), "", attempt);
    }

    private static UUID attemptId(UUID siegeId, String step, int ordinal, int attempt) {
        return commandId(siegeId, step + ":" + ordinal + (attempt == 0 ? "" : ":" + attempt));
    }

    public static UUID commandId(UUID siegeId, String step) {
        return UUID.nameUUIDFromBytes(("siegebridge:automatic:" + siegeId + ":" + step).getBytes(StandardCharsets.UTF_8));
    }

    private static String message(Throwable error) {
        while (error.getCause() != null && error.getCause() != error) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    @Override public synchronized void close() throws IOException { closed = true; store.close(); }
}
