package com.earthpol.siege.transfer.paper;

import org.bukkit.Location;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SafeArrivalTest {
    @Test void exactOriginWinsWithoutReadingGroundHeightOrStartingNeighbors() {
        Location origin=new Location(null,32.75,68,-17.25,90,10);
        Location found=SafeArrival.preferred(origin,at->at.equals(origin),(x,z)->{throw new AssertionError("Unneeded height read");});
        assertEquals(origin,found);assertNotSame(origin,found);
        var result=SafeArrival.firstOrFallback(CompletableFuture.completedFuture(found),()->{throw new AssertionError("Neighbors must not be loaded");});
        assertEquals(found,result.toCompletableFuture().join());
    }

    @Test void SameColumnGroundKeepsItsExistingPriorityAndNeverReturnsUnsafeOrigin() {
        Location origin=new Location(null,32.75,68,-17.25,90,10);
        Location found=SafeArrival.preferred(origin,at->at.getY()==67,(x,z)->{
            assertEquals(32,x);assertEquals(-18,z);return 66;
        });
        assertNotNull(found);assertEquals(32.5,found.getX());assertEquals(-17.5,found.getZ());
        assertEquals(67,found.getY());assertEquals(90,found.getYaw());assertEquals(10,found.getPitch());
        assertNull(SafeArrival.preferred(origin,at->false,(x,z)->66));
    }

    @Test void NeighborsRemainUnrequestedUntilBothPreferredCandidatesAreUnsafe() {
        var preferred=new CompletableFuture<Location>();var neighbors=new CompletableFuture<Location>();
        var started=new AtomicBoolean();
        var result=SafeArrival.firstOrFallback(preferred,()->{started.set(true);return neighbors;}).toCompletableFuture();
        assertFalse(started.get());assertFalse(result.isDone());
        preferred.complete(null);assertTrue(started.get());assertFalse(result.isDone());
        Location safe=new Location(null,33.5,67,-17.5);neighbors.complete(safe);
        assertEquals(safe,result.join());
    }

    @Test void PreferredChunkFailureStaysFailedClosedWithoutSearchingElsewhere() {
        var failure=new IllegalStateException("Owner region unavailable");
        var preferred=CompletableFuture.<Location>failedFuture(failure);
        var result=SafeArrival.firstOrFallback(preferred,()->{throw new AssertionError("Failure must not be hidden by fallback");});
        assertSame(failure,assertThrows(java.util.concurrent.CompletionException.class,()->result.toCompletableFuture().join()).getCause());
    }
}
