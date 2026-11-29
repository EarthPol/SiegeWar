package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class OfflinePlayerFileTest {
    @TempDir Path directory;
    private final UUID player=UUID.randomUUID();

    @Test void missingFinalFileNeverUsesOldSavedInventory()throws Exception {
        Files.writeString(directory.resolve(player+".dat_old"),"old inventory");
        assertThrows(IOException.class,()->new OfflinePlayerFile(directory,player));
        assertFalse(Files.exists(directory.resolve(player+".dat")));
    }
    @Test void loadingAndPublicationRequireAnUnchangedFinalImage()throws Exception {
        Path file=directory.resolve(player+".dat");Files.writeString(file,"current loot");
        var lease=new OfflinePlayerFile(directory,player);lease.unchanged();
        Files.writeString(file,"concurrent mutation");assertThrows(IOException.class,lease::unchanged);
        lease.published();lease.unchanged();Files.delete(file);assertThrows(IOException.class,lease::unchanged);
    }
    @Test void emptyFinalSaveDoesNotLoadDefaultInventory()throws Exception {
        Files.createFile(directory.resolve(player+".dat"));
        assertThrows(IOException.class,()->new OfflinePlayerFile(directory,player));
    }
}
