package com.earthpol.siege.transfer.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SiegeMessagesTest {
    @Test void usesOriginalCatalogAndPrefixColors() {
        assertEquals("&f[&6SiegeWar&f] ", SiegeMessages.catalog().get("siegewar_plugin_prefix"));
        String rendered = LegacyComponentSerializer.legacyAmpersand().serialize(SiegeMessages.message("msg_siege_war_banner_control_session_success", Map.of()));
        assertTrue(rendered.startsWith("&f[&6SiegeWar&f] "));
        assertTrue(rendered.contains("&bBanner control session succeeded!"));
    }
    @Test void customTownyTemplatesAndClickSpansSurviveThePrefix() {
        var link = Component.text("Join").clickEvent(ClickEvent.runCommand("/stb enter current"));
        var styled = SiegeMessages.prefix(link, Map.of("siegewar_plugin_prefix", "&f[&6Custom&f] "));
        assertEquals(link.clickEvent(), styled.children().getLast().children().getFirst().clickEvent());
        assertEquals("&2 > Balance: &a17", LegacyComponentSerializer.legacyAmpersand().serialize(
                SiegeMessages.text("status_town_siege_status_siege_balance", Map.of(), 17)));
    }
    @Test void bundlesOriginalLocalesWithEnglishFallbackAndSectionCodes() {
        assertTrue(SiegeMessages.catalog("fr_FR").containsKey("siegewar_plugin_prefix"));
        assertEquals(SiegeMessages.catalog(), SiegeMessages.catalog("unknown_LOCALE"));
        assertEquals("&cHeld", LegacyComponentSerializer.legacyAmpersand().serialize(
                SiegeMessages.text("custom", Map.of("custom", "\u00a7cHeld"))));
    }
}
