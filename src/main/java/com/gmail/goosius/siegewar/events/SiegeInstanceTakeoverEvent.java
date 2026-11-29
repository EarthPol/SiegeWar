package com.gmail.goosius.siegewar.events;

import com.gmail.goosius.siegewar.objects.SiegeCamp;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;

/**
 * Fired after a player's banner request passes the normal siege validation, before
 * a legacy camp, siege, charge or occupation change is created. A handler must
 * claim the request before beginning asynchronous work. A claimed request never
 * resumes the legacy engine, including when that asynchronous work fails.
 */
public final class SiegeInstanceTakeoverEvent extends Event {
    private static final HandlerList handlers = new HandlerList();
    private final SiegeCamp camp;
    private final Claim claim = new Claim();

    public SiegeInstanceTakeoverEvent(SiegeCamp camp) {
        this.camp = Objects.requireNonNull(camp, "camp");
    }

    public SiegeCamp getCamp() { return camp; }
    public Claim claim() { return claim; }
    public boolean isHandled() { return claim.isHandled(); }

    /** A one-way claim; an instance provider cannot return a failed request to legacy execution. */
    public static final class Claim {
        private Object owner;
        public synchronized void takeOver(Object owner) {
            Objects.requireNonNull(owner, "owner");
            if (this.owner != null && this.owner != owner)
                throw new IllegalStateException("Siege banner request already has an instance provider");
            this.owner = owner;
        }
        public synchronized boolean isHandled() { return owner != null; }
    }

    @Override public @NotNull HandlerList getHandlers() { return handlers; }
    public static HandlerList getHandlerList() { return handlers; }
}
