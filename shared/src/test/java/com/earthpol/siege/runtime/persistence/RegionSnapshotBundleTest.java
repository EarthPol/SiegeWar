package com.earthpol.siege.runtime.persistence;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class RegionSnapshotBundleTest {
    @TempDir Path directory;
    private static final long CAP = 2 * 1024 * 1024;
    private final Protocol.Bounds negative = new Protocol.Bounds(UUID.randomUUID(), -512, -64, -1024, 512, 384, 512);

    @Test void preservesValidUnpaddedLastSectorAndRejectsTruncatedArtifactPayload() throws Exception {
        byte[] raw = new byte[8192 + 9];
        ByteBuffer file = ByteBuffer.wrap(raw);
        file.putInt(0, (2 << 8) | 1);
        file.putInt(8192, 5); file.put(8196, (byte) 3); // Uncompressed chunk record plus four opaque payload bytes.
        file.putInt(8197, 123);
        Path artifact = directory.resolve("unpadded.native");
        RegionSnapshotBundle.write(artifact, negative, 5100, List.of(source("region/r.-1.-2.mca", raw)), CAP);
        Path destination = directory.resolve("unpadded-instance");
        RegionSnapshotBundle.extract(artifact, destination, negative, CAP);
        assertArrayEquals(raw, Files.readAllBytes(destination.resolve("region/r.-1.-2.mca")));
        byte[] bytes = Files.readAllBytes(artifact);
        Path truncated = Files.write(directory.resolve("truncated-unpadded.native"), Arrays.copyOf(bytes, bytes.length - 1));
        Path rejected = directory.resolve("truncated-instance");
        assertThrows(IOException.class, () -> RegionSnapshotBundle.extract(truncated, rejected, negative, CAP));
        assertFalse(Files.exists(rejected.resolve("region")));
    }

    @Test void streamsExactNegativeRegionPoiExternalAndOversizedFiles() throws Exception {
        byte[] region = region(34);
        List<RegionSnapshotBundle.SourceFile> sources = List.of(
                source("region/r.-1.-2.mca", region),
                source("region/c.-32.-64.mcc", new byte[]{7, 9, 11}),
                source("region/r.-1.-2.oversized.nbt", new byte[1024]),
                source("region/r.-1.-2_oversized_-32_-64.nbt", new byte[]{4, 5, 6}),
                source("poi/r.-1.-2.mca", region(2)),
                source("poi/c.-31.-63.mcc", new byte[]{8}));
        Path artifact = directory.resolve("snapshot.native");
        var manifest = RegionSnapshotBundle.write(artifact, negative, 5100, sources, CAP);
        assertTrue(RegionSnapshotBundle.detect(artifact));
        assertEquals(RegionSnapshotBundle.STORAGE_FORMAT, manifest.storageFormat());
        assertEquals(5100, manifest.dataVersion());
        assertEquals(manifest, RegionSnapshotBundle.readManifest(artifact, negative, Files.size(artifact)));
        Path destination = directory.resolve("instance");
        Files.createDirectory(destination);
        Files.writeString(destination.resolve("instance.seal"), "preserved");
        assertEquals(manifest, RegionSnapshotBundle.extract(artifact, destination, negative, Files.size(artifact)));
        for (var source : sources)
            assertArrayEquals(Files.readAllBytes(source.file()), Files.readAllBytes(destination.resolve(source.relativePath())));
        assertEquals("preserved", Files.readString(destination.resolve("instance.seal")));
        assertThrows(IOException.class, () -> RegionSnapshotBundle.readManifest(artifact, negative, Files.size(artifact) - 1));
        assertThrows(IOException.class, () -> RegionSnapshotBundle.write(artifact, negative, 5100, sources, CAP));
        Path legacy = Files.writeString(directory.resolve("legacy.nbt"), "not-native");
        assertFalse(RegionSnapshotBundle.detect(legacy));
    }

    @Test void pinsCanvas1048ArtifactsToTheirOwnDataVersionAndStorageFormat() throws Exception {
        var sources = List.of(source("region/r.-1.-2.mca", region(2)));
        Path legacy = directory.resolve("canvas941.native");
        Path updated = directory.resolve("canvas1048.native");

        var before = RegionSnapshotBundle.write(legacy, negative, 4903, sources, CAP);
        var after = RegionSnapshotBundle.write(updated, negative, 5023, sources, CAP);

        assertEquals(RegionSnapshotBundle.STORAGE_FORMAT, before.storageFormat());
        assertEquals("canvas-26.3-1048-anvil-v1", after.storageFormat());
        assertEquals(before, RegionSnapshotBundle.readManifest(legacy, negative, CAP));
        assertEquals(after, RegionSnapshotBundle.readManifest(updated, negative, CAP));
        rejected(updated, json -> json.addProperty("storageFormat", before.storageFormat()));
        rejected(updated, json -> json.addProperty("dataVersion", before.dataVersion()));
    }

    @Test void clipsOnlyInstalledHeadersAndOmitsOutsideSidecarsAfterVerifyingRawBytes() throws Exception {
        Protocol.Bounds oneChunk = new Protocol.Bounds(UUID.randomUUID(), -16, -64, -16, 16, 384, 16);
        byte[] raw = region(4);
        ByteBuffer header = ByteBuffer.wrap(raw);
        int inside = (31 + 31 * 32) * 4;
        header.putInt(inside, (2 << 8) | 1); header.putInt(inside + 4096, 123);
        header.putInt(0, (3 << 8) | 1); header.putInt(4096, 456);
        byte[] oversized = new byte[1024]; oversized[0] = 1; oversized[1023] = 1;
        var sources = List.of(source("region/r.-1.-1.mca", raw),
                source("region/r.-1.-1.oversized.nbt", oversized),
                source("region/c.-1.-1.mcc", new byte[]{1}),
                source("region/c.-32.-32.mcc", new byte[]{2}),
                source("region/r.-1.-1_oversized_-1_-1.nbt", new byte[]{3}),
                source("region/r.-1.-1_oversized_-32_-32.nbt", new byte[]{4}));
        Path artifact = directory.resolve("clip.native");
        RegionSnapshotBundle.write(artifact, oneChunk, 5100, sources, CAP);
        String sealedHash = ControlClient.sha256(artifact);
        Path destination = directory.resolve("clipped-instance");
        RegionSnapshotBundle.extract(artifact, destination, oneChunk, CAP);
        byte[] installed = Files.readAllBytes(destination.resolve("region/r.-1.-1.mca"));
        ByteBuffer clipped = ByteBuffer.wrap(installed);
        assertEquals((2 << 8) | 1, clipped.getInt(inside));
        assertEquals(123, clipped.getInt(inside + 4096));
        assertEquals(0, clipped.getInt(0)); assertEquals(0, clipped.getInt(4096));
        assertArrayEquals(Arrays.copyOfRange(raw, 8192, raw.length), Arrays.copyOfRange(installed, 8192, installed.length));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(destination.resolve("region/c.-1.-1.mcc")));
        assertFalse(Files.exists(destination.resolve("region/c.-32.-32.mcc")));
        assertTrue(Files.exists(destination.resolve("region/r.-1.-1_oversized_-1_-1.nbt")));
        assertFalse(Files.exists(destination.resolve("region/r.-1.-1_oversized_-32_-32.nbt")));
        byte[] installedFlags = Files.readAllBytes(destination.resolve("region/r.-1.-1.oversized.nbt"));
        assertEquals(0, installedFlags[0]); assertEquals(1, installedFlags[1023]);
        assertEquals(sealedHash, ControlClient.sha256(artifact));
        assertArrayEquals(raw, Files.readAllBytes(sources.getFirst().file()));
    }

    @Test void rejectsTraversalIdentityEntitiesDuplicatesWrongCoordinatesAndIncompatibleManifests() throws Exception {
        Path artifact = valid();
        List<String> paths = List.of("../r.-1.-2.mca", "/region/r.-1.-2.mca", "region/../r.-1.-2.mca",
                "region\\r.-1.-2.mca", "entities/r.-1.-2.mca", "region/uid.dat", "world/region/r.-1.-2.mca",
                "region/r.-01.-2.mca", "region/r.-1.-2_oversized_0_0.nbt");
        for (String path : paths) rejected(artifact, json -> first(json).addProperty("relativePath", path));
        rejected(artifact, json -> json.getAsJsonArray("files").add(first(json).deepCopy()));
        rejected(artifact, json -> first(json).addProperty("regionX", 0));
        rejected(artifact, json -> first(json).addProperty("byteLength", -1));
        rejected(artifact, json -> first(json).addProperty("byteLength", Long.MAX_VALUE));
        rejected(artifact, json -> first(json).addProperty("sha256", "bad"));
        rejected(artifact, json -> json.addProperty("formatVersion", 2));
        rejected(artifact, json -> json.addProperty("storageFormat", "unknown"));
        rejected(artifact, json -> json.addProperty("dataVersion", 0));
        var other = new Protocol.Bounds(UUID.randomUUID(), negative.minX(), negative.minY(), negative.minZ(),
                negative.sizeX(), negative.sizeY(), negative.sizeZ());
        assertThrows(IOException.class, () -> RegionSnapshotBundle.readManifest(artifact, other, CAP));
    }

    @Test void neverPublishesStorageWhenLastFileChecksumOrEnvelopeLengthFails() throws Exception {
        var sources = List.of(source("region/r.-1.-2.mca", region(2)), source("poi/r.-1.-2.mca", region(2)));
        Path artifact = directory.resolve("checksums.native");
        RegionSnapshotBundle.write(artifact, negative, 5100, sources, CAP);
        byte[] original = Files.readAllBytes(artifact);
        byte[] changed = original.clone(); changed[changed.length - 1] ^= 1;
        for (byte[] broken : List.of(changed, Arrays.copyOf(original, original.length - 1), Arrays.copyOf(original, original.length + 1))) {
            Path corrupt = Files.write(directory.resolve("broken-" + UUID.randomUUID()), broken);
            Path destination = directory.resolve("unexposed-" + UUID.randomUUID());
            assertThrows(IOException.class, () -> RegionSnapshotBundle.extract(corrupt, destination, negative, CAP));
            assertFalse(Files.exists(destination.resolve("region")));
            assertFalse(Files.exists(destination.resolve("poi")));
        }
        Path destination = directory.resolve("unchanged-destination");
        Files.createDirectories(destination.resolve("region"));
        Files.writeString(destination.resolve("region/keep"), "keep");
        assertThrows(IOException.class, () -> RegionSnapshotBundle.extract(artifact, destination, negative, CAP));
        assertEquals("keep", Files.readString(destination.resolve("region/keep")));
    }

    @Test void refusesChangedSourcesAndBoundsFileCountAndRegionFootprintWithoutNineRegionRestriction() throws Exception {
        var source = source("region/r.-1.-2.mca", region(2));
        byte[] changed = region(2); changed[0] = 1;
        Files.write(source.file(), changed);
        Path artifact = directory.resolve("changed.native");
        assertThrows(IOException.class, () -> RegionSnapshotBundle.write(artifact, negative, 5100, List.of(source), CAP));
        assertFalse(Files.exists(artifact));
        var duplicate = source("region/r.-1.-2.mca", region(2));
        assertThrows(IOException.class, () -> RegionSnapshotBundle.write(artifact, negative, 5100, List.of(duplicate, duplicate), CAP));
        assertThrows(IOException.class, () -> RegionSnapshotBundle.write(artifact, negative, 5100,
                Collections.nCopies(4097, duplicate), CAP));
        var origin = source("region/r.0.0.mca", region(2));
        var twelve = new Protocol.Bounds(UUID.randomUUID(), 0, -64, 0, 4 * 512, 384, 3 * 512);
        RegionSnapshotBundle.write(directory.resolve("twelve.native"), twelve, 5100, List.of(origin), CAP);
        var excessive = new Protocol.Bounds(UUID.randomUUID(), 0, -64, 0, 65 * 512, 384, 512);
        assertThrows(IOException.class, () -> RegionSnapshotBundle.write(artifact, excessive, 5100, List.of(origin), CAP));
    }

    @Test void refusesSymlinkSourcesAndDestinationsWhenFilesystemSupportsThem() throws Exception {
        var source = source("region/r.-1.-2.mca", region(2));
        Path link = directory.resolve("linked.mca");
        try { Files.createSymbolicLink(link, source.file()); }
        catch (IOException | UnsupportedOperationException | SecurityException unsupported) { assumeTrue(false, "Symbolic links unavailable"); }
        var redirected = new RegionSnapshotBundle.SourceFile(source.relativePath(), link, source.length(), source.sha256());
        assertThrows(IOException.class, () -> RegionSnapshotBundle.write(directory.resolve("linked.native"), negative, 5100, List.of(redirected), CAP));
        Path artifact = valid();
        Path destination = directory.resolve("destination"); Files.createDirectory(destination);
        Path other = directory.resolve("other"); Files.createDirectory(other);
        Files.createSymbolicLink(destination.resolve("region"), other);
        assertThrows(IOException.class, () -> RegionSnapshotBundle.extract(artifact, destination, negative, CAP));
        try (var files = Files.list(other)) { assertEquals(0, files.count()); }
    }

    private Path valid() throws Exception {
        Path artifact = directory.resolve("valid-" + UUID.randomUUID());
        RegionSnapshotBundle.write(artifact, negative, 5100, List.of(source("region/r.-1.-2.mca", region(2))), CAP);
        return artifact;
    }
    private RegionSnapshotBundle.SourceFile source(String name, byte[] bytes) throws Exception {
        Path path = directory.resolve("source-" + UUID.randomUUID()); Files.write(path, bytes);
        return new RegionSnapshotBundle.SourceFile(name, path, bytes.length, ControlClient.sha256(path));
    }
    private static byte[] region(int sectors) { return region(sectors, (byte) 43); }
    private static byte[] region(int sectors, byte fill) {
        byte[] bytes = new byte[sectors * 4096]; Arrays.fill(bytes, 8192, bytes.length, fill); return bytes;
    }
    private static JsonObject first(JsonObject json) { return json.getAsJsonArray("files").get(0).getAsJsonObject(); }
    private void rejected(Path original, Consumer<JsonObject> mutate) throws Exception {
        try (var input = new DataInputStream(Files.newInputStream(original))) {
            long magic = input.readLong(); int length = input.readInt();
            JsonObject metadata = Protocol.JSON.fromJson(new String(input.readNBytes(length), StandardCharsets.UTF_8), JsonObject.class);
            byte[] payload = input.readAllBytes(); mutate.accept(metadata);
            byte[] json = Protocol.JSON.toJson(metadata).getBytes(StandardCharsets.UTF_8);
            Path modified = directory.resolve("invalid-" + UUID.randomUUID());
            try (var output = new DataOutputStream(Files.newOutputStream(modified))) {
                output.writeLong(magic); output.writeInt(json.length); output.write(json); output.write(payload);
            }
            Path destination = directory.resolve("rejected-" + UUID.randomUUID());
            assertThrows(IOException.class, () -> RegionSnapshotBundle.extract(modified, destination, negative, CAP));
            assertFalse(Files.exists(destination.resolve("region")));
            assertFalse(Files.exists(destination.resolve("poi")));
        }
    }
}
