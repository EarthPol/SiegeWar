package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.runtime.core.SiegeEngine.Side;

/** Original SiegeSide ordering: town guards, defending nation/allies, then attacking nation/allies. */
final class MilitaryMembership {
    private MilitaryMembership() { }
    static Side resolve(boolean targetResident, boolean townGuard, boolean nationSoldier,
                        boolean defenderNationOrMutualAlly, boolean attackerNationOrMutualAlly) {
        if (targetResident && townGuard || nationSoldier && defenderNationOrMutualAlly) return Side.DEFENDERS;
        return nationSoldier && attackerNationOrMutualAlly ? Side.ATTACKERS : Side.NONE;
    }
}
