package com.earthpol.siege.velocity;

import com.earthpol.siege.control.Protocol;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

record RoutingConfig(int schemaVersion, boolean enabled, String coordinatorUrl, String tokenEnvironment,
                     String mainServerName, List<String> workerServerNames, long pollMillis) {
    RoutingConfig {
        if (schemaVersion != 1 || coordinatorUrl == null || tokenEnvironment == null
                || !tokenEnvironment.matches("[A-Za-z_][A-Za-z0-9_]*") || !validName(mainServerName)
                || workerServerNames == null || pollMillis < 250 || pollMillis > 30_000)
            throw new IllegalArgumentException("Invalid routing configuration");
        URI uri = URI.create(coordinatorUrl);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getScheme().equals("http") || uri.getScheme().equals("https")))
            throw new IllegalArgumentException("Coordinator URL must be HTTP(S) without credentials");
        workerServerNames = List.copyOf(workerServerNames);
        Set<String> unique = new HashSet<>();
        unique.add(mainServerName);
        for (String worker : workerServerNames) {
            if (!validName(worker) || !unique.add(worker))
                throw new IllegalArgumentException("Backend names must be valid and distinct");
        }
    }

    Set<String> allowedServers() {
        Set<String> servers = new HashSet<>(workerServerNames);
        servers.add(mainServerName);
        return Set.copyOf(servers);
    }

    static RoutingConfig load(Path directory) throws IOException {
        Files.createDirectories(directory);
        Path file = directory.resolve("config.json");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            try (InputStream source = RoutingConfig.class.getResourceAsStream("/config.example.json")) {
                if (source == null) throw new IOException("Missing bundled routing configuration");
                Files.copy(source, file);
            }
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 64 * 1024)
            throw new IOException("Routing configuration must be a bounded regular file");
        try {
            RoutingConfig result = Protocol.JSON.fromJson(Files.readString(file, StandardCharsets.UTF_8), RoutingConfig.class);
            if (result == null) throw new IOException("Missing routing configuration");
            return result;
        } catch (RuntimeException exception) {
            throw new IOException("Invalid routing configuration", exception);
        }
    }

    private static boolean validName(String name) { return name != null && name.matches("[A-Za-z0-9_.-]{1,64}"); }
}
