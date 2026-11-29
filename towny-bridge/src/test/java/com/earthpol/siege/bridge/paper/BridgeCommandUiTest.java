package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BridgeCommandUiTest {
    private static final String VIEWER = "player:test";
    private static final UUID FIRST = UUID.fromString("12345678-0000-4000-8000-000000000001");
    private static final UUID SECOND = UUID.fromString("12345678-0000-4000-8000-000000000002");
    private static final UUID THIRD = UUID.fromString("87654321-0000-4000-8000-000000000003");

    @Test
    void infersOnlyTheSoleActiveSiegeAndPreservesExplicitSelectionDuringCacheLag() {
        var ui = new BridgeCommandUi();
        ui.publish(List.of(view(FIRST, "Athens", Protocol.Lifecycle.READY),
                view(SECOND, "Finished", Protocol.Lifecycle.CLOSED)));
        assertEquals(FIRST, ui.resolve(VIEWER, null, "status"));
        assertEquals(FIRST, ui.resolve(VIEWER, null, "enter"));

        ui.select(VIEWER, THIRD);
        assertTrue(ui.selected(VIEWER, THIRD));
        assertFalse(ui.selected("another player", THIRD));
        assertEquals(THIRD, ui.resolve(VIEWER, "current", "enter"),
                "A just-declared selection must not silently switch before the cache refreshes");
        ui.forget(VIEWER);
        assertEquals(FIRST, ui.resolve(VIEWER, null, "enter"));
    }

    @Test
    void resolvesUniqueNamesAndPrefixesButNeverChoosesAnAmbiguousMatch() {
        var ui = new BridgeCommandUi();
        ui.publish(List.of(view(FIRST, "New Athens", Protocol.Lifecycle.READY),
                view(SECOND, "New Athens", Protocol.Lifecycle.READY),
                view(THIRD, "Sparta", Protocol.Lifecycle.READY)));
        assertThrows(BridgeCommandUi.SelectionRequired.class,
                () -> ui.resolve(VIEWER, "NEW_ATHENS", "enter"));
        assertThrows(BridgeCommandUi.SelectionRequired.class,
                () -> ui.resolve(VIEWER, "12345678", "enter"));
        assertThrows(BridgeCommandUi.SelectionRequired.class,
                () -> ui.resolve(VIEWER, null, "enter"));
        assertEquals(THIRD, ui.resolve(VIEWER, "sPaRtA", "enter"));
        assertEquals(THIRD, ui.resolve(VIEWER, "8765", "enter"));
        assertEquals(SECOND, ui.resolve(VIEWER, SECOND.toString(), "status"));
    }

    @Test
    void entryIgnoresFinishedSiegesAndDoesNotReplaceAnIneligibleSelection() {
        var ui = new BridgeCommandUi();
        ui.publish(List.of(view(FIRST, "Finished", Protocol.Lifecycle.CLOSED)));
        assertThrows(BridgeCommandUi.SelectionRequired.class,
                () -> ui.resolve(VIEWER, null, "enter"));
        assertTrue(ui.targets(VIEWER, "enter", "").isEmpty());

        ui.publish(List.of(view(FIRST, "Finished", Protocol.Lifecycle.CLOSED),
                view(SECOND, "Available", Protocol.Lifecycle.READY)));
        ui.select(VIEWER, FIRST);
        assertThrows(BridgeCommandUi.SelectionRequired.class,
                () -> ui.resolve(VIEWER, "selected", "enter"));
        assertEquals(FIRST, ui.resolve(VIEWER, "selected", "status"));
    }

    @Test
    void completionFiltersByOperationPrefixAndUnambiguousTownNames() {
        var ui = new BridgeCommandUi();
        ui.publish(List.of(view(FIRST, "New Athens", Protocol.Lifecycle.READY),
                view(SECOND, "Unassigned", Protocol.Lifecycle.DECLARED),
                view(THIRD, "Retry town", Protocol.Lifecycle.PROVISIONING_FAILED)));
        ui.select(VIEWER, FIRST);
        assertEquals(List.of("New_Athens"), ui.targets(VIEWER, "enter", "nEw"));
        assertTrue(ui.targets(VIEWER, "enter", "").contains("current"));
        assertEquals(List.of(SECOND.toString(), "Unassigned"), ui.targets(VIEWER, "region", ""));
        assertEquals(List.of("Retry_town"), ui.targets(VIEWER, "retry", "RETRY"));

        ui.publish(List.of(view(FIRST, "Same town", Protocol.Lifecycle.READY),
                view(SECOND, "Same town", Protocol.Lifecycle.READY)));
        assertTrue(ui.targets(VIEWER, "enter", "same").isEmpty(),
                "Duplicate town names must complete with UUIDs instead");
        assertEquals(List.of(FIRST.toString(), SECOND.toString()), ui.targets(VIEWER, "enter", "1234"));
        ui.publish(List.of(view(FIRST, "Athens", Protocol.Lifecycle.CLOSED), view(SECOND, "Athens", Protocol.Lifecycle.READY)));
        assertEquals(List.of("Athens"), ui.targets(VIEWER, "enter", "ath"));
        assertEquals(SECOND, ui.resolve(VIEWER, "Athens", "enter"));
        assertThrows(BridgeCommandUi.SelectionRequired.class, () -> ui.resolve(VIEWER, "Athens", "status"));
    }

    @Test
    void actionsRespectLifecycleBattlePhaseAndCleanup() {
        assertTrue(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.DECLARED), "region"));
        assertFalse(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.PROVISIONING), "region"));
        assertTrue(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.PROVISIONING_FAILED), "retry"));
        assertTrue(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.RECOVERY_REQUIRED), "recover"));
        assertTrue(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.READY,
                SiegeEngine.Phase.PREPARATION, Protocol.CleanupStatus.NOT_READY), "battle"));
        assertTrue(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.ACTIVE,
                SiegeEngine.Phase.INTERMISSION, Protocol.CleanupStatus.NOT_READY), "battle"));
        assertFalse(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.ACTIVE,
                SiegeEngine.Phase.BATTLE, Protocol.CleanupStatus.NOT_READY), "battle"));
        assertFalse(BridgeCommandUi.joinable(view(FIRST, "Town", Protocol.Lifecycle.ACTIVE,
                SiegeEngine.Phase.RETURN_ONLY, Protocol.CleanupStatus.NOT_READY)));
        assertFalse(BridgeCommandUi.joinable(view(FIRST, "Town", Protocol.Lifecycle.READY,
                SiegeEngine.Phase.PREPARATION, Protocol.CleanupStatus.DRAINING)));
        assertFalse(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.OUTCOME_RECORDED), "cancel"));
        assertFalse(BridgeCommandUi.eligible(view(FIRST, "Town", Protocol.Lifecycle.CANCEL_REQUESTED), "cancel"));
    }

    @Test
    void richButtonsUseExactRunSuggestAndClipboardActionsWithHoverText() {
        Component run = BridgeCommandUi.run("Status", "/stb status " + FIRST, "View siege status");
        assertEquals(ClickEvent.runCommand("/stb status " + FIRST), run.clickEvent());
        assertEquals(HoverEvent.showText(Component.text("View siege status")), run.hoverEvent());
        Component suggest = BridgeCommandUi.suggest("Region", "/stb region " + FIRST + " ", "Choose a region");
        assertEquals(ClickEvent.suggestCommand("/stb region " + FIRST + " "), suggest.clickEvent());
        assertEquals(ClickEvent.copyToClipboard(FIRST.toString()), BridgeCommandUi.copy(FIRST).clickEvent());
        assertNotEquals(run.clickEvent().action(), suggest.clickEvent().action());
    }

    @Test
    void cachedSiegesAndRegionsAreDetachedImmutableSnapshots() {
        var ui = new BridgeCommandUi();
        var views = new ArrayList<>(List.of(view(FIRST, "Town", Protocol.Lifecycle.READY)));
        var regions = new ArrayList<>(List.of("us", "eu", "eu"));
        ui.publish(views);
        ui.regions(regions);
        views.clear();
        regions.clear();
        assertEquals(FIRST, ui.listed(false).getFirst().definition().siegeId());
        assertEquals(List.of("eu", "us"), ui.regions());
        assertThrows(UnsupportedOperationException.class, () -> ui.listed(false).clear());
        assertThrows(UnsupportedOperationException.class, () -> ui.regions().add("other"));
    }

    private static Protocol.SiegeView view(UUID id, String town, Protocol.Lifecycle lifecycle) {
        return view(id, town, lifecycle, null, Protocol.CleanupStatus.NOT_READY);
    }

    private static Protocol.SiegeView view(UUID id, String town, Protocol.Lifecycle lifecycle,
                                           SiegeEngine.Phase phase, Protocol.CleanupStatus cleanup) {
        var bounds = new Protocol.Bounds(THIRD, -32, -64, -32, 64, 384, 64);
        var snapshot = new Protocol.Snapshot(THIRD, "0".repeat(64), 1, bounds, List.of(), 0);
        var rules = new SiegeEngine.Rules(1000, 1000, 1, 1, 1, 1, false, 0, SiegeEngine.Aggregation.NET, 2);
        var definition = new Protocol.Definition(id, THIRD, THIRD, null, town, "Nation", "test:mode", snapshot,
                0, 64, 0, 16, -.5, 512, rules, 0, 1000, false, "test:politics", Map.of());
        SiegeEngine.State state = phase == null ? null : new SiegeEngine.State(new SiegeEngine.Spec(id, THIRD, rules),
                phase, 0, null, List.of(), List.of(), List.of(), SiegeEngine.Side.NONE,
                0, 0, 0, 0, 0, List.of(), Set.of(), 0, 0);
        return new Protocol.SiegeView(definition, "eu", "eu-1", 1, lifecycle, 1,
                state, List.of(), null, null, cleanup);
    }
}
