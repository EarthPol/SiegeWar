package com.earthpol.siege.runtime.paper;

import net.kyori.adventure.text.event.ClickEvent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RuntimeCommandUiTest {
    private static final UUID FIRST = UUID.fromString("12345678-1111-4111-8111-111111111111");
    private static final UUID SECOND = UUID.fromString("abcdef12-2222-4222-8222-222222222222");

    @Test void defaultsOnlyToCurrentSelectionOrSingleCandidate() {
        assertEquals(FIRST, RuntimeCommandUi.resolve(List.of(FIRST, SECOND), FIRST, null));
        assertEquals(SECOND, RuntimeCommandUi.resolve(List.of(SECOND), null, "current"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeCommandUi.resolve(List.of(SECOND), FIRST, "current"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeCommandUi.resolve(List.of(FIRST, SECOND), null, null));
        assertThrows(IllegalArgumentException.class, () -> RuntimeCommandUi.resolve(List.of(), FIRST, null));
    }

    @Test void uuidPrefixesAreCaseInsensitiveAndUnambiguous() {
        assertEquals(SECOND, RuntimeCommandUi.resolve(List.of(FIRST, SECOND), FIRST, "ABCDEF"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeCommandUi.resolve(List.of(FIRST, SECOND), FIRST, ""));
        assertThrows(IllegalArgumentException.class, () -> RuntimeCommandUi.resolve(List.of(FIRST, SECOND), FIRST, "missing"));
    }

    @Test void completionsAreFilteredDeduplicatedAndSorted() {
        assertEquals(List.of("battle", "Battleplan"), RuntimeCommandUi.matching(List.of("status", "Battleplan", "battle", "battle"), "BA"));
    }

    @Test void readControlsExecuteAndMutationControlsOnlySuggest() {
        var status = RuntimeCommandUi.run("Status", "/sr status " + FIRST, "Inspect");
        assertEquals(ClickEvent.Action.RUN_COMMAND, status.clickEvent().action());
        assertEquals("/sr status " + FIRST, status.clickEvent().value());
        var battle = RuntimeCommandUi.suggest("Battle", "/sr battle " + FIRST + " 0 300", "Review");
        assertEquals(ClickEvent.Action.SUGGEST_COMMAND, battle.clickEvent().action());
        assertNotNull(battle.hoverEvent());
    }

    @Test void copyButtonsUseClipboardWithFullUnshortenedUuid() {
        var copy = RuntimeCommandUi.copy(FIRST);
        assertEquals(ClickEvent.Action.COPY_TO_CLIPBOARD, copy.clickEvent().action());
        assertEquals(FIRST.toString(), copy.clickEvent().value());
    }
}
