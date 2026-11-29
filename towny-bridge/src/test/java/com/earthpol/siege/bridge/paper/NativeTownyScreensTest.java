package com.earthpol.siege.bridge.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.towny.TownyContext;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.permissions.Permission;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NativeTownyScreensTest {
    @Test void publicViewerCannotAcquireConsoleOrPlayerPrivileges() {
        var viewer = new PublicTownyViewer();
        assertFalse(ConsoleCommandSender.class.isInstance(viewer));
        assertFalse(Player.class.isInstance(viewer));
        assertFalse(viewer.isOp());
        assertTrue(viewer.isPermissionSet("towny.admin"));
        assertFalse(viewer.hasPermission("towny.admin"));
        assertFalse(viewer.hasPermission((Permission) null));
        assertTrue(viewer.getEffectivePermissions().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> viewer.setOp(true));
        assertThrows(UnsupportedOperationException.class, () -> viewer.addAttachment(null));
    }

    @Test void screenEnrichmentPreservesGrantIdentityScopeAndRequestCompareAndSet() {
        var context = context();
        var grant = new SiegeEngine.Grant(UUID.randomUUID(), UUID.randomUUID(), SiegeEngine.Side.ATTACKERS,
                Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.PREPARE), null, 1, 100);
        var request = request("GRANT", new Protocol.GrantUpdate(grant, context));
        var updated = NativeTownyScreens.withContext(request, enriched(context));
        sameEnvelope(request, updated);
        var body = Protocol.body(updated, Protocol.GrantUpdate.class);
        assertEquals(grant, body.grant());
        assertEquals(enriched(context), body.context());
        assertEquals(context.protectionFingerprint(), body.context().protectionFingerprint());
    }

    @Test void screenEnrichmentPreservesWholeBattleAuthorization() {
        var context = context();
        var battle = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1, 100);
        var grant = new SiegeEngine.Grant(UUID.randomUUID(), UUID.randomUUID(), SiegeEngine.Side.DEFENDERS,
                Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.FIGHT), battle.battleId(), 1, 100);
        var request = request("AUTHORIZE", new Protocol.BattleAuthorization(battle, List.of(grant), context));
        var updated = NativeTownyScreens.withContext(request, enriched(context));
        sameEnvelope(request, updated);
        var body = Protocol.body(updated, Protocol.BattleAuthorization.class);
        assertEquals(battle, body.plan());
        assertEquals(List.of(grant), body.grants());
        assertEquals(enriched(context), body.context());
    }

    @Test void screenEnrichmentPreservesContextVersionAndCaptureTime() {
        var context = context();
        var request = request("CONTEXT", context);
        var updated = NativeTownyScreens.withContext(request, enriched(context));
        sameEnvelope(request, updated);
        assertEquals(enriched(context), Protocol.body(updated, TownyContext.Projection.class));
    }

    private static Protocol.Request request(String type, Object payload) {
        return Protocol.request(UUID.randomUUID(), type, UUID.randomUUID(), 19, new Protocol.Actor("towny-public-reader", false), payload);
    }
    private static void sameEnvelope(Protocol.Request before, Protocol.Request after) {
        assertEquals(before.schemaVersion(), after.schemaVersion());
        assertEquals(before.commandId(), after.commandId());
        assertEquals(before.type(), after.type());
        assertEquals(before.siegeId(), after.siegeId());
        assertEquals(before.expectedRevision(), after.expectedRevision());
        assertEquals(before.actor(), after.actor());
    }
    private static TownyContext.Projection context() {
        return new TownyContext.Projection(UUID.randomUUID(), 5, 101, List.of(), List.of(), List.of(), List.of(),
                new TownyContext.Settings(false, false, false, false, true, false, false, false, true), Map.of("existing", "retained"));
    }
    private static TownyContext.Projection enriched(TownyContext.Projection context) {
        return new TownyContext.Projection(context.siegeId(), context.revision(), context.capturedAtMillis(), context.claims(),
                context.towns(), context.nations(), context.residents(), context.settings(),
                Map.of("existing", "retained", "towny.screen.format", "1"));
    }
}
