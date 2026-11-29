package com.earthpol.siege.coordinator;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/** Immutable opaque compressed Structure NBT. No caller-supplied filename becomes a storage path. */
final class ArtifactStore {
    private final Path directory;
    private final long maxBytes;

    ArtifactStore(Path directory, long maxBytes) throws IOException {
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("Artifact size limit must be positive");
        }
        this.directory = directory.toAbsolutePath().normalize();
        this.maxBytes = maxBytes;
        checkPath(this.directory);
        Files.createDirectories(this.directory);
        checkPath(this.directory);
    }

    synchronized long put(String hash, InputStream input) throws IOException {
        Path target = path(hash);
        Path temporary = directory.resolve(".upload-" + UUID.randomUUID());
        MessageDigest digest = digest();
        long size = 0;
        try {
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = new byte[64 * 1024];
                int read;
                while ((read = input.read(bytes)) != -1) {
                    if (read > maxBytes - size) {
                        throw new ArtifactException(413, "Snapshot artifact exceeds the configured size limit");
                    }
                    size += read;
                    digest.update(bytes, 0, read);
                    ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, read);
                    while (buffer.hasRemaining()) {
                        output.write(buffer);
                    }
                }
                output.force(true);
            }
            if (size == 0 || !hash.equals(HexFormat.of().formatHex(digest.digest()))) {
                throw new ArtifactException(400, "Snapshot artifact is empty or does not match its SHA-256 identity");
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.size(target) != size || !hash.equals(hash(target))) {
                    throw new ArtifactException(500, "Existing artifact integrity is invalid; retained for reconciliation");
                }
                return size;
            }
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            return size;
        } finally {
            // This is a generated upload file, never a recursively enumerated or supplied path.
            Files.deleteIfExists(temporary);
        }
    }

    Path require(String hash) throws IOException {
        Path file = path(hash);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new ArtifactException(404, "Snapshot artifact is unavailable");
        }
        if (Files.size(file) > maxBytes) {
            throw new ArtifactException(500, "Stored snapshot artifact exceeds its configured limit");
        }
        if (!hash.equals(hash(file))) {
            throw new ArtifactException(500, "Stored snapshot artifact failed integrity validation; retained for recovery");
        }
        return file;
    }

    private Path path(String hash) throws IOException {
        if (hash == null || !hash.matches("[0-9a-f]{64}")) {
            throw new ArtifactException(400, "Artifact identity must be a lowercase SHA-256 hash");
        }
        Path path = directory.resolve(hash + ".nbt");
        checkPath(path);
        return path;
    }

    static String hash(Path path) throws IOException {
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by Java", exception);
        }
    }

    private static void checkPath(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path current = absolute.getRoot();
        for (Path component : absolute) {
            current = current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attributes = Files.readAttributes(current, BasicFileAttributes.class,
                        LinkOption.NOFOLLOW_LINKS);
                if (attributes.isSymbolicLink() || attributes.isOther() || !current.equals(current.toRealPath())) {
                    throw new IOException("Artifact storage cannot contain filesystem redirections");
                }
            }
        }
    }

    static final class ArtifactException extends IOException {
        private final int status;
        ArtifactException(int status, String message) {
            super(message);
            this.status = status;
        }
        int status() { return status; }
    }
}
