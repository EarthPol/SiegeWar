package com.earthpol.siege.transfer.paper;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Serial durable journal writes. Accepted writes are never cancelled to hurry shutdown. */
final class OrderedJournalIo implements AutoCloseable {
    @FunctionalInterface interface CheckedSupplier<T> { T get() throws Exception; }
    private final AtomicInteger pending=new AtomicInteger();
    private volatile Thread worker;
    private final ExecutorService executor=Executors.newSingleThreadExecutor(task->{
        Thread thread=new Thread(task,"siege-custody-journal");thread.setDaemon(true);worker=thread;return thread;
    });
    private boolean accepting=true;

    synchronized <T> CompletionStage<T> submit(CheckedSupplier<T> operation) {
        java.util.Objects.requireNonNull(operation);
        if(!accepting)return CompletableFuture.failedFuture(new IOException("Custody journal is shutting down"));
        CompletableFuture<T> result=new CompletableFuture<>();pending.incrementAndGet();
        try {
            executor.execute(()-> {
                T value;
                try {value=operation.get();}
                catch(Throwable error){pending.decrementAndGet();result.completeExceptionally(error);return;}
                pending.decrementAndGet();result.complete(value);
            });
        }catch(RejectedExecutionException error){pending.decrementAndGet();result.completeExceptionally(error);}
        return result;
    }
    int pending() {return pending.get();}
    boolean idle() {return pending()==0;}

    /** Stop acceptance and drain. On failure the caller must keep storage open and the boot guard dirty. */
    void close(Duration timeout)throws IOException {
        java.util.Objects.requireNonNull(timeout);
        long nanos;
        try {nanos=timeout.toNanos();}catch(ArithmeticException error){throw new IllegalArgumentException("Shutdown timeout is too large",error);}
        if(nanos<=0)throw new IllegalArgumentException("Shutdown timeout must be positive");
        synchronized(this){accepting=false;executor.shutdown();}
        if(Thread.currentThread()==worker)throw new IOException("Journal shutdown cannot wait on its own writer");
        try {
            if(!executor.awaitTermination(nanos,TimeUnit.NANOSECONDS))throw new IOException("Custody journal writes did not drain before shutdown timeout");
        }catch(InterruptedException error){Thread.currentThread().interrupt();throw new IOException("Custody journal shutdown was interrupted; accepted writes remain pending",error);}
    }
    @Override public void close()throws IOException {close(Duration.ofSeconds(10));}
}
