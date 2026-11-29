package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.control.Protocol;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/** A Towny removal applies to the identities frozen in the original declaration. */
public final class TownyLifecycle {
    private TownyLifecycle() {}

    public enum Kind { TOWN_RUINED, TOWN_DELETED, NATION_DELETED }

    public record Loss(Kind kind, UUID subject) {
        public Loss {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(subject);
        }

        public boolean affects(Protocol.Definition definition) {
            return switch (kind) {
                case TOWN_RUINED, TOWN_DELETED -> subject.equals(definition.townId());
                case NATION_DELETED -> subject.equals(definition.attackingNationId()) || subject.equals(definition.defendingNationId());
            };
        }

        public Protocol.Request cancellation(Protocol.Definition definition) {
            if (!affects(definition)) throw new IllegalArgumentException("Towny loss does not affect the original declaration");
            var command = cancellationId(definition.siegeId());
            String reason = switch (kind) {
                case TOWN_RUINED -> "Target town became ruined";
                case TOWN_DELETED -> "Target town was deleted";
                case NATION_DELETED -> "Participating nation was deleted";
            };
            return Protocol.request(command, "CANCEL", definition.siegeId(), -1,
                    new Protocol.Actor("towny-lifecycle", true), new Protocol.Cancel(reason + " (" + subject + ")"));
        }
    }

    public static UUID cancellationId(UUID siegeId) {
        return UUID.nameUUIDFromBytes(("towny-lifecycle:" + siegeId).getBytes(StandardCharsets.UTF_8));
    }

    public static boolean mayCancel(Protocol.SiegeView view) {
        return view.cancellation() == null && view.victoryDecision() == null && view.terminalResult() == null
                && view.lifecycle() != Protocol.Lifecycle.OUTCOME_RECORDED && view.lifecycle() != Protocol.Lifecycle.CLOSED;
    }
}
