package com.earthpol.siege.transfer.paper;

import com.earthpol.siege.custody.Custody;
import org.bukkit.entity.Player;
import java.io.IOException;
import java.util.UUID;
import java.util.Optional;

/** Required storage integration. Paper save(true) alone can log and swallow write failures. */
public interface DurabilityAdapter {
    /** Healthy storage whose affected actors changed before a receipt could be sealed. No boundary was acknowledged. */
    class CheckpointBusy extends IOException {
        public CheckpointBusy(String message) { super(message); }
    }
    enum Boundary { SOURCE_BEFORE, SOURCE_DRAINED, DESTINATION_STAGED, DESTINATION_ACTIVATED,
        DEATH_BEFORE, DEATH_AFTER, CLEAN_SHUTDOWN, INSTANCE_RETIRED, RECOVERY_OBSERVED }
    /** The operation itself changes only player data; providers still retain tracked world mutations and pending native writes. */
    record Checkpoint(Boundary boundary, Player player, UUID transferId, Custody.Payload before, Custody.Payload after,
                      boolean playerOnlyAllowed) {
        public Checkpoint(Boundary boundary,Player player,UUID transferId,Custody.Payload before,Custody.Payload after) {
            this(boundary,player,transferId,before,after,false);
        }
    }
    record Recovery(String receipt, Boundary boundary, UUID playerId, UUID transferId,
                    String beforeFingerprint, String afterFingerprint) {}
    /** A detached native player loaded from its final saved image. Never register it as an online player. */
    interface OfflinePlayer extends AutoCloseable {
        Player player();
        /** Recompute equipment state after custody removes carried items; no events, ticks, or disk writes. */
        void refresh() throws IOException;
        @Override void close() throws IOException;
    }
    /** Main-thread lease only. Missing/corrupt/changed data and unsupported native versions must fail closed. */
    default OfflinePlayer openOffline(UUID playerId) throws IOException {
        throw new IOException("Storage provider does not support acknowledged offline inventory custody");
    }
    /** Only positively verified global storage evidence captured before this boot writes any state. */
    default Optional<Recovery> recoveryCheckpoint() throws IOException { return Optional.empty(); }
    /** True only when the exact player file was present in the checkpoint verified before this boot wrote storage. */
    default boolean recoveryCovers(UUID playerId) throws IOException { return false; }
    /** Poll observed asynchronous storage failures without saving or acknowledging current state. */
    default void checkHealth() throws IOException { }
    /** After custody is empty and the world unloaded, acknowledge excluding its disposable storage. */
    default String retireWorld(UUID siegeId, java.nio.file.Path directory) throws IOException {
        throw new IOException("Storage provider does not support acknowledged instance retirement");
    }
    default java.util.concurrent.CompletionStage<String> retireWorldAsync(UUID siegeId,java.nio.file.Path directory) {
        if(BackendScheduler.regionized())return java.util.concurrent.CompletableFuture.failedFuture(new IOException("Storage provider has no region-threaded retirement implementation"));
        try{return java.util.concurrent.CompletableFuture.completedFuture(retireWorld(siegeId,directory));}
        catch(IOException|RuntimeException error){return java.util.concurrent.CompletableFuture.failedFuture(error);}
    }
    /** Return true only when the pinned final native flush will call the consumer with a positive global receipt. */
    default boolean deferCleanShutdown(java.util.function.Consumer<String> acknowledged)throws IOException {return false;}
    /** Called on an actor's owning entity region after an allowed item/storage mutation. */
    default void noteAffected(Player player) throws IOException { }
    /** Stable implementation/configuration identity, included in cross-backend capability checks. */
    String compatibilityId();
    /**
     * Runs synchronously on the Paper thread. Positively verify all affected player and world/container/entity
     * writes across the entire backend, including players who received items. Return a durable, queryable
     * receipt bound to this boundary and transfer. Throw on missing or uncertain evidence. A bare save call
     * or a configuration acknowledgement does not implement this contract.
     */
    String checkpoint(Checkpoint checkpoint) throws IOException;
    /** Region-threaded providers must finish native owner-region saves without blocking a ticking region. */
    default java.util.concurrent.CompletionStage<String> checkpointAsync(Checkpoint checkpoint) {
        if(BackendScheduler.regionized())return java.util.concurrent.CompletableFuture.failedFuture(new IOException("Storage provider has no acknowledged region-threaded checkpoint implementation"));
        try{return java.util.concurrent.CompletableFuture.completedFuture(checkpoint(checkpoint));}
        catch(IOException|RuntimeException error){return java.util.concurrent.CompletableFuture.failedFuture(error);}
    }
}
