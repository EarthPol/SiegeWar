package com.earthpol.siege.runtime.persistence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

/** Copies an administrator-prepared offline template; never captures a running world. */
public final class SnapshotFiles {
    public static final String MANIFEST_FILE = "siege-snapshot.json";
    public static final String RECEIPT_FILE = ".siege-provisioned.json";
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of("playerdata", "stats", "advancements");
    private static final Set<String> SKIPPED_FILES = Set.of("uid.dat", "session.lock", RECEIPT_FILE);
    private final Gson gson = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private final Path snapshotsDirectory;
    private final Path worldContainer;

    public SnapshotFiles(Path approvedSnapshotsDirectory, Path worldContainer) throws IOException {
        this.snapshotsDirectory = SafePaths.directory(approvedSnapshotsDirectory, true);
        this.worldContainer = SafePaths.directory(worldContainer, false);
    }

    public synchronized PreparedSnapshot prepare(String snapshotName, UUID siegeId) throws IOException {
        return prepare(snapshotName, siegeId, inspect(snapshotName).contentSha256());
    }

    public synchronized SnapshotDescriptor inspect(String snapshotName) throws IOException {
        Path source = sourcePath(snapshotName);
        SafePaths.directory(source, false);
        Path levelData = source.resolve("level.dat");
        SafePaths.checkAncestors(levelData);
        if (!Files.isRegularFile(levelData, LinkOption.NOFOLLOW_LINKS) || Files.size(levelData) == 0) {
            throw new IOException("Prepared snapshot is missing nonempty level.dat");
        }
        Path manifestPath = source.resolve(MANIFEST_FILE);
        SafePaths.checkAncestors(manifestPath);
        byte[] manifestBytes = Files.readAllBytes(manifestPath);
        String snapshotId = validateManifest(manifestBytes);
        String contentHash = contentIdentity(source);
        if (!Arrays.equals(manifestBytes, Files.readAllBytes(manifestPath))) {
            throw new IOException("Prepared snapshot manifest changed during inspection");
        }
        return new SnapshotDescriptor(snapshotId, AtomicJsonStore.sha256(manifestBytes), contentHash);
    }

    public synchronized PreparedSnapshot prepare(String snapshotName, UUID siegeId, String expectedContentSha256)
            throws IOException {
        Path source = sourcePath(snapshotName);
        if (expectedContentSha256 == null || !expectedContentSha256.matches("[0-9a-f]{64}")) {
            throw new IOException("Missing or invalid declared snapshot content identity");
        }
        if (siegeId == null) {
            throw new IOException("Missing siege ID");
        }
        SafePaths.checkAncestors(worldContainer);
        Path target = worldContainer.resolve("siege_" + siegeId).normalize();
        if (!target.getParent().equals(worldContainer) || target.startsWith(source) || source.startsWith(target)) {
            throw new IOException("Snapshot source and world target must be isolated approved paths");
        }
        Path provisionLockPath = worldContainer.resolve(".siege_" + siegeId + ".provision.lock");
        SafePaths.checkAncestors(provisionLockPath);
        try (FileChannel channel = FileChannel.open(provisionLockPath, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException exception) {
                throw new IOException("Siege world is already provisioning: " + siegeId, exception);
            }
            if (lock == null) {
                throw new IOException("Siege world is already provisioning: " + siegeId);
            }
            try (lock) {
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    return verifyReceipt(target, siegeId, snapshotName, expectedContentSha256);
                }
                SnapshotDescriptor descriptor = inspect(snapshotName);
                if (!expectedContentSha256.equals(descriptor.contentSha256())) {
                    throw new IOException("Prepared snapshot differs from the declaration's saved content identity");
                }
                Path staging = worldContainer.resolve(".siege_" + siegeId + ".staging-" + UUID.randomUUID());
                Files.createDirectory(staging);
                // Failed staging directories are deliberately retained and are never admitted as worlds.
                copyTemplate(source, staging);
                if (!expectedContentSha256.equals(contentIdentity(staging))) {
                    throw new IOException("Copied snapshot differs from the declaration's saved content identity");
                }
                JsonObject receipt = new JsonObject();
                receipt.addProperty("schemaVersion", 1);
                receipt.addProperty("siegeId", siegeId.toString());
                receipt.addProperty("snapshotName", snapshotName);
                receipt.addProperty("snapshotId", descriptor.snapshotId());
                receipt.addProperty("manifestSha256", descriptor.manifestSha256());
                receipt.addProperty("contentSha256", expectedContentSha256);
                AtomicJsonStore.writeForced(staging.resolve(RECEIPT_FILE),
                        gson.toJson(receipt).getBytes(StandardCharsets.UTF_8));
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Refusing to replace existing siege world: " + target);
                }
                // No fallback to copying into the final target and no recursive deletion/replacement.
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
                return new PreparedSnapshot(target, descriptor.snapshotId(), descriptor.manifestSha256(), false,
                        expectedContentSha256);
            }
        }
    }

    private Path sourcePath(String snapshotName) throws IOException {
        if (snapshotName == null || !SAFE_NAME.matcher(snapshotName).matches()) {
            throw new IOException("Snapshot must be one approved directory name");
        }
        SafePaths.checkAncestors(snapshotsDirectory);
        Path source = snapshotsDirectory.resolve(snapshotName).normalize();
        if (!source.getParent().equals(snapshotsDirectory)) {
            throw new IOException("Snapshot escaped the approved directory");
        }
        return source;
    }

    private String validateManifest(byte[] bytes) throws IOException {
        try {
            JsonObject manifest = gson.fromJson(new String(bytes, java.nio.charset.StandardCharsets.UTF_8),
                    JsonObject.class);
            if (manifest == null || !manifest.keySet().equals(Set.of("schemaVersion", "snapshotId", "prepared"))
                    || !manifest.get("schemaVersion").isJsonPrimitive()
                    || !manifest.get("schemaVersion").getAsJsonPrimitive().isNumber()
                    || !"1".equals(manifest.get("schemaVersion").getAsString())
                    || !manifest.get("snapshotId").isJsonPrimitive()
                    || !manifest.get("snapshotId").getAsJsonPrimitive().isString()
                    || manifest.get("snapshotId").getAsString().isBlank()
                    || !manifest.get("prepared").isJsonPrimitive()
                    || !manifest.get("prepared").getAsJsonPrimitive().isBoolean()
                    || !manifest.get("prepared").getAsBoolean()) {
                throw new IOException("Snapshot requires schema 1 and an explicit prepared=true manifest");
            }
            return manifest.get("snapshotId").getAsString();
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException exception) {
            throw new IOException("Malformed prepared snapshot manifest", exception);
        }
    }

    private PreparedSnapshot verifyReceipt(Path target, UUID siegeId, String snapshotName, String contentHash) throws IOException {
        SafePaths.directory(target, false);
        Path receiptPath = target.resolve(RECEIPT_FILE);
        SafePaths.checkAncestors(receiptPath);
        try {
            JsonObject receipt = gson.fromJson(Files.readString(receiptPath), JsonObject.class);
            if (receipt == null || !receipt.keySet().equals(Set.of("schemaVersion", "siegeId", "snapshotName", "snapshotId", "manifestSha256", "contentSha256"))
                    || !receipt.get("schemaVersion").isJsonPrimitive()
                    || !receipt.get("schemaVersion").getAsJsonPrimitive().isNumber()
                    || !"1".equals(receipt.get("schemaVersion").getAsString())
                    || !isString(receipt, "siegeId") || !isString(receipt, "snapshotId")
                    || !isString(receipt, "snapshotName") || !isString(receipt, "manifestSha256")
                    || !isString(receipt, "contentSha256")
                    || !siegeId.toString().equals(receipt.get("siegeId").getAsString())
                    || !snapshotName.equals(receipt.get("snapshotName").getAsString())
                    || receipt.get("snapshotId").getAsString().isBlank()
                    || !receipt.get("manifestSha256").getAsString().matches("[0-9a-f]{64}")
                    || !contentHash.equals(receipt.get("contentSha256").getAsString())) {
                throw new IOException("Existing siege world does not match its complete provisioning receipt: " + target);
            }
            return new PreparedSnapshot(target, receipt.get("snapshotId").getAsString(),
                    receipt.get("manifestSha256").getAsString(), true, contentHash);
        } catch (JsonParseException | IllegalStateException | UnsupportedOperationException exception) {
            throw new IOException("Malformed provisioning receipt; existing world retained: " + target, exception);
        }
    }

    private static boolean isString(JsonObject object, String field) {
        return object.get(field).isJsonPrimitive() && object.get(field).getAsJsonPrimitive().isString();
    }

    private static String contentIdentity(Path directory) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", exception);
        }
        digest.update("siege-snapshot-content-v1".getBytes(StandardCharsets.UTF_8));
        Map<String, ContentEntry> entries = inventory(directory);
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        for (var item : entries.entrySet()) {
            byte[] name = item.getKey().getBytes(StandardCharsets.UTF_8);
            ContentEntry entry = item.getValue();
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(name.length).array());
            digest.update(name);
            digest.update((byte) (entry.fingerprint().directory() ? 'D' : 'F'));
            if (!entry.fingerprint().directory()) {
                digest.update(ByteBuffer.allocate(Long.BYTES).putLong(entry.fingerprint().size()).array());
                try (FileChannel input = FileChannel.open(entry.path(), StandardOpenOption.READ,
                        LinkOption.NOFOLLOW_LINKS)) {
                    buffer.clear();
                    while (input.read(buffer) >= 0) {
                        buffer.flip();
                        digest.update(buffer);
                        buffer.clear();
                    }
                }
                if (!entry.fingerprint().equals(fingerprint(entry.path()))) {
                    throw new IOException("Prepared snapshot changed during hashing: " + entry.path());
                }
            }
        }
        if (!entries.equals(inventory(directory))) {
            throw new IOException("Prepared snapshot file set changed during hashing: " + directory);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static Map<String, ContentEntry> inventory(Path root) throws IOException {
        Map<String, ContentEntry> entries = new TreeMap<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                SafePaths.checkEntry(directory);
                if (!directory.equals(root) && SKIPPED_DIRECTORIES.contains(directory.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                add(directory);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                SafePaths.checkEntry(file);
                if (!attributes.isRegularFile()) {
                    throw new IOException("Snapshot contains a non-regular file: " + file);
                }
                if (!SKIPPED_FILES.contains(file.getFileName().toString())) {
                    add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            private void add(Path path) throws IOException {
                String name = root.relativize(path).toString().replace('\\', '/');
                entries.put(name, new ContentEntry(path, fingerprint(path)));
            }
        });
        return entries;
    }

    private static Fingerprint fingerprint(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                LinkOption.NOFOLLOW_LINKS);
        return new Fingerprint(attributes.isDirectory(), attributes.size(), attributes.lastModifiedTime(),
                attributes.fileKey());
    }

    private record Fingerprint(boolean directory, long size, FileTime modified, Object fileKey) { }
    private record ContentEntry(Path path, Fingerprint fingerprint) { }

    private void copyTemplate(Path source, Path staging) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                SafePaths.checkEntry(directory);
                if (!directory.equals(source) && SKIPPED_DIRECTORIES.contains(directory.getFileName().toString())) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path relative = source.relativize(directory);
                Path destination = staging.resolve(relative).normalize();
                if (!destination.startsWith(staging)) {
                    throw new IOException("Copy escaped staging directory");
                }
                if (!directory.equals(source)) {
                    Files.createDirectory(destination);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                SafePaths.checkEntry(file);
                if (!attributes.isRegularFile()) {
                    throw new IOException("Snapshot contains a non-regular file: " + file);
                }
                if (!SKIPPED_FILES.contains(file.getFileName().toString())) {
                    copyForced(file, staging.resolve(source.relativize(file)));
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void copyForced(Path source, Path destination) throws IOException {
        BasicFileAttributes before = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        try (FileChannel input = FileChannel.open(source, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
             FileChannel output = FileChannel.open(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                     LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
            while (input.read(buffer) >= 0) {
                buffer.flip();
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                buffer.clear();
            }
            output.force(true);
        }
        BasicFileAttributes after = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !java.util.Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("Prepared snapshot file changed while copying: " + source);
        }
    }

    public record SnapshotDescriptor(String snapshotId, String manifestSha256, String contentSha256) { }

    public record PreparedSnapshot(Path worldDirectory, String snapshotId, String manifestSha256, boolean reused,
                                   String contentSha256) { }
}
