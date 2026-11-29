package com.earthpol.siege.coordinator;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.google.gson.Strictness;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Configuration contains secret references, never bearer-token values. */
public record CoordinatorConfig(String bindHost, int port, Path dataDirectory, long maxArtifactBytes,
                                TokenReference townyToken, List<Worker> workers, TokenReference proxyToken,
                                String mainServerName) {
    public CoordinatorConfig(String bindHost, int port, Path dataDirectory, long maxArtifactBytes,
                             TokenReference townyToken, List<Worker> workers) {
        this(bindHost, port, dataDirectory, maxArtifactBytes, townyToken, workers, null, "towny");
    }
    public CoordinatorConfig {
        if (bindHost == null || bindHost.isBlank() || port < 0 || port > 65535 || dataDirectory == null
                || maxArtifactBytes <= 0 || townyToken == null || workers == null || workers.isEmpty()) {
            throw new IllegalArgumentException("Invalid coordinator configuration");
        }
        workers = List.copyOf(workers);
        mainServerName = mainServerName == null ? "towny" : mainServerName;
        if (!mainServerName.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid main server route");
        Set<String> ids = new HashSet<>();
        Set<String> regions = new HashSet<>();
        Set<String> serverNames = new HashSet<>();
        serverNames.add(mainServerName);
        for (Worker worker : workers) {
            if (!ids.add(worker.id()) || !regions.add(worker.region()) || !serverNames.add(worker.serverName())) {
                throw new IllegalArgumentException("Worker IDs, assigned regions and route names must be unique");
            }
        }
        dataDirectory = dataDirectory.toAbsolutePath().normalize();
    }

    public static CoordinatorConfig load(Path path) throws IOException {
        Gson gson = new GsonBuilder().setStrictness(Strictness.STRICT).create();
        try {
            ConfigurationFile file = gson.fromJson(Files.readString(path), ConfigurationFile.class);
            if (file == null || file.schemaVersion() != 1 || file.dataDirectory() == null) {
                throw new IOException("Unsupported or incomplete coordinator configuration");
            }
            Path base = path.toAbsolutePath().normalize().getParent();
            return new CoordinatorConfig(file.bindHost(), file.port(), base.resolve(file.dataDirectory()),
                    file.maxArtifactBytes(), resolve(file.townyToken(), base),
                    file.workers().stream().map(worker -> new Worker(worker.id(), worker.region(),
                            resolve(worker.token(), base), worker.serverName())).toList(),
                    file.proxyToken() == null ? null : resolve(file.proxyToken(), base), file.mainServerName());
        } catch (JsonParseException | IllegalArgumentException | NullPointerException exception) {
            throw new IOException("Invalid coordinator configuration; verify schema and secret references", exception);
        }
    }

    private static TokenReference resolve(TokenReference reference, Path base) {
        if (reference == null) {
            throw new IllegalArgumentException("Missing token reference");
        }
        return new TokenReference(reference.env(), reference.file() == null ? null
                : base.resolve(reference.file()).normalize().toString());
    }

    public record TokenReference(String env, String file) {
        public TokenReference {
            env = env == null || env.isBlank() ? null : env;
            file = file == null || file.isBlank() ? null : file;
            if ((env == null) == (file == null)) {
                throw new IllegalArgumentException("Set exactly one token environment variable or file reference");
            }
        }

        public String read() throws IOException {
            String token = env != null ? System.getenv(env) : Files.readString(Path.of(file)).strip();
            if (token == null || token.length() < 32 || token.chars().anyMatch(Character::isWhitespace)) {
                throw new IOException("Bearer token reference must resolve to at least 32 non-whitespace characters");
            }
            return token;
        }
    }

    public record Worker(String id, String region, TokenReference token, String serverName) {
        public Worker(String id, String region, TokenReference token) { this(id, region, token, id); }
        public Worker {
            serverName = serverName == null ? id : serverName;
            if (id == null || !id.matches("[a-zA-Z0-9_-]{1,64}")
                    || region == null || !region.matches("[a-zA-Z0-9_-]{1,64}") || token == null
                    || !serverName.matches("[a-zA-Z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid configured worker or region");
            }
        }
    }

    private record ConfigurationFile(int schemaVersion, String bindHost, int port, String dataDirectory,
                                     long maxArtifactBytes, TokenReference townyToken, List<Worker> workers,
                                     TokenReference proxyToken, String mainServerName) { }
}
