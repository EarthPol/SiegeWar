package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.core.SiegeEngine.Scope;
import com.earthpol.siege.towny.TownyContext.Action;
import com.earthpol.siege.towny.TownyContext.Claim;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.LootGenerateEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Restrictive local sandbox boundaries, not production item provenance. */
public final class SandboxListener implements Listener {
    private static final Set<EntityType> PVP_EXPLOSIVES = Set.of(
            EntityType.FIREWORK_ROCKET, EntityType.TNT_MINECART, EntityType.TNT, EntityType.END_CRYSTAL);
    private final JavaPlugin plugin;
    private final InstanceManager manager;
    private final SandboxSessions sessions;
    private final NamespacedKey deathKey;

    public SandboxListener(JavaPlugin plugin, InstanceManager manager, SandboxSessions sessions) {
        this.plugin = plugin;
        this.manager = manager;
        this.sessions = sessions;
        deathKey = new NamespacedKey(plugin, "sandbox_death");
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void damage(EntityDamageEvent event) {
        var found = manager.byWorld(event.getEntity().getWorld());
        if (found.isEmpty()) return;
        var instance = found.orElseThrow();
        NativeCombatRules combat = manager.combatRules(instance);
        if (combat == null && event.isCancelled()) return;
        if (!(event.getEntity() instanceof Player victim) || !sessions.allowed(victim, Scope.FIGHT)
                || !locationAllowed(victim.getLocation())) {
            event.setCancelled(true);
            return;
        }
        if (combat == null) {
            if (event.getDamageSource().getCausingEntity() instanceof Player attacker && !fight(attacker, victim))
                event.setCancelled(true);
            return;
        }
        nativeDamage(event, instance, combat, victim);
    }

    private void nativeDamage(EntityDamageEvent event, InstanceManager.Managed instance, NativeCombatRules combat, Player victim) {
        TownyView towny = manager.townyView(instance);
        if (towny == null) {
            event.setCancelled(true);
            return;
        }
        Location target = victim.getLocation();
        boolean targetInZone = manager.deathScoresAt(instance, target);
        var targetClaim = towny.claim(target.getBlockX(), target.getBlockZ());
        var entityDamage = event instanceof EntityDamageByEntityEvent byEntity ? byEntity : null;
        var direct = entityDamage == null ? null : entityDamage.getDamager();
        boolean override = entityDamage != null && targetInZone && combat.stopAllPvpProtection();
        if (event.isCancelled() && !override) return;
        boolean pvpExplosion = direct != null && event.getCause() == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                && PVP_EXPLOSIVES.contains(direct.getType());
        var attacker = event.getDamageSource().getCausingEntity() instanceof Player source ? source : null;
        if (direct != null && !(direct instanceof Player)
                && NativeCombatPolicy.forbiddenExplosion(combat, direct.getType().name(), targetInZone, targetClaim == null)
                || attacker != null && !participant(attacker, victim)) {
            event.setCancelled(true);
            return;
        }
        if (pvpExplosion && !nativeLocationPvp(instance, combat, towny, targetClaim)) {
            // Towny zeros these explosions before SiegeWar can clear the cancellation.
            if (!event.isCancelled()) event.setDamage(0);
            event.setCancelled(!override);
            return;
        }
        if (attacker != null && !pvpExplosion && !override && !nativeFight(instance, combat, towny, attacker, victim)) {
            event.setCancelled(true);
        } else if (override) {
            event.setCancelled(false);
        }
    }

    private boolean fight(Player attacker, Player victim) {
        var instance = manager.byWorld(victim.getWorld());
        if (instance.isEmpty() || !participant(attacker, victim)) return false;
        var engine = instance.get().engine();
        TownyView towny = manager.townyView(instance.get());
        NativeCombatRules combat = manager.combatRules(instance.get());
        if (combat != null) return towny != null && nativeFight(instance.get(), combat, towny, attacker, victim);
        if (sessions.networked()) {
            if (towny == null) return false;
            Location location = victim.getLocation();
            var claim = towny.claim(location.getBlockX(), location.getBlockZ());
            if (!towny.pvp(claim, manager.allowsSiegePlotPvp(instance.get(), claim))
                    || !towny.projection.settings().friendlyFire() && towny.friendly(attacker.getUniqueId(), victim.getUniqueId()))
                return false;
        }
        long now = System.currentTimeMillis();
        var side = engine.side(attacker.getUniqueId(), now);
        return engine.phase() == SiegeEngine.Phase.BATTLE && side != SiegeEngine.Side.NONE
                && engine.side(victim.getUniqueId(), now) != SiegeEngine.Side.NONE
                && (side != engine.side(victim.getUniqueId(), now)||towny!=null&&towny.projection.settings().friendlyFire())
                && engine.allowed(attacker.getUniqueId(), Scope.FIGHT, now)
                && engine.allowed(victim.getUniqueId(), Scope.FIGHT, now);
    }

    private boolean participant(Player attacker, Player victim) {
        return attacker.getWorld().equals(victim.getWorld())
                && sessions.allowed(attacker, Scope.FIGHT) && sessions.allowed(victim, Scope.FIGHT)
                && locationAllowed(attacker.getLocation()) && locationAllowed(victim.getLocation());
    }

    private boolean nativeFight(InstanceManager.Managed instance, NativeCombatRules combat, TownyView towny,
                                Player attacker, Player victim) {
        if (attacker.equals(victim)) return true;
        Location source = attacker.getLocation();
        Location target = victim.getLocation();
        var sourceClaim = towny.claim(source.getBlockX(), source.getBlockZ());
        var targetClaim = towny.claim(target.getBlockX(), target.getBlockZ());
        boolean worldFriendlyFire = towny.projection.settings().friendlyFire();
        boolean sourceInZone = manager.deathScoresAt(instance, source);
        boolean explicitSides = towny.nativeSideOverrides() && sourceInZone && manager.deathScoresAt(instance, target);
        long now = System.currentTimeMillis();
        boolean sameSide = explicitSides && instance.engine().side(attacker.getUniqueId(), now)
                == instance.engine().side(victim.getUniqueId(), now);
        if (NativeCombatPolicy.blocksSameAssignedSide(combat, worldFriendlyFire, explicitSides, sameSide)) return false;
        if (isArena(sourceClaim) && isArena(targetClaim)) return true;
        return nativeLocationPvp(instance, combat, towny, sourceClaim)
                && nativeLocationPvp(instance, combat, towny, targetClaim)
                && NativeCombatPolicy.allowsFriendlyFire(combat, worldFriendlyFire,
                        towny.townyAllied(towny.home(attacker.getUniqueId()), towny.home(victim.getUniqueId())),
                        sourceInZone, explicitSides, sameSide);
    }

    private boolean nativeLocationPvp(InstanceManager.Managed instance, NativeCombatRules combat, TownyView towny, Claim claim) {
        if (claim == null) return towny.projection.settings().wildernessPvp();
        return NativeCombatPolicy.plotPvp(combat, claim.pvp(), towny.nativePlotPvp(claim),
                manager.allowsSiegePlotPvp(instance, claim));
    }

    private static boolean isArena(Claim claim) {
        return claim != null && claim.plotType().equalsIgnoreCase("arena");
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void splash(PotionSplashEvent event) {
        if (manager.byWorld(event.getEntity().getWorld()).isEmpty()) return;
        Player source = event.getPotion().getShooter() instanceof Player player ? player : null;
        boolean harmful=event.getPotion().getEffects().stream().anyMatch(effect->effect.getType().getCategory()==org.bukkit.potion.PotionEffectTypeCategory.HARMFUL);
        for (var target : event.getAffectedEntities()) {
            if (!(target instanceof Player player) || source == null
                    || !(source.equals(player) ? sessions.allowed(player, Scope.PREPARE) : harmful?fight(source, player):support(source,player)))
                event.setIntensity(target, 0);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void cloud(AreaEffectCloudApplyEvent event) {
        if (manager.byWorld(event.getEntity().getWorld()).isEmpty()) return;
        Player source = event.getEntity().getSource() instanceof Player player ? player : null;
        boolean harmful=event.getEntity().getCustomEffects().stream().anyMatch(effect->effect.getType().getCategory()==org.bukkit.potion.PotionEffectTypeCategory.HARMFUL)
                ||event.getEntity().getBasePotionType()!=null&&event.getEntity().getBasePotionType().getPotionEffects().stream().anyMatch(effect->effect.getType().getCategory()==org.bukkit.potion.PotionEffectTypeCategory.HARMFUL);
        event.getAffectedEntities().removeIf(target -> !(target instanceof Player player) || source == null
                || !(source.equals(player) ? sessions.allowed(player, Scope.PREPARE) : harmful?fight(source, player):support(source,player)));
    }
    private boolean support(Player source,Player target){
        var instance=manager.byWorld(target.getWorld());if(instance.isEmpty()||!source.getWorld().equals(target.getWorld())||!sessions.active(source)||!sessions.active(target)
                ||!locationAllowed(source.getLocation())||!locationAllowed(target.getLocation()))return false;
        var engine=instance.get().engine();long now=System.currentTimeMillis();var side=engine.side(source.getUniqueId(),now);
        return side!=SiegeEngine.Side.NONE&&side==engine.side(target.getUniqueId(),now)&&engine.allowed(source.getUniqueId(),Scope.PREPARE,now)&&engine.allowed(target.getUniqueId(),Scope.PREPARE,now);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void login(PlayerLoginEvent event) {
        if (!manager.ready()) event.disallow(PlayerLoginEvent.Result.KICK_OTHER,
                net.kyori.adventure.text.Component.text("Siege instances are loading; please reconnect shortly."));
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        com.earthpol.siege.transfer.paper.BackendScheduler.player(plugin, event.getPlayer(), () -> {
            if (event.getPlayer().isOnline()) sessions.reconcile(event.getPlayer());
        }, () -> { });
    }

    @EventHandler
    public void quit(PlayerQuitEvent event) { removeParticipation(event.getPlayer(), event.getPlayer().getWorld()); }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void death(PlayerDeathEvent event) {
        if (sessions.networked()) return; // Network custody journals the post-death state and return separately.
        Player player = event.getEntity();
        var instance = manager.byWorld(player.getWorld());
        if (instance.isEmpty() || !instance.get().id().equals(sessions.sessionId(player))) return;
        var data = player.getPersistentDataContainer();
        String stored = data.get(deathKey, PersistentDataType.STRING);
        UUID deathId;
        try { deathId = stored == null ? UUID.randomUUID() : UUID.fromString(stored); }
        catch (IllegalArgumentException ignored) { deathId = UUID.randomUUID(); }
        data.set(deathKey, PersistentDataType.STRING, deathId.toString());
        instance.get().engine().recordDeath(deathId, player.getUniqueId(), System.currentTimeMillis(),
                manager.deathScoresAt(instance.get(), player.getLocation()));
        instance.get().engine().removePlayer(player.getUniqueId());
        manager.changed(instance.get());
        event.getDrops().removeIf(item -> !sessions.marked(item, instance.get().id()));
        event.setDroppedExp(0);
        event.setShouldDropExperience(false);
        event.setKeepInventory(false);
        event.setKeepLevel(false);
        event.setNewExp(0);
        event.setNewLevel(0);
        event.setNewTotalExp(0);
        sessions.beginReturn(player);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void respawn(PlayerRespawnEvent event) {
        if (sessions.networked()) return;
        if (!sessions.hasSession(event.getPlayer())) return;
        Location target = sessions.returnLocation(event.getPlayer());
        if (target != null) event.setRespawnLocation(target);
        com.earthpol.siege.transfer.paper.BackendScheduler.player(plugin, event.getPlayer(), () -> {
            Player player = event.getPlayer();
            player.getPersistentDataContainer().remove(deathKey);
            if (player.isOnline()) sessions.reconcile(player);
        }, () -> { });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (event.getTo() == null) return;
        var destination = manager.byWorld(event.getTo().getWorld());
        if (destination.isEmpty()) return; // Departure is always permitted.
        boolean within = event.getFrom().getWorld().equals(event.getTo().getWorld());
        if (!manager.withinSnapshot(destination.get(), event.getTo())
                || !(within && sessions.active(event.getPlayer()) || sessions.entering(event.getPlayer(), destination.get())))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.getTo() == null || event instanceof PlayerTeleportEvent) return;
        manager.byWorld(event.getPlayer().getWorld()).ifPresent(instance -> {
            if (!manager.withinSnapshot(instance, event.getTo())) event.setCancelled(true);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void vehicle(org.bukkit.event.vehicle.VehicleMoveEvent event) {
        if (locationAllowed(event.getTo()) || event.getVehicle().getPassengers().stream().noneMatch(Player.class::isInstance)) return;
        event.getVehicle().setVelocity(new org.bukkit.util.Vector());
        event.getVehicle().teleportAsync(event.getFrom(), PlayerTeleportEvent.TeleportCause.PLUGIN,
                io.papermc.paper.entity.TeleportFlag.EntityState.RETAIN_PASSENGERS);
    }

    @EventHandler
    public void changedWorld(PlayerChangedWorldEvent event) {
        removeParticipation(event.getPlayer(), event.getFrom());
        sessions.reconcile(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void portal(PlayerPortalEvent event) {
        if (manager.byWorld(event.getFrom().getWorld()).isPresent()
                || (event.getTo() != null && manager.byWorld(event.getTo().getWorld()).isPresent()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void command(PlayerCommandPreprocessEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isEmpty()) return;
        String command = event.getMessage().split("\\s+", 2)[0];
        String root=command.toLowerCase(java.util.Locale.ROOT).replaceFirst("^/","");
        if(root.startsWith("siegeruntime:"))root=root.substring("siegeruntime:".length());
        if (!java.util.Set.of("sr","siegeinstance","town","t","nation","n","nat","resident","res","p","player","plot").contains(root)
                && !WorkerChat.allowed(root)) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(SiegeMessages.prefix(net.kyori.adventure.text.Component.text("Use /sr, /town, /nation, /resident, /plot or /chat in a siege.",net.kyori.adventure.text.format.NamedTextColor.RED)));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interact(PlayerInteractEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isEmpty()) return;
        if (!manager.sanitizeAccess(event.getPlayer().getLocation())
                || event.getClickedBlock() != null && !manager.sanitizeAccess(event.getClickedBlock().getLocation())) {
            event.setCancelled(true); return;
        }
        if (!sessions.allowed(event.getPlayer(), Scope.PREPARE)
                || (event.getClickedBlock() != null && event.getClickedBlock().getType() == Material.ENDER_CHEST)
                || !legitimate(event.getItem(), event.getPlayer())) event.setCancelled(true);
        if(event.getClickedBlock()!=null&&event.getAction()==org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK
                &&requiresAction(event.getClickedBlock(),Action.SWITCH,event.getClickedBlock().getType())
                &&!claimAllowed(event.getPlayer(),event.getClickedBlock(),Action.SWITCH,event.getClickedBlock().getType()))event.setCancelled(true);
        if(event.hasItem()){
            Block target=event.getClickedBlock()==null?event.getPlayer().getLocation().getBlock():event.getClickedBlock();
            if(requiresAction(target,Action.ITEM_USE,event.getMaterial())&&!claimAllowed(event.getPlayer(),target,Action.ITEM_USE,event.getMaterial()))event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void interactEntity(PlayerInteractEntityEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()
                && (!sessions.allowed(event.getPlayer(), Scope.PREPARE)
                ||!claimAllowed(event.getPlayer(),event.getRightClicked().getLocation().getBlock(),Action.SWITCH,null))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        if (manager.byWorld(event.getBlock().getWorld()).isEmpty()) return;
        event.setDropItems(false);
        event.setExpToDrop(0);
        if (protectedBlock(event.getBlock()) || !sessions.allowed(event.getPlayer(), Scope.PREPARE)
                ||!claimAllowed(event.getPlayer(),event.getBlock(),Action.DESTROY,event.getBlock().getType()))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void placeBlock(BlockPlaceEvent event) {
        if (manager.byWorld(event.getBlock().getWorld()).isEmpty()) return;
        if (protectedBlock(event.getBlock()) || !sessions.allowed(event.getPlayer(), Scope.PREPARE)
                ||!claimAllowed(event.getPlayer(),event.getBlock(),Action.BUILD,event.getBlock().getType())
                || !legitimate(event.getItemInHand(), event.getPlayer())) event.setCancelled(true);
        if (event instanceof BlockMultiPlaceEvent multiple
                && multiple.getReplacedBlockStates().stream().anyMatch(state -> protectedBlock(state.getBlock())
                ||!claimAllowed(event.getPlayer(),state.getBlock(),Action.BUILD,event.getBlock().getType())))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void openInventory(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player) || manager.byWorld(player.getWorld()).isEmpty()) return;
        if (event.getInventory().getType() == InventoryType.ENDER_CHEST
                || !sessions.allowed(player, Scope.PREPARE) || !inventoryAccess(event.getInventory())
                ||event.getInventory().getLocation()!=null&&requiresAction(event.getInventory().getLocation().getBlock(),Action.SWITCH,event.getInventory().getLocation().getBlock().getType())
                &&!claimAllowed(player,event.getInventory().getLocation().getBlock(),Action.SWITCH,null)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void inventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || manager.byWorld(player.getWorld()).isEmpty()) return;
        if (event instanceof InventoryCreativeEvent || !sessions.allowed(player, Scope.PREPARE)
                || !inventoryAccess(event.getView().getTopInventory())
                || event.getView().getTopInventory().getType() == InventoryType.ENDER_CHEST
                || !legitimate(event.getCursor(), player) || !legitimate(event.getCurrentItem(), player))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void inventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && manager.byWorld(player.getWorld()).isPresent()
                && (!sessions.allowed(player, Scope.PREPARE) || !inventoryAccess(event.getView().getTopInventory())
                || !legitimate(event.getOldCursor(), player)))
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void craft(PrepareItemCraftEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player)) return;
        var instance = manager.byWorld(player.getWorld());
        if (instance.isEmpty()) return;
        for (ItemStack input : event.getInventory().getMatrix()) {
            if (!legitimate(input, player)) { event.getInventory().setResult(null); return; }
        }
        event.getInventory().setResult(sessions.allowed(player, Scope.PREPARE)
                ? sessions.mark(event.getInventory().getResult(), instance.get().id()) : null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void anvil(PrepareAnvilEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player)) return;
        var instance = manager.byWorld(player.getWorld());
        if (instance.isEmpty()) return;
        if (!sessions.allowed(player, Scope.PREPARE) || !legitimate(event.getInventory().getItem(0), player)
                || !legitimate(event.getInventory().getItem(1), player)) event.setResult(null);
        else event.setResult(sessions.mark(event.getResult(), instance.get().id()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void brew(BrewEvent event) {
        var instance = manager.byWorld(event.getBlock().getWorld());
        if (instance.isEmpty()) return;
        for (ItemStack input : event.getContents().getContents()) {
            if (input != null && !input.getType().isAir() && !sessions.marked(input, instance.get().id())) {
                event.setCancelled(true); return;
            }
        }
        List<ItemStack> results = event.getResults();
        for (int i = 0; i < results.size(); i++) results.set(i, sessions.mark(results.get(i), instance.get().id()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void cook(BlockCookEvent event) {
        var instance = manager.byWorld(event.getBlock().getWorld());
        if (instance.isEmpty()) return;
        if (!sessions.marked(event.getSource(), instance.get().id())) event.setCancelled(true);
        else event.setResult(sessions.mark(event.getResult(), instance.get().id()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void furnaceFuel(FurnaceBurnEvent event) {
        manager.byWorld(event.getBlock().getWorld()).ifPresent(instance -> {
            if (!sessions.marked(event.getFuel(), instance.id())) event.setCancelled(true);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void moveItem(InventoryMoveItemEvent event) {
        var source = inventoryInstance(event.getSource());
        var destination = inventoryInstance(event.getDestination());
        if (!inventoryAccess(event.getSource()) || !inventoryAccess(event.getDestination())
                || (source != null && !sessions.marked(event.getItem(), source.id()))
                || (destination != null && !sessions.marked(event.getItem(), destination.id()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void hopperPickup(InventoryPickupItemEvent event) {
        var instance = inventoryInstance(event.getInventory());
        if (instance != null && (!inventoryAccess(event.getInventory()) || !locationAllowed(event.getItem().getLocation())
                || !sessions.marked(event.getItem().getItemStack(), instance.id()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void itemSpawn(ItemSpawnEvent event) {
        manager.byWorld(event.getLocation().getWorld()).ifPresent(instance -> {
            if (!sessions.marked(event.getEntity().getItemStack(), instance.id())) event.setCancelled(true);
            else sessions.stamp(event.getEntity(), instance.id());
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        manager.byWorld(event.getEntity().getWorld()).ifPresent(instance -> {
            if (!(event.getEntity() instanceof Player player) || !sessions.allowed(player, Scope.PREPARE)
                    || !locationAllowed(event.getItem().getLocation()) || !locationAllowed(player.getLocation())
                    || !sessions.marked(event.getItem().getItemStack(), instance.id())) event.setCancelled(true);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()
                && (!sessions.allowed(event.getPlayer(), Scope.PREPARE)
                || !locationAllowed(event.getItemDrop().getLocation())
                || !legitimate(event.getItemDrop().getItemStack(), event.getPlayer()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        var instance = manager.byWorld(event.getPlayer().getWorld());
        if (instance.isEmpty()) return;
        if (!sessions.allowed(event.getPlayer(), Scope.PREPARE) || !legitimate(event.getItem(), event.getPlayer())) {
            event.setCancelled(true); return;
        }
        ItemStack replacement = event.getReplacement();
        if (replacement == null) {
            replacement = switch (event.getItem().getType()) {
                case POTION, HONEY_BOTTLE -> new ItemStack(Material.GLASS_BOTTLE);
                case MILK_BUCKET -> new ItemStack(Material.BUCKET);
                case MUSHROOM_STEW, RABBIT_STEW, BEETROOT_SOUP, SUSPICIOUS_STEW -> new ItemStack(Material.BOWL);
                default -> null;
            };
        }
        if (replacement != null) event.setReplacement(sessions.mark(replacement, instance.get().id()));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void loot(LootGenerateEvent event) {
        if (manager.byWorld(event.getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void creature(CreatureSpawnEvent event) {
        if (manager.byWorld(event.getLocation().getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler
    public void entities(EntitiesLoadEvent event) {
        manager.byWorld(event.getWorld()).ifPresent(instance -> {
            for (Entity entity : event.getEntities())
                if (!(entity instanceof Player) && !sessions.stamped(entity, instance.id())) entity.remove();
        });
    }

    @EventHandler
    public void chunk(ChunkLoadEvent event) {
        if (manager.byWorld(event.getWorld()).isPresent()) manager.sanitize(event.getChunk());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void placeEntity(EntityPlaceEvent event) {
        manager.byWorld(event.getEntity().getWorld()).ifPresent(instance -> {
            Player player = event.getPlayer();
            if (player == null || !sessions.allowed(player, Scope.PREPARE)
                    ||!claimAllowed(player,event.getEntity().getLocation().getBlock(),Action.ITEM_USE,null)
                    || !legitimate(player.getInventory().getItem(event.getHand()), player)) event.setCancelled(true);
            else sessions.stamp(event.getEntity(), instance.id());
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void blockExplosion(BlockExplodeEvent event) {
        manager.byWorld(event.getBlock().getWorld()).ifPresent(instance -> {
            filterExplosion(instance, event.blockList());
            event.setYield(0);
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entityExplosion(EntityExplodeEvent event) {
        manager.byWorld(event.getLocation().getWorld()).ifPresent(instance -> {
            NativeCombatRules rules = manager.combatRules(instance);
            Location origin = event.getLocation();
            TownyView towny = rules == null ? null : manager.townyView(instance);
            if (towny != null && NativeCombatPolicy.forbiddenExplosion(rules, event.getEntityType().name(),
                    activeSiegeZone(instance, origin), towny.claim(origin.getBlockX(), origin.getBlockZ()) == null)) {
                event.setCancelled(true);
                return;
            }
            filterExplosion(instance, event.blockList());
            event.setYield(0);
        });
    }

    private void filterExplosion(InstanceManager.Managed instance, List<Block> blocks) {
        NativeCombatRules rules = manager.combatRules(instance);
        TownyView towny = rules == null ? null : manager.townyView(instance);
        blocks.removeIf(block -> protectedBlock(block)
                || !(towny != null && towny.nativeForceExplosions()) && !environment(block, "explosions"));
        if (towny == null || !rules.wildernessTrapMitigation() || blocks.isEmpty()) return;
        blocks.sort(Comparator.comparingInt(Block::getY));
        if (!activeSiegeZone(instance, blocks.getFirst().getLocation())) return;
        var banner = instance.metadata();
        blocks.removeIf(block -> NativeCombatPolicy.trapProtected(rules,
                block.getX(), block.getY(), block.getZ(), banner.bannerX(), banner.bannerY(), banner.bannerZ(),
                towny.claim(block.getX(), block.getZ()) == null));
    }

    private boolean activeSiegeZone(InstanceManager.Managed instance, Location location) {
        return switch (instance.engine().phase()) {
            case PREPARATION, INTERMISSION, BATTLE -> manager.deathScoresAt(instance, location);
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pistonExtend(BlockPistonExtendEvent event) {
        if (event.getBlocks().stream().anyMatch(block -> protectedBlock(block)
                || protectedBlock(block.getRelative(event.getDirection()))
                ||!environmentMove(block,block.getRelative(event.getDirection())))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void pistonRetract(BlockPistonRetractEvent event) {
        if (event.getBlocks().stream().anyMatch(block -> protectedBlock(block)
                || protectedBlock(block.getRelative(event.getDirection()))
                || protectedBlock(block.getRelative(event.getDirection().getOppositeFace()))
                ||!environmentMove(block,block.getRelative(event.getDirection()))
                ||!environmentMove(block,block.getRelative(event.getDirection().getOppositeFace())))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fluid(BlockFromToEvent event) {
        if (protectedBlock(event.getToBlock()) || protectedBlock(event.getBlock())||!environmentMove(event.getBlock(),event.getToBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void burn(BlockBurnEvent event) { if (protectedBlock(event.getBlock())||!environment(event.getBlock(),"fire")) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void ignite(BlockIgniteEvent event) { if (protectedBlock(event.getBlock())||!environment(event.getBlock(),"fire")
            ||event.getPlayer()!=null&&!claimAllowed(event.getPlayer(),event.getBlock(),Action.ITEM_USE,Material.FLINT_AND_STEEL)) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void entityBlock(EntityChangeBlockEvent event) {
        if (protectedBlock(event.getBlock())||manager.byWorld(event.getBlock().getWorld()).isPresent()&&!unclaimed(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void physics(BlockPhysicsEvent event) { if (protectedBlock(event.getBlock())) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucketFill(PlayerBucketFillEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bucketEmpty(PlayerBucketEmptyEvent event) {
        manager.byWorld(event.getPlayer().getWorld()).ifPresent(instance -> {
            if (protectedBlock(event.getBlock()) || !sessions.allowed(event.getPlayer(), Scope.PREPARE)
                    ||!claimAllowed(event.getPlayer(),event.getBlock(),Action.ITEM_USE,null)
                    || !legitimate(event.getPlayer().getInventory().getItem(event.getHand()), event.getPlayer()))
                event.setCancelled(true);
            else event.setItemStack(sessions.mark(event.getItemStack(), instance.id()));
        });
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void harvest(PlayerHarvestBlockEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void fish(PlayerFishEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void shear(PlayerShearEntityEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void dispenserShear(BlockShearEntityEvent event) {
        if (manager.byWorld(event.getBlock().getWorld()).isPresent()) event.setCancelled(true);
    }

    @EventHandler
    public void experience(PlayerExpChangeEvent event) {
        if (manager.byWorld(event.getPlayer().getWorld()).isPresent()) event.setAmount(0);
    }

    @EventHandler
    public void blockExperience(BlockExpEvent event) {
        if (manager.byWorld(event.getBlock().getWorld()).isPresent()) event.setExpToDrop(0);
    }

    private boolean protectedBlock(Block block) {
        var instance = manager.byWorld(block.getWorld());
        if (instance.isEmpty()) return false;
        if (!manager.withinSnapshot(instance.get(), block.getLocation())) return true;
        var metadata = instance.get().metadata();
        return block.getX() == metadata.bannerX() && block.getZ() == metadata.bannerZ()
                && (block.getY() == metadata.bannerY() || block.getY() == metadata.bannerY() - 1);
    }

    private boolean claimAllowed(Player player,Block block,Action action,Material material) {
        var instance=manager.byWorld(block.getWorld());if(instance.isEmpty())return true;
        if(!manager.withinSnapshot(instance.get(),block.getLocation()))return false;
        if(!sessions.networked())return true;
        TownyView view=manager.townyView(instance.get());
        boolean allowed=view!=null&&view.allows(player.getUniqueId(),action,block.getX(),block.getZ(),material==null?null:material.name());
        if(!allowed)player.sendActionBar(SiegeMessages.prefix(net.kyori.adventure.text.Component.text("Towny claim protection: "+action.toString().toLowerCase(java.util.Locale.ROOT),net.kyori.adventure.text.format.NamedTextColor.RED)));
        return allowed;
    }
    private boolean requiresAction(Block block,Action action,Material material) {
        var instance=manager.byWorld(block.getWorld());if(instance.isEmpty())return false;
        if(!manager.withinSnapshot(instance.get(),block.getLocation()))return true;
        if(!sessions.networked())return false;
        TownyView view=manager.townyView(instance.get());return view==null||view.requiresAction(action,block.getX(),block.getZ(),material.name());
    }
    private boolean environment(Block block,String kind) {
        var instance=manager.byWorld(block.getWorld());if(instance.isEmpty()||!sessions.networked())return true;
        TownyView view=manager.townyView(instance.get());return view!=null&&(kind.equals("fire")?view.fire(block.getX(),block.getZ()):view.explosions(block.getX(),block.getZ()));
    }
    private boolean unclaimed(Block block) {
        var instance=manager.byWorld(block.getWorld());if(instance.isEmpty()||!sessions.networked())return true;
        TownyView view=manager.townyView(instance.get());return view!=null&&view.claim(block.getX(),block.getZ())==null;
    }
    private boolean environmentMove(Block from,Block to) {
        if (!locationAllowed(from.getLocation()) || !locationAllowed(to.getLocation())) return false;
        var instance=manager.byWorld(from.getWorld());if(instance.isEmpty()||!sessions.networked())return true;
        TownyView view=manager.townyView(instance.get());if(view==null)return false;
        var source=view.claim(from.getX(),from.getZ());var target=view.claim(to.getX(),to.getZ());
        return source==null&&target==null||source!=null&&target!=null&&source.townId().equals(target.townId())
                &&java.util.Objects.equals(source.ownerId(),target.ownerId())&&source.permissions().equals(target.permissions())
                &&source.overrides().equals(target.overrides())&&source.trusted().equals(target.trusted());
    }

    private boolean legitimate(ItemStack item, Player player) {
        return item == null || item.getType().isAir()
                || sessions.sessionId(player) != null && sessions.marked(item, sessions.sessionId(player));
    }

    private InstanceManager.Managed inventoryInstance(Inventory inventory) {
        Location location = inventory.getLocation();
        return location == null ? null : manager.byWorld(location.getWorld()).orElse(null);
    }

    private void removeParticipation(Player player, org.bukkit.World world) {
        manager.byWorld(world).ifPresent(instance -> {
            instance.engine().removePlayer(player.getUniqueId());
            manager.changed(instance);
        });
    }

    private boolean inventoryAccess(Inventory inventory) {
        Location location = inventory.getLocation();
        if (location != null && !manager.sanitizeAccess(location)) return false;
        if (inventory.getHolder() instanceof org.bukkit.block.DoubleChest chest)
            return chestSideAccess(chest.getLeftSide()) && chestSideAccess(chest.getRightSide());
        return true;
    }

    private boolean chestSideAccess(org.bukkit.inventory.InventoryHolder holder) {
        return holder instanceof org.bukkit.block.BlockState state && manager.sanitizeAccess(state.getLocation());
    }

    private boolean locationAllowed(Location location) {
        var instance = manager.byWorld(location.getWorld());
        return instance.isEmpty() || manager.withinSnapshot(instance.get(), location);
    }
}
