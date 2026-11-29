package com.earthpol.siege.velocity;

import com.earthpol.siege.custody.Custody;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Retry failed connections to the same authoritative route; successful or newer transfers never wait. */
final class ConnectionBackoff {
    private record Identity(String server,UUID transfer,long ownership,long assignment) {
        static Identity of(Custody.Route route) {
            return new Identity(route.serverName(),route.transferId(),route.ownershipEpoch(),route.assignmentEpoch());
        }
    }
    static final class Attempt {
        private final Identity identity;private final long started;
        private Attempt(Identity identity,long started){this.identity=identity;this.started=started;}
    }
    private final ConcurrentHashMap<UUID,Attempt> attempts=new ConcurrentHashMap<>();
    boolean delayed(Custody.Route route,long now) {
        var prior=attempts.get(route.playerId());
        return prior!=null && prior.identity.equals(Identity.of(route)) && now-prior.started<5_000;
    }
    Attempt started(Custody.Route route,long now) {
        var attempt=new Attempt(Identity.of(route),now);attempts.put(route.playerId(),attempt);return attempt;
    }
    void succeeded(UUID player,Attempt attempt){attempts.remove(player,attempt);}
    void forget(UUID player){attempts.remove(player);}
}
