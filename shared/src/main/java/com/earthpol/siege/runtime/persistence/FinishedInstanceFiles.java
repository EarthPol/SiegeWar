package com.earthpol.siege.runtime.persistence;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.UUID;

/** Deletes only one sealed instance directory; control records and player custody live elsewhere. */
public final class FinishedInstanceFiles {
    private FinishedInstanceFiles() { }

    public static Path directory(Path worldContainer, UUID siegeId) throws IOException {
        Path container = SafePaths.directory(worldContainer, false);
        Path target = container.resolve("siege_" + Objects.requireNonNull(siegeId)).normalize();
        if (!container.equals(target.getParent())) throw new IOException("Instance escaped the world container");
        SafePaths.checkAncestors(target);
        return target;
    }

    public static void delete(Path worldContainer, UUID siegeId) throws IOException {
        deleteDirectory(directory(worldContainer, siegeId));
    }

    /** Canvas 26.2 native storage for the fixed minecraft:siege_UUID world key. Never the shared level root. */
    public static Path canvasDirectory(Path levelRoot, UUID siegeId) throws IOException {
        Path root = SafePaths.directory(levelRoot, false);
        Path target = root.resolve("dimensions").resolve("minecraft").resolve("siege_" + Objects.requireNonNull(siegeId)).normalize();
        if (!target.startsWith(root) || target.getNameCount() != root.getNameCount() + 3)
            throw new IOException("Instance escaped the Canvas dimension directory");
        SafePaths.checkAncestors(target);
        return target;
    }

    public static void deleteCanvas(Path levelRoot, UUID siegeId) throws IOException {
        deleteDirectory(canvasDirectory(levelRoot, siegeId));
    }

    private static void deleteDirectory(Path target) throws IOException {
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Instance path is not a directory");
        // Reject redirected/special children before deleting anything, then check each entry again during removal.
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                SafePaths.checkEntry(dir); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                SafePaths.checkEntry(file); return FileVisitResult.CONTINUE;
            }
        });
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                SafePaths.checkEntry(dir); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                SafePaths.checkEntry(file); Files.delete(file); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
                if (error != null) throw error;
                SafePaths.checkEntry(dir); Files.delete(dir); return FileVisitResult.CONTINUE;
            }
        });
    }
}
