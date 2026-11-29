package com.earthpol.siege.runtime.paper;

import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkerInitialSpawnTest {
    private static World world(String name) {
        UUID id=UUID.randomUUID();
        return (World)Proxy.newProxyInstance(World.class.getClassLoader(),new Class<?>[]{World.class},(proxy,method,args)->switch(method.getName()) {
            case "getName"->name;case "getUID"->id;case "equals"->proxy==args[0];case "hashCode"->System.identityHashCode(proxy);
            case "toString"->name;default->throw new UnsupportedOperationException(method.getName());
        });
    }

    @Test void unmanagedFallbackCoordinatesUseThePreparedLobbyBeforeChunkLoading() {
        World fallback=world("world");Location distant=new Location(fallback,1558.75,67,-18800.5);
        Location lobby=new Location(fallback,-21.5,69,58.5,90,0);
        Location selected=WorkerInitialSpawn.resolve(distant,false,lobby);
        assertEquals(lobby,selected);assertNotSame(lobby,selected);
        selected.setX(9000);
        assertEquals(-21.5,lobby.getX());assertEquals(1558.75,distant.getX());
    }

    @Test void existingManagedWorldPositionsArePreserved() {
        Location saved=new Location(world("siege_"+UUID.randomUUID()),1558.75,67,-18800.5);
        Location lobby=new Location(world("world"),0.5,70,0.5);
        assertNull(WorkerInitialSpawn.resolve(saved,true,lobby));
    }

    @Test void unavailableLobbyDoesNotInventAnInitialSpawn() {
        assertNull(WorkerInitialSpawn.resolve(new Location(world("world"),1,70,1),false,null));
        assertNull(WorkerInitialSpawn.resolve(null,false,new Location(world("world"),1,70,1)));
    }
}
