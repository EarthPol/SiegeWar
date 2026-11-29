package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.bridge.automation.AutomationPlan;
import com.earthpol.siege.control.Protocol;

/** Wait for the worker's next published automatic authorization before admission can refresh its context. */
final class AutomaticEntryWindow {
    private AutomaticEntryWindow() { }

    static boolean waiting(Protocol.SiegeView view, long now) {
        if (!BridgeCommandUi.joinable(view)
                || AutomationPlan.read(view.definition().customData()).isEmpty()) return false;
        var state = view.runtimeState();
        if (state == null || state.battle() == null) return true;
        var battle = state.battle();
        return battle.endsAtMillis() <= now
                || view.results().stream().anyMatch(result -> result.battleId().equals(battle.battleId()));
    }
}
