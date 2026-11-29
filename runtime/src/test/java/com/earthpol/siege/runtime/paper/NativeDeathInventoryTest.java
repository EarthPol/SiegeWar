package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine.Side;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static com.earthpol.siege.runtime.paper.NativeDeathInventory.Disposition.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

class NativeDeathInventoryTest {
    @Test void onlyInventoryRescuedBySiegeWarWearsOut() {
        var rules = rules(true);
        assertEquals(KEEP_WITH_WEAR, NativeDeathInventory.disposition(false, true, rules, Side.ATTACKERS, 100));
        assertEquals(KEEP, NativeDeathInventory.disposition(true, true, rules, Side.ATTACKERS, 100));
        assertEquals(DROP, NativeDeathInventory.disposition(false, false, rules, Side.ATTACKERS, 100));
        assertEquals(KEEP, NativeDeathInventory.disposition(true, false, rules, Side.DEFENDERS, 100));
        assertEquals(DROP, NativeDeathInventory.disposition(true, true, rules(false), Side.ATTACKERS, 0));
    }

    @Test void losingDefendersDropAtTheConfiguredThresholdEvenInTheirOwnTown() {
        var rules = rules(true);
        assertEquals(KEEP, NativeDeathInventory.disposition(true, true, rules, Side.DEFENDERS, 99));
        assertEquals(DROP, NativeDeathInventory.disposition(true, true, rules, Side.DEFENDERS, 100));
        assertEquals(DROP, NativeDeathInventory.disposition(false, true, rules, Side.DEFENDERS, 100));
    }

    @Test void gearWearUsesTruncationAndTheNativeTwentyFiveDurabilityFloor() {
        assertEquals(new NativeDeathInventory.Wear(329, false), NativeDeathInventory.wear(1561, 17, 20));
        assertEquals(new NativeDeathInventory.Wear(85, true), NativeDeathInventory.wear(100, 65, 20));
        assertEquals(new NativeDeathInventory.Wear(75, true), NativeDeathInventory.wear(100, 73, 40));
        assertEquals(new NativeDeathInventory.Wear(94, true), NativeDeathInventory.wear(100, 94, 20));
    }

    private NativeCombatRules rules(boolean keep) {
        return new NativeCombatRules(keep, 20, true, 100, false, true, false,
                Set.of(), false, 0, 0, 0, 0,
                new NativeCombatRules.TownyInventory(false, true, false, false, false));
    }
}
