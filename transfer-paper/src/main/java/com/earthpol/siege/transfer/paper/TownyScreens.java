package com.earthpol.siege.transfer.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.TranslationArgument;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Native Towny presentation transported with the existing immutable context. */
public final class TownyScreens {
    public enum Kind { TOWN, NATION, RESIDENT }
    private static final int MAX_CARD_LENGTH = 65_536;
    private static final Set<String> TOWN_DETAILS = Set.of("reslist", "ranklist", "plots");
    private static final Set<String> NATION_DETAILS = Set.of("townlist", "allylist", "enemylist", "ranklist");
    // Adventure 5 narrows the action constants' field types, while factory return descriptors stay compatible.
    private static final ClickEvent.Action RUN_COMMAND = ClickEvent.runCommand("/town").action();
    private static final ClickEvent.Action SUGGEST_COMMAND = ClickEvent.suggestCommand("/town").action();
    private static final ClickEvent.Action COPY_TO_CLIPBOARD = ClickEvent.copyToClipboard("town").action();
    private static final ClickEvent.Action OPEN_URL = ClickEvent.openUrl("https://example.invalid").action();

    private TownyScreens() { }

    public static String key(Kind kind, UUID id) {
        return "towny.screen." + kind.name().toLowerCase(Locale.ROOT) + "." + id;
    }

    public static Optional<Component> decode(Map<String, String> messages, Kind kind, UUID id) {
        String json = messages.get(key(kind, id));
        if (json == null || json.isBlank() || json.length() > MAX_CARD_LENGTH) return Optional.empty();
        try {
            return Optional.of(readOnly(GsonComponentSerializer.gson().deserialize(json)));
        } catch (RuntimeException invalidCard) {
            // Older or unavailable presentation must not disable political information or gameplay.
            return Optional.empty();
        }
    }

    /** Preserve native formatting and hovers; only supported read-only worker commands can execute. */
    public static Component readOnly(Component source) {
        Component result = source.children(source.children().stream().map(TownyScreens::readOnly).toList());
        if (result instanceof TranslatableComponent translated)
            result = translated.arguments(translated.arguments().stream().map(argument ->
                    argument.value() instanceof Component component ? TranslationArgument.component(readOnly(component)) : argument).toList());
        ClickEvent click = result.clickEvent();
        if (click != null) {
            if ((click.action() == RUN_COMMAND || click.action() == SUGGEST_COMMAND)
                    && click.payload() instanceof ClickEvent.Payload.Text text) {
                Optional<String> command = readOnlyCommand(text.value());
                result = result.clickEvent(command.map(value -> click.action() == RUN_COMMAND
                        ? ClickEvent.runCommand(value) : ClickEvent.suggestCommand(value)).orElse(null));
            } else if (click.action() != COPY_TO_CLIPBOARD && !(click.action() == OPEN_URL
                    && click.payload() instanceof ClickEvent.Payload.Text url && url.value().matches("(?i)https?://[^\\s]+"))) {
                result = result.clickEvent(null);
            }
        }
        HoverEvent<?> hover = result.hoverEvent();
        if (hover != null && hover.action() == HoverEvent.Action.SHOW_TEXT)
            result = result.hoverEvent(HoverEvent.showText(readOnly((Component) hover.value())));
        return result;
    }

    public static Optional<String> readOnlyCommand(String input) {
        if (input == null || input.indexOf('\n') >= 0 || input.indexOf('\r') >= 0) return Optional.empty();
        String[] words = input.trim().split(" +");
        if (words.length < 1 || words.length > 3 || !words[0].startsWith("/")) return Optional.empty();
        String root = words[0].substring(1).toLowerCase(Locale.ROOT);
        if (root.startsWith("towny:") || root.startsWith("siegeruntime:")) root = root.substring(root.indexOf(':') + 1);
        root = switch (root) { case "t" -> "town"; case "n", "nat" -> "nation"; case "res", "p", "player" -> "resident"; default -> root; };
        if (!Set.of("town", "nation", "resident").contains(root)) return Optional.empty();
        for (int i = 1; i < words.length; i++) if (!words[i].matches("[\\p{L}\\p{N}_.'-]+")) return Optional.empty();
        if (words.length == 3 && !(root.equals("town") && TOWN_DETAILS.contains(words[1].toLowerCase(Locale.ROOT)))
                && !(root.equals("nation") && NATION_DETAILS.contains(words[1].toLowerCase(Locale.ROOT))))
            return Optional.empty();
        if (words.length == 2 && Set.of("join", "leave", "delete", "new", "set", "toggle", "spawn", "outpost",
                "deposit", "withdraw", "rank", "kick", "add", "invite", "tax", "friend", "ally", "enemy", "trust", "untrust")
                .contains(words[1].toLowerCase(Locale.ROOT))) return Optional.empty();
        return Optional.of("/" + root + (words.length > 1 ? " " + String.join(" ", java.util.Arrays.copyOfRange(words, 1, words.length)) : ""));
    }
}
