package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

/** Ordering contract: native load can force SPECTATOR, and changing mode resets flight flags. */
class PaperOfflinePlayerTest {
    @Test void detachedSavedModeAndAbilitiesAreRestoredAfterNativeLoadWithoutGameModeEvents()throws Exception {
        String source=Files.readString(Path.of("src/main/java/com/earthpol/siege/storage/PaperOfflinePlayer.java"));
        int load=source.indexOf("getMethod(\"load\","),mode=source.indexOf("setMode.invoke("),abilities=source.indexOf("getMethod(\"apply\",packed)");
        assertTrue(load>=0&&mode>load&&abilities>mode,"Restore saved modes after native load, then exact packed abilities");
        assertTrue(source.contains("previous==-1?null:"));
        assertTrue(source.contains(".invoke(input,\"abilities\",packed.getField(\"CODEC\").get(null))"));
        assertFalse(source.contains("changeGameModeForPlayer"));assertFalse(source.contains("player.setGameMode("));
    }
}
