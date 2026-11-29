package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.persistence.RoleEvidenceJournal;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.custody.Custody;
import com.earthpol.siege.runtime.core.SiegeEngine;

import java.util.Set;
import java.util.UUID;

/** A worker roster reuses bounded main evidence only for a settled owner of this exact assignment. */
final class WorkerRosterAuthorization {
    private WorkerRosterAuthorization() { }
    static void require(UUID player, Protocol.SiegeView siege, Custody.View owner, RoleEvidenceJournal.Evidence evidence,
                        UUID town, UUID nation, Set<String> townRanks, Set<String> nationRanks, long now) {
        var expected = new Custody.Backend(Custody.Kind.WORKER, siege.workerId(), siege.definition().siegeId(), siege.epoch());
        if (owner == null || !player.equals(owner.playerId()) || !expected.equals(owner.owner())
                || owner.transfer() != null && owner.transfer().phase() != Custody.Phase.COMPLETE)
            throw new IllegalStateException("Player does not have settled custody in this siege assignment");
        if (siege.runtimeState() == null || siege.runtimeState().grants().stream().noneMatch(grant -> grant.playerId().equals(player)
                && grant.battleId() == null && grant.scopes().containsAll(Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE))
                && grant.validFromMillis() <= now && now < grant.expiresAtMillis()))
            throw new IllegalStateException("Player on the worker needs a current Towny preparation grant");
        if (evidence == null || !evidence.matches(player, town, nation, townRanks, nationRanks, now))
            throw new IllegalStateException("Saved Towny military role evidence expired or affiliation/ranks changed; return to Towny to renew it");
    }
}
