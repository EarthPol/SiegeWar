package com.earthpol.siege.bridge.api;

import com.earthpol.siege.runtime.core.SiegeEngine.Side;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Local policies run on the Towny global controller; region-owned player mutations must be scheduled separately. */
public final class PolicyRegistry {
    public enum Action { DECLARE, ENTER, PREPARE, FIGHT, CAPTURE, RETRY }
    public record Context(Action action, UUID actorId, UUID siegeId, UUID targetTownId,
                          UUID attackerNationId, String typeId, Side side) {}
    public record Decision(boolean allowed, String reason) {
        public Decision { Objects.requireNonNull(reason, "reason"); }
        public static Decision allow() { return new Decision(true, "Allowed"); }
        public static Decision deny(String reason) { return new Decision(false, reason); }
    }
    @FunctionalInterface public interface Policy { Decision evaluate(Context context); }
    private record Registration(Object owner, Policy policy) {}
    private final Map<String, Registration> registrations = new LinkedHashMap<>();

    public synchronized void register(Object owner, String id, Policy policy) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(policy, "policy");
        requireId(id);
        Registration previous = registrations.get(id);
        if (previous != null && previous.owner() != owner)
            throw new IllegalArgumentException("Policy belongs to another plugin: " + id);
        registrations.put(id, new Registration(owner, policy));
    }

    public synchronized void unregisterOwner(Object owner) { registrations.values().removeIf(value -> value.owner() == owner); }

    public synchronized Decision evaluate(Set<String> required, Context context) {
        for (String id : required.stream().sorted().toList()) {
            Registration registration = registrations.get(id);
            if (registration == null) return Decision.deny("Required local policy is unavailable: " + id);
            try {
                Decision decision = registration.policy().evaluate(context);
                if (decision == null) return Decision.deny("Policy returned no decision: " + id);
                if (!decision.allowed()) return decision;
            } catch (RuntimeException exception) {
                return Decision.deny("Local policy failed: " + id);
            }
        }
        return Decision.allow();
    }

    public static void requireId(String id) {
        if (id == null || !id.matches("[a-z0-9._-]+:[a-z0-9/._-]+"))
            throw new IllegalArgumentException("Use a namespaced identifier");
    }
}
