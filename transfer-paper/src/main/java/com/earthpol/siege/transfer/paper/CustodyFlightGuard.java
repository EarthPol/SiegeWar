package com.earthpol.siege.transfer.paper;

import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.entity.Player;
import java.lang.reflect.*;
import java.util.Optional;

/** A custody hold may suspend an airborne player; this never grants flight or changes saved abilities. */
final class CustodyFlightGuard {
    private CustodyFlightGuard() { }
    // Canvas exposes this public API; retain binary compatibility with the older Paper compile target.
    private static final ClassValue<Optional<Method>> RESET=new ClassValue<>() {
        @Override protected Optional<Method> computeValue(Class<?> type) {
            try{return Optional.of(type.getMethod("resetFlyingTicks"));}
            catch(NoSuchMethodException error){return Optional.empty();}
        }
    };

    static void move(PlayerMoveEvent event,boolean frozen,boolean internalMove) {
        if(!frozen)return;
        // Run even for a move another plugin cancelled: native floating ticks still advance independently.
        if(!(event instanceof PlayerTeleportEvent&&internalMove)&&event.hasChangedPosition())event.setCancelled(true);
        reset(event.getPlayer());
    }

    static boolean kick(PlayerKickEvent event,boolean frozen) {
        if(!frozen||event.getCause()!=PlayerKickEvent.Cause.FLYING_PLAYER)return false;
        // A client may send no move packets while its world is loading; reset and suppress only that held-player kick.
        event.setCancelled(true);reset(event.getPlayer());return true;
    }
    private static void reset(Player player) {
        Optional<Method> reset=RESET.get(player.getClass());if(reset.isEmpty())return;
        try{reset.get().invoke(player);}
        catch(ReflectiveOperationException error){throw new IllegalStateException("Frozen player's native flight counter could not be reset",error);}
    }
}
