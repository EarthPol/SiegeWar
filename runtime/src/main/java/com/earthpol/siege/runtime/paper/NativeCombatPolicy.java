package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.NativeCombatRules;

/** Native rules after the worker has checked active custody, grants and snapshot boundaries. */
final class NativeCombatPolicy {
    private NativeCombatPolicy() { }

    static boolean blocksSameAssignedSide(NativeCombatRules rules, boolean worldFriendlyFire, boolean assignedSides, boolean sameSide) {
        return assignedSides && sameSide && !worldFriendlyFire && !rules.stopFriendlyFireProtection();
    }

    static boolean allowsFriendlyFire(NativeCombatRules rules, boolean worldFriendlyFire, boolean allies,
                                      boolean sourceInZone, boolean assignedSides, boolean sameSide) {
        return worldFriendlyFire || !allies || assignedSides && !sameSide
                || rules.stopFriendlyFireProtection() && (assignedSides || sourceInZone);
    }

    static boolean plotPvp(NativeCombatRules rules, boolean rawPlotPvp, boolean effectivePlotPvp, boolean plotInZone) {
        return effectivePlotPvp || rules.stopPlotPvpProtection() && !rawPlotPvp && plotInZone;
    }

    static boolean forbiddenExplosion(NativeCombatRules rules, String entityType, boolean inZone, boolean wilderness) {
        return inZone && wilderness && rules.forbiddenWildernessExplosionEntityTypes().contains(entityType);
    }

    static boolean trapProtected(NativeCombatRules rules, int x, int y, int z, int bannerX, int bannerY, int bannerZ, boolean wilderness) {
        if (!rules.wildernessTrapMitigation()) return false;
        if (!wilderness)
            return NativeBattleGeometry.withinHorizontalRadius(x, z, bannerX, bannerZ, rules.besiegedTownTrapRadius());
        int relativeHeight = y - bannerY;
        return (relativeHeight < rules.wildernessTrapMinHeight() || relativeHeight > rules.wildernessTrapMaxHeight())
                && NativeBattleGeometry.withinHorizontalRadius(x, z, bannerX, bannerZ, rules.wildernessTrapRadius());
    }
}
