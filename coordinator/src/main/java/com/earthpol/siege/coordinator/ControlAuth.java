package com.earthpol.siege.coordinator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class ControlAuth {
    enum Role { TOWNY, WORKER, PROXY }
    record Principal(Role role, String workerId, String region) { }
    private record Credential(byte[] token, Principal principal) { }
    private final List<Credential> credentials = new ArrayList<>();

    ControlAuth(CoordinatorConfig config) throws IOException {
        add(config.townyToken().read(), new Principal(Role.TOWNY, null, null));
        if (config.proxyToken() != null) add(config.proxyToken().read(), new Principal(Role.PROXY, null, null));
        for (CoordinatorConfig.Worker worker : config.workers()) {
            add(worker.token().read(), new Principal(Role.WORKER, worker.id(), worker.region()));
        }
    }

    private void add(String token, Principal principal) throws IOException {
        byte[] bytes = token.getBytes(StandardCharsets.UTF_8);
        for (Credential credential : credentials) {
            if (MessageDigest.isEqual(bytes, credential.token())) {
                throw new IOException("Each coordinator role requires a distinct bearer token reference");
            }
        }
        credentials.add(new Credential(bytes, principal));
    }

    Optional<Principal> authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 8192) {
            return Optional.empty();
        }
        byte[] token = authorization.substring(7).getBytes(StandardCharsets.UTF_8);
        Principal found = null;
        for (Credential credential : credentials) {
            if (MessageDigest.isEqual(token, credential.token())) {
                found = credential.principal();
            }
        }
        return Optional.ofNullable(found);
    }
}
