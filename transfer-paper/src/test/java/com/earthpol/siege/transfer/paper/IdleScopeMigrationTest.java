package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import com.google.gson.Gson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class IdleScopeMigrationTest {
    @TempDir Path directory;
    private static final UUID GUARD=UUID.nameUUIDFromBytes("siege-custody-backend-guard-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    private PaperCustody.Settings settings(){return new PaperCustody.Settings(Custody.Kind.TOWNY,null,directory.resolve("custody"),20,Set.of());}
    @Test void explicitIdleMigrationPreservesOldEvidenceAndFutureV2Recovery()throws Exception {
        var settings=settings();Path legacy=settings.directory().resolve("backend");
        try(var guard=new BootGuard(legacy)){guard.begin();}
        byte[] original=Files.readAllBytes(legacy.resolve(GUARD+".json"));
        authorization(settings,0,true);
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            Path selected=IdleScopeMigration.select(settings.directory(),settings,journal);
            assertEquals(settings.directory().resolve("backend-region-v2"),selected);
            try(var guard=new BootGuard(selected)){assertFalse(guard.quarantined());guard.begin();}
            assertArrayEquals(original,Files.readAllBytes(legacy.resolve(GUARD+".json")));
            assertEquals(selected,IdleScopeMigration.select(settings.directory(),settings,journal));
            try(var guard=new BootGuard(selected)){assertTrue(guard.quarantined());}
        }
    }

    @Test void canvas1048UsesExistingScopedGuardAndPreservesSettledHistory()throws Exception {
        var settings=settings();
        Path legacy=settings.directory().resolve("backend");
        try(var guard=new BootGuard(legacy)){guard.begin();}
        byte[] legacyGuard=Files.readAllBytes(legacy.resolve(GUARD+".json"));
        authorization(settings,0,true);

        assertTrue(IdleScopeMigration.scopedCanvas("canvas-26.2-941-region-v2"));
        assertTrue(IdleScopeMigration.scopedCanvas("canvas-26.3-1048-region-v2"));
        assertFalse(IdleScopeMigration.scopedCanvas("canvas-26.3-1049-region-v2"));
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            Path existing=IdleScopeMigration.select(settings.directory(),settings,journal);
            try(var guard=new BootGuard(existing)) {
                guard.begin();
                journal.record(UUID.randomUUID(),UUID.randomUUID(),CustodyJournal.Stage.RELEASED,null,null,null);
                guard.cleanCheckpoint(journal.settled(),"canvas-941:final");
            }

            assertFalse(journal.neverUsed());
            Path upgraded=IdleScopeMigration.select(settings.directory(),settings,journal);
            assertEquals(existing,upgraded);
            try(var guard=new BootGuard(upgraded)) {
                assertFalse(guard.quarantined());
                guard.begin();
            }
            try(var guard=new BootGuard(upgraded)) {
                assertTrue(guard.quarantined());
            }
        }
        assertArrayEquals(legacyGuard,Files.readAllBytes(legacy.resolve(GUARD+".json")));
    }

    @Test void pendingCoordinatorUnknownOrMissingProofCannotBypassLegacyGuard()throws Exception {
        var settings=settings();
        try(var guard=new BootGuard(settings.directory().resolve("backend"))){guard.begin();}
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
            authorization(settings,1,true);
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
            authorization(settings,0,false);
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
            authorization(settings,0,true);Files.delete(settings.directory().resolve("backend").resolve(GUARD+".json"));
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
            assertFalse(Files.exists(settings.directory().resolve("backend-region-v2").resolve(GUARD+".json")));
        }
    }
    @Test void existingCustodyHistoryBlocksInitialMigrationEvenWhenCurrentMapEmpty()throws Exception {
        var settings=settings();
        try(var guard=new BootGuard(settings.directory().resolve("backend"))){guard.begin();}
        authorization(settings,0,true);
        UUID player=UUID.randomUUID();
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            journal.record(player,UUID.randomUUID(),CustodyJournal.Stage.EXPORT_INTENT,null,null,null);
        }
        Files.delete(settings.directory().resolve("players").resolve(player+".json"));
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            assertTrue(journal.entries().isEmpty());
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
        }
    }
    @Test void abandonedJournalWriteBlocksInitialMigration()throws Exception {
        var settings=settings();
        try(var guard=new BootGuard(settings.directory().resolve("backend"))){guard.begin();}
        authorization(settings,0,true);
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            Files.writeString(settings.directory().resolve("players/history/.unknown.tmp"),"uncertain native transfer image");
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
        }
    }
    @Test void missingOrChangedNativeManifestCannotAuthorizeMigration()throws Exception {
        var settings=settings();
        try(var guard=new BootGuard(settings.directory().resolve("backend"))){guard.begin();}
        Path nativeDirectory=directory.resolve("storage-checkpoints");Files.createDirectories(nativeDirectory);
        byte[] bytes="native-manifest-evidence-only-no-world-files".getBytes();String id=sha(bytes);
        Files.writeString(nativeDirectory.resolve("HEAD"),id+"\n");Files.write(nativeDirectory.resolve(id+".checkpoint"),bytes);
        authorization(settings,0,true);
        Files.writeString(nativeDirectory.resolve(id+".checkpoint"),"changed");
        try(var journal=new CustodyJournal(settings.directory().resolve("players"))) {
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
            Files.delete(nativeDirectory.resolve(id+".checkpoint"));
            assertThrows(java.io.IOException.class,()->IdleScopeMigration.select(settings.directory(),settings,journal));
        }
    }
    private static String sha(byte[] bytes)throws Exception{return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));}
    private static void authorization(PaperCustody.Settings settings,int owners,boolean authenticated)throws Exception {
        long now=System.currentTimeMillis()-100;
        String zero=sha("authenticated-coordinator-empty-responses".getBytes());
        var first=new IdleScopeMigration.Observation(now-1,authenticated,0,owners,0,0,zero);
        var second=new IdleScopeMigration.Observation(now,authenticated,0,owners,0,0,zero);
        Path nativeDirectory=settings.directory().getParent().resolve("storage-checkpoints");Path head=nativeDirectory.resolve("HEAD");
        String headSha=Files.exists(head)?sha(Files.readAllBytes(head)):"ABSENT";
        String manifestSha=Files.exists(head)?Files.readString(head).strip():"ABSENT";
        var proof=new IdleScopeMigration.Authorization(1,"IDLE_NATIVE_SCOPE_MIGRATION",UUID.randomUUID(),now+1,IdleScopeMigration.COMPATIBILITY,
                settings.kind().name(),settings.workerId(),sha(Files.readAllBytes(settings.directory().resolve("backend").resolve(GUARD+".json"))),headSha,manifestSha,first,second);
        byte[] payload=new Gson().toJson(proof).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var envelope=Map.of("schemaVersion",1,"checksum",sha(payload),"payload",Base64.getEncoder().encodeToString(payload));
        Files.writeString(settings.directory().resolve("region-v2-idle-migration.json"),new Gson().toJson(envelope));
    }
}
