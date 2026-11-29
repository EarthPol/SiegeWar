package com.earthpol.siege.bridge.persistence;

import com.earthpol.siege.runtime.persistence.AtomicJsonStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Permission evidence is written only by Towny before departure; workers cannot issue or renew it. */
public final class RoleEvidenceJournal implements AutoCloseable {
    public record Evidence(UUID playerId, String playerName, UUID townId, UUID nationId, Set<String> townRanks, Set<String> nationRanks,
                           boolean administrator, boolean declare, boolean declareNation, boolean participate,
                           boolean spectate, String gameMode, boolean townGuard, boolean nationSoldier,
                           long capturedAtMillis, long expiresAtMillis) {
        public Evidence {
            java.util.Objects.requireNonNull(playerId); java.util.Objects.requireNonNull(gameMode);
            if (playerName == null || playerName.isBlank()) throw new IllegalArgumentException("Role evidence requires the captured player name");
            townRanks = Set.copyOf(townRanks); nationRanks = Set.copyOf(nationRanks);
            if (capturedAtMillis < 0 || expiresAtMillis <= capturedAtMillis)
                throw new IllegalArgumentException("Invalid role evidence validity");
        }
        public boolean matches(UUID player, UUID town, UUID nation, Set<String> townRoles, Set<String> nationRoles, long now) {
            return playerId.equals(player) && java.util.Objects.equals(townId, town)
                    && java.util.Objects.equals(nationId, nation) && townRanks.equals(townRoles)
                    && nationRanks.equals(nationRoles) && capturedAtMillis <= now && now < expiresAtMillis;
        }
    }

    private final AtomicJsonStore<Evidence> store;
    private final Map<UUID, Evidence> evidence;
    public RoleEvidenceJournal(Path directory) throws IOException {
        store = new AtomicJsonStore<>(directory, Evidence.class);
        try { evidence = new java.util.concurrent.ConcurrentHashMap<>(store.loadAll()); }
        catch (IOException | RuntimeException error) { store.close(); throw error; }
    }
    /** Called on the bridge I/O executor; only published, durable evidence is visible to game threads. */
    public void save(Evidence value) throws IOException { store.save(value.playerId(), value); evidence.put(value.playerId(), value); }
    public Evidence get(UUID playerId) { return evidence.get(playerId); }
    @Override public void close() throws IOException { store.close(); }
}
