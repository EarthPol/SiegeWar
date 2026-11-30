package com.earthpol.siege.transfer.paper;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** Explicit administrator authorization to change native scope only on a never-used custody backend. */
final class IdleScopeMigration {
    static final String COMPATIBILITY="canvas-26.2-941-region-v2";
    private static final String CANVAS_1048_COMPATIBILITY="canvas-26.3-1048-region-v2";
    private static final UUID GUARD=UUID.nameUUIDFromBytes("siege-custody-backend-guard-v1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    record Observation(long observedAtMillis,boolean authenticated,int sieges,int owners,int transfers,int recoveryPlans,String responseSha256) { }
    record Authorization(int schemaVersion,String operation,UUID migrationId,long createdAtMillis,String targetCompatibility,
                         String backendKind,String workerId,String legacyGuardSha256,String legacyHeadSha256,
                         String legacyManifestSha256,Observation first,Observation second) { }
    private IdleScopeMigration() { }
    static boolean scopedCanvas(String compatibility) {
        return COMPATIBILITY.equals(compatibility) || CANVAS_1048_COMPATIBILITY.equals(compatibility);
    }

    static Path select(Path custody,PaperCustody.Settings settings,CustodyJournal journal)throws IOException {
        Path legacy=custody.resolve("backend").resolve(GUARD+".json");
        Path current=custody.resolve("backend-region-v2");
        Path authorization=custody.resolve("region-v2-idle-migration.json");
        if(!Files.exists(legacy,LinkOption.NOFOLLOW_LINKS)) {
            if(Files.exists(authorization,LinkOption.NOFOLLOW_LINKS))throw new IOException("Authorized legacy backend guard is missing");
            return current;
        }
        Authorization proof=read(authorization);
        if(proof.schemaVersion()!=1 || !"IDLE_NATIVE_SCOPE_MIGRATION".equals(proof.operation()) || proof.migrationId()==null
                || !COMPATIBILITY.equals(proof.targetCompatibility()) || !settings.kind().name().equals(proof.backendKind())
                || !Objects.equals(settings.workerId(),proof.workerId()))throw new IOException("Native scope migration identity is invalid");
        observation(proof.first());observation(proof.second());
        if(proof.first().observedAtMillis()>=proof.second().observedAtMillis() || proof.createdAtMillis()<proof.second().observedAtMillis())
            throw new IOException("Native scope migration requires two ordered coordinator observations");
        requireHash(legacy,proof.legacyGuardSha256());
        Path nativeDirectory=custody.getParent().resolve("storage-checkpoints");
        Path head=nativeDirectory.resolve("HEAD");requireHash(head,proof.legacyHeadSha256());
        if(Files.exists(head,LinkOption.NOFOLLOW_LINKS)) {
            String id=Files.readString(head).strip();if(!id.matches("[0-9a-f]{64}"))throw new IOException("Legacy native HEAD is invalid");
            requireHash(nativeDirectory.resolve(id+".checkpoint"),proof.legacyManifestSha256());
            if(!id.equals(proof.legacyManifestSha256()))throw new IOException("Legacy native manifest identity differs");
        } else if(!"ABSENT".equals(proof.legacyManifestSha256()))throw new IOException("Legacy native manifest is missing");
        Path activated=current.resolve(GUARD+".json");
        if(!Files.exists(activated,LinkOption.NOFOLLOW_LINKS)) {
            long now=System.currentTimeMillis();
            if(proof.createdAtMillis()>now || now-proof.first().observedAtMillis()>3_600_000L || !journal.neverUsed())
                throw new IOException("Idle native scope migration requires recent zero-ownership proof and an empty custody journal");
        }
        return current;
    }
    private static void observation(Observation value)throws IOException {
        if(value==null || value.observedAtMillis()<=0 || !value.authenticated() || value.sieges()!=0 || value.owners()!=0
                || value.transfers()!=0 || value.recoveryPlans()!=0 || value.responseSha256()==null || !value.responseSha256().matches("[0-9a-f]{64}"))
            throw new IOException("Native scope migration lacks authenticated empty coordinator evidence");
    }
    private static Authorization read(Path file)throws IOException {
        try {
            check(file);if(Files.size(file)>16_384)throw new IOException("Native scope migration record exceeds limit");
            var gson=new GsonBuilder().setStrictness(Strictness.STRICT).create();
            JsonObject envelope=gson.fromJson(Files.readString(file),JsonObject.class);
            if(envelope==null || !envelope.keySet().equals(Set.of("schemaVersion","checksum","payload")) || envelope.get("schemaVersion").getAsInt()!=1)
                throw new IOException("Invalid native scope migration envelope");
            byte[] payload=Base64.getDecoder().decode(envelope.get("payload").getAsString());
            if(!sha(payload).equals(envelope.get("checksum").getAsString()))throw new IOException("Native scope migration checksum differs");
            Authorization proof=gson.fromJson(new String(payload,java.nio.charset.StandardCharsets.UTF_8),Authorization.class);
            if(proof==null)throw new IOException("Native scope migration authorization is missing");return proof;
        } catch(RuntimeException error){throw new IOException("Invalid native scope migration authorization",error);}
    }
    private static void requireHash(Path file,String expected)throws IOException {
        if(Files.notExists(file,LinkOption.NOFOLLOW_LINKS)) {if("ABSENT".equals(expected))return;throw new IOException("Native scope migration evidence is missing: "+file);}
        check(file);if(expected==null || !expected.matches("[0-9a-f]{64}") || !sha(Files.readAllBytes(file)).equals(expected))
            throw new IOException("Native scope migration evidence changed: "+file);
    }
    private static void check(Path file)throws IOException {
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))throw new IOException("Native scope migration evidence is not a regular file: "+file);
        Path current=file.toAbsolutePath().normalize().getRoot();
        for(Path part:file.toAbsolutePath().normalize()) {current=current.resolve(part);if(Files.isSymbolicLink(current)||!current.equals(current.toRealPath()))throw new IOException("Linked native scope migration path");}
    }
    private static String sha(byte[] bytes)throws IOException {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));}
        catch(java.security.NoSuchAlgorithmException error){throw new IOException(error);}
    }
}
