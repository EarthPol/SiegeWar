package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.persistence.StructureFragmentBundle;
import com.earthpol.siege.runtime.persistence.StructureFragments;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class PreparedStructureTest {
    @TempDir Path temporary;

    @Test void bundlePlanKeepsOnlyOffsetsAndLoadsExactSectionsOnDemand() throws Exception {
        var fragments = StructureFragments.split(snapshot(17, 17, 17), 15, -1, 17, 17, 17);
        byte[] encoded = StructureFragmentBundle.encode(fragments, 15, -1, 17, 17, 17, 1_000_000);
        Path artifact = temporary.resolve("snapshot.nbt");
        Files.write(artifact, encoded);

        PreparedStructure prepared = PreparedStructure.read(artifact, 15, -1, 17, 17, 17, 1_000_000);
        assertEquals(fragments.size(), prepared.pieces().size());
        for (int index = 0; index < fragments.size(); index++) {
            var piece = prepared.pieces().get(index);
            var expected = fragments.get(index);
            assertNotNull(piece.section());
            assertNull(piece.legacy(), "Bundle plans must not retain decoded section payloads");
            assertEquals(expected.x(), piece.x());
            assertEquals(expected.y(), piece.y());
            assertEquals(expected.z(), piece.z());
            assertArrayEquals(expected.bytes(), prepared.load(piece).bytes());
        }

        var first = prepared.pieces().getFirst();
        encoded[Math.toIntExact(first.section().offset()) + first.section().length() / 2] ^= 1;
        Files.write(artifact, encoded);
        assertThrows(IOException.class, () -> prepared.load(first), "Sections must be read and validated when loaded");
    }

    @Test void legacyVanillaSnapshotsRemainSupported() throws Exception {
        byte[] original = snapshot(17, 2, 1);
        var fragments = StructureFragments.split(original, 15, -1, 17, 2, 1);
        Path artifact = temporary.resolve("legacy.nbt");
        Files.write(artifact, original);
        PreparedStructure prepared = PreparedStructure.read(artifact, 15, -1, 17, 2, 1, 1_000_000);
        assertEquals(fragments.size(), prepared.pieces().size());
        for (int index = 0; index < fragments.size(); index++) {
            var piece = prepared.pieces().get(index);
            assertNull(piece.section());
            assertNotNull(piece.legacy());
            assertArrayEquals(fragments.get(index).bytes(), prepared.load(piece).bytes());
        }
    }

    @Test void rejectsBundleBoundsMismatchAndConfiguredByteLimitBeforeImport() throws Exception {
        var fragments = StructureFragments.split(snapshot(1, 1, 1), 0, 0, 1, 1, 1);
        byte[] encoded = StructureFragmentBundle.encode(fragments, 0, 0, 1, 1, 1, 1_000_000);
        Path artifact = temporary.resolve("bounds.nbt");
        Files.write(artifact, encoded);
        assertThrows(IOException.class, () -> PreparedStructure.read(artifact, 1, 0, 1, 1, 1, 1_000_000));
        assertThrows(IOException.class, () -> PreparedStructure.read(artifact, 0, 0, 2, 1, 1, 1_000_000));
        assertThrows(IOException.class, () -> PreparedStructure.read(artifact, 0, 0, 1, 1, 1, encoded.length - 1));
    }

    private byte[] snapshot(int sizeX, int sizeY, int sizeZ) throws IOException {
        var buffer = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new GZIPOutputStream(buffer))) {
            out.writeByte(10); out.writeUTF("");
            out.writeByte(3); out.writeUTF("DataVersion"); out.writeInt(4903);
            ints(out, "size", sizeX, sizeY, sizeZ);
            out.writeByte(9); out.writeUTF("palette"); out.writeByte(10); out.writeInt(1);
            out.writeByte(8); out.writeUTF("Name"); out.writeUTF("minecraft:stone"); out.writeByte(0);
            out.writeByte(9); out.writeUTF("blocks"); out.writeByte(10); out.writeInt(sizeX * sizeY * sizeZ);
            for (int x = 0; x < sizeX; x++) for (int z = 0; z < sizeZ; z++) for (int y = 0; y < sizeY; y++) {
                ints(out, "pos", x, y, z);
                out.writeByte(3); out.writeUTF("state"); out.writeInt(0);
                if (x == 0 && y == 0 && z == 0) {
                    out.writeByte(10); out.writeUTF("nbt");
                    out.writeByte(7); out.writeUTF("opaque"); out.writeInt(3); out.write(new byte[]{0, 127, -1});
                    out.writeByte(0);
                }
                out.writeByte(0);
            }
            out.writeByte(9); out.writeUTF("entities"); out.writeByte(10); out.writeInt(0);
            out.writeByte(0);
        }
        return buffer.toByteArray();
    }

    private void ints(DataOutputStream out, String name, int... values) throws IOException {
        out.writeByte(9); out.writeUTF(name); out.writeByte(3); out.writeInt(values.length);
        for (int value : values) out.writeInt(value);
    }
}
