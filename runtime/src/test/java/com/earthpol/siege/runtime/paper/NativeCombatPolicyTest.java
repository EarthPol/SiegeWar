package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.NativeCombatRules;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class NativeCombatPolicyTest {
    private static NativeCombatRules rules(boolean plotOverride, boolean friendlyOverride, boolean trapProtection) {
        return new NativeCombatRules(false, 0, false, 0, false, plotOverride, friendlyOverride,
                Set.of("TNT", "TNT_MINECART"), trapProtection, 25, -4, 5, 12,
                new NativeCombatRules.TownyInventory(false, false, false, false, false));
    }

    @Test void plotOverrideOnlyAppliesToDisabledPlotFlagsInsideTheSiegeZone() {
        NativeCombatRules rules = rules(true, false, true);
        assertTrue(NativeCombatPolicy.plotPvp(rules, false, false, true));
        assertFalse(NativeCombatPolicy.plotPvp(rules, false, false, false));
        assertFalse(NativeCombatPolicy.plotPvp(rules, true, false, true));
        assertTrue(NativeCombatPolicy.plotPvp(rules, false, true, false));
    }

    @Test void friendlyFireUsesAttackerZoneAndExplicitSideAssignments() {
        NativeCombatRules strict = rules(false, false, true);
        NativeCombatRules override = rules(false, true, true);
        assertFalse(NativeCombatPolicy.allowsFriendlyFire(strict, false, true, true, false, false));
        assertFalse(NativeCombatPolicy.allowsFriendlyFire(override, false, true, false, false, false));
        assertTrue(NativeCombatPolicy.allowsFriendlyFire(override, false, true, true, false, false));
        assertTrue(NativeCombatPolicy.allowsFriendlyFire(strict, false, true, true, true, false));
        assertTrue(NativeCombatPolicy.blocksSameAssignedSide(strict, false, true, true));
        assertFalse(NativeCombatPolicy.blocksSameAssignedSide(strict, true, true, true));
        assertFalse(NativeCombatPolicy.blocksSameAssignedSide(override, false, true, true));
    }

    @Test void configuredExplosivesAreBlockedOnlyInSiegeWilderness() {
        NativeCombatRules rules = rules(false, false, true);
        assertTrue(NativeCombatPolicy.forbiddenExplosion(rules, "TNT", true, true));
        assertTrue(NativeCombatPolicy.forbiddenExplosion(rules, "TNT_MINECART", true, true));
        assertFalse(NativeCombatPolicy.forbiddenExplosion(rules, "CREEPER", true, true));
        assertFalse(NativeCombatPolicy.forbiddenExplosion(rules, "TNT", false, true));
        assertFalse(NativeCombatPolicy.forbiddenExplosion(rules, "TNT", true, false));
    }

    @Test void trapProtectionUsesHeightBandForWildernessAndSeparateClaimRadius() {
        NativeCombatRules rules = rules(false, false, true);
        assertTrue(NativeCombatPolicy.trapProtected(rules, 25, 59, 0, 0, 64, 0, true));
        assertTrue(NativeCombatPolicy.trapProtected(rules, 25, 70, 0, 0, 64, 0, true));
        assertFalse(NativeCombatPolicy.trapProtected(rules, 25, 60, 0, 0, 64, 0, true));
        assertFalse(NativeCombatPolicy.trapProtected(rules, 25, 69, 0, 0, 64, 0, true));
        assertFalse(NativeCombatPolicy.trapProtected(rules, 26, 70, 0, 0, 64, 0, true));
        assertTrue(NativeCombatPolicy.trapProtected(rules, 12, 64, 0, 0, 64, 0, false));
        assertFalse(NativeCombatPolicy.trapProtected(rules, 13, 64, 0, 0, 64, 0, false));
        assertFalse(NativeCombatPolicy.trapProtected(rules(false, false, false), 0, 70, 0, 0, 64, 0, true));
    }
}
