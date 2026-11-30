package com.earthpol.siege.velocity;

import com.earthpol.siege.custody.Custody;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Fresh authenticated routes are still checked against local backend and replay constraints. */
final class RoutePolicy {
    record Decision(boolean allowed, boolean managed, String serverName, boolean settledOnMain, String reason) {
        static Decision denied(String reason) { return new Decision(false, true, null, false, reason); }
    }
    private record Identity(long epoch, String server, UUID transfer, long assignment) { }
    private record Observation(Identity identity, boolean sourcePending) { }
    private final String mainServer;
    private final Set<String> allowedServers;
    private final Map<UUID, Observation> observed = new HashMap<>();

    RoutePolicy(String mainServer, Set<String> allowedServers) {
        this.mainServer = Objects.requireNonNull(mainServer);
        this.allowedServers = Set.copyOf(allowedServers);
        if (!allowedServers.contains(mainServer)) throw new IllegalArgumentException("Main server is not allowed");
    }

    synchronized Decision decide(UUID playerId, Custody.Route route, long now) {
        if (route == null || !playerId.equals(route.playerId())) return Decision.denied("Route identity does not match");
        if (route.expiresAtMillis() <= now || route.expiresAtMillis() - now > 30_000)
            return Decision.denied("Route has expired or clocks disagree");
        if (!allowedServers.contains(route.serverName()) || route.ownershipEpoch() < 0 || route.assignmentEpoch() < 0)
            return Decision.denied("Route names an invalid backend");
        boolean sourceReconnect=route.phase()==Custody.Phase.REQUESTED || route.phase()==Custody.Phase.SOURCE_FROZEN;
        if (route.transferId() == null) {
            if (route.ownershipEpoch() != 0 || route.assignmentEpoch() != 0 || route.phase() != null
                    || !mainServer.equals(route.serverName())) return Decision.denied("Invalid initial ownership route");
        } else {
            if (!route.allowed()) return Decision.denied("Inventory transfer is not ready");
            if (!sourceReconnect && route.ownershipEpoch() <= 0 || !sourceReconnect && !routable(route.phase())
                    || !mainServer.equals(route.serverName()) && route.assignmentEpoch() <= 0)
                return Decision.denied("Transfer has not reached a routable phase");
        }
        Identity identity = new Identity(route.ownershipEpoch(), route.serverName(), route.transferId(), route.assignmentEpoch());
        Observation observation = observed.get(playerId);
        Identity prior = observation == null ? null : observation.identity();
        if(sourceReconnect) {
            if(prior!=null && (identity.epoch()<prior.epoch() || identity.epoch()==prior.epoch()
                    && (!identity.server().equals(prior.server()) || identity.assignment()!=prior.assignment())))
                return Decision.denied("An older or conflicting source reconnect was rejected");
            // Preserve the replay high-water mark and suppress Lobby visits after a newer same-owner transfer starts.
            Identity highWater = prior == null || identity.epoch() > prior.epoch() ? identity : prior;
            observed.put(playerId, new Observation(highWater, true));
            return new Decision(true, true, route.serverName(), false, "");
        }
        if (prior != null && (identity.epoch() < prior.epoch()
                || identity.epoch() == prior.epoch() && !identity.equals(prior)))
            return Decision.denied("An older or conflicting transfer route was rejected");
        boolean sourcePending = observation != null && identity.epoch() == prior.epoch() && observation.sourcePending();
        observed.put(playerId, new Observation(identity, sourcePending));
        // An epoch-zero route proves that custody has never taken this inventory. Leave normal
        // lobby/forced-host selection to Velocity; a held backend capability does not enroll players.
        boolean managed = route.transferId() != null;
        boolean settledOnMain = managed && !sourcePending && route.phase() == Custody.Phase.COMPLETE
                && mainServer.equals(route.serverName()) && route.assignmentEpoch() == 0;
        return new Decision(true, managed, managed ? route.serverName() : null, settledOnMain, "");
    }

    synchronized void forget(UUID playerId) { observed.remove(playerId); }

    boolean allowsUnmanagedDestination(String serverName) {
        return mainServer.equals(serverName) || !allowedServers.contains(serverName);
    }

    boolean mayRemainInLobby(Decision decision, String serverName) {
        return decision.settledOnMain() && "lobby".equals(serverName) && !allowedServers.contains(serverName);
    }

    boolean mayVisitLobby(Decision decision, String previousServer, String requestedServer) {
        return mainServer.equals(previousServer) && mayRemainInLobby(decision, requestedServer);
    }

    private static boolean routable(Custody.Phase phase) {
        return phase == Custody.Phase.ESCROWED || phase == Custody.Phase.DESTINATION_STAGED
                || phase == Custody.Phase.OWNERSHIP_COMMITTED || phase == Custody.Phase.ACTIVATED
                || phase == Custody.Phase.COMPLETE;
    }
}
