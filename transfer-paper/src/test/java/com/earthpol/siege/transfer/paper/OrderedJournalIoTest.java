package com.earthpol.siege.transfer.paper;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class OrderedJournalIoTest {
    @Test void neverRunsOnCallerAndPreservesSubmissionOrder()throws Exception {
        Thread caller=Thread.currentThread();var executed=new CopyOnWriteArrayList<Integer>();
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var writer=new AtomicReference<Thread>();
        try(var io=new OrderedJournalIo()) {
            var first=io.submit(()->{writer.set(Thread.currentThread());entered.countDown();release.await();executed.add(1);return 1;});
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            var second=io.submit(()->{executed.add(2);return 2;});var third=io.submit(()->{executed.add(3);return 3;});
            assertNotSame(caller,writer.get());assertEquals("siege-custody-journal",writer.get().getName());
            assertEquals(3,io.pending());assertFalse(io.idle());release.countDown();
            assertEquals(1,first.toCompletableFuture().get(2,TimeUnit.SECONDS));
            assertEquals(2,second.toCompletableFuture().get(2,TimeUnit.SECONDS));
            assertEquals(3,third.toCompletableFuture().get(2,TimeUnit.SECONDS));assertEquals(List.of(1,2,3),executed);
            assertTrue(io.idle());
        }finally{release.countDown();}
        writer.get().join(2_000);
        assertFalse(writer.get().isAlive());
    }
    @Test void failedWriteDoesNotRunMutationContinuationAndLaterWritesContinue()throws Exception {
        AtomicBoolean mutated=new AtomicBoolean();IOException original=new IOException("disk failed");
        try(var io=new OrderedJournalIo()) {
            var failed=io.<Void>submit(()->{throw original;}).thenRun(()->mutated.set(true));
            var error=assertThrows(ExecutionException.class,()->failed.toCompletableFuture().get(2,TimeUnit.SECONDS));
            assertSame(original,error.getCause());assertFalse(mutated.get());
            assertEquals("next-write",io.submit(()->"next-write").toCompletableFuture().get(2,TimeUnit.SECONDS));
        }
    }
    @Test void shutdownStopsAcceptanceButDrainsRunningAndQueuedWrites()throws Exception {
        var io=new OrderedJournalIo();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var written=new CopyOnWriteArrayList<Integer>();
        var first=io.submit(()->{entered.countDown();release.await();written.add(1);return 1;});
        assertTrue(entered.await(2,TimeUnit.SECONDS));var second=io.submit(()->{written.add(2);return 2;});
        assertThrows(IOException.class,()->io.close(Duration.ofMillis(10)));
        assertFalse(first.toCompletableFuture().isDone());assertFalse(second.toCompletableFuture().isDone());
        var rejected=io.submit(()->{written.add(99);return 99;});
        assertThrows(ExecutionException.class,()->rejected.toCompletableFuture().get(2,TimeUnit.SECONDS));
        release.countDown();io.close(Duration.ofSeconds(2));
        assertEquals(List.of(1,2),written);assertEquals(2,second.toCompletableFuture().get(2,TimeUnit.SECONDS));assertTrue(io.idle());
    }
    @Test void interruptedShutdownKeepsAcceptedWriteAndRestoresInterruptFlag()throws Exception {
        var io=new OrderedJournalIo();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var result=io.submit(()->{entered.countDown();release.await();return "saved";});assertTrue(entered.await(2,TimeUnit.SECONDS));
        try {
            Thread.currentThread().interrupt();assertThrows(IOException.class,()->io.close(Duration.ofSeconds(1)));
            assertTrue(Thread.currentThread().isInterrupted());assertFalse(result.toCompletableFuture().isDone());
        }finally{Thread.interrupted();release.countDown();io.close(Duration.ofSeconds(2));}
        assertEquals("saved",result.toCompletableFuture().get(2,TimeUnit.SECONDS));
    }
}
