package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.transfer.paper.BackendScheduler;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.lang.reflect.InvocationTargetException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Canvas' save and unload operations complete asynchronously; a scheduled save is never a receipt. */
final class WorldOperations {
    private WorldOperations() { }

    static java.nio.file.Path levelDirectory() throws java.io.IOException {
        try {
            return ((java.nio.file.Path) Bukkit.getServer().getClass().getMethod("getLevelDirectory")
                    .invoke(Bukkit.getServer())).toAbsolutePath().normalize();
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new java.io.IOException("Cannot resolve the Canvas level storage directory", unwrap(error));
        }
    }

    static CompletableFuture<Void> save(org.bukkit.plugin.java.JavaPlugin plugin, World world) {
        if (!BackendScheduler.regionized()) {
            world.save();
            return CompletableFuture.completedFuture(null);
        }
        try {
            Object handle = world.getClass().getMethod("getHandle").invoke(world);
            handle.getClass().getMethod("saveLevelData", boolean.class).invoke(handle, true);
            return com.earthpol.siege.storage.CanvasWorldBarrier.saveRegions(plugin, world).toCompletableFuture();
        } catch (ReflectiveOperationException | RuntimeException error) {
            return CompletableFuture.failedFuture(unwrap(error));
        }
    }

    static CompletableFuture<Void> unload(World world) {
        if (!BackendScheduler.regionized()) return Bukkit.unloadWorld(world, true)
                ? CompletableFuture.completedFuture(null)
                : CompletableFuture.failedFuture(new IllegalStateException("Instance unload was rejected"));
        var result = new CompletableFuture<Void>();
        try {
            Consumer<Object> callback = status -> {
                if (status instanceof Enum<?> value && value.name().equals("SUCCESS")) {
                    try {
                        com.earthpol.siege.storage.CanvasWorldBarrier.recordUnloaded(world);
                        result.complete(null);
                    } catch (java.io.IOException | RuntimeException error) { result.completeExceptionally(error); }
                }
                else result.completeExceptionally(new IllegalStateException("Canvas instance unload: " + status));
            };
            Bukkit.getServer().getClass().getMethod("unloadWorldAsync", World.class, boolean.class, Consumer.class)
                    .invoke(Bukkit.getServer(), world, true, callback);
        } catch (ReflectiveOperationException | RuntimeException error) { result.completeExceptionally(unwrap(error)); }
        return result.orTimeout(60, TimeUnit.SECONDS);
    }

    private static Throwable unwrap(Throwable error) {
        return error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
    }
}
