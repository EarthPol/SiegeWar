package com.earthpol.siege.transfer.paper;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;

/** A storage integration registers its provider before the first server tick. */
public final class DurabilityProviders {
    private DurabilityProviders() {}
    public static void attach(JavaPlugin plugin, PaperCustody custody) {
        var registration = plugin.getServer().getServicesManager().getRegistration(DurabilityAdapter.class);
        if (registration == null) {
            plugin.getLogger().warning("Real inventory handoffs are unavailable: no acknowledged storage checkpoint provider is registered.");
            return;
        }
        custody.registerDurabilityAdapter(guarded(registration.getProvider(), registration.getPlugin()::isEnabled));
    }
    static DurabilityAdapter guarded(DurabilityAdapter provider, java.util.function.BooleanSupplier enabled) {
        return new DurabilityAdapter() {
            private void available() throws IOException {
                if (!enabled.getAsBoolean()) throw new IOException("Storage checkpoint provider is disabled");
            }
            @Override public String compatibilityId() { return provider.compatibilityId(); }
            @Override public String checkpoint(Checkpoint checkpoint) throws IOException {
                available();
                return provider.checkpoint(checkpoint);
            }
            @Override public java.util.concurrent.CompletionStage<String> checkpointAsync(Checkpoint checkpoint) {
                try{available();return provider.checkpointAsync(checkpoint);}
                catch(IOException error){return java.util.concurrent.CompletableFuture.failedFuture(error);}
            }
            @Override public java.util.Optional<Recovery> recoveryCheckpoint() throws IOException {
                available();
                return provider.recoveryCheckpoint();
            }
            @Override public void checkHealth() throws IOException { available(); provider.checkHealth(); }
            @Override public OfflinePlayer openOffline(java.util.UUID playerId) throws IOException {
                available();return provider.openOffline(playerId);
            }
            @Override public String retireWorld(java.util.UUID siegeId, java.nio.file.Path directory) throws IOException {
                available(); return provider.retireWorld(siegeId, directory);
            }
            @Override public java.util.concurrent.CompletionStage<String> retireWorldAsync(java.util.UUID siegeId,java.nio.file.Path directory) {
                try{available();return provider.retireWorldAsync(siegeId,directory);}
                catch(IOException error){return java.util.concurrent.CompletableFuture.failedFuture(error);}
            }
            @Override public boolean deferCleanShutdown(java.util.function.Consumer<String> acknowledged)throws IOException {
                available();return provider.deferCleanShutdown(acknowledged);
            }
        };
    }
}
