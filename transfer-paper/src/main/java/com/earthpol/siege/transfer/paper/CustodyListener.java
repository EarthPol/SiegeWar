package com.earthpol.siege.transfer.paper;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Admission and mutations are blocked until the coordinator's ownership and local saved receipt agree. */
final class CustodyListener implements Listener {
    private final PaperCustody custody;
    private final JavaPlugin plugin;
    CustodyListener(PaperCustody custody,JavaPlugin plugin){this.custody=custody;this.plugin=plugin;}
    private boolean blocked(org.bukkit.entity.HumanEntity entity){return entity instanceof Player player && custody.frozen(player);}
    @EventHandler(priority=EventPriority.LOWEST) public void login(AsyncPlayerPreLoginEvent event){if(custody.quarantined())event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,net.kyori.adventure.text.Component.text("This backend requires custody recovery."));}
    @EventHandler(priority=EventPriority.LOWEST) public void join(PlayerJoinEvent event){custody.joined(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR) public void quit(PlayerQuitEvent event){custody.observedQuit(event.getPlayer());custody.quit(event.getPlayer());}
    @EventHandler(priority=EventPriority.HIGHEST) public void move(PlayerMoveEvent event){CustodyFlightGuard.move(event,custody.frozen(event.getPlayer()),custody.moving(event.getPlayer()));}
    @EventHandler(priority=EventPriority.HIGHEST) public void kick(PlayerKickEvent event){if(CustodyFlightGuard.kick(event,custody.frozen(event.getPlayer())))plugin.getLogger().info("[custody] held-flight-kick player="+event.getPlayer().getUniqueId()+" protection=custody-frozen");}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void teleport(PlayerTeleportEvent event){if(custody.frozen(event.getPlayer()) && !custody.moving(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void interact(PlayerInteractEvent event){if(custody.frozen(event.getPlayer())){event.setCancelled(true);event.setUseItemInHand(Event.Result.DENY);event.setUseInteractedBlock(Event.Result.DENY);}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void entity(PlayerInteractEntityEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void consume(PlayerItemConsumeEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void breakBlock(BlockBreakEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void place(BlockPlaceEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void click(InventoryClickEvent event){if(blocked(event.getWhoClicked()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void drag(InventoryDragEvent event){if(blocked(event.getWhoClicked()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void open(InventoryOpenEvent event){if(blocked(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void drop(PlayerDropItemEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void pickup(EntityPickupItemEvent event){if(event.getEntity() instanceof Player player && custody.frozen(player))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void arrow(PlayerPickupArrowEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void fish(PlayerFishEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void mend(PlayerItemMendEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void damageItem(PlayerItemDamageEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void xp(PlayerExpChangeEvent event){if(custody.frozen(event.getPlayer()))event.setAmount(0);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void swap(PlayerSwapHandItemsEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void damage(EntityDamageEvent event){
        if(event.getEntity() instanceof Player player && custody.frozen(player))event.setCancelled(true);
        if(event.getDamageSource().getCausingEntity() instanceof Player player && custody.frozen(player))event.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void food(FoodLevelChangeEvent event){if(blocked(event.getEntity()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void regain(EntityRegainHealthEvent event){if(event.getEntity() instanceof Player player && custody.frozen(player))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void potion(EntityPotionEffectEvent event){if(event.getEntity() instanceof Player player && custody.frozen(player) && !custody.moving(player))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void vehicle(VehicleEnterEvent event){if(event.getEntered() instanceof Player player && custody.frozen(player))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void command(PlayerCommandPreprocessEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void book(PlayerEditBookEvent event){if(custody.frozen(event.getPlayer()))event.setCancelled(true);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true) public void death(PlayerDeathEvent event){
        Player player=event.getEntity();
        if(BackendScheduler.regionized() && custody.worker() && custody.active(player) && !custody.deathPrepared(player)) {
            event.setCancelled(true);event.setReviveHealth(1);custody.prepareRegionDeath(player);return;
        }
        if(custody.frozen(player) && !custody.deathPrepared(player)){event.setCancelled(true);event.setReviveHealth(1);}
    }
    // Remember real item recipients even after they leave the transferor's region.
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedClick(InventoryClickEvent event){if(event.getWhoClicked() instanceof Player player)custody.noteAffected(player);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedDrag(InventoryDragEvent event){if(event.getWhoClicked() instanceof Player player)custody.noteAffected(player);}
    @EventHandler(priority=EventPriority.MONITOR) public void observedClose(InventoryCloseEvent event){if(event.getPlayer() instanceof Player player)custody.observedClose(player,event.getView());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedDrop(PlayerDropItemEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedPickup(EntityPickupItemEvent event){if(event.getEntity() instanceof Player player)custody.noteAffected(player);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedArrow(PlayerPickupArrowEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedFish(PlayerFishEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedMend(PlayerItemMendEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedDamageItem(PlayerItemDamageEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR) public void observedBrokenItem(PlayerItemBreakEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR) public void observedXp(PlayerExpChangeEvent event){if(event.getAmount()!=0)custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedSwap(PlayerSwapHandItemsEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedConsume(PlayerItemConsumeEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedBreak(BlockBreakEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedPlace(BlockPlaceEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedInteract(PlayerInteractEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedEntity(PlayerInteractEntityEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void observedBook(PlayerEditBookEvent event){custody.noteAffected(event.getPlayer());}
    @EventHandler(priority=EventPriority.MONITOR) public void deathFinished(PlayerDeathEvent event){
        Player player=event.getEntity();
        if(event.isCancelled())return;
        custody.noteAffected(player);
        if(!custody.worker())return;
        if(custody.deathPrepared(player))custody.completeRegionDeath(event);
        else {if(!custody.active(player))return;custody.death(event);}
        if(event.isCancelled())return;
        if(custody.deathId(player).isEmpty())return;
        String deathId=custody.deathId(player).orElseThrow().toString();
        for(var item:event.getDrops())if(item!=null && !item.getType().isAir()) {
            var meta=item.getItemMeta();meta.getPersistentDataContainer().set(new org.bukkit.NamespacedKey(plugin,"custody_death_drop"),
                    org.bukkit.persistence.PersistentDataType.STRING,deathId);item.setItemMeta(meta);
        }
        // Vanilla creates drops after this event. Never create a second set from the saved image.
        BackendScheduler.player(plugin,player,() -> {if(player.isOnline() && player.isDead())player.spigot().respawn();},()->{});
    }
    @EventHandler(priority=EventPriority.MONITOR) public void respawn(PlayerRespawnEvent event){
        custody.noteAffected(event.getPlayer());
        if(custody.worker() && custody.deathId(event.getPlayer()).isPresent())
            BackendScheduler.player(plugin,event.getPlayer(),() -> {if(event.getPlayer().isOnline())custody.respawned(event.getPlayer());},()->{});
    }
}
