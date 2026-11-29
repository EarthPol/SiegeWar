package com.earthpol.siege.runtime.paper;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import com.earthpol.siege.transfer.paper.SiegeMessages;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Chat controls carry complete commands, so players never need to transcribe an instance UUID. */
final class RuntimeCommandUi {
    private RuntimeCommandUi() { }

    static Component run(String label, String command, String explanation) {
        return button(label, ClickEvent.runCommand(command), explanation);
    }

    static Component suggest(String label, String command, String explanation) {
        return button(label, ClickEvent.suggestCommand(command), explanation);
    }

    static Component copy(UUID id) {
        return copy("Copy UUID", id.toString());
    }

    static Component copy(String label, String text) {
        return button(label, ClickEvent.copyToClipboard(text), text);
    }

    private static Component button(String label, ClickEvent click, String explanation) {
        return SiegeMessages.text("siege_lore_color_value", java.util.Map.of(), "[" + label + "]")
                .clickEvent(click).hoverEvent(HoverEvent.showText(Component.text(explanation)));
    }

    static List<String> matching(Collection<String> choices, String prefix) {
        String lower = prefix.toLowerCase(Locale.ROOT);
        return choices.stream().filter(choice -> choice.toLowerCase(Locale.ROOT).startsWith(lower))
                .distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }

    static UUID resolve(Collection<UUID> candidates, UUID preferred, String value) {
        if (value == null || value.equalsIgnoreCase("current")) {
            if (preferred != null && candidates.contains(preferred)) return preferred;
            if (preferred != null)
                throw new IllegalArgumentException("Your current or selected siege is unavailable for this action. Choose one from /sr list.");
            if (candidates.size() == 1) return candidates.iterator().next();
            throw new IllegalArgumentException(candidates.isEmpty() ? "No matching siege instances; use /sr list."
                    : "Several siege instances match. Click Status in /sr list to select one, or enter its UUID/prefix.");
        }
        String lower = value.toLowerCase(Locale.ROOT);
        List<UUID> matches = candidates.stream().filter(id -> id.toString().startsWith(lower)).toList();
        if (matches.size() != 1)
            throw new IllegalArgumentException("Use one unambiguous siege UUID/prefix from /sr list.");
        return matches.getFirst();
    }
}
