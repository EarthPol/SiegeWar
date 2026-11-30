package com.earthpol.siege.storage;

import com.earthpol.siege.transfer.paper.*;
import org.bukkit.plugin.java.JavaPlugin;
import java.io.IOException;

/** Registered custom providers retain priority; otherwise use the pinned, observed Paper writer. */
public final class StorageProviders {
    private StorageProviders() {}
    public static void attach(JavaPlugin plugin,PaperCustody custody) {
        if(plugin.getServer().getServicesManager().getRegistration(DurabilityAdapter.class)!=null) {
            DurabilityProviders.attach(plugin,custody);return;
        }
        try {
            String canvasProfile = StorageProfiles.canvasForMinecraft(org.bukkit.Bukkit.getMinecraftVersion());
            if (canvasProfile != null) {
                var checkpoints = plugin.getDataFolder().toPath().resolve(StorageProfiles.canvasCheckpointDirectory(canvasProfile));
                custody.registerDurabilityAdapter(new CanvasStorageProvider(plugin, checkpoints));
                return;
            }
            PaperStorageProvider provider=new PaperStorageProvider(plugin.getDataFolder().toPath().resolve("storage-checkpoints"));
            provider.listen(plugin);custody.registerDurabilityAdapter(provider);
        }
        catch(IOException error){
            plugin.getLogger().warning("Real inventory handoffs are unavailable: "+error.getMessage());
            custody.failClosed("Storage checkpoint provider is unavailable; backend custody is quarantined.");
        }
    }
}
