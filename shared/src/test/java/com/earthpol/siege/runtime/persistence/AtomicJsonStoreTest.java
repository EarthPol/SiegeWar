package com.earthpol.siege.runtime.persistence;

import com.google.gson.JsonParser;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.earthpol.siege.runtime.core.SiegeEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AtomicJsonStoreTest {
    @TempDir Path directory;

    @Test
    void persistsUpdatesAndReloadsAfterReleasingLock() throws IOException {
        UUID id = UUID.randomUUID();
        TestState expected = new TestState("ACTIVE", List.of("first", "second"));
        try (var store = new AtomicJsonStore<>(directory, TestState.class)) {
            assertTrue(store.load(id).isEmpty());
            store.save(id, new TestState("READY", List.of()));
            store.save(id, expected);
            assertEquals(expected, store.load(id).orElseThrow());
        }
        try (var reloaded = new AtomicJsonStore<>(directory, TestState.class)) {
            assertEquals(Map.of(id, expected), reloaded.loadAll());
        }
    }

    @Test
    void rejectsSecondWriterUntilFirstStoreCloses() throws IOException {
        try (var first = new AtomicJsonStore<>(directory, TestState.class)) {
            assertThrows(IOException.class, () -> new AtomicJsonStore<>(directory, TestState.class));
        }
        try (var reopened = new AtomicJsonStore<>(directory, TestState.class)) {
            assertTrue(reopened.loadAll().isEmpty());
        }
    }

    @Test
    void roundTripsEngineRecordsUuidSetsEnumsAndNestedRules() throws IOException {
        UUID id = UUID.randomUUID();
        UUID player = UUID.randomUUID();
        var spec = new SiegeEngine.Spec(id, UUID.randomUUID(), new SiegeEngine.Rules(
                500, 100, 1, 1, 2, 2, true, 1.5, SiegeEngine.Aggregation.NET, 3));
        var battle = new SiegeEngine.BattlePlan(UUID.randomUUID(), 1_000, 2_000);
        var grant = new SiegeEngine.Grant(UUID.randomUUID(), player, SiegeEngine.Side.ATTACKERS,
                Set.of(SiegeEngine.Scope.ENTER, SiegeEngine.Scope.FIGHT, SiegeEngine.Scope.CAPTURE),
                battle.battleId(), 0, 2_000);
        var state = new SiegeEngine.State(spec, SiegeEngine.Phase.BATTLE, 7, battle, List.of(grant),
                List.of(new SiegeEngine.Capture(player, SiegeEngine.Side.ATTACKERS, 1_000, 1_500)),
                List.of(), SiegeEngine.Side.NONE, 0, 0, 0, 0, 0, List.of(), Set.of(UUID.randomUUID()),
                1_100, 1_000);
        try (var store = new AtomicJsonStore<>(directory, SiegeEngine.State.class)) {
            store.save(id, state);
            assertEquals(state, store.load(id).orElseThrow());
        }
    }

    @Test
    void refusesChecksumCorruptionAndDoesNotOverwriteEvidence() throws IOException {
        UUID id = UUID.randomUUID();
        try (var store = new AtomicJsonStore<>(directory, TestState.class)) {
            store.save(id, new TestState("READY", List.of()));
            Path file = directory.resolve(id + ".json");
            var envelope = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            envelope.addProperty("checksum", "0".repeat(64));
            String corrupt = envelope.toString();
            Files.writeString(file, corrupt);
            assertThrows(IOException.class, () -> store.load(id));
            assertThrows(IOException.class, () -> store.save(id, new TestState("ACTIVE", List.of())));
            assertEquals(corrupt, Files.readString(file));
        }
    }

    @Test
    void cachedValidationStillRejectsSameLengthCorruptionWithRestoredModificationTime() throws IOException {
        UUID id=UUID.randomUUID();
        try(var store=new AtomicJsonStore<>(directory,TestState.class)) {
            store.save(id,new TestState("READY",List.of("saved")));
            Path file=directory.resolve(id+".json");
            var modified=Files.getLastModifiedTime(file);String original=Files.readString(file);
            int field=original.indexOf("\"checksum\":\"");assertTrue(field>=0);
            int checksum=field+"\"checksum\":\"".length();
            String corrupt=original.substring(0,checksum)+(original.charAt(checksum)=='0'?'1':'0')+original.substring(checksum+1);
            Files.writeString(file,corrupt);Files.setLastModifiedTime(file,modified);
            assertEquals(original.getBytes(StandardCharsets.UTF_8).length,Files.size(file));
            assertEquals(modified,Files.getLastModifiedTime(file));
            // No intervening load: the save must verify bytes rather than trust its cache or file metadata.
            assertThrows(IOException.class,()->store.save(id,new TestState("ACTIVE",List.of())));
            assertEquals(corrupt,Files.readString(file));
        }
    }

    @Test
    void readsAndWritesTheExactLegacySchemaOneEnvelopeIncludingUtf8AndBase64Padding() throws IOException {
        UUID id=UUID.randomUUID();var legacy=new GsonBuilder().serializeNulls().setStrictness(Strictness.STRICT).create();
        TestState state=new TestState("İstanbul <>&='",List.of("é","line\nbreak","\"quoted\""));
        byte[] payload=legacy.toJson(state,TestState.class).getBytes(StandardCharsets.UTF_8);
        if(payload.length%3==0){state=new TestState(state.phase()+"x",state.entries());payload=legacy.toJson(state,TestState.class).getBytes(StandardCharsets.UTF_8);}
        JsonObject envelope=new JsonObject();envelope.addProperty("schemaVersion",1);envelope.addProperty("recordId",id.toString());
        envelope.addProperty("checksum",AtomicJsonStore.sha256(payload));envelope.addProperty("payload",Base64.getEncoder().encodeToString(payload));
        String original=legacy.toJson(envelope);Path file=directory.resolve(id+".json");Files.writeString(file,original);
        assertTrue(original.contains("\\u003d"));
        try(var store=new AtomicJsonStore<>(directory,TestState.class)) {
            assertEquals(state,store.load(id).orElseThrow());
            store.save(id,state);
            assertEquals(original,Files.readString(file));
            assertEquals(state,store.load(id).orElseThrow());
        }
        try(var paths=Files.list(directory)){assertTrue(paths.noneMatch(path->path.getFileName().toString().startsWith("."+id)));}
    }

    @Test
    void exclusiveOwnerValidatesStartupAndDetectsExternalChangesBeforeReplacing() throws IOException {
        UUID id = UUID.randomUUID();
        try (var store = new AtomicJsonStore<>(directory, TestState.class, AtomicJsonStore.Validation.EXCLUSIVE_OWNER)) {
            store.save(id, new TestState("READY", List.of("saved")));
            store.save(id, new TestState("ACTIVE", List.of("updated")));
            assertEquals("ACTIVE", store.load(id).orElseThrow().phase());
            Path file = directory.resolve(id + ".json");
            var modified = Files.getLastModifiedTime(file);
            String original = Files.readString(file);
            int checksum = original.indexOf("\"checksum\":\"") + "\"checksum\":\"".length();
            String corrupt = original.substring(0, checksum) + (original.charAt(checksum) == '0' ? '1' : '0')
                    + original.substring(checksum + 1);
            Files.writeString(file, corrupt);
            Files.setLastModifiedTime(file, modified);
            assertThrows(IOException.class, () -> store.save(id, new TestState("RETURN_ONLY", List.of())));
            assertEquals(corrupt, Files.readString(file));
        }
        try (var restarted = new AtomicJsonStore<>(directory, TestState.class, AtomicJsonStore.Validation.EXCLUSIVE_OWNER)) {
            assertThrows(IOException.class, () -> restarted.load(id));
        }
    }

    @Test
    void failedSinglePassSerializationPreservesTheCommittedRecordAndCleansItsPrivatePayload() throws IOException {
        UUID id=UUID.randomUUID();
        try(var store=new AtomicJsonStore<>(directory,NumberState.class)) {
            store.save(id,new NumberState(1));Path file=directory.resolve(id+".json");String committed=Files.readString(file);
            assertThrows(IllegalArgumentException.class,()->store.save(id,new NumberState(Double.NaN)));
            assertEquals(committed,Files.readString(file));
            assertEquals(new NumberState(1),store.load(id).orElseThrow());
            try(var paths=Files.list(directory)){assertTrue(paths.noneMatch(path->path.getFileName().toString().startsWith("."+id)));}
        }
    }

    @Test
    void preservesExistingPosixRecordPermissionsWhenPublishingAnUpdate() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        UUID id=UUID.randomUUID();
        try(var store=new AtomicJsonStore<>(directory,TestState.class)) {
            store.save(id,new TestState("READY",List.of()));Path file=directory.resolve(id+".json");
            var permissions=java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----");
            Files.setPosixFilePermissions(file,permissions);
            store.save(id,new TestState("ACTIVE",List.of("updated")));
            assertEquals(permissions,Files.getPosixFilePermissions(file));
            assertEquals("ACTIVE",store.load(id).orElseThrow().phase());
        }
    }

    @Test
    void rejectsUnknownSchemaAndMalformedRecordsWithoutResettingThem() throws IOException {
        UUID id = UUID.randomUUID();
        Path file = directory.resolve(id + ".json");
        try (var store = new AtomicJsonStore<>(directory, TestState.class)) {
            store.save(id, new TestState("READY", List.of()));
            var envelope = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            envelope.addProperty("schemaVersion", 2);
            Files.writeString(file, envelope.toString());
            assertThrows(IOException.class, store::loadAll);
            Files.writeString(file, "{\"schemaVersion\":1,");
            assertThrows(IOException.class, () -> store.load(id));
            assertTrue(Files.exists(file));
        }
    }

    @Test
    void streamingLoadRejectsTrailingBase64AndMalformedUtf8WithoutReplacingEvidence() throws IOException {
        UUID id = UUID.randomUUID();
        Path file = directory.resolve(id + ".json");
        try (var store = new AtomicJsonStore<>(directory, TestState.class)) {
            store.save(id, new TestState("READY", List.of()));
            var original = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            byte[] payload = Base64.getDecoder().decode(original.get("payload").getAsString());
            if (payload.length % 3 == 0) payload = java.util.Arrays.copyOf(payload, payload.length + 1);
            if (payload[payload.length - 1] == 0) payload[payload.length - 1] = ' ';
            original.addProperty("checksum", AtomicJsonStore.sha256(payload));
            original.addProperty("payload", Base64.getEncoder().encodeToString(payload));
            Files.writeString(file, original.toString());
            assertEquals("READY", store.load(id).orElseThrow().phase());
            for (boolean trailing : List.of(true, false)) {
                var corrupt = original.deepCopy();
                if (trailing) corrupt.addProperty("payload", original.get("payload").getAsString() + "AA==");
                else {
                    byte[] invalid = {(byte) 0xff};
                    corrupt.addProperty("payload", Base64.getEncoder().encodeToString(invalid));
                    corrupt.addProperty("checksum", AtomicJsonStore.sha256(invalid));
                }
                Files.writeString(file, corrupt.toString());
                assertThrows(IOException.class, () -> store.load(id));
                assertThrows(IOException.class, () -> store.save(id, new TestState("ACTIVE", List.of())));
                assertEquals(corrupt.toString(), Files.readString(file));
            }
        }
    }

    private record TestState(String phase, List<String> entries) { }
    private record NumberState(double value) { }
}
