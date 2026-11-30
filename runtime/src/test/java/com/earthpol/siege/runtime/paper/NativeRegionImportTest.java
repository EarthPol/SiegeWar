package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.ControlClient;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.persistence.RegionSnapshotBundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NativeRegionImportTest {
    @TempDir Path temporary;
    private static final long CAP = 2_000_000;
    private static final int DATA_VERSION = 5100;
    private final UUID siege = UUID.randomUUID(), snapshot = UUID.randomUUID();
    private final Protocol.Bounds bounds = new Protocol.Bounds(UUID.randomUUID(), -16, -64, -16, 16, 384, 16);

    @Test void publishesNativeFilesBeforeWorldLoadWithPersistentBoundsAndFreshSanitationToken() throws Exception {
        Path artifact = artifact(true);
        Path directory = destination();
        var receipt = prepare(artifact, directory);
        assertEquals(receipt, NativeRegionImport.read(directory));
        assertEquals(bounds, receipt.bounds());
        assertTrue(receipt.bounds().contains(-16, -64, -16));
        assertFalse(receipt.bounds().contains(0, 65, -8), "Access remains inside the original declaration, not the physical MCA grid");
        assertNotEquals(siege.toString(), receipt.marker(), "A copied legacy chunk marker cannot skip native sanitation");
        assertEquals(List.of("region/r.-1.-1.mca"), receipt.files(), "Omitted outside sidecars are never registered as imported files");
        byte[] installed = Files.readAllBytes(directory.resolve("region/r.-1.-1.mca"));
        assertEquals(0, ByteBuffer.wrap(installed).getInt(0));
        assertEquals((2 << 8) | 1, ByteBuffer.wrap(installed).getInt(1023 * 4));
        assertFalse(Files.exists(directory.resolve("level.dat")));
        assertFalse(Files.exists(directory.resolve("uid.dat")));
        assertFalse(Files.exists(directory.resolve("entities")));
        try (var paths = Files.list(directory.getParent())) {
            assertEquals(1, paths.count(), "Private staging is atomically consumed by publication");
        }
    }

    @Test void retryReusesTheSealedWorldWithoutRecopyingGameplayChangesOrChangingSanitationToken() throws Exception {
        Path artifact = artifact(true), directory = destination();
        var original = prepare(artifact, directory);
        Path region = directory.resolve("region/r.-1.-1.mca");
        byte[] gameplay = Files.readAllBytes(region);
        gameplay[gameplay.length - 1] ^= 1;
        Files.write(region, gameplay);
        Files.writeString(directory.resolve("supplies-test.marker"), "persistent supplies");
        assertEquals(original, prepare(artifact, directory));
        assertArrayEquals(gameplay, Files.readAllBytes(region));
        assertEquals("persistent supplies", Files.readString(directory.resolve("supplies-test.marker")));
        assertEquals(original.marker(), NativeRegionImport.read(directory).marker());
        assertThrows(IOException.class, () -> NativeRegionImport.prepare(artifact, directory, siege, UUID.randomUUID(),
                ControlClient.sha256(artifact), bounds, DATA_VERSION, CAP, -8, -8));
    }

    @Test void missingBannerChunkNeverPublishesOrGeneratesAReplacementWorld() throws Exception {
        Path artifact = artifact(false), directory = destination();
        assertThrows(IOException.class, () -> prepare(artifact, directory));
        assertFalse(Files.exists(directory));
        try (var paths = Files.list(directory.getParent())) { assertEquals(0, paths.count()); }
    }

    @Test void acceptsACompleteBannerPayloadInAnUnpaddedLiveMcaLastSector() throws Exception {
        Path artifact = artifact(true, true), directory = destination();
        assertNotNull(prepare(artifact, directory));
        assertEquals(2 * 4096 + 9, Files.size(directory.resolve("region/r.-1.-1.mca")));
    }

    @Test void acceptsCanvasLegacy255SectorSentinelWithCompleteOversizedPayload() throws Exception {
        int length = 255 * 4096 + 7;
        byte[] bytes = new byte[2 * 4096 + 4 + length];
        ByteBuffer header = ByteBuffer.wrap(bytes);
        header.putInt(1023 * 4, (2 << 8) | 255);
        header.putInt(2 * 4096, length); header.put(2 * 4096 + 4, (byte) 3);
        assertNotNull(prepare(artifact(bytes), destination()));
    }

    @Test void incompatibleDataVersionOrBadPayloadNeverPublishesNativeStorage() throws Exception {
        Path artifact = artifact(true), directory = destination();
        assertThrows(IOException.class, () -> NativeRegionImport.prepare(artifact, directory, siege, snapshot,
                ControlClient.sha256(artifact), bounds, DATA_VERSION + 1, CAP, -8, -8));
        assertFalse(Files.exists(directory));
        byte[] corrupt = Files.readAllBytes(artifact);
        corrupt[corrupt.length - 1] ^= 1;
        Files.write(artifact, corrupt);
        assertThrows(IOException.class, () -> prepare(artifact, directory));
        assertFalse(Files.exists(directory));
    }

    @Test void canvas263RequiresMatchingDataVersionAndReadsBackItsSealedReceipt() throws Exception {
        int canvas263DataVersion = 5023;
        Path artifact = artifact(true, false, canvas263DataVersion), directory = destination();
        String sha = ControlClient.sha256(artifact);
        assertThrows(IOException.class, () -> NativeRegionImport.prepare(artifact, directory, siege, snapshot,
                sha, bounds, 4903, CAP, -8, -8));
        assertFalse(Files.exists(directory));

        var receipt = NativeRegionImport.prepare(artifact, directory, siege, snapshot,
                sha, bounds, canvas263DataVersion, CAP, -8, -8);
        assertEquals("canvas-26.3-1048-anvil-v1", receipt.storageFormat());
        assertEquals(receipt, NativeRegionImport.read(directory));
        assertEquals(receipt, NativeRegionImport.prepare(artifact, directory, siege, snapshot,
                sha, bounds, canvas263DataVersion, CAP, -8, -8));
    }

    @Test void neverOverwritesAnUnsealedWorldOrCorruptImportReceipt() throws Exception {
        Path artifact = artifact(true), directory = destination();
        Files.createDirectories(directory);
        Path sentinel = Files.writeString(directory.resolve("keep"), "existing state");
        assertThrows(IOException.class, () -> prepare(artifact, directory));
        assertEquals("existing state", Files.readString(sentinel));
        Files.writeString(directory.resolve(NativeRegionImport.RECEIPT), "{invalid}");
        assertThrows(IOException.class, () -> prepare(artifact, directory));
        assertEquals("existing state", Files.readString(sentinel));
    }

    private Path destination() { return temporary.resolve("dimensions/minecraft/siege_" + siege); }

    private NativeRegionImport.Receipt prepare(Path artifact, Path directory) throws IOException {
        return NativeRegionImport.prepare(artifact, directory, siege, snapshot, ControlClient.sha256(artifact),
                bounds, DATA_VERSION, CAP, -8, -8);
    }

    private Path artifact(boolean bannerPresent) throws Exception {
        return artifact(bannerPresent, false);
    }

    private Path artifact(boolean bannerPresent, boolean unpadded) throws Exception {
        return artifact(bannerPresent, unpadded, DATA_VERSION);
    }

    private Path artifact(boolean bannerPresent, boolean unpadded, int dataVersion) throws Exception {
        byte[] bytes = new byte[unpadded ? 2 * 4096 + 9 : 4 * 4096];
        Arrays.fill(bytes, 8192, bytes.length, (byte) 37);
        ByteBuffer header = ByteBuffer.wrap(bytes);
        if (!unpadded) {
            header.putInt(0, (3 << 8) | 1); // A physically copied chunk outside the declaration is clipped.
            record(header, 3 * 4096);
        }
        if (bannerPresent) header.putInt(1023 * 4, (2 << 8) | 1);
        record(header, 2 * 4096);
        return artifact(bytes, dataVersion);
    }

    private Path artifact(byte[] bytes) throws Exception {
        return artifact(bytes, DATA_VERSION);
    }

    private Path artifact(byte[] bytes, int dataVersion) throws Exception {
        Path source = Files.write(temporary.resolve("source-" + UUID.randomUUID() + ".mca"), bytes);
        Path sidecar = Files.write(temporary.resolve("sidecar-" + UUID.randomUUID()), new byte[]{1, 2, 3});
        Path artifact = temporary.resolve("snapshot-" + UUID.randomUUID() + ".native");
        RegionSnapshotBundle.write(artifact, bounds, dataVersion, List.of(
                new RegionSnapshotBundle.SourceFile("region/r.-1.-1.mca", source, bytes.length, ControlClient.sha256(source)),
                new RegionSnapshotBundle.SourceFile("region/c.-32.-32.mcc", sidecar, 3, ControlClient.sha256(sidecar))), CAP);
        return artifact;
    }

    private static void record(ByteBuffer bytes, int offset) {
        bytes.putInt(offset, 5); bytes.put(offset + 4, (byte) 3); // Uncompressed, empty NBT compound payload.
        bytes.put(offset + 5, (byte) 10); bytes.put(offset + 6, (byte) 0);
        bytes.put(offset + 7, (byte) 0); bytes.put(offset + 8, (byte) 0);
    }
}
