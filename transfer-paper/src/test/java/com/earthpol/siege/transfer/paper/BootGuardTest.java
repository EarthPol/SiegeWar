package com.earthpol.siege.transfer.paper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class BootGuardTest {
    @TempDir Path directory;
    @Test void dirtyRestartCannotBeAcknowledgedClean() throws Exception {
        try(var first=new BootGuard(directory)){assertFalse(first.quarantined());first.begin();}
        try(var second=new BootGuard(directory)) {
            assertTrue(second.quarantined());
            assertThrows(java.io.IOException.class,() -> second.cleanCheckpoint(true,"receipt"));
        }
    }
    @Test void successfulCheckpointAllowsNextBootButPendingWorkDoesNot() throws Exception {
        try(var guard=new BootGuard(directory)) {
            guard.begin();
            assertThrows(java.io.IOException.class,() -> guard.cleanCheckpoint(false,"receipt"));
            guard.cleanCheckpoint(true,"receipt");
        }
        try(var guard=new BootGuard(directory)){assertFalse(guard.quarantined());}
    }
    @Test void missingStorageAdapterDoesNotDirtyAnUnusedBackend() throws Exception {
        try(var ignored=new BootGuard(directory)) { }
        try(var guard=new BootGuard(directory)){assertFalse(guard.quarantined());}
    }
    @Test void dirtyBootOnlyResumesFromAProviderVerifiedCheckpoint() throws Exception {
        try(var guard=new BootGuard(directory)){guard.begin();}
        var proof=new DurabilityAdapter.Recovery("verified:global-manifest",DurabilityAdapter.Boundary.CLEAN_SHUTDOWN,
                null,null,null,null);
        var provider=new DurabilityAdapter() {
            public String compatibilityId(){return "test:verified";}
            public String checkpoint(Checkpoint checkpoint){throw new AssertionError("Recovery must not save or accept current storage");}
            public Optional<Recovery> recoveryCheckpoint(){return Optional.of(proof);}
        };
        try(var guard=new BootGuard(directory)) {
            assertEquals(proof,guard.recover(provider).orElseThrow());
            assertFalse(guard.quarantined());
        }
        // Recovery starts another dirty boot; a second crash never creates a clean shutdown receipt.
        try(var guard=new BootGuard(directory)){assertTrue(guard.quarantined());}
    }
    @Test void missingOrFailedStorageProofKeepsTheDirtyGuard() throws Exception {
        try(var guard=new BootGuard(directory)){guard.begin();}
        var provider=new DurabilityAdapter() {
            public String compatibilityId(){return "test:unverified";}
            public String checkpoint(Checkpoint checkpoint){throw new AssertionError();}
        };
        try(var guard=new BootGuard(directory)) {
            assertTrue(guard.recover(provider).isEmpty());
            assertTrue(guard.quarantined());
        }
    }
    @Test void deferredCheckpointSurvivesPluginJarClosure() throws Exception {
        Path jar=directory.resolve("isolated-plugin.jar");
        try(var output=new java.util.jar.JarOutputStream(java.nio.file.Files.newOutputStream(jar))) {
            copyClasses(output,BootGuard.class,"com/earthpol/siege/transfer/paper/BootGuard");
            copyClasses(output,DurabilityAdapter.class,"com/earthpol/siege/transfer/paper/DurabilityAdapter");
            copyClasses(output,com.earthpol.siege.runtime.persistence.AtomicJsonStore.class,"com/earthpol/siege/runtime/persistence/AtomicJsonStore");
            copyClasses(output,com.earthpol.siege.runtime.persistence.AtomicJsonStore.class,"com/earthpol/siege/runtime/persistence/SafePaths");
        }
        // Reproduce the old callback: its first deserialization loads Gson classes from the closed plugin JAR.
        try(var legacyLoader=new java.net.URLClassLoader(new java.net.URL[]{jar.toUri().toURL(),
                com.google.gson.Gson.class.getProtectionDomain().getCodeSource().getLocation()},ClassLoader.getPlatformClassLoader())) {
            Class<?> type=legacyLoader.loadClass(BootGuard.class.getName());
            Object guard=type.getConstructor(Path.class).newInstance(directory.resolve("legacy-isolated-state"));
            type.getMethod("begin").invoke(guard);
            var checkpoint=type.getMethod("cleanCheckpoint",boolean.class,String.class);var close=type.getMethod("close");
            legacyLoader.close();
            var failure=assertThrows(java.lang.reflect.InvocationTargetException.class,()->checkpoint.invoke(guard,true,"native:receipt"));
            assertInstanceOf(LinkageError.class,failure.getCause());
            close.invoke(guard);
        }
        Path state=directory.resolve("isolated-state");
        try(var loader=new java.net.URLClassLoader(new java.net.URL[]{jar.toUri().toURL(),
                com.google.gson.Gson.class.getProtectionDomain().getCodeSource().getLocation()},ClassLoader.getPlatformClassLoader())) {
            Class<?> type=loader.loadClass(BootGuard.class.getName());
            Object guard=type.getConstructor(Path.class).newInstance(state);
            type.getMethod("begin").invoke(guard);
            Object prepared=type.getMethod("prepareCleanCheckpoint",boolean.class).invoke(guard,true);
            var acknowledge=prepared.getClass().getMethod("acknowledge",String.class);
            var close=type.getMethod("close");
            loader.close(); // Matches Canvas invoking its final native flush after plugin JARs have closed.
            acknowledge.invoke(prepared,"native:final-receipt");
            close.invoke(guard);
        }
        try(var guard=new BootGuard(state)){assertFalse(guard.quarantined());}
    }
    private static void copyClasses(java.util.jar.JarOutputStream output,Class<?> anchor,String prefix)throws Exception {
        Path root=Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path parent=root.resolve(prefix).getParent();String name=Path.of(prefix).getFileName().toString();
        try(var files=java.nio.file.Files.newDirectoryStream(parent,name+"*.class")) {
            for(Path file:files) {
                output.putNextEntry(new java.util.jar.JarEntry(root.relativize(file).toString().replace('\\','/')));
                java.nio.file.Files.copy(file,output);output.closeEntry();
            }
        }
    }
    @Test void preparedCheckpointRefusesPendingQuarantinedMissingAndChangedEvidence() throws Exception {
        Path pending=directory.resolve("pending");
        try(var guard=new BootGuard(pending)) {
            guard.begin();assertThrows(java.io.IOException.class,()->guard.prepareCleanCheckpoint(false));
        }
        try(var guard=new BootGuard(pending)) {
            assertTrue(guard.quarantined());assertThrows(java.io.IOException.class,()->guard.prepareCleanCheckpoint(true));
        }
        Path missing=directory.resolve("missing");
        try(var guard=new BootGuard(missing)) {
            guard.begin();var prepared=guard.prepareCleanCheckpoint(true);
            try(var files=java.nio.file.Files.newDirectoryStream(missing,"*.json")){java.nio.file.Files.delete(files.iterator().next());}
            assertThrows(java.io.IOException.class,()->prepared.acknowledge("native:receipt"));
            assertThrows(java.io.IOException.class,()->guard.prepareCleanCheckpoint(true));
        }
        Path changed=directory.resolve("changed");
        try(var guard=new BootGuard(changed)) {
            guard.begin();var prepared=guard.prepareCleanCheckpoint(true);
            try(var files=java.nio.file.Files.newDirectoryStream(changed,"*.json")){java.nio.file.Files.writeString(files.iterator().next(),"changed");}
            assertThrows(java.io.IOException.class,()->prepared.acknowledge("native:receipt"));
        }
    }
}
