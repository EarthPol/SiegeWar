package com.earthpol.siege.runtime.persistence;

import com.earthpol.siege.control.Protocol;
import com.google.gson.JsonParseException;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Streaming native Anvil snapshot. Only named terrain/POI files cross the server boundary. */
public final class RegionSnapshotBundle {
    public static final String STORAGE_FORMAT = "canvas-26.2-941-anvil-v1";
    private static final String CANVAS_1048_STORAGE_FORMAT = "canvas-26.3-1048-anvil-v1";
    private static final int CANVAS_1048_DATA_VERSION = 5023;

    public static String storageFormat(int dataVersion) {
        return dataVersion == CANVAS_1048_DATA_VERSION ? CANVAS_1048_STORAGE_FORMAT : STORAGE_FORMAT;
    }
    private static final long MAGIC = 0x5349454752474e31L; // SIEGRGN1
    private static final int VERSION = 1, HEADER_BYTES = 12, MAX_MANIFEST_BYTES = 1024 * 1024;
    private static final int MAX_FILES = 4096, MAX_REGIONS = 64, BUFFER_BYTES = 64 * 1024;
    private static final Pattern REGION = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
    private static final Pattern EXTERNAL = Pattern.compile("c\\.(-?\\d+)\\.(-?\\d+)\\.mcc");
    private static final Pattern OVERSIZED_META = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.oversized\\.nbt");
    private static final Pattern OVERSIZED_CHUNK = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)_oversized_(-?\\d+)_(-?\\d+)\\.nbt");

    public record SourceFile(String relativePath, Path file, long length, String sha256) { }
    public record Entry(String relativePath, int regionX, int regionZ, long byteLength, String sha256) { }
    public record Manifest(int formatVersion, String storageFormat, int dataVersion,
                           Protocol.Bounds bounds, List<Entry> files) {
        public Manifest { files = List.copyOf(files); }
    }
    private enum Kind { REGION, EXTERNAL, OVERSIZED_META, OVERSIZED_CHUNK }
    private record NamedFile(String folder, int regionX, int regionZ, Integer chunkX, Integer chunkZ, Kind kind) { }
    private RegionSnapshotBundle() { }

    public static boolean detect(Path artifact) throws IOException {
        regularFile(artifact);
        if (Files.size(artifact) < Long.BYTES) return false;
        try (var input = new DataInputStream(Files.newInputStream(artifact, LinkOption.NOFOLLOW_LINKS))) {
            return input.readLong() == MAGIC;
        }
    }

    /** Source files must already be sealed by the source world's native writer barrier. */
    public static Manifest write(Path artifact, Protocol.Bounds bounds, int dataVersion,
                                 List<SourceFile> sources, long maximumBytes) throws IOException {
        if (sources == null || sources.isEmpty() || sources.size() > MAX_FILES)
            throw new IOException("Invalid native snapshot file count");
        List<SourceFile> ordered = new ArrayList<>(sources);
        if (ordered.stream().anyMatch(Objects::isNull)) throw new IOException("Null native snapshot source");
        ordered.sort(Comparator.comparing(SourceFile::relativePath, Comparator.nullsFirst(String::compareTo)));
        var entries = new ArrayList<Entry>(ordered.size());
        for (SourceFile source : ordered) {
            NamedFile name = named(source.relativePath());
            if (source.file() == null) throw new IOException("Missing native snapshot source");
            regularFile(source.file());
            if (Files.size(source.file()) != source.length()) throw new IOException("Native snapshot source length changed");
            entries.add(new Entry(source.relativePath(), name.regionX(), name.regionZ(), source.length(), source.sha256()));
        }
        Manifest manifest = new Manifest(VERSION, storageFormat(dataVersion), dataVersion, bounds, entries);
        long payloadBytes = validate(manifest, bounds, maximumBytes);
        byte[] metadata = Protocol.JSON.toJson(manifest).getBytes(StandardCharsets.UTF_8);
        if (metadata.length > MAX_MANIFEST_BYTES) throw new IOException("Native snapshot manifest exceeds its size limit");
        long total = add(add(HEADER_BYTES, metadata.length), payloadBytes);
        if (total > maximumBytes) throw new IOException("Native snapshot exceeds configured byte limit");
        Path target = artifact.toAbsolutePath().normalize();
        Path parent = SafePaths.directory(target.getParent(), true);
        SafePaths.checkAncestors(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Native snapshot destination already exists");
        Path temporary = parent.resolve(".native-snapshot-" + UUID.randomUUID() + ".tmp");
        boolean published = false;
        try {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                var output = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel), BUFFER_BYTES));
                output.writeLong(MAGIC); output.writeInt(metadata.length); output.write(metadata);
                for (int i = 0; i < ordered.size(); i++) {
                    SourceFile source = ordered.get(i);
                    regularFile(source.file());
                    try (InputStream input = Files.newInputStream(source.file(), LinkOption.NOFOLLOW_LINKS)) {
                        copyChecked(input, output, entries.get(i));
                        if (input.read() != -1) throw new IOException("Native snapshot source grew during capture");
                    }
                }
                output.flush(); channel.force(true);
            }
            SafePaths.checkAncestors(target);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Native snapshot destination already exists");
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            published = true;
            return manifest;
        } finally {
            if (!published) Files.deleteIfExists(temporary);
        }
    }

    /** Metadata only: validates exact bounds, the named file allowlist and total raw payload size. */
    public static Manifest readManifest(Path artifact, Protocol.Bounds expected, long maximumBytes) throws IOException {
        regularFile(artifact);
        try (var input = new DataInputStream(new BufferedInputStream(
                Files.newInputStream(artifact, LinkOption.NOFOLLOW_LINKS), BUFFER_BYTES))) {
            return readManifest(input, Files.size(artifact), expected, maximumBytes);
        }
    }

    /** Verifies every original byte before publishing storage into a fresh, still unloaded dimension. */
    public static Manifest extract(Path artifact, Path destination, Protocol.Bounds expected, long maximumBytes) throws IOException {
        regularFile(artifact);
        Path root = SafePaths.directory(destination, true);
        for (String folder : List.of("region", "poi")) {
            Path target = root.resolve(folder); SafePaths.checkAncestors(target);
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Native dimension storage already exists");
        }
        Path stage = root.resolve(".native-extract-" + UUID.randomUUID());
        Files.createDirectory(stage);
        List<Path> stagedFiles = new ArrayList<>();
        Map<Path, Object> published = new LinkedHashMap<>();
        try {
            Manifest manifest;
            try (var input = new DataInputStream(new BufferedInputStream(
                    Files.newInputStream(artifact, LinkOption.NOFOLLOW_LINKS), BUFFER_BYTES))) {
                manifest = readManifest(input, Files.size(artifact), expected, maximumBytes);
                for (Entry entry : manifest.files()) {
                    NamedFile name = named(entry.relativePath());
                    boolean retain = name.chunkX() == null || intersectsChunk(expected, name.chunkX(), name.chunkZ());
                    if (retain) {
                        Path target = stage.resolve(entry.relativePath());
                        SafePaths.directory(target.getParent(), true);
                        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE_NEW,
                                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                            stagedFiles.add(target);
                            copyChecked(input, Channels.newOutputStream(channel), entry);
                            channel.force(true);
                        }
                    } else copyChecked(input, OutputStream.nullOutputStream(), entry);
                }
                if (input.read() != -1) throw new IOException("Unexpected native snapshot trailing bytes");
            }
            // The sealed artifact stays byte-identical; only the private installed copy loses out-of-bounds chunks.
            for (Entry entry : manifest.files()) {
                NamedFile name = named(entry.relativePath());
                if (name.kind() == Kind.REGION) clipHeader(stage.resolve(entry.relativePath()), name, expected);
                else if (name.kind() == Kind.OVERSIZED_META) clipOversizedFlags(stage.resolve(entry.relativePath()), name, expected);
            }
            for (String folder : List.of("region", "poi")) {
                Path source = stage.resolve(folder);
                if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) continue;
                Path target = root.resolve(folder); SafePaths.checkAncestors(target);
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Native dimension storage appeared during import");
                Object identity = Files.readAttributes(source, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
                published.put(target, identity);
            }
            Files.delete(stage);
            return manifest;
        } catch (IOException | RuntimeException error) {
            // Only our freshly moved directories can be rolled back; another world's files are never overwritten.
            for (var moved : published.entrySet()) {
                try {
                    SafePaths.checkAncestors(moved.getKey());
                    Object identity = Files.readAttributes(moved.getKey(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
                    if (moved.getValue() == null || !Objects.equals(moved.getValue(), identity))
                        throw new IOException("Cannot prove ownership of failed native import directory");
                    Files.move(moved.getKey(), stage.resolve(moved.getKey().getFileName()), StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException failure) { error.addSuppressed(failure); }
            }
            cleanup(stage, stagedFiles, error);
            if (error instanceof IOException io) throw io;
            throw new IOException("Invalid native snapshot", error);
        }
    }

    private static Manifest readManifest(DataInputStream input, long artifactSize, Protocol.Bounds expected,
                                         long maximumBytes) throws IOException {
        if (maximumBytes <= 0 || artifactSize < HEADER_BYTES || artifactSize > maximumBytes)
            throw new IOException("Native snapshot exceeds configured byte limit or is truncated");
        if (input.readLong() != MAGIC) throw new IOException("Unsupported native snapshot format");
        int length = input.readInt();
        if (length <= 0 || length > MAX_MANIFEST_BYTES || length > artifactSize - HEADER_BYTES)
            throw new IOException("Invalid native snapshot manifest length");
        byte[] metadata = input.readNBytes(length);
        if (metadata.length != length) throw new EOFException("Truncated native snapshot manifest");
        Manifest manifest;
        try {
            String json = StandardCharsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(ByteBuffer.wrap(metadata)).toString();
            manifest = Protocol.JSON.fromJson(json, Manifest.class);
        } catch (JsonParseException | IllegalArgumentException | NullPointerException error) {
            throw new IOException("Malformed native snapshot manifest", error);
        }
        long payload = validate(manifest, expected, maximumBytes);
        if (add(add(HEADER_BYTES, length), payload) != artifactSize) throw new IOException("Native snapshot payload length differs from manifest");
        return manifest;
    }

    private static long validate(Manifest manifest, Protocol.Bounds expected, long maximumBytes) throws IOException {
        if (maximumBytes <= 0 || manifest == null || manifest.formatVersion() != VERSION
                || !storageFormat(manifest.dataVersion()).equals(manifest.storageFormat()) || manifest.dataVersion() <= 0
                || expected == null || !expected.equals(manifest.bounds()) || manifest.files().isEmpty()
                || manifest.files().size() > MAX_FILES) throw new IOException("Native snapshot manifest is incompatible with declaration");
        long minX = Math.floorDiv(expected.minX(), 512), minZ = Math.floorDiv(expected.minZ(), 512);
        long maxX = Math.floorDiv((long) expected.minX() + expected.sizeX() - 1, 512);
        long maxZ = Math.floorDiv((long) expected.minZ() + expected.sizeZ() - 1, 512);
        if ((maxX - minX + 1) * (maxZ - minZ + 1) > MAX_REGIONS)
            throw new IOException("Native snapshot exceeds implementation region ceiling");
        Set<String> names = new HashSet<>();
        long total = 0; boolean terrain = false;
        for (Entry entry : manifest.files()) {
            if (entry == null || entry.byteLength() < 0 || entry.sha256() == null || !entry.sha256().matches("[a-f0-9]{64}"))
                throw new IOException("Invalid native snapshot file metadata");
            NamedFile name = named(entry.relativePath());
            if (!names.add(entry.relativePath()) || name.regionX() != entry.regionX() || name.regionZ() != entry.regionZ()
                    || name.regionX() < minX || name.regionX() > maxX || name.regionZ() < minZ || name.regionZ() > maxZ)
                throw new IOException("Native snapshot file escaped or duplicated its region grid");
            // An open RegionFile may have an unpadded final sector; Canvas pads it only on close.
            if (name.kind() == Kind.REGION && entry.byteLength() < 8192)
                throw new IOException("Native region file has an incomplete header");
            if (name.kind() == Kind.OVERSIZED_META && entry.byteLength() != 1024)
                throw new IOException("Native oversized flag table must contain exactly 1024 bytes");
            terrain |= name.folder().equals("region") && name.kind() == Kind.REGION;
            total = add(total, entry.byteLength());
            if (total > maximumBytes) throw new IOException("Native snapshot exceeds configured byte limit");
        }
        if (!terrain) throw new IOException("Native snapshot has no terrain region files");
        for (Entry entry : manifest.files()) {
            NamedFile name = named(entry.relativePath());
            if (name.kind() != Kind.REGION && !names.contains(name.folder() + "/r." + name.regionX() + "." + name.regionZ() + ".mca"))
                throw new IOException("Native sidecar has no matching region file");
        }
        return total;
    }

    private static NamedFile named(String path) throws IOException {
        if (path == null || path.length() > 128 || path.indexOf('\\') >= 0) throw new IOException("Invalid native snapshot path");
        String[] parts = path.split("/", -1);
        if (parts.length != 2 || !(parts[0].equals("region") || parts[0].equals("poi")))
            throw new IOException("Native snapshot path is not terrain or POI storage");
        Matcher matcher = REGION.matcher(parts[1]);
        if (matcher.matches()) return new NamedFile(parts[0], number(matcher.group(1)), number(matcher.group(2)), null, null, Kind.REGION);
        matcher = OVERSIZED_META.matcher(parts[1]);
        if (matcher.matches()) return new NamedFile(parts[0], number(matcher.group(1)), number(matcher.group(2)), null, null, Kind.OVERSIZED_META);
        matcher = EXTERNAL.matcher(parts[1]);
        if (matcher.matches()) {
            int x = number(matcher.group(1)), z = number(matcher.group(2));
            return new NamedFile(parts[0], Math.floorDiv(x, 32), Math.floorDiv(z, 32), x, z, Kind.EXTERNAL);
        }
        matcher = OVERSIZED_CHUNK.matcher(parts[1]);
        if (matcher.matches()) {
            int rx = number(matcher.group(1)), rz = number(matcher.group(2)), x = number(matcher.group(3)), z = number(matcher.group(4));
            if (Math.floorDiv(x, 32) != rx || Math.floorDiv(z, 32) != rz) throw new IOException("Native oversized chunk escaped its region");
            return new NamedFile(parts[0], rx, rz, x, z, Kind.OVERSIZED_CHUNK);
        }
        throw new IOException("Native snapshot filename is not an allowed region or sidecar");
    }

    private static int number(String value) throws IOException {
        try {
            int number = Integer.parseInt(value);
            if (!Integer.toString(number).equals(value)) throw new NumberFormatException();
            return number;
        } catch (NumberFormatException error) { throw new IOException("Invalid native snapshot coordinate", error); }
    }
    private static boolean intersectsChunk(Protocol.Bounds bounds, long x, long z) {
        return x >= Math.floorDiv(bounds.minX(), 16) && x <= Math.floorDiv((long) bounds.minX() + bounds.sizeX() - 1, 16)
                && z >= Math.floorDiv(bounds.minZ(), 16) && z <= Math.floorDiv((long) bounds.minZ() + bounds.sizeZ() - 1, 16);
    }
    private static void clipHeader(Path file, NamedFile name, Protocol.Bounds bounds) throws IOException {
        regularFile(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer header = ByteBuffer.allocate(8192);
            while (header.hasRemaining()) if (channel.read(header) < 0) throw new EOFException("Truncated native region header");
            boolean changed = false;
            for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
                if (!intersectsChunk(bounds, (long) name.regionX() * 32 + x, (long) name.regionZ() * 32 + z)) {
                    int index = (x + z * 32) * 4;
                    if (header.getInt(index) != 0 || header.getInt(index + 4096) != 0) changed = true;
                    header.putInt(index, 0); header.putInt(index + 4096, 0);
                }
            }
            if (changed) {
                header.flip(); channel.position(0);
                while (header.hasRemaining()) channel.write(header);
                channel.force(true);
            }
        }
    }
    private static void clipOversizedFlags(Path file, NamedFile name, Protocol.Bounds bounds) throws IOException {
        // Pinned Canvas RegionFile.writeOversizedMeta writes its raw 1024-byte array, without NBT framing.
        regularFile(file);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer flags = ByteBuffer.allocate(1024);
            while (flags.hasRemaining()) if (channel.read(flags) < 0) throw new EOFException("Truncated native oversized flag table");
            boolean changed = false;
            for (int z = 0; z < 32; z++) for (int x = 0; x < 32; x++) {
                int index = x + z * 32;
                if (!intersectsChunk(bounds, (long) name.regionX() * 32 + x, (long) name.regionZ() * 32 + z)
                        && flags.get(index) != 0) {
                    flags.put(index, (byte) 0); changed = true;
                }
            }
            if (changed) {
                flags.flip(); channel.position(0);
                while (flags.hasRemaining()) channel.write(flags);
                channel.force(true);
            }
        }
    }
    private static void copyChecked(InputStream input, OutputStream output, Entry entry) throws IOException {
        MessageDigest digest = digest(); byte[] buffer = new byte[BUFFER_BYTES]; long remaining = entry.byteLength();
        while (remaining > 0) {
            int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) throw new EOFException("Truncated native snapshot file");
            if (read == 0) continue;
            digest.update(buffer, 0, read); output.write(buffer, 0, read); remaining -= read;
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(entry.sha256())) throw new IOException("Native snapshot file checksum differs");
    }
    private static void regularFile(Path file) throws IOException {
        if (file == null) throw new IOException("Missing native snapshot file");
        SafePaths.checkAncestors(file);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Native snapshot path is not a regular file");
    }
    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static long add(long first, long second) throws IOException {
        try { return Math.addExact(first, second); }
        catch (ArithmeticException error) { throw new IOException("Native snapshot byte length overflow", error); }
    }
    private static void cleanup(Path stage, List<Path> files, Throwable original) {
        for (Path file : files) try { SafePaths.checkAncestors(file); Files.deleteIfExists(file); }
        catch (IOException error) { original.addSuppressed(error); }
        for (Path path : List.of(stage.resolve("region"), stage.resolve("poi"), stage)) {
            try { SafePaths.checkAncestors(path); Files.deleteIfExists(path); }
            catch (IOException error) { original.addSuppressed(error); }
        }
    }
}
