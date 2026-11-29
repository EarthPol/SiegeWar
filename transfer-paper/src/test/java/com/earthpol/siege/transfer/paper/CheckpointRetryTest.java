package com.earthpol.siege.transfer.paper;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CheckpointRetryTest {
    @Test void contentionRetriesOnlyTheBoundaryAndNeverAdvancesBeforePositiveReceipt() {
        var tasks = new ArrayDeque<Runnable>();
        var attempts = new AtomicInteger();
        var mutations = new AtomicInteger();
        var completed = CheckpointRetry.run(() -> attempts.incrementAndGet() <= 2
                        ? CompletableFuture.failedFuture(new DurabilityAdapter.CheckpointBusy("actors changed"))
                        : CompletableFuture.completedFuture("positive-receipt"),
                () -> true, (task, delay) -> tasks.add(task), () -> fail("Not a prolonged hold"));
        var advanced = completed.thenRun(mutations::incrementAndGet);
        assertEquals(0, mutations.get());
        tasks.remove().run();
        assertEquals(0, mutations.get());
        tasks.remove().run();
        assertEquals("positive-receipt", completed.join());
        advanced.join();
        assertEquals(1, mutations.get());
        assertEquals(3, attempts.get());
    }

    @Test void nativeFailureIsNotClassifiedAsRetryableOrHiddenByEarlierContention() {
        var tasks = new ArrayDeque<Runnable>();
        var attempts = new AtomicInteger();
        IOException failure = new IOException("native FAULT");
        var result = CheckpointRetry.run(() -> CompletableFuture.failedFuture(attempts.incrementAndGet() == 1
                        ? new DurabilityAdapter.CheckpointBusy("actors changed") : failure),
                () -> true, (task, delay) -> tasks.add(task), () -> fail("Unexpected hold"));
        tasks.remove().run();
        var error = assertThrows(java.util.concurrent.CompletionException.class, result::join);
        assertSame(failure, error.getCause());
        assertFalse(CheckpointRetry.busy(error));
        assertEquals(0, tasks.size());
    }

    @Test void immediateRetriesAreBoundedThenDeferredAndDisconnectRetainsIntent() {
        var tasks = new ArrayDeque<Runnable>();
        var delays = new ArrayList<Long>();
        var active = new AtomicBoolean(true);
        var held = new AtomicInteger();
        var attempts = new AtomicInteger();
        var result = CheckpointRetry.run(() -> {
                    attempts.incrementAndGet();
                    return CompletableFuture.failedFuture(new DurabilityAdapter.CheckpointBusy("actors changed"));
                }, active::get, (task, delay) -> { tasks.add(task); delays.add(delay); }, held::incrementAndGet);
        for (int index = 0; index < 5; index++) tasks.remove().run();
        assertEquals(java.util.List.of(100L, 175L, 250L, 1_000L, 1_000L, 1_000L), delays);
        assertEquals(1, held.get());
        assertFalse(result.isDone());
        active.set(false);
        tasks.remove().run();
        assertTrue(CheckpointRetry.busy(assertThrows(java.util.concurrent.CompletionException.class, result::join)));
        assertEquals(6, attempts.get());
    }

    @Test void stoppedContinuationCannotRetryOrApplyAnotherMutation() {
        var tasks = new ArrayDeque<Runnable>();
        var attempts = new AtomicInteger();
        var result = CheckpointRetry.run(() -> {
                    attempts.incrementAndGet();
                    return CompletableFuture.failedFuture(new DurabilityAdapter.CheckpointBusy("actors changed"));
                }, () -> true, (task, delay) -> tasks.add(task), () -> { });
        result.completeExceptionally(new DurabilityAdapter.CheckpointBusy("Backend stopped; intent retained"));
        tasks.remove().run();
        assertEquals(1, attempts.get());
        assertTrue(CheckpointRetry.busy(assertThrows(java.util.concurrent.CompletionException.class, result::join)));
    }
}
