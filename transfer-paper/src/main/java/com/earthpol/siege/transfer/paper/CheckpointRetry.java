package com.earthpol.siege.transfer.paper;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Retry the exact positive-receipt boundary; never replay an inventory mutation or manufacture a receipt. */
final class CheckpointRetry {
    private CheckpointRetry() { }

    static CompletableFuture<String> run(Supplier<CompletionStage<String>> operation, BooleanSupplier available,
                                         BiConsumer<Runnable, Long> scheduler, Runnable held) {
        var result = new CompletableFuture<String>();
        attempt(operation, available, scheduler, held, result, 0);
        return result;
    }

    private static void attempt(Supplier<CompletionStage<String>> operation, BooleanSupplier available,
                                BiConsumer<Runnable, Long> scheduler, Runnable held,
                                CompletableFuture<String> result, int retries) {
        if (result.isDone()) return;
        if (!available.getAsBoolean()) {
            result.completeExceptionally(new DurabilityAdapter.CheckpointBusy("Checkpoint continuation stopped; durable intent retained"));
            return;
        }
        CompletionStage<String> pending;
        try { pending = operation.get(); }
        catch (Throwable failure) { pending = CompletableFuture.failedFuture(failure); }
        pending.whenComplete((receipt, error) -> {
            if (result.isDone()) return;
            if (error == null) { result.complete(receipt); return; }
            Throwable cause = cause(error);
            if (!(cause instanceof DurabilityAdapter.CheckpointBusy)) { result.completeExceptionally(cause); return; }
            if (retries == 3) held.run();
            // Three quick retries, then one deferred attempt each second. Other players and checkpoints continue.
            long delay = retries < 3 ? 100L + retries * 75L : 1_000L;
            try { scheduler.accept(() -> attempt(operation, available, scheduler, held, result, retries + 1), delay); }
            catch (Throwable stopped) { result.completeExceptionally(new DurabilityAdapter.CheckpointBusy("Checkpoint retry scheduler stopped; durable intent retained")); }
        });
    }

    static boolean busy(Throwable error) { return cause(error) instanceof DurabilityAdapter.CheckpointBusy; }
    private static Throwable cause(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause() != null)
            error = error.getCause();
        return error;
    }
}
