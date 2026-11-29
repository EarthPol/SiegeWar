package com.earthpol.siege.runtime.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SnapshotFilesTest {
    @TempDir Path root;

    @Test
    void copiesPreparedTemplateWithoutPlayerIdentityAndNeverRecopiesExistingWorld() throws IOException {
        Path template = preparedTemplate();
        Files.createDirectory(template.resolve("region"));
        Files.writeString(template.resolve("region/r.0.0.mca"), "terrain");
        Files.writeString(template.resolve("uid.dat"), "old world identity");
        Files.writeString(template.resolve("session.lock"), "old lock");
        for (String personal : new String[] {"playerdata", "stats", "advancements"}) {
            Files.createDirectory(template.resolve(personal));
            Files.writeString(template.resolve(personal).resolve("player.dat"), "private data");
        }
        SnapshotFiles files = snapshots();
        UUID siegeId = UUID.randomUUID();
        var first = files.prepare("town", siegeId);
        assertFalse(first.reused());
        assertEquals("snapshot-original", first.snapshotId());
        assertEquals("terrain", Files.readString(first.worldDirectory().resolve("region/r.0.0.mca")));
        assertFalse(Files.exists(first.worldDirectory().resolve("uid.dat")));
        assertFalse(Files.exists(first.worldDirectory().resolve("session.lock")));
        assertFalse(Files.exists(first.worldDirectory().resolve("playerdata")));
        assertTrue(Files.exists(template.resolve("uid.dat")));
        Files.writeString(first.worldDirectory().resolve("region/r.0.0.mca"), "live changes");
        var repeated = files.prepare("town", siegeId);
        assertTrue(repeated.reused());
        assertEquals("live changes", Files.readString(repeated.worldDirectory().resolve("region/r.0.0.mca")));
    }

    @Test
    void rejectsPathEscapeAndRetainsUnrecognizedExistingTarget() throws IOException {
        preparedTemplate();
        SnapshotFiles files = snapshots();
        for (String name : new String[] {"../town", "..", "town/child", "town\\child", "/town", "C:\\town"}) {
            assertThrows(IOException.class, () -> files.prepare(name, UUID.randomUUID()));
        }
        UUID siegeId = UUID.randomUUID();
        Path existing = Files.createDirectory(root.resolve("worlds/siege_" + siegeId));
        Files.writeString(existing.resolve("keep.dat"), "existing world");
        assertThrows(IOException.class, () -> files.prepare("town", siegeId));
        assertEquals("existing world", Files.readString(existing.resolve("keep.dat")));
    }

    @Test
    void rejectsUnpreparedManifestAndChangedSnapshotReceipt() throws IOException {
        Path template = preparedTemplate();
        SnapshotFiles files = snapshots();
        Files.writeString(template.resolve(SnapshotFiles.MANIFEST_FILE),
                "{\"schemaVersion\":1,\"snapshotId\":\"snapshot-original\",\"prepared\":false}");
        assertThrows(IOException.class, () -> files.prepare("town", UUID.randomUUID()));
        writeManifest(template);
        UUID siegeId = UUID.randomUUID();
        var result = files.prepare("town", siegeId);
        Files.writeString(result.worldDirectory().resolve(SnapshotFiles.RECEIPT_FILE), "{}");
        assertThrows(IOException.class, () -> files.prepare("town", siegeId));
        assertTrue(Files.isDirectory(result.worldDirectory()));
    }

    @Test
    void declarationIdentityCoversTerrainAndRetryCannotAcceptEditedTemplate() throws IOException {
        Path template = preparedTemplate();
        SnapshotFiles files = snapshots();
        var declared = files.inspect("town");
        assertEquals(declared, files.inspect("town"));
        Files.writeString(template.resolve("level.dat"), "edited terrain with unchanged manifest");
        assertNotEquals(declared.contentSha256(), files.inspect("town").contentSha256());
        UUID siegeId = UUID.randomUUID();
        assertThrows(IOException.class, () -> files.prepare("town", siegeId, declared.contentSha256()));
        assertFalse(Files.exists(root.resolve("worlds/siege_" + siegeId)));
    }

    @Test
    void exactReceiptReusesMutableWorldWithoutScanningOrRecopyingItsContents() throws IOException {
        Path template = preparedTemplate();
        SnapshotFiles files = snapshots();
        var declared = files.inspect("town");
        UUID siegeId = UUID.randomUUID();
        var result = files.prepare("town", siegeId, declared.contentSha256());
        Files.writeString(result.worldDirectory().resolve("level.dat"), "siege changes");
        Files.writeString(template.resolve("level.dat"), "later template edit");
        var reused = files.prepare("town", siegeId, declared.contentSha256());
        assertTrue(reused.reused());
        assertEquals(declared.contentSha256(), reused.contentSha256());
        assertEquals("siege changes", Files.readString(reused.worldDirectory().resolve("level.dat")));
    }

    @Test
    void rejectsSymlinkedSnapshotContent() throws IOException {
        Path template = preparedTemplate();
        Path outside = Files.writeString(root.resolve("outside.dat"), "must not copy");
        boolean supported;
        try {
            Files.createSymbolicLink(template.resolve("linked.dat"), outside);
            supported = true;
        } catch (IOException | UnsupportedOperationException | SecurityException exception) {
            supported = false;
        }
        assumeTrue(supported, "Creating symbolic links requires platform support/privilege");
        SnapshotFiles files = snapshots();
        UUID siegeId = UUID.randomUUID();
        assertThrows(IOException.class, () -> files.prepare("town", siegeId));
        assertFalse(Files.exists(root.resolve("worlds/siege_" + siegeId)));
        assertEquals("must not copy", Files.readString(outside));
    }

    @Test
    void rejectsWindowsJunctionsInsideTemplate() throws IOException, InterruptedException {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        Path template = preparedTemplate();
        Path outside = Files.createDirectory(root.resolve("outside"));
        Files.writeString(outside.resolve("keep.dat"), "must not copy");
        Path junction = template.resolve("junction");
        Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J",
                junction.toString(), outside.toString()).redirectErrorStream(true).start();
        try {
            boolean finished = process.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
            }
            assumeTrue(finished && process.exitValue() == 0, "Creating a test junction is unavailable");
            SnapshotFiles files = snapshots();
            UUID siegeId = UUID.randomUUID();
            assertThrows(IOException.class, () -> files.prepare("town", siegeId));
            assertFalse(Files.exists(root.resolve("worlds/siege_" + siegeId)));
            assertEquals("must not copy", Files.readString(outside.resolve("keep.dat")));
        } finally {
            // Delete the junction entry itself, never traverse or remove its target contents.
            Files.deleteIfExists(junction);
        }
    }

    private SnapshotFiles snapshots() throws IOException {
        Files.createDirectories(root.resolve("worlds"));
        return new SnapshotFiles(root.resolve("snapshots"), root.resolve("worlds"));
    }

    private Path preparedTemplate() throws IOException {
        Path template = Files.createDirectories(root.resolve("snapshots/town"));
        Files.writeString(template.resolve("level.dat"), "prepared offline world");
        writeManifest(template);
        return template;
    }

    private void writeManifest(Path template) throws IOException {
        Files.writeString(template.resolve(SnapshotFiles.MANIFEST_FILE),
                "{\"schemaVersion\":1,\"snapshotId\":\"snapshot-original\",\"prepared\":true}");
    }
}
