package com.earthpol.siege.velocity;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ConnectionBackoffTest {
    private final UUID player=UUID.randomUUID(),transfer=UUID.randomUUID();
    private Custody.Route route(String server,UUID id,long epoch,long expires) {
        return new Custody.Route(player,server,id,epoch,1,Custody.Phase.ESCROWED,true,expires,"");
    }
    @Test void failedAttemptKeepsSameRouteBackoffEvenWhenItsExpiryIsRefreshed() {
        var backoff=new ConnectionBackoff();var route=route("siege-dev",transfer,3,10000);
        backoff.started(route,1000);
        assertTrue(backoff.delayed(route("siege-dev",transfer,3,20000),5999));
        assertFalse(backoff.delayed(route,6000));
    }
    @Test void successfulConnectionDoesNotDelayTheNextHandoff() {
        var backoff=new ConnectionBackoff();var route=route("siege-dev",transfer,3,10000);
        var attempt=backoff.started(route,1000);backoff.succeeded(player,attempt);
        assertFalse(backoff.delayed(route,1001));
    }
    @Test void newAuthoritativeTransferOrBackendNeverInheritsOldFailureDelay() {
        var backoff=new ConnectionBackoff();backoff.started(route("siege-dev",transfer,3,10000),1000);
        assertFalse(backoff.delayed(route("folia",transfer,3,10000),1001));
        assertFalse(backoff.delayed(route("siege-dev",UUID.randomUUID(),3,10000),1001));
        assertFalse(backoff.delayed(route("siege-dev",transfer,4,10000),1001));
    }
    @Test void lateSuccessCannotClearAReplacementAttemptsBackoff() {
        var backoff=new ConnectionBackoff();var route=route("siege-dev",transfer,3,10000);
        var old=backoff.started(route,1000);backoff.started(route,1001);backoff.succeeded(player,old);
        assertTrue(backoff.delayed(route,1002));backoff.forget(player);assertFalse(backoff.delayed(route,1002));
    }
}
