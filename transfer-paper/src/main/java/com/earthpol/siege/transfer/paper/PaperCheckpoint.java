package com.earthpol.siege.transfer.paper;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Paper save calls plus forced filesystem writes; dirty-boot quarantine handles crash ambiguity. */
final class PaperCheckpoint {
    static void backend() throws IOException {
        main();
        for(Player player:Bukkit.getOnlinePlayers())player(player);
        for(World world:Bukkit.getWorlds())world(world);
    }
    static void player(Player player) throws IOException {
        main();
        player.saveData();
        Path file = Bukkit.getWorlds().getFirst().getWorldFolder().toPath().resolve("playerdata").resolve(player.getUniqueId() + ".dat");
        force(file);
    }
    static void world(World world) throws IOException {
        main();
        world.save(true);
        Path root = world.getWorldFolder().toPath();
        for (String name : new String[]{"region", "entities", "poi", "DIM-1/region", "DIM-1/entities", "DIM-1/poi", "DIM1/region", "DIM1/entities", "DIM1/poi"}) {
            Path directory = root.resolve(name);
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) continue;
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(directory))
                throw new IOException("Checkpoint refuses linked world storage");
            try (var files = Files.newDirectoryStream(directory, "*.mca")) { for (Path file : files) force(file); }
        }
        Path level = root.resolve("level.dat");
        if (Files.exists(level, LinkOption.NOFOLLOW_LINKS)) force(level);
    }
    private static void force(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Checkpoint data file is missing or linked: " + file.getFileName());
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel.force(true); }
    }
    static void main() { BackendScheduler.requireGlobal(); }
    static void playerThread(Player player) {BackendScheduler.requirePlayer(player);}
}
