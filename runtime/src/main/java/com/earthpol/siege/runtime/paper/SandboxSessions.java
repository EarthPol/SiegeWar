package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.SiegeEngine.Scope;
import com.earthpol.siege.runtime.core.SiegeEngine.Phase;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Local, disposable inventories only. This is deliberately not a real-item handoff. */
public class SandboxSessions {
    private final JavaPlugin plugin;
    private final InstanceManager manager;
    private final NamespacedKey sessionKey;
    private final NamespacedKey returnKey;
    private final NamespacedKey modeKey;
    private final NamespacedKey pendingKey;
    private final NamespacedKey itemKey;
    private final Set<UUID> entering = new HashSet<>();

    public SandboxSessions(JavaPlugin plugin, InstanceManager manager) {
        this.plugin = plugin;
        this.manager = manager;
        sessionKey = new NamespacedKey(plugin, "sandbox_session");
        returnKey = new NamespacedKey(plugin, "sandbox_return");
        modeKey = new NamespacedKey(plugin, "sandbox_mode");
        pendingKey = new NamespacedKey(plugin, "sandbox_return_pending");
        itemKey = new NamespacedKey(plugin, "sandbox_item");
    }

    public boolean join(Player player, InstanceManager.Managed instance) {
        if (!plugin.getConfig().getBoolean("development-mode", false))
            return reject(player, "Local sandbox entry requires development-mode.");
        if (manager.networkEligible(instance))
            return reject(player, "Network custody worlds cannot admit disposable sandbox inventories.");
        if (!manager.executionReady()) return reject(player, "Worker ownership is not ready.");
        if (hasSession(player)) {
            reconcile(player);
            if (hasSession(player)) return reject(player, "Leave your current sandbox session first.");
        }
        if (manager.byWorld(player.getWorld()).isPresent())
            return reject(player, "Enter from the unmanaged lobby world.");
        if (instance.failed() || instance.world() == null
                || instance.metadata().provisioning() != InstanceRecord.Provisioning.READY
                || !instance.engine().allowed(player.getUniqueId(), Scope.ENTER, now()))
            return reject(player, "No current entry grant for that instance.");
        if (!empty(player))
            return reject(player, "Sandbox entry requires empty inventory, armor, offhand, cursor, and XP.");
        Location origin = safeNear(player.getLocation());
        if (origin == null || fallback() == null)
            return reject(player, "No safe unmanaged lobby/return location is available.");
        var metadata = instance.metadata();
        Location target = safeNear(new Location(instance.world(), metadata.bannerX() + 2.5,
                metadata.bannerY() + 1, metadata.bannerZ() + 0.5));
        if (target == null || !manager.withinSnapshot(instance, target))
            return reject(player, "No safe instance entry location is available inside the snapshot.");

        player.closeInventory();
        player.getPersistentDataContainer().set(sessionKey, PersistentDataType.STRING, instance.id().toString());
        player.getPersistentDataContainer().set(returnKey, PersistentDataType.STRING, encode(origin));
        player.getPersistentDataContainer().set(modeKey, PersistentDataType.STRING, player.getGameMode().name());
        player.saveData();
        entering.add(player.getUniqueId());
        boolean moved;
        try {
            moved = player.teleport(target);
        } finally {
            entering.remove(player.getUniqueId());
        }
        if (!moved || !player.getWorld().equals(instance.world())) {
            if (manager.byWorld(player.getWorld()).isEmpty()) forget(player);
            return reject(player, "Sandbox entry was not completed.");
        }
        player.setGameMode(GameMode.SURVIVAL);
        player.saveData();
        return true;
    }

    public boolean networked() { return false; }

    /** A failed return retains the inventory and session in a protected waiting state. */
    public boolean leave(Player player) {
        boolean admitted = hasSession(player);
        var current = manager.byWorld(player.getWorld());
        if (!admitted && current.isEmpty()) return reject(player, "You are not in a sandbox session.");
        Location target = returnLocation(player);
        if (current.isEmpty()) {
            if (admitted) finishReturn(player);
            if (target != null) player.teleport(target);
            return true;
        }
        if (admitted) beginReturn(player);
        current.ifPresent(instance -> {
            instance.engine().removePlayer(player.getUniqueId());
            manager.changed(instance);
        });
        if (target == null) return reject(player, "Return is waiting for a safe unmanaged lobby.");
        if (!player.teleport(target) || manager.byWorld(player.getWorld()).isPresent())
            return reject(player, "Return could not complete; your sandbox state is retained.");
        if (admitted && hasSession(player)) finishReturn(player);
        return true;
    }

    public void reconcile(Player player) {
        UUID session = sessionId(player);
        var current = manager.byWorld(player.getWorld());
        if (session == null) {
            if (current.isPresent()) {
                // An unadmitted player's real inventory must never be cleared.
                Location target = returnLocation(player);
                if (target != null) player.teleport(target);
            }
            return;
        }
        if (current.isEmpty()) {
            Location target = returnLocation(player);
            finishReturn(player); // The player has already successfully left instance custody.
            if (target != null) player.teleport(target);
            return;
        }
        var instance = current.get();
        if (session.equals(instance.id()) && !pending(player)
                && instance.engine().phase() == Phase.RECOVERY_REQUIRED) return;
        if (!session.equals(instance.id()) || instance.failed() || pending(player)
                || !instance.engine().allowed(player.getUniqueId(), Scope.ENTER, now())) leave(player);
    }

    public boolean give(Player player, Material material, int amount) {
        var instance = instance(player);
        if (instance.isEmpty() || !allowed(player, Scope.PREPARE))
            return reject(player, "Supplies require an active sandbox preparation grant.");
        if (!material.isItem() || material.isAir() || amount < 1 || amount > 36 * material.getMaxStackSize())
            return reject(player, "Invalid sandbox supply amount or material.");
        for (int remaining = amount; remaining > 0;) {
            int count = Math.min(remaining, material.getMaxStackSize());
            ItemStack stack = mark(new ItemStack(material, count), instance.get().id());
            for (ItemStack leftover : player.getInventory().addItem(stack).values()) {
                Entity dropped = player.getWorld().dropItemNaturally(player.getLocation(), leftover);
                stamp(dropped, instance.get().id());
            }
            remaining -= count;
        }
        return true;
    }

    public boolean active(Player player) {
        var instance = instance(player);
        return manager.executionReady() && instance.isPresent() && !instance.get().failed() && !pending(player)
                && instance.get().metadata().provisioning() == InstanceRecord.Provisioning.READY
                && instance.get().world() != null && instance.get().world().equals(player.getWorld())
                && instance.get().engine().allowed(player.getUniqueId(), Scope.ENTER, now());
    }

    public ItemStack mark(ItemStack item, UUID instanceId) {
        if (item == null || item.getType().isAir()) return item;
        ItemStack copy = item.clone();
        ItemMeta meta = copy.getItemMeta();
        meta.getPersistentDataContainer().set(itemKey, PersistentDataType.STRING, instanceId.toString());
        copy.setItemMeta(meta);
        return copy;
    }

    public boolean marked(ItemStack item, UUID instanceId) {
        return item != null && !item.getType().isAir() && item.hasItemMeta()
                && instanceId.toString().equals(item.getItemMeta().getPersistentDataContainer()
                .get(itemKey, PersistentDataType.STRING));
    }

    /** Null means that a return must wait; a managed world is never a fallback. */
    public Location returnLocation(Player player) {
        String encoded = player.getPersistentDataContainer().get(returnKey, PersistentDataType.STRING);
        if (encoded != null) {
            try {
                String[] parts = encoded.split("\\|");
                World world = Bukkit.getWorld(UUID.fromString(parts[0]));
                if (world != null && manager.byWorld(world).isEmpty()) {
                    Location location = new Location(world, Double.parseDouble(parts[1]),
                            Double.parseDouble(parts[2]), Double.parseDouble(parts[3]),
                            Float.parseFloat(parts[4]), Float.parseFloat(parts[5]));
                    Location safe = safeNear(location);
                    if (safe != null) return safe;
                }
            } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
                // A missing/corrupt return record uses only a verified unmanaged fallback.
            }
        }
        return fallback();
    }

    Optional<InstanceManager.Managed> instance(Player player) {
        UUID id = sessionId(player);
        if (id == null) return Optional.empty();
        return manager.instances().stream().filter(instance -> instance.id().equals(id)).findFirst();
    }

    boolean allowed(Player player, Scope scope) {
        return active(player) && instance(player).orElseThrow().engine().allowed(player.getUniqueId(), scope, now());
    }

    boolean entering(Player player, InstanceManager.Managed instance) {
        return manager.executionReady() && entering.contains(player.getUniqueId()) && instance.id().equals(sessionId(player))
                && !pending(player) && empty(player) && !instance.failed() && instance.world() != null
                && instance.metadata().provisioning() == InstanceRecord.Provisioning.READY
                && instance.engine().allowed(player.getUniqueId(), Scope.ENTER, now());
    }

    boolean hasSession(Player player) { return sessionId(player) != null; }

    UUID sessionId(Player player) {
        String value = player.getPersistentDataContainer().get(sessionKey, PersistentDataType.STRING);
        try { return value == null ? null : UUID.fromString(value); }
        catch (IllegalArgumentException ignored) { return null; }
    }

    void beginReturn(Player player) {
        player.getPersistentDataContainer().set(pendingKey, PersistentDataType.BYTE, (byte) 1);
        player.saveData();
    }

    private boolean pending(Player player) {
        return player.getPersistentDataContainer().has(pendingKey, PersistentDataType.BYTE);
    }

    void stamp(Entity entity, UUID instanceId) {
        entity.getPersistentDataContainer().set(itemKey, PersistentDataType.STRING, instanceId.toString());
    }

    boolean stamped(Entity entity, UUID instanceId) {
        return instanceId.toString().equals(entity.getPersistentDataContainer().get(itemKey, PersistentDataType.STRING));
    }

    private void finishReturn(Player player) {
        if (!hasSession(player)) return;
        player.closeInventory();
        player.getInventory().clear();
        player.getInventory().setArmorContents(new ItemStack[4]);
        player.getInventory().setItemInOffHand(new ItemStack(Material.AIR));
        player.setItemOnCursor(null);
        player.setExp(0);
        player.setLevel(0);
        player.setTotalExperience(0);
        String mode = player.getPersistentDataContainer().get(modeKey, PersistentDataType.STRING);
        forget(player);
        if (mode != null) {
            try { player.setGameMode(GameMode.valueOf(mode)); }
            catch (IllegalArgumentException ignored) { player.setGameMode(GameMode.SURVIVAL); }
        }
        player.saveData();
    }

    private void forget(Player player) {
        var data = player.getPersistentDataContainer();
        data.remove(sessionKey);
        data.remove(returnKey);
        data.remove(modeKey);
        data.remove(pendingKey);
        player.saveData();
    }

    private Location fallback() {
        String configured = plugin.getConfig().getString("lobby-world", "");
        if (!configured.isBlank()) {
            World lobby = Bukkit.getWorld(configured);
            return lobby == null || manager.byWorld(lobby).isPresent() ? null : safeNear(lobby.getSpawnLocation());
        }
        for (World world : Bukkit.getWorlds()) {
            if (manager.byWorld(world).isEmpty()) {
                Location safe = safeNear(world.getSpawnLocation());
                if (safe != null) return safe;
            }
        }
        return null;
    }

    private static Location safeNear(Location location) {
        World world = location.getWorld();
        if (world == null || !Double.isFinite(location.getX()) || !Double.isFinite(location.getY())
                || !Double.isFinite(location.getZ())) return null;
        if (safe(location)) return location.clone();
        for (int radius = 0; radius <= 8; radius++) {
            for (int x = -radius; x <= radius; x++) {
                for (int z = -radius; z <= radius; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) != radius) continue;
                    int blockX = location.getBlockX() + x;
                    int blockZ = location.getBlockZ() + z;
                    Location candidate = new Location(world, blockX + 0.5,
                            world.getHighestBlockYAt(blockX, blockZ) + 1, blockZ + 0.5,
                            location.getYaw(), location.getPitch());
                    if (safe(candidate)) return candidate;
                }
            }
        }
        return null;
    }

    private static boolean safe(Location location) {
        World world = location.getWorld();
        if (location.getY() <= world.getMinHeight() || location.getY() + 1 >= world.getMaxHeight()
                || !world.getWorldBorder().isInside(location)) return false;
        Block feet = location.getBlock();
        Block head = feet.getRelative(0, 1, 0);
        Block floor = feet.getRelative(0, -1, 0);
        return feet.isPassable() && head.isPassable() && !feet.isLiquid() && !head.isLiquid()
                && floor.getType().isSolid() && !hazard(feet.getType()) && !hazard(head.getType())
                && !hazard(floor.getType());
    }

    private static boolean hazard(Material material) {
        return material == Material.FIRE || material == Material.SOUL_FIRE || material == Material.LAVA
                || material == Material.MAGMA_BLOCK || material == Material.CACTUS
                || material == Material.POWDER_SNOW || material == Material.SWEET_BERRY_BUSH
                || material == Material.CAMPFIRE || material == Material.SOUL_CAMPFIRE;
    }

    private static boolean empty(Player player) {
        for (ItemStack item : player.getInventory().getContents())
            if (item != null && !item.getType().isAir()) return false;
        ItemStack cursor = player.getItemOnCursor();
        return (cursor == null || cursor.getType().isAir()) && player.getTotalExperience() == 0
                && player.getLevel() == 0 && player.getExp() == 0;
    }

    private static String encode(Location location) {
        return location.getWorld().getUID() + "|" + location.getX() + "|" + location.getY() + "|"
                + location.getZ() + "|" + location.getYaw() + "|" + location.getPitch();
    }

    private static long now() { return System.currentTimeMillis(); }

    private static boolean reject(Player player, String message) {
        SiegeMessages.sendError(player, message);
        return false;
    }
}
