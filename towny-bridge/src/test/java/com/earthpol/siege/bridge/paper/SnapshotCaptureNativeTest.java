package com.earthpol.siege.bridge.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SnapshotCaptureNativeTest {
    @TempDir Path directory;

    @Test void fixedSquareUsesBannerCoordinatesAndFullHeightAtNegativeCoordinates() {
        UUID world=UUID.randomUUID();
        var bounds=SnapshotCapture.bannerBounds(world,-64,320,-513,-1,2048,4_000_000_000L);
        assertEquals(world,bounds.worldId());
        assertEquals(-1537,bounds.minX());
        assertEquals(-1025,bounds.minZ());
        assertEquals(2048,bounds.sizeX());
        assertEquals(2048,bounds.sizeZ());
        assertEquals(384,bounds.sizeY());
        assertEquals(-513,bounds.minX()+bounds.sizeX()/2);
        assertEquals(-1,bounds.minZ()+bounds.sizeZ()/2);
        assertEquals(1_610_612_736L,bounds.blocks());
        assertTrue(bounds.contains(-1537,-64,-1025));
        assertTrue(bounds.contains(510,319,1022));
        assertFalse(bounds.contains(-1538,65,-1025));
        assertFalse(bounds.contains(511,65,1022));
        assertFalse(bounds.contains(510,65,1023));
        assertFalse(bounds.contains(510,320,1022));
    }

    @Test void fixedSquareRejectsInvalidSizeVolumeAndCoordinateOverflow() {
        UUID world=UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,()->SnapshotCapture.bannerBounds(world,-64,320,0,0,0,4_000_000_000L));
        assertThrows(IllegalArgumentException.class,()->SnapshotCapture.bannerBounds(world,-64,320,0,0,2048,4_000_000));
        assertThrows(ArithmeticException.class,()->SnapshotCapture.bannerBounds(world,-64,320,Integer.MIN_VALUE,0,2048,4_000_000_000L));
        assertThrows(ArithmeticException.class,()->SnapshotCapture.bannerBounds(world,-64,320,Integer.MAX_VALUE,0,2048,4_000_000_000L));
    }

    @Test void publishesDetachedFileAndNeverReplacesTheOriginalDeclaration() throws Exception {
        var manifest = manifest();
        Path captured = Files.write(directory.resolve(".native-capture"), new byte[]{1, 2, 3});
        var artifact = SnapshotCapture.write(new SnapshotCapture.Captured(captured, manifest), directory);
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(artifact.file()));
        assertEquals(SnapshotCapture.sha256(artifact.file()), artifact.sha256());
        assertEquals(3, artifact.bytes());
        assertFalse(Files.exists(captured));
        assertTrue(Files.exists(directory.resolve(manifest.declarationId() + ".claims.json")));

        Path another = Files.write(directory.resolve(".another-capture"), new byte[]{4, 5});
        assertThrows(IOException.class, () -> SnapshotCapture.write(new SnapshotCapture.Captured(another, manifest), directory));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(artifact.file()));
        assertArrayEquals(new byte[]{4, 5}, Files.readAllBytes(another));
    }

    @Test void refusesToMoveFilesFromOutsideTheDeclarationDirectory() throws Exception {
        Path artifacts = Files.createDirectory(directory.resolve("artifacts"));
        Path outside = Files.write(directory.resolve("outside"), new byte[]{9});
        assertThrows(IOException.class, () -> SnapshotCapture.write(new SnapshotCapture.Captured(outside, manifest()), artifacts));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(outside));
        try (var files = Files.list(artifacts)) { assertEquals(0, files.count()); }
    }

    private SnapshotCapture.Manifest manifest() {
        return new SnapshotCapture.Manifest(UUID.randomUUID(), UUID.randomUUID(),
                new SnapshotCapture.Bounds(UUID.randomUUID(), "world", 0, -64, 0, 16, 384, 16,
                        8, 65, 8, 1), List.of(), List.of());
    }
}
