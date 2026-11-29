package com.earthpol.siege.bridge.api;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

import java.util.Objects;
import java.util.UUID;

/** One journaled normal respawn resolution; providers can key effects by resolutionId. */
public final class SiegeRespawnResolveEvent extends PlayerEvent {
    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID resolutionId;
    private Location location;
    public SiegeRespawnResolveEvent(Player player, UUID resolutionId, Location location) {
        super(player); this.resolutionId = Objects.requireNonNull(resolutionId); this.location = location.clone();
    }
    public UUID getResolutionId() { return resolutionId; }
    public Location getRespawnLocation() { return location.clone(); }
    public void setRespawnLocation(Location location) { this.location = Objects.requireNonNull(location).clone(); }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
