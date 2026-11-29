package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class PublishedEntryGrantTest {
    private final UUID player=UUID.randomUUID(),battleId=UUID.randomUUID();
    private final BattlePlan battle=new BattlePlan(battleId,100,1000);
    private Grant grant(UUID who,Side side,Set<Scope> scopes,UUID id,long from,long until) {
        return new Grant(UUID.randomUUID(),who,side,scopes,id,from,until);
    }
    private Grant select(Grant grant,long now) {
        return PublishedEntryGrant.find(Protocol.Lifecycle.ACTIVE,2,Phase.BATTLE,battle,List.of(grant),player,Side.ATTACKERS,now);
    }
    @Test void reusesCurrentWholeBattleGrantWithoutAnotherAdmission() {
        var grant=grant(player,Side.ATTACKERS,EnumSet.allOf(Scope.class),battleId,100,1000);
        assertSame(grant,select(grant,500));
    }
    @Test void rejectsWrongPlayerSideBattleAndInsufficientScopes() {
        assertNull(select(grant(UUID.randomUUID(),Side.ATTACKERS,EnumSet.allOf(Scope.class),battleId,100,1000),500));
        assertNull(select(grant(player,Side.DEFENDERS,EnumSet.allOf(Scope.class),battleId,100,1000),500));
        assertNull(select(grant(player,Side.ATTACKERS,EnumSet.allOf(Scope.class),UUID.randomUUID(),100,1000),500));
        assertNull(select(grant(player,Side.ATTACKERS,Set.of(Scope.ENTER,Scope.PREPARE),battleId,100,1000),500));
    }
    @Test void rejectsExpiredFutureAndShorterBattleGrants() {
        var grant=grant(player,Side.ATTACKERS,EnumSet.allOf(Scope.class),battleId,100,1000);
        assertNull(select(grant,99));assertNull(select(grant,1000));
        assertNull(select(grant(player,Side.ATTACKERS,EnumSet.allOf(Scope.class),battleId,100,999),500));
    }
    @Test void rejectsMissingAssignmentAndNonPlayablePublishedState() {
        var grant=grant(player,Side.ATTACKERS,EnumSet.allOf(Scope.class),battleId,100,1000);
        assertNull(PublishedEntryGrant.find(Protocol.Lifecycle.ACTIVE,0,Phase.BATTLE,battle,List.of(grant),player,Side.ATTACKERS,500));
        assertNull(PublishedEntryGrant.find(Protocol.Lifecycle.PROVISIONING,2,Phase.BATTLE,battle,List.of(grant),player,Side.ATTACKERS,500));
        assertNull(PublishedEntryGrant.find(Protocol.Lifecycle.ACTIVE,2,Phase.RECOVERY_REQUIRED,battle,List.of(grant),player,Side.ATTACKERS,500));
        assertNull(PublishedEntryGrant.find(Protocol.Lifecycle.ACTIVE,2,Phase.RETURN_ONLY,battle,List.of(grant),player,Side.ATTACKERS,500));
    }
    @Test void preparationOnlyReusesPublishedPreparationGrant() {
        var grant=grant(player,Side.ATTACKERS,Set.of(Scope.ENTER,Scope.PREPARE),null,100,1000);
        assertSame(grant,PublishedEntryGrant.find(Protocol.Lifecycle.READY,2,Phase.PREPARATION,null,List.of(grant),player,Side.ATTACKERS,500));
        assertNull(PublishedEntryGrant.find(Protocol.Lifecycle.READY,2,Phase.PREPARATION,null,List.of(),player,Side.ATTACKERS,500));
    }
}
