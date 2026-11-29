package com.earthpol.siege.runtime.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FinishedInstanceFilesTest {
    @TempDir Path temporary;

    @Test void removesLeftoversOnlyFromSelectedWorldAndCanRetryAfterDeletion() throws Exception {
        UUID siege = UUID.randomUUID();
        Path battlefield = Files.createDirectories(temporary.resolve("siege_" + siege).resolve("entities"));
        Files.writeString(battlefield.resolve("r.0.0.mca"), "items deliberately left in the finished instance");
        Path other = Files.createDirectory(temporary.resolve("siege_" + UUID.randomUUID()));
        Path main = Files.createDirectories(temporary.resolve("world/playerdata"));
        Files.writeString(main.resolve("player.dat"), "returned inventory");
        FinishedInstanceFiles.delete(temporary, siege);
        FinishedInstanceFiles.delete(temporary, siege);
        assertFalse(Files.exists(battlefield.getParent()));
        assertTrue(Files.isDirectory(other));
        assertEquals("returned inventory", Files.readString(main.resolve("player.dat")));
    }

    @Test void refusesNonDirectoryInstance() throws Exception {
        UUID siege = UUID.randomUUID();
        Path file = temporary.resolve("siege_" + siege);
        Files.writeString(file, "unowned file");
        assertThrows(java.io.IOException.class, () -> FinishedInstanceFiles.delete(temporary, siege));
        assertEquals("unowned file", Files.readString(file));
    }

    @Test void canvasDeletesOnlyItsExactDimensionAndRetainsSharedLevelAndPlayerData() throws Exception {
        UUID siege = UUID.randomUUID();
        Path root = Files.createDirectory(temporary.resolve("level"));
        Files.writeString(root.resolve("level.dat"), "shared native metadata");
        Path players = Files.createDirectories(root.resolve("players/data"));
        Files.writeString(players.resolve("player.dat"), "escrow delivered inventory");
        Path target = FinishedInstanceFiles.canvasDirectory(root, siege);
        Files.createDirectories(target.resolve("entities"));
        Files.writeString(target.resolve("entities/items.dat"), "discarded instance loot");
        Path other = Files.createDirectories(root.resolve("dimensions/minecraft/siege_" + UUID.randomUUID()));
        FinishedInstanceFiles.deleteCanvas(root, siege);
        FinishedInstanceFiles.deleteCanvas(root, siege);
        assertFalse(Files.exists(target));
        assertTrue(Files.isDirectory(other));
        assertEquals("shared native metadata", Files.readString(root.resolve("level.dat")));
        assertEquals("escrow delivered inventory", Files.readString(players.resolve("player.dat")));
    }

    @Test void refusesLinkedChildBeforeRemovingAnyContents() throws Exception {
        UUID siege = UUID.randomUUID();
        Path target = Files.createDirectory(temporary.resolve("siege_" + siege));
        Path external = Files.createDirectory(temporary.resolve("external"));
        Files.writeString(external.resolve("valuable.dat"), "outside instance");
        Files.writeString(target.resolve("retain.dat"), "untouched on unsafe path");
        boolean linked;
        try { Files.createSymbolicLink(target.resolve("link"), external); linked = true; }
        catch (java.io.IOException | UnsupportedOperationException | SecurityException error) { linked = false; }
        assumeTrue(linked, "Symbolic links require platform support/privilege");
        assertThrows(java.io.IOException.class, () -> FinishedInstanceFiles.delete(temporary, siege));
        assertTrue(Files.exists(target.resolve("retain.dat")));
        assertEquals("outside instance", Files.readString(external.resolve("valuable.dat")));
    }
}
