package com.earthpol.siege.runtime.paper;

import org.bukkit.Chunk;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import static org.junit.jupiter.api.Assertions.*;

class ArrivalPrewarmTest {
    private World world(Map<String,CompletableFuture<Chunk>> loads) {
        return (World)Proxy.newProxyInstance(World.class.getClassLoader(),new Class<?>[]{World.class},(proxy,method,args)-> {
            if(!method.getName().equals("getChunkAtAsync"))throw new UnsupportedOperationException(method.getName());
            assertEquals(true,args[2]);
            var future=new CompletableFuture<Chunk>();
            assertNull(loads.put(args[0]+":"+args[1],future));return future;
        });
    }
    @Test void prewarmsOnlyFortyNineChunksAroundActualArrivalAndWaitsForAll() {
        var loads=new LinkedHashMap<String,CompletableFuture<Chunk>>();
        var ready=InstanceManager.prewarmArrival(world(loads),15,-1);
        assertEquals(49,loads.size());assertTrue(loads.containsKey("-2:-4"));assertTrue(loads.containsKey("4:2"));
        assertFalse(loads.containsKey("-3:-4"));assertFalse(loads.containsKey("4:3"));
        var futures=new ArrayList<>(loads.values());for(int i=0;i<futures.size()-1;i++)futures.get(i).complete(null);
        assertFalse(ready.isDone());futures.getLast().complete(null);assertTrue(ready.isDone());ready.join();
    }
    @Test void failedChunkCannotPublishReady() {
        var loads=new LinkedHashMap<String,CompletableFuture<Chunk>>();var ready=InstanceManager.prewarmArrival(world(loads),0,0);
        var futures=new ArrayList<>(loads.values());futures.getFirst().completeExceptionally(new IllegalStateException("unavailable"));
        for(int i=1;i<futures.size();i++)futures.get(i).complete(null);
        assertThrows(CompletionException.class,ready::join);
    }
}
