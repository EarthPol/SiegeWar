package com.earthpol.siege.coordinator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ControlAuthTest {
    @TempDir Path directory;

    @Test
    void derivesDistinctRolesFromConfiguredSecretFiles() throws IOException {
        String towny = "towny-access-token-for-local-tests-0001";
        String worker = "worker-access-token-for-local-tests-0001";
        ControlAuth auth = new ControlAuth(config(towny, worker));
        assertEquals(ControlAuth.Role.TOWNY, auth.authenticate("Bearer " + towny).orElseThrow().role());
        var principal = auth.authenticate("Bearer " + worker).orElseThrow();
        assertEquals(ControlAuth.Role.WORKER, principal.role());
        assertEquals("eu-1", principal.workerId());
        assertTrue(auth.authenticate("Bearer unrecognized-token").isEmpty());
        assertTrue(auth.authenticate(null).isEmpty());
        assertThrows(IOException.class, () -> new ControlAuth(config(towny, towny)));
    }

    private CoordinatorConfig config(String towny, String worker) throws IOException {
        Path townyFile = Files.writeString(directory.resolve("towny.token"), towny);
        Path workerFile = Files.writeString(directory.resolve("worker.token"), worker);
        return new CoordinatorConfig("127.0.0.1", 0, directory.resolve("data"), 1024,
                new CoordinatorConfig.TokenReference(null, townyFile.toString()),
                List.of(new CoordinatorConfig.Worker("eu-1", "eu",
                        new CoordinatorConfig.TokenReference(null, workerFile.toString()))));
    }
}
