package com.earthpol.siege.velocity;

import com.earthpol.siege.custody.Custody;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RoutePolicyTest {
    private final UUID player = UUID.randomUUID();
    private final UUID transfer = UUID.randomUUID();
    private final RoutePolicy policy = new RoutePolicy("towny", Set.of("towny", "eu-1"));
    private final long now = 100_000;

    @Test void onlyTheExpectedPlayerMayUseAFreshConfiguredRoute() {
        assertTrue(policy.decide(player, initial(player, now + 15_000), now).allowed());
        assertFalse(policy.decide(UUID.randomUUID(), initial(player, now + 15_000), now).allowed());
        assertFalse(policy.decide(player, initial(player, now), now).allowed());
        assertFalse(policy.decide(player, initial(player, now + 30_001), now).allowed());
        Custody.Route unknown = new Custody.Route(player, "unregistered", transfer, 1, 1,
                Custody.Phase.ESCROWED, true, now + 15_000, "");
        assertFalse(policy.decide(player, unknown, now).allowed());
    }

    @Test void playersWithoutCustodyKeepNormalProxySelectionButCannotSelectAWorker() {
        RoutePolicy.Decision decision = policy.decide(player, initial(player, now + 15_000), now);
        assertTrue(decision.allowed());
        assertFalse(decision.managed());
        assertNull(decision.serverName());
        assertTrue(policy.allowsUnmanagedDestination("lobby"));
        assertTrue(policy.allowsUnmanagedDestination("towny"));
        assertFalse(policy.allowsUnmanagedDestination("eu-1"));
    }

    @Test void untrackedPlayersDoNotBecomeManagedWhenTheTownyCapabilityIsHeld() {
        Custody.Route held = new Custody.Route(player, "towny", null, 0, 0, null, false, now + 15_000, "Backend held");
        RoutePolicy.Decision decision = policy.decide(player, held, now);
        assertTrue(decision.allowed());
        assertFalse(decision.managed());
        assertFalse(policy.decide(player, new Custody.Route(player, "eu-1", null, 0, 0, null,
                true, now + 15_000, ""), now).allowed());
    }

    @Test void firstLoginAfterACompletedReturnStillRoutesToTheOwnedTownyInventory() {
        Custody.Route home = new Custody.Route(player, "towny", transfer, 3, 0,
                Custody.Phase.COMPLETE, true, now + 15_000, "");
        RoutePolicy.Decision decision = policy.decide(player, home, now);
        assertTrue(decision.allowed());
        assertTrue(decision.managed());
        assertEquals("towny", decision.serverName());
        assertFalse(policy.decide(player, initial(player, now + 15_000), now).allowed());
    }

    @Test void aCompletedTownyReturnAllowsAnExplicitLobbyVisit() {
        var home = new Custody.Route(player, "towny", transfer, 3, 0,
                Custody.Phase.COMPLETE, true, now + 15_000, "");
        var decision = policy.decide(player, home, now);
        assertTrue(policy.mayVisitLobby(decision, "towny", "lobby"));
        assertTrue(policy.mayRemainInLobby(decision, "lobby"));
        assertFalse(policy.mayVisitLobby(decision, null, "lobby"));
        assertFalse(policy.mayVisitLobby(decision, "eu-1", "lobby"));
        assertFalse(policy.mayVisitLobby(decision, "towny", "eu-1"));
        assertFalse(policy.mayVisitLobby(decision, "towny", "other"));
        var managedLobby = new RoutePolicy("towny", Set.of("towny", "lobby"));
        assertFalse(managedLobby.mayRemainInLobby(managedLobby.decide(player, home, now), "lobby"));
    }

    @Test void onlySettledTownyCustodyAllowsThePollToLeaveAPlayerInLobby() {
        var home = new Custody.Route(player, "towny", transfer, 3, 0,
                Custody.Phase.COMPLETE, true, now + 15_000, "");
        assertTrue(policy.mayRemainInLobby(policy.decide(player, home, now), "lobby"));
        var entry = new Custody.Route(player, "towny", UUID.randomUUID(), 3, 0,
                Custody.Phase.REQUESTED, true, now + 15_000, "");
        assertFalse(policy.mayRemainInLobby(policy.decide(player, entry, now), "lobby"));
        var delayed = policy.decide(player, home, now);
        assertTrue(delayed.allowed());
        assertFalse(policy.mayVisitLobby(delayed, "towny", "lobby"));
        assertFalse(policy.mayRemainInLobby(delayed, "lobby"));
        assertFalse(policy.mayRemainInLobby(policy.decide(player, route(entry.transferId(), 4,
                Custody.Phase.COMPLETE, true), now), "lobby"));
        var returned = new Custody.Route(player, "towny", UUID.randomUUID(), 5, 0,
                Custody.Phase.COMPLETE, true, now + 15_000, "");
        assertTrue(policy.mayRemainInLobby(policy.decide(player, returned, now), "lobby"));
        var unavailable = new Custody.Route(player, "towny", returned.transferId(), 5, 0,
                Custody.Phase.COMPLETE, false, now + 15_000, "Backend held");
        assertFalse(policy.mayRemainInLobby(policy.decide(player, unavailable, now), "lobby"));
    }

    @Test void escrowAuthorizesAFrozenDestinationBeforeOwnershipCommit() {
        RoutePolicy.Decision escrow = policy.decide(player, route(transfer, 1, Custody.Phase.ESCROWED, true), now);
        assertTrue(escrow.allowed());
        assertTrue(escrow.managed());
        assertEquals("eu-1", escrow.serverName());
        assertTrue(policy.decide(player, route(transfer, 1, Custody.Phase.OWNERSHIP_COMMITTED, true), now).allowed());
        assertTrue(policy.decide(player, route(transfer, 1, Custody.Phase.COMPLETE, true), now).allowed());
    }

    @Test void freezeAndUncertainRecoveryNeverAuthorizeRouting() {
        assertFalse(policy.decide(player, route(transfer, 1, Custody.Phase.REQUESTED, false), now).allowed());
        assertFalse(policy.decide(player, route(transfer, 1, Custody.Phase.SOURCE_FROZEN, false), now).allowed());
        assertFalse(policy.decide(player, route(transfer, 1, Custody.Phase.RECONCILIATION_REQUIRED, true), now).allowed());
        assertFalse(policy.decide(player, route(transfer, 1, Custody.Phase.ESCROWED, false), now).allowed());
    }

    @Test void sourceReconnectIsManagedWithoutErasingDestinationReplayProtection() {
        var initialPending=new Custody.Route(player,"towny",transfer,0,0,Custody.Phase.REQUESTED,true,now+15000,"");
        assertTrue(policy.decide(player,initialPending,now).allowed());assertTrue(policy.decide(player,initialPending,now).managed());
        assertEquals("towny",policy.decide(player,initialPending,now).serverName());
        var initialFrozen=new Custody.Route(player,"towny",transfer,0,0,Custody.Phase.SOURCE_FROZEN,true,now+15000,"");
        assertTrue(policy.decide(player,initialFrozen,now).allowed());
        assertTrue(policy.decide(player,route(transfer,1,Custody.Phase.ESCROWED,true),now).allowed());
        assertFalse(policy.decide(player,initialPending,now).allowed());assertFalse(policy.decide(player,initialFrozen,now).allowed());
        UUID returning=UUID.randomUUID();var home=new Custody.Route(player,"towny",returning,2,0,Custody.Phase.COMPLETE,true,now+15000,"");
        assertTrue(policy.decide(player,home,now).allowed());
        var reentry=new Custody.Route(player,"towny",UUID.randomUUID(),2,0,Custody.Phase.REQUESTED,true,now+15000,"");
        assertTrue(policy.decide(player,reentry,now).allowed());assertTrue(policy.decide(player,home,now).allowed());
        assertFalse(policy.decide(player,new Custody.Route(player,"eu-1",transfer,2,7,Custody.Phase.REQUESTED,true,now+15000,""),now).allowed());
        assertFalse(policy.decide(player,new Custody.Route(player,"towny",transfer,2,0,Custody.Phase.RECONCILIATION_REQUIRED,true,now+15000,""),now).allowed());
    }

    @Test void higherSourceOwnershipStillRejectsDelayedOlderDestinationRoutes() {
        var prior=new Custody.Route(player,"towny",UUID.randomUUID(),2,0,Custody.Phase.COMPLETE,true,now+15000,"");
        assertTrue(policy.decide(player,prior,now).allowed());
        var source=new Custody.Route(player,"eu-1",UUID.randomUUID(),3,7,Custody.Phase.REQUESTED,true,now+15000,"");
        assertTrue(policy.decide(player,source,now).allowed());
        assertFalse(policy.decide(player,prior,now).allowed());
    }

    @Test void delayedResponsesCannotMoveAPlayerBackToAnOlderTransfer() {
        assertTrue(policy.decide(player, route(transfer, 2, Custody.Phase.COMPLETE, true), now).allowed());
        assertFalse(policy.decide(player, route(UUID.randomUUID(), 1, Custody.Phase.ESCROWED, true), now).allowed());
        assertFalse(policy.decide(player, route(UUID.randomUUID(), 2, Custody.Phase.COMPLETE, true), now).allowed());
        assertFalse(policy.decide(player, initial(player, now + 15_000), now).allowed());
        UUID returning = UUID.randomUUID();
        Custody.Route home = new Custody.Route(player, "towny", returning, 3, 0,
                Custody.Phase.ESCROWED, true, now + 15_000, "");
        assertTrue(policy.decide(player, home, now).allowed());
        assertTrue(policy.decide(player, home, now).managed());
        assertEquals("towny", policy.decide(player, home, now).serverName());
        assertFalse(policy.decide(player, route(transfer, 2, Custody.Phase.COMPLETE, true), now).allowed());
    }

    @Test void deniedRoutesHaveNoFallbackDestinationAndDoNotEraseObservedOwnership() {
        assertTrue(policy.decide(player, route(transfer, 2, Custody.Phase.COMPLETE, true), now).allowed());
        RoutePolicy.Decision denied = policy.decide(player, null, now);
        assertFalse(denied.allowed());
        assertNull(denied.serverName());
        assertFalse(policy.decide(player, initial(player, now + 15_000), now).allowed());
        assertTrue(policy.decide(player, route(transfer, 2, Custody.Phase.COMPLETE, true), now).allowed());
    }

    private Custody.Route route(UUID transferId, long epoch, Custody.Phase phase, boolean allowed) {
        return new Custody.Route(player, "eu-1", transferId, epoch, 7, phase, allowed, now + 15_000, "");
    }
    private Custody.Route initial(UUID playerId, long expires) {
        return new Custody.Route(playerId, "towny", null, 0, 0, null, true, expires, "");
    }
}
