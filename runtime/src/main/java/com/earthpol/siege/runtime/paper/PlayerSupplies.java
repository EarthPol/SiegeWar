package com.earthpol.siege.runtime.paper;

import org.bukkit.NamespacedKey;
import org.bukkit.block.Container;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.UUID;

/** Only imported player supplies acquire provenance; copied terrain never does. */
final class PlayerSupplies {
    private final NamespacedKey key;
    PlayerSupplies(JavaPlugin plugin) { key = new NamespacedKey(plugin, "sandbox_item"); }
    ItemStack mark(ItemStack item, UUID instance) { return transform(item, instance, false, 0); }
    ItemStack export(ItemStack item, UUID instance) { return transform(item, instance, true, 0); }

    private ItemStack transform(ItemStack item, UUID instance, boolean export, int depth) {
        if (item == null || item.getType().isAir()) return item;
        if (depth > 32) throw new IllegalArgumentException("Nested container depth exceeds transfer policy");
        ItemStack result = item.clone(); var meta = result.getItemMeta();
        String marker = meta.getPersistentDataContainer().get(key, PersistentDataType.STRING);
        if (export && !instance.toString().equals(marker))
            throw new IllegalStateException("Unclassified item cannot leave the siege instance");
        if (export) meta.getPersistentDataContainer().remove(key);
        else meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, instance.toString());
        if (meta instanceof BlockStateMeta blockMeta && blockMeta.getBlockState() instanceof Container container) {
            var inventory = container.getInventory();
            for (int i = 0; i < inventory.getSize(); i++)
                inventory.setItem(i, transform(inventory.getItem(i), instance, export, depth + 1));
            blockMeta.setBlockState(container);
        }
        if (meta instanceof BundleMeta bundle) {
            var contents = new ArrayList<ItemStack>();
            for (var child : bundle.getItems()) contents.add(transform(child, instance, export, depth + 1));
            bundle.setItems(contents);
        }
        result.setItemMeta(meta);
        return result;
    }
}
