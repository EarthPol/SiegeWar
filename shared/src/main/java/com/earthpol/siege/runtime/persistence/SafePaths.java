package com.earthpol.siege.runtime.persistence;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;

final class SafePaths {
    private SafePaths() { }

    static Path directory(Path requested, boolean create) throws IOException {
        Path path = Objects.requireNonNull(requested, "directory").toAbsolutePath().normalize();
        checkAncestors(path);
        if (create) {
            Files.createDirectories(path);
        }
        checkAncestors(path);
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Not a directory: " + path);
        }
        return path;
    }

    static void checkAncestors(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path component : absolute) {
            current = current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                checkEntry(current);
            }
        }
    }

    static void checkEntry(Path path) throws IOException {
        BasicFileAttributes direct = Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        if (direct.isSymbolicLink() || direct.isOther()) {
            throw new IOException("Linked or special filesystem entry is forbidden: " + path);
        }
        Path normalized = path.toAbsolutePath().normalize();
        if (!normalized.equals(path.toRealPath())) {
            throw new IOException("Redirected filesystem entry is forbidden: " + path);
        }
        BasicFileAttributes followed = Files.readAttributes(path, BasicFileAttributes.class);
        if (direct.fileKey() != null && followed.fileKey() != null
                && !direct.fileKey().equals(followed.fileKey())) {
            throw new IOException("Filesystem reparse redirection is forbidden: " + path);
        }
    }
}
