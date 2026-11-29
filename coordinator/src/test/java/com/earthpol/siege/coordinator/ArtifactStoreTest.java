package com.earthpol.siege.coordinator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class ArtifactStoreTest {
    @TempDir Path directory;

    @Test
    void storesImmutableContentAndRejectsWrongIdentityAndOversizedUploads() throws Exception {
        ArtifactStore artifacts = new ArtifactStore(directory.resolve("artifacts"), 16);
        byte[] data = "snapshot".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        assertEquals(data.length, artifacts.put(hash, new ByteArrayInputStream(data)));
        assertEquals(data.length, artifacts.put(hash, new ByteArrayInputStream(data)));
        assertArrayEquals(data, Files.readAllBytes(artifacts.require(hash)));
        assertThrows(IOException.class, () -> artifacts.put("0".repeat(64), new ByteArrayInputStream(data)));
        assertThrows(IOException.class, () -> artifacts.put(hash, new ByteArrayInputStream(new byte[17])));
        assertThrows(IOException.class, () -> artifacts.require("../snapshot"));
        assertArrayEquals(data, Files.readAllBytes(artifacts.require(hash)));
    }
}
