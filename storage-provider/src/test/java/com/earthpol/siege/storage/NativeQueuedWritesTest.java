package com.earthpol.siege.storage;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

class NativeQueuedWritesTest {
    static final class NativeTask {
        private volatile Object inProgressWrite;
        private final Set<Object> allPendingWrites=new HashSet<>();
        private boolean failedWrite;
    }
    @Test void pureReadsAndAbsentTasksDoNotBlockTheWriteBarrier()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);
        assertFalse(classifier.hasWrites(null));assertFalse(classifier.hasWrites(new NativeTask()));
    }
    @Test void currentWritesAndEarlierPendingWritesRemainMandatory()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);var task=new NativeTask();
        task.inProgressWrite=new Object();assertTrue(classifier.hasWrites(task));
        task.inProgressWrite=null;task.allPendingWrites.add(new Object());assertTrue(classifier.hasWrites(task));
        task.allPendingWrites.clear();assertFalse(classifier.hasWrites(task));
    }
    @Test void failedWritesAndUnknownNativeShapesCannotBeTreatedAsReads()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);var task=new NativeTask();task.failedWrite=true;
        assertThrows(IOException.class,()->classifier.hasWrites(task));
        assertThrows(IOException.class,()->classifier.hasWrites(new Object()));
        assertThrows(NoSuchFieldException.class,()->new CanvasWorldBarrier.QueuedWrites(Object.class));
    }
    @Test void promotionSelectsOnlyRequiredCurrentAndPendingWrites()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);
        var read=new NativeTask();var current=new NativeTask();current.inProgressWrite=new Object();
        var pending=new NativeTask();pending.allPendingWrites.add(new Object());
        var outside=new NativeTask();outside.inProgressWrite=new Object();
        Map<Long,NativeTask> tasks=Map.of(1L,read,2L,current,3L,pending,4L,outside);
        List<Long> promoted=new ArrayList<>();
        CanvasWorldBarrier.prioritizeQueuedWrites(List.of(0L,1L,2L,3L),classifier,tasks::get,promoted::add);
        assertEquals(List.of(2L,3L),promoted);
    }
    @Test void failedWriteStopsPromotionInsteadOfAcknowledgingOrHidingIt()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);var failed=new NativeTask();failed.failedWrite=true;
        List<Long> promoted=new ArrayList<>();
        assertThrows(IOException.class,()->CanvasWorldBarrier.prioritizeQueuedWrites(List.of(1L),classifier,key->failed,promoted::add));
        assertTrue(promoted.isEmpty());
    }
    @Test void drainPromotesNewAndReplacementWritesOnceEach()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);var drain=new CanvasWorldBarrier.DrainPriority();
        var first=new NativeTask();first.inProgressWrite=new Object();
        var replacement=new NativeTask();replacement.allPendingWrites.add(new Object());
        List<Long> promoted=new ArrayList<>();
        assertTrue(drain.pending(7L,first,classifier,promoted::add));
        assertTrue(drain.pending(7L,first,classifier,promoted::add));
        assertTrue(drain.pending(7L,replacement,classifier,promoted::add));
        assertTrue(drain.pending(7L,replacement,classifier,promoted::add));
        assertEquals(List.of(7L,7L),promoted);
    }
    @Test void drainExcludesPureReadsButPromotesWhenTheSameReadAcquiresAWrite()throws Exception {
        var classifier=new CanvasWorldBarrier.QueuedWrites(NativeTask.class);var drain=new CanvasWorldBarrier.DrainPriority();var task=new NativeTask();
        List<Long> promoted=new ArrayList<>();
        assertFalse(drain.pending(7L,null,classifier,promoted::add));
        assertFalse(drain.pending(7L,task,classifier,promoted::add));assertTrue(promoted.isEmpty());
        task.allPendingWrites.add(new Object());assertTrue(drain.pending(7L,task,classifier,promoted::add));
        assertEquals(List.of(7L),promoted);
    }
}
