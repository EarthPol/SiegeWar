package com.earthpol.siege.runtime.api;

import com.earthpol.siege.towny.TownyContext;
import java.util.Optional;
import java.util.UUID;

/** Read-only, siege-scoped Towny data. Queries never grant participation or mutate the main server. */
public interface TownyInstanceApi {
    Optional<TownyContext.Projection> townyContext(UUID siegeId);
    Optional<TownyContext.Claim> townyClaim(UUID siegeId, int x, int z);
    boolean townyAllows(UUID siegeId, UUID playerId, TownyContext.Action action, int x, int z);
}
