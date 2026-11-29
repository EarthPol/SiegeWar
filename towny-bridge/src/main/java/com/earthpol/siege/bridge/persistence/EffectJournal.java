package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.runtime.persistence.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Persist CALLING before any external effect. An ambiguous call is never automatically repeated. */
public final class EffectJournal implements AutoCloseable {
    public enum Kind { METADATA, RESERVATION, PAYOUT, POLITICAL, UNCLAIMED_PAYMENT }
    public enum Status { PENDING, CALLING, APPLIED, RECONCILIATION_REQUIRED }
    public record Effect(UUID effectId, UUID siegeId, Kind kind, UUID accountId, long minorUnits,
                         Status status, String detail) {}
    private final AtomicJsonStore<Effect> store;
    private final Map<UUID, Effect> effects;

    public EffectJournal(Path directory) throws IOException {
        store = new AtomicJsonStore<>(directory, Effect.class);
        try {
            effects = new java.util.LinkedHashMap<>(store.loadAll());
            for (Effect effect : List.copyOf(effects.values())) {
                if (effect.status() == Status.CALLING)
                    save(new Effect(effect.effectId(), effect.siegeId(), effect.kind(), effect.accountId(),
                            effect.minorUnits(), effect.kind() == Kind.METADATA ? Status.PENDING : Status.RECONCILIATION_REQUIRED,
                            "Process ended before the external effect receipt was durable"));
            }
        } catch (IOException | RuntimeException exception) {
            store.close();
            throw exception;
        }
    }

    public synchronized Effect ensure(UUID id, UUID siegeId, Kind kind, UUID accountId, long minorUnits) throws IOException {
        if (minorUnits < 0) throw new IllegalArgumentException("Minor units must be nonnegative");
        Effect existing = effects.get(id);
        if (existing != null) {
            if (!existing.siegeId().equals(siegeId) || existing.kind() != kind
                    || !Objects.equals(existing.accountId(), accountId) || existing.minorUnits() != minorUnits)
                throw new IllegalArgumentException("Effect identity already has different contents");
            return existing;
        }
        return save(new Effect(id, siegeId, kind, accountId, minorUnits, Status.PENDING, ""));
    }

    public synchronized Effect begin(UUID id) throws IOException {
        Effect effect = require(id);
        if (effect.status() != Status.PENDING) return effect;
        return save(new Effect(id, effect.siegeId(), effect.kind(), effect.accountId(), effect.minorUnits(), Status.CALLING, ""));
    }

    public synchronized Effect complete(UUID id, String detail) throws IOException {
        Effect effect = require(id);
        if (effect.status() == Status.APPLIED) return effect;
        if (effect.status() != Status.CALLING) throw new IllegalStateException("External effect was not begun");
        return save(new Effect(id, effect.siegeId(), effect.kind(), effect.accountId(), effect.minorUnits(), Status.APPLIED, detail));
    }

    public synchronized Effect reconcile(UUID id, String detail) throws IOException {
        Effect effect = require(id);
        return save(new Effect(id, effect.siegeId(), effect.kind(), effect.accountId(), effect.minorUnits(),
                Status.RECONCILIATION_REQUIRED, detail));
    }

    public synchronized Effect get(UUID id) { return require(id); }
    /** One external call per stable effect identity; uncertainty is retained instead of retried. */
    public Effect apply(UUID id, UUID siegeId, Kind kind, UUID accountId, long minorUnits,
                        java.util.concurrent.Callable<String> action) throws IOException {
        synchronized (this) {
            Effect effect = ensure(id, siegeId, kind, accountId, minorUnits);
            if (effect.status() != Status.PENDING) return effect;
            begin(id);
        }
        try {
            String reference = action.call();
            if (reference == null || reference.isBlank()) throw new IllegalStateException("Effect returned no receipt");
            return complete(id, reference);
        } catch (Exception error) {
            return reconcile(id, "External effect outcome is ambiguous: " + error.getClass().getSimpleName());
        }
    }
    /** Record an unavailable original recipient without representing a deposit or retrying an attempted payment. */
    public Effect pay(UUID id, UUID siegeId, UUID accountId, long minorUnits, boolean accountUnavailable,
                      java.util.concurrent.Callable<String> action) throws IOException {
        synchronized (this) {
            Effect existing = effects.get(id);
            if (existing != null && existing.kind() == Kind.UNCLAIMED_PAYMENT)
                return ensure(id, siegeId, Kind.UNCLAIMED_PAYMENT, accountId, minorUnits);
            if (accountUnavailable && (existing == null || existing.status() == Status.PENDING)) {
                if (existing != null) ensure(id, siegeId, Kind.PAYOUT, accountId, minorUnits);
                if (minorUnits < 0) throw new IllegalArgumentException("Minor units must be nonnegative");
                return save(new Effect(id, siegeId, Kind.UNCLAIMED_PAYMENT, accountId, minorUnits, Status.APPLIED,
                        "Unclaimed payment. Original Towny account " + accountId + " no longer exists. Amount in minor units: " + minorUnits));
            }
        }
        return apply(id, siegeId, Kind.PAYOUT, accountId, minorUnits, action);
    }
    public synchronized List<Effect> all() { return List.copyOf(effects.values()); }
    private Effect require(UUID id) {
        Effect effect = effects.get(id);
        if (effect == null) throw new IllegalArgumentException("Unknown effect " + id);
        return effect;
    }
    private Effect save(Effect effect) throws IOException {
        store.save(effect.effectId(), effect);
        effects.put(effect.effectId(), effect);
        return effect;
    }
    @Override public void close() throws IOException { store.close(); }
}
