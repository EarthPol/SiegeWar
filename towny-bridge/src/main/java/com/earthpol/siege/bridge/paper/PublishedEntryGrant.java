package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine.*;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/** Reuse only a current grant already published by the assigned worker, after fresh Towny policy checks. */
final class PublishedEntryGrant {
    private PublishedEntryGrant() { }
    static Grant find(Protocol.Lifecycle lifecycle,long epoch,Phase phase,BattlePlan battle,Collection<Grant> grants,
                      UUID player,Side side,long now) {
        if(epoch<=0 || lifecycle!=Protocol.Lifecycle.READY&&lifecycle!=Protocol.Lifecycle.ACTIVE
                || phase==null || phase==Phase.RETURN_ONLY || phase==Phase.RECOVERY_REQUIRED || side==Side.NONE)return null;
        Set<Scope> required=battle==null?EnumSet.of(Scope.ENTER,Scope.PREPARE):EnumSet.allOf(Scope.class);
        for(Grant grant:grants) {
            if(!grant.playerId().equals(player) || grant.side()!=side || !grant.scopes().containsAll(required)
                    || grant.validFromMillis()>now || grant.expiresAtMillis()<=now)continue;
            if(battle==null?grant.battleId()!=null:!battle.battleId().equals(grant.battleId()) || grant.expiresAtMillis()<battle.endsAtMillis())continue;
            return grant;
        }
        return null;
    }
}
