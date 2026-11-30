package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.persistence.RegionSnapshotBundle;
import com.google.gson.Gson;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/** Publishes only a complete, sealed native world before Minecraft is allowed to open it. */
final class NativeRegionImport {
    static final String RECEIPT = ".siege-native-region-import.json";
    private static final Gson GSON = new Gson();
    record Receipt(int schemaVersion, UUID siegeId, UUID snapshotId, String sha256,
                   Protocol.Bounds bounds, String storageFormat, int dataVersion, UUID sanitationToken, List<String> files) {
        Receipt {
            if (schemaVersion != 1 || siegeId == null || snapshotId == null || sha256 == null
                    || !sha256.matches("[a-f0-9]{64}") || bounds == null || sanitationToken == null
                    || dataVersion <= 0 || !RegionSnapshotBundle.storageFormat(dataVersion).equals(storageFormat) || files == null
                    || files.isEmpty() || files.size() > 4096 || files.stream().anyMatch(path -> !safeFile(path)))
                throw new IllegalArgumentException("Invalid native instance import receipt");
            files = List.copyOf(files);
        }
        String marker() { return "native-region:" + sanitationToken; }
    }
    private record Envelope(int schemaVersion, String checksum, String payload) { }
    private NativeRegionImport() { }

    static Receipt prepare(Path artifact, Path requested, UUID siegeId, UUID snapshotId, String sha256,
                           Protocol.Bounds bounds, int dataVersion, long maximumBytes, int bannerX, int bannerZ) throws IOException {
        Path directory = requested.toAbsolutePath().normalize();
        safe(directory);
        if (!directory.getFileName().toString().equals("siege_" + siegeId))
            throw new IOException("Native import requires its sealed siege directory");
        var manifest = RegionSnapshotBundle.readManifest(artifact, bounds, maximumBytes);
        if (manifest.dataVersion() != dataVersion || !RegionSnapshotBundle.storageFormat(dataVersion).equals(manifest.storageFormat()))
            throw new IOException("Native snapshot storage format or Minecraft data version differs from this worker");
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Receipt existing = read(directory);
            if (existing == null || !existing.siegeId().equals(siegeId) || !existing.snapshotId().equals(snapshotId)
                    || !existing.sha256().equals(sha256) || !existing.bounds().equals(bounds) || existing.dataVersion() != dataVersion)
                throw new IOException("Existing native world has a different or missing import receipt; never overwrite it");
            return existing;
        }
        Files.createDirectories(directory.getParent());
        safe(directory.getParent());
        Path stage = directory.resolveSibling("." + directory.getFileName() + ".native-stage-" + UUID.randomUUID());
        Files.createDirectory(stage);
        try {
            RegionSnapshotBundle.extract(artifact, stage, bounds, maximumBytes);
            requireBannerChunk(stage, bannerX, bannerZ);
            List<String> imported = manifest.files().stream().map(RegionSnapshotBundle.Entry::relativePath)
                    .filter(name -> Files.isRegularFile(stage.resolve(name), LinkOption.NOFOLLOW_LINKS)).toList();
            Receipt receipt = new Receipt(1, siegeId, snapshotId, sha256, bounds,
                    manifest.storageFormat(), dataVersion, UUID.randomUUID(), imported);
            byte[] payload = GSON.toJson(receipt).getBytes(StandardCharsets.UTF_8);
            byte[] seal = GSON.toJson(new Envelope(1, hash(payload), Base64.getEncoder().encodeToString(payload)))
                    .getBytes(StandardCharsets.UTF_8);
            try (FileChannel out = FileChannel.open(stage.resolve(RECEIPT), StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer bytes = ByteBuffer.wrap(seal);
                while (bytes.hasRemaining()) out.write(bytes);
                out.force(true);
            }
            // The final world path remains absent until every selected file and its receipt are complete.
            Files.move(stage, directory, StandardCopyOption.ATOMIC_MOVE);
            return receipt;
        } catch (IOException | RuntimeException failure) {
            try { removeStage(stage, directory); }
            catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static Receipt read(Path directory) throws IOException {
        Path path = directory.resolve(RECEIPT);
        safe(path);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1_048_576)
            throw new IOException("Invalid native import receipt file");
        try {
            Envelope envelope = GSON.fromJson(Files.readString(path), Envelope.class);
            if (envelope == null || envelope.schemaVersion() != 1 || envelope.payload() == null || envelope.checksum() == null)
                throw new IOException("Invalid native import receipt envelope");
            byte[] payload = Base64.getDecoder().decode(envelope.payload());
            if (!hash(payload).equals(envelope.checksum())) throw new IOException("Native import receipt checksum differs");
            Receipt receipt = GSON.fromJson(new String(payload, StandardCharsets.UTF_8), Receipt.class);
            if (receipt == null) throw new IOException("Missing native import receipt");
            return receipt;
        } catch (RuntimeException error) {
            throw new IOException("Native import receipt is corrupt; retained for recovery", error);
        }
    }

    private static void requireBannerChunk(Path directory, int x, int z) throws IOException {
        int chunkX = x >> 4, chunkZ = z >> 4;
        Path region = directory.resolve("region/r." + Math.floorDiv(chunkX, 32) + "." + Math.floorDiv(chunkZ, 32) + ".mca");
        safe(region);
        if (!Files.isRegularFile(region, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The declaration banner chunk is absent from the native snapshot");
        try (FileChannel input = FileChannel.open(region, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer entry = ByteBuffer.allocate(4);
            long offset = 4L * (Math.floorMod(chunkX, 32) + 32 * Math.floorMod(chunkZ, 32));
            while (entry.hasRemaining()) {
                int count = input.read(entry, offset + entry.position());
                if (count < 0) throw new IOException("Truncated native region header");
            }
            int location = entry.flip().getInt(), sectors = location & 255, sector = location >>> 8;
            long payloadOffset = (long) sector * 4096;
            if (sector < 2 || sectors == 0 || payloadOffset > input.size() - 5)
                throw new IOException("The declaration banner chunk is missing or truncated; refusing to generate a replacement");
            ByteBuffer record = ByteBuffer.allocate(5);
            while (record.hasRemaining()) {
                int count = input.read(record, payloadOffset + record.position());
                if (count < 0) throw new IOException("Truncated native banner chunk record");
            }
            record.flip();
            int length = record.getInt(), compression = record.get() & 255;
            // Open MCA files may end at their last payload; padding is added only when RegionFile closes.
            if (length < 1 || sectors != 255 && length > sectors * 4096 - 4 || length > input.size() - payloadOffset - 4
                    || (compression & 127) == 0)
                throw new IOException("The declaration banner chunk payload is missing or truncated");
            if ((compression & 128) != 0) {
                Path external = directory.resolve("region/c." + chunkX + "." + chunkZ + ".mcc");
                safe(external);
                if (!Files.isRegularFile(external, LinkOption.NOFOLLOW_LINKS) || Files.size(external) == 0)
                    throw new IOException("The declaration banner chunk external payload is missing");
            }
        }
    }

    private static void safe(Path path) throws IOException {
        Path normalized = path.toAbsolutePath().normalize(), current = normalized.getRoot();
        for (Path part : normalized) {
            current = current.resolve(part);
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) continue;
            BasicFileAttributes attributes = Files.readAttributes(current, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attributes.isSymbolicLink() || attributes.isOther() || !current.equals(current.toRealPath()))
                throw new IOException("Redirected native import path");
        }
    }

    private static void removeStage(Path stage, Path directory) throws IOException {
        Path target = stage.toAbsolutePath().normalize(), destination = directory.toAbsolutePath().normalize();
        if (!target.getParent().equals(destination.getParent())
                || !target.getFileName().toString().startsWith("." + destination.getFileName() + ".native-stage-"))
            throw new IOException("Native staging cleanup escaped its generated directory");
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return;
        safe(target);
        Files.walkFileTree(target, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) throws IOException {
                safe(path); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) throws IOException {
                safe(path); Files.delete(path); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path path, IOException error) throws IOException {
                if (error != null) throw error;
                Files.delete(path); return FileVisitResult.CONTINUE;
            }
        });
    }

    private static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static boolean safeFile(String name) {
        return name != null && name.matches("(?:region|poi)/(?:r\\.-?\\d+\\.-?\\d+\\.mca|c\\.-?\\d+\\.-?\\d+\\.mcc|r\\.-?\\d+\\.-?\\d+\\.oversized\\.nbt|r\\.-?\\d+\\.-?\\d+_oversized_-?\\d+_-?\\d+\\.nbt)");
    }
}
