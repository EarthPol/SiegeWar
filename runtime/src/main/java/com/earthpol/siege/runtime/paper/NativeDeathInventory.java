package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.NativeCombatRules;
import com.earthpol.siege.runtime.core.SiegeEngine.Side;
import com.earthpol.siege.transfer.paper.SiegeMessages;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.meta.Damageable;

import java.util.Map;

/** The projected Towny keep-inventory decision with SiegeWar's native zone override. */
final class NativeDeathInventory {
    enum Disposition { KEEP, DROP, KEEP_WITH_WEAR }
    record Wear(int damage, boolean warn) { }

    private NativeDeathInventory() { }

    static void apply(PlayerDeathEvent event, NativeCombatRules rules, TownyView towny, boolean siegeZone,
                      Side side, int projectedBalance) {
        Player player = event.getEntity();
        boolean vanillaKeeps = rules.townyInventory().vanillaKeepInventory();
        if (towny == null || !towny.residents.containsKey(player.getUniqueId())) {
            if (vanillaKeeps) {
                event.setKeepInventory(true);
                event.getDrops().clear();
            }
            return;
        }
        boolean normallyKeep = townyKeepsInventory(event, rules.townyInventory(), towny);
        Disposition result = disposition(normallyKeep, siegeZone, rules, side, projectedBalance);
        if (result == Disposition.KEEP_WITH_WEAR)
            degrade(player, rules.gearDegradePercent(), towny.projection.messages());
        // A cancelled Towny keep event leaves the original vanilla keep-inventory decision in place.
        boolean keep = result != Disposition.DROP || vanillaKeeps;
        event.setKeepInventory(keep);
        if (keep) event.getDrops().clear();
    }

    static Disposition disposition(boolean normallyKeep, boolean siegeZone, NativeCombatRules rules,
                                   Side side, int projectedBalance) {
        if (!siegeZone) return normallyKeep ? Disposition.KEEP : Disposition.DROP;
        if (!rules.keepInventory()
                || rules.defendersDropWhenLosing() && side == Side.DEFENDERS && projectedBalance >= rules.defenderDropThreshold())
            return Disposition.DROP;
        return normallyKeep ? Disposition.KEEP : Disposition.KEEP_WITH_WEAR;
    }

    private static boolean townyKeepsInventory(PlayerDeathEvent event, NativeCombatRules.TownyInventory settings,
                                               TownyView towny) {
        var location = event.getEntity().getLocation();
        var claim = towny.claim(location.getBlockX(), location.getBlockZ());
        if (claim == null) return false;
        var home = towny.home(event.getEntity().getUniqueId());
        return settings.towns() || settings.arenas() && "ARENA".equalsIgnoreCase(claim.plotType())
                || home != null && (settings.ownTown() && home.id().equals(claim.townId())
                || settings.alliedTowns() && towny.townyAllied(towny.towns.get(claim.townId()), home));
    }

    static Wear wear(int maximum, int current, double percent) {
        int added = (int) (maximum / 100.0 * percent);
        int newDamage = current + added;
        if (newDamage >= maximum) return new Wear(Math.max(maximum - 25, current), true);
        return new Wear(newDamage, current + 2 * added >= maximum);
    }

    private static void degrade(Player player, double percent, Map<String, String> messages) {
        var inventory = player.getInventory();
        var contents = inventory.getContents();
        boolean changed = false, warn = false;
        for (int i = 0; i < contents.length; i++) {
            var item = contents[i];
            if (item == null || item.getType().getMaxDurability() == 0
                    || !(item.getItemMeta() instanceof Damageable meta) || meta.isUnbreakable()) continue;
            Wear wear = wear(item.getType().getMaxDurability(), meta.getDamage(), percent);
            warn |= wear.warn();
            if (wear.damage() == meta.getDamage()) continue;
            var worn = item.clone();
            meta.setDamage(wear.damage());
            worn.setItemMeta(meta);
            contents[i] = worn;
            changed = true;
        }
        if (changed) inventory.setContents(contents);
        if (warn) player.sendMessage(SiegeMessages.localizedMessage(player.getLocale(), "msg_inventory_degrade_warning", messages));
    }
}
