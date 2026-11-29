package com.earthpol.siege.transfer.paper;

import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.player.*;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CustodyFlightGuardTest {
    public interface Resettable {void resetFlyingTicks();}
    private static final World WORLD=(World)Proxy.newProxyInstance(World.class.getClassLoader(),new Class<?>[]{World.class},
            (proxy,method,args)->switch(method.getName()){case "equals"->proxy==args[0];case "hashCode"->System.identityHashCode(proxy);case "toString"->"world";default->throw new AssertionError(method.getName());});
    @Test void frozenMovesResetOnlyNativeCountersEvenWhenAnotherPluginAlreadyCancelled()throws Exception {
        AtomicInteger resets=new AtomicInteger();Player player=player(resets);
        var move=new PlayerMoveEvent(player,new Location(WORLD,0,70,0),new Location(WORLD,0,69,0));move.setCancelled(true);
        CustodyFlightGuard.move(move,true,false);assertTrue(move.isCancelled());assertEquals(1,resets.get());
        var lookOnly=new PlayerMoveEvent(player,new Location(WORLD,0,70,0),new Location(WORLD,0,70,0,90,0));
        CustodyFlightGuard.move(lookOnly,true,false);assertFalse(lookOnly.isCancelled());assertEquals(2,resets.get());
        assertFalse(CustodyListener.class.getMethod("move",PlayerMoveEvent.class).getAnnotation(EventHandler.class).ignoreCancelled());
    }
    @Test void normalPlayersAndOtherKickCausesKeepTheirExistingEnforcement() {
        AtomicInteger resets=new AtomicInteger();Player player=player(resets);
        var move=new PlayerMoveEvent(player,new Location(WORLD,0,70,0),new Location(WORLD,1,70,0));
        CustodyFlightGuard.move(move,false,false);assertFalse(move.isCancelled());assertEquals(0,resets.get());
        for(var cause:PlayerKickEvent.Cause.values()) {
            var event=kick(player,cause);boolean protectedKick=CustodyFlightGuard.kick(event,true);
            assertEquals(cause==PlayerKickEvent.Cause.FLYING_PLAYER,protectedKick);
            assertEquals(protectedKick,event.isCancelled());
        }
        assertEquals(1,resets.get());
        var active=kick(player,PlayerKickEvent.Cause.FLYING_PLAYER);assertFalse(CustodyFlightGuard.kick(active,false));
        assertFalse(active.isCancelled());assertEquals(1,resets.get());
    }
    @Test void onlyTheAuthorizedInternalTeleportCanMoveTheFrozenPlayer() {
        AtomicInteger resets=new AtomicInteger();Player player=player(resets);
        var teleport=new PlayerTeleportEvent(player,new Location(WORLD,0,70,0),new Location(WORLD,1,70,0));
        CustodyFlightGuard.move(teleport,true,true);assertFalse(teleport.isCancelled());assertEquals(1,resets.get());
        var external=new PlayerTeleportEvent(player,new Location(WORLD,0,70,0),new Location(WORLD,1,70,0));
        CustodyFlightGuard.move(external,true,false);assertTrue(external.isCancelled());assertEquals(2,resets.get());
    }
    private static PlayerKickEvent kick(Player player,PlayerKickEvent.Cause cause){return new PlayerKickEvent(player,Component.text("kick"),Component.empty(),cause);}
    private static Player player(AtomicInteger resets) {
        return (Player)Proxy.newProxyInstance(Player.class.getClassLoader(),new Class<?>[]{Player.class,Resettable.class},(proxy,method,args)->{
            if(method.getName().equals("resetFlyingTicks")){resets.incrementAndGet();return null;}
            if(method.getName().equals("toString"))return "held-player";
            // Any ability, inventory, gravity or mode mutation fails this test instead of changing the payload.
            throw new AssertionError("Unexpected player access: "+method.getName());
        });
    }
}
