package com.earthpol.siege.transfer.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TownyScreensTest {
    @Test void nativeLayoutColorsAndHoverSurviveTheContextRoundTrip() {
        var id = UUID.randomUUID();
        var card = Component.text("___[ İstanbul (Settlement) ]___", NamedTextColor.GOLD).appendNewline()
                .append(Component.text("Mayor: ", NamedTextColor.DARK_GREEN))
                .append(Component.text("MrTytanic", NamedTextColor.GREEN)
                        .hoverEvent(HoverEvent.showText(Component.text("Registered: Oct 17 2026"))))
                .appendNewline().append(Component.text("[Residents]", NamedTextColor.GREEN));
        assertEquals(card, TownyScreens.decode(Map.of(TownyScreens.key(TownyScreens.Kind.TOWN, id),
                GsonComponentSerializer.gson().serialize(card)), TownyScreens.Kind.TOWN, id).orElseThrow());
    }

    @Test void nativeReadOnlyLinksRouteToTheWorkerIncludingDetails() {
        for (String[] pair : new String[][]{{"/towny:town İstanbul", "/town İstanbul"},
                {"/towny:resident 0xBit", "/resident 0xBit"}, {"/towny:nation Greece", "/nation Greece"},
                {"/towny:t İstanbul", "/town İstanbul"}, {"/towny:n Greece", "/nation Greece"},
                {"/towny:nat Greece", "/nation Greece"}, {"/towny:res 0xBit", "/resident 0xBit"},
                {"/towny:p 0xBit", "/resident 0xBit"}, {"/towny:player 0xBit", "/resident 0xBit"},
                {"/siegeruntime:nat Greece", "/nation Greece"}, {"/siegeruntime:player 0xBit", "/resident 0xBit"},
                {"/towny:town reslist İstanbul", "/town reslist İstanbul"},
                {"/towny:town ranklist Athens", "/town ranklist Athens"},
                {"/towny:town plots Athens", "/town plots Athens"},
                {"/towny:nation allylist Greece", "/nation allylist Greece"},
                {"/towny:nation townlist Greece", "/nation townlist Greece"}})
            assertEquals(pair[1], TownyScreens.readOnlyCommand(pair[0]).orElseThrow());
        var source = Component.text("Nation").clickEvent(ClickEvent.runCommand("/towny:nation Greece"));
        assertEquals(ClickEvent.runCommand("/nation Greece"), TownyScreens.readOnly(source).clickEvent());
    }

    @Test void mutationsExternalCommandsAndInjectedArgumentsCannotExecute() {
        for (String command : new String[]{"/towny:town join Athens", "/nation enemy add Greece", "/towny:town spawn Athens",
                "/minecraft:stop", "/evil:town Athens", "/town Athens\nstop", "/town Athens;stop", "/resident tax 0xBit"}) {
            assertTrue(TownyScreens.readOnlyCommand(command).isEmpty(), command);
            assertNull(TownyScreens.readOnly(Component.text("Link").clickEvent(ClickEvent.runCommand(command))).clickEvent());
        }
    }

    @Test void sanitizesNestedHoverAndTranslationArgumentsWithoutLosingStyle() {
        var unsafe = Component.text("Join").clickEvent(ClickEvent.runCommand("/town join Athens"));
        var card = Component.translatable("test", unsafe).color(NamedTextColor.GREEN)
                .hoverEvent(HoverEvent.showText(unsafe)).append(unsafe);
        var cleaned = TownyScreens.readOnly(card);
        assertEquals(NamedTextColor.GREEN, cleaned.color());
        assertNull(cleaned.children().getFirst().clickEvent());
        assertNull(((TranslatableComponent) cleaned).args().getFirst().clickEvent());
        assertNull(((Component) cleaned.hoverEvent().value()).clickEvent());
    }

    @Test void clipboardAndOrdinaryWebMapLinksRemainUsable() {
        for (ClickEvent click : new ClickEvent[]{ClickEvent.copyToClipboard("town-id"), ClickEvent.openUrl("https://map.example/town")})
            assertEquals(click, TownyScreens.readOnly(Component.text("Town").clickEvent(click)).clickEvent());
        assertNull(TownyScreens.readOnly(Component.text("Bad").clickEvent(ClickEvent.openUrl("file:///private"))).clickEvent());
    }

    @Test void oldMissingCorruptAndOversizedPresentationFallsBack() {
        UUID id = UUID.randomUUID();
        String key = TownyScreens.key(TownyScreens.Kind.RESIDENT, id);
        for (Map<String, String> data : java.util.List.of(Map.<String,String>of(), Map.of(key, "{"), Map.of(key, "x".repeat(65_537))))
            assertTrue(TownyScreens.decode(data, TownyScreens.Kind.RESIDENT, id).isEmpty());
    }
}
