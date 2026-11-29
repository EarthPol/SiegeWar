package com.earthpol.siege.runtime.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WorkerChatTest {
    @Test void everyEpmcChatAliasCanPassTheSandboxGuard() {
        for (String alias : List.of("chat", "channel", "ch", "g", "general", "tc", "townchat", "nc", "nationchat",
                "lc", "local", "ally", "alliance", "alliancechat", "trade", "tr", "moderator", "mod", "modchat",
                "moderatorchat", "mchat", "admin", "adminchat", "chatprefs", "chatignore", "ignore")) {
            assertTrue(WorkerChat.allowed(alias), alias);
            assertTrue(WorkerChat.allowed("siegeruntime:" + alias), alias);
            assertTrue(WorkerChat.allowed("epmcchat:" + alias), alias);
        }
    }

    @Test void clickNamespaceResolvesToTheOwnedCanonicalCommand() {
        assertEquals("chat", WorkerChat.canonical("EPMCChat:CHANNEL"));
        assertEquals("moderator", WorkerChat.canonical("siegeruntime:mchat"));
        assertEquals("chatignore", WorkerChat.canonical("ignore"));
        assertEquals("ally", WorkerChat.canonical("alliancechat"));
    }

    @Test void unrelatedCommandsAndForeignNamespacesRemainBlocked() {
        for (String command : List.of("op", "minecraft:op", "unknown:chat", "epmcchat:chatadmin", "chat:op", "chat send", "epmcchat:chat:op"))
            assertFalse(WorkerChat.allowed(command), command);
    }

    @Test void localizesRootAndNestedCommandClicksWithoutChangingPresentation() {
        var hover = HoverEvent.showText(Component.text("Select your channel"));
        Component original = Component.text("Channels", NamedTextColor.GOLD).decorate(TextDecoration.BOLD)
                .hoverEvent(hover).clickEvent(ClickEvent.runCommand("/epmcchat:chat list"))
                .append(Component.text("Town").clickEvent(ClickEvent.runCommand("/epmcchat:channel send town"))
                        .append(Component.text("Suggest").clickEvent(ClickEvent.suggestCommand("/EPMCChat:GENERAL  hello there"))));

        Component localized = WorkerChat.localizeLinks(original);

        assertEquals(ClickEvent.runCommand("/siegeruntime:chat list"), localized.clickEvent());
        assertEquals(ClickEvent.runCommand("/siegeruntime:chat send town"), localized.children().getFirst().clickEvent());
        assertEquals(ClickEvent.suggestCommand("/siegeruntime:g  hello there"), localized.children().getFirst().children().getFirst().clickEvent());
        assertEquals(original.style().clickEvent(localized.clickEvent()), localized.style());
        assertEquals(hover, localized.hoverEvent());
        assertEquals(original.children().getFirst().style().clickEvent(localized.children().getFirst().clickEvent()), localized.children().getFirst().style());
    }

    @Test void preservesForeignUnrecognizedAndNonCommandClicks() {
        for (ClickEvent click : List.of(ClickEvent.runCommand("/town here"), ClickEvent.suggestCommand("/other:chat send town"),
                ClickEvent.runCommand("/epmcchat:chatadmin reload"), ClickEvent.suggestCommand("/siegeruntime:chat send town"),
                ClickEvent.copyToClipboard("/epmcchat:chat send town"), ClickEvent.openUrl("https://earthpol.com"))) {
            Component original = Component.text("Control", NamedTextColor.AQUA).clickEvent(click);
            assertEquals(original, WorkerChat.localizeLinks(original));
        }
    }
}
