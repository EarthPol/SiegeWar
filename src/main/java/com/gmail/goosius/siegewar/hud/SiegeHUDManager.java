package com.gmail.goosius.siegewar.hud;

import com.gmail.goosius.siegewar.SiegeController;
import com.gmail.goosius.siegewar.SiegeWar;
import com.gmail.goosius.siegewar.api.RemoteSiegeHudProvider;
import com.gmail.goosius.siegewar.objects.Siege;
import com.palmergames.bukkit.towny.Towny;
import com.palmergames.bukkit.towny.huds.HUDManager;
import com.palmergames.bukkit.towny.huds.providers.FoliaHUD;
import com.palmergames.bukkit.towny.huds.providers.HUD;
import com.palmergames.bukkit.towny.huds.providers.PaperHUD;
import com.palmergames.bukkit.towny.huds.providers.ServerHUD;
import com.palmergames.bukkit.towny.object.Town;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

public class SiegeHUDManager implements Listener {

	private static final String SIEGE_WAR_HUD_NAME = "siegeWarHUD";
	private static final String SIEGE_WAR_HUD_OBJ = "SIEGE_HUD_OBJ";
	private static final Map<Player, Selection> warHudUsers = new ConcurrentHashMap<>();

	private record Selection(UUID siegeId, Siege localSiege, Town remoteTown) {}

	public static RemoteSiegeHudProvider.View findRemoteSiege(UUID townId) {
		var provider = Bukkit.getServicesManager().load(RemoteSiegeHudProvider.class);
		return provider == null ? null : provider.find(townId);
	}

	/** Resolves the live town view while preserving the native siege and its settled history. */
	public static RemoteSiegeHudProvider.View findRemoteSiege(Town town, Siege siege) {
		if (town == null)
			return null;
		var remote = findRemoteSiege(town.getUUID());
		if (remote == null || siege == null)
			return remote;
		if (siege.getUUID().equals(remote.siegeId()))
			return siege.isRemoteControlled() && siege.getStatus().isActive() ? remote : null;
		return !siege.getStatus().isActive() && remote.phase().isActive() ? remote : null;
	}

	public static Collection<String> remoteTownNames() {
		var provider = Bukkit.getServicesManager().load(RemoteSiegeHudProvider.class);
		return provider == null ? List.of() : provider.townNames();
	}

    public SiegeHUDManager() {
		boolean isFolia = Towny.getPlugin().isFolia();

		HUD siegeWarHUD = new HUD(SIEGE_WAR_HUD_NAME, SIEGE_WAR_HUD_OBJ, (p) -> SiegeWarHud.updateHUD(p), (p, siege) -> SiegeWarHud.updateHUD(p, (Siege) siege));
		SiegeWarHud siegeHUD = new SiegeWarHud(siegeWarHUD);
		HUDManager.addHUD(SIEGE_WAR_HUD_NAME, isFolia ? new FoliaHUD(siegeHUD) : new PaperHUD(siegeHUD));
    }

    public void toggleWarHud(Player player, Siege siege) {
		if (toggleSelection(player, new Selection(siege.getUUID(), siege, null)))
			SiegeWarHud.updateHUD(player, siege);
    }

	public void toggleWarHud(Player player, Town town, RemoteSiegeHudProvider.View remote) {
		if (toggleSelection(player, new Selection(remote.siegeId(), null, town)))
			SiegeWarHud.updateHUD(player, remote);
	}

	private boolean toggleSelection(Player player, Selection selection) {
		ServerHUD hud = HUDManager.getHUD(SIEGE_WAR_HUD_NAME);
		if (hud == null)
			return false;

		Selection current = warHudUsers.get(player);
		if (current != null && current.siegeId().equals(selection.siegeId()) && hud.isActive(player)) {
			toggleOff(player);
			return false;
		}
		warHudUsers.put(player, selection);
		if (!hud.isActive(player))
			hud.toggleOn(player);
		return true;
	}

	static boolean updateSelection(Player player) {
		Selection selection = warHudUsers.get(player);
		if (selection == null)
			return false;

		if (selection.localSiege() != null) {
			SiegeWarHud.updateHUD(player, selection.localSiege());
			return true;
		}

		Town town = selection.remoteTown();
		var remote = findRemoteSiege(town.getUUID());
		if (remote != null && selection.siegeId().equals(remote.siegeId())) {
			SiegeWarHud.updateHUD(player, remote);
		} else {
			Siege settled = SiegeController.getSiege(town);
			if (settled != null && !settled.getStatus().isActive() && selection.siegeId().equals(settled.getUUID()))
				SiegeWarHud.updateHUD(player, settled);
		}
		return true;
	}

    public static void toggleOff(Player player) {
        warHudUsers.remove(player);
        HUDManager.toggleAllOff(player);
    }

	public static void updateHUDs() {
		ServerHUD hud = HUDManager.getHUD(SIEGE_WAR_HUD_NAME);
		if (hud == null)
			return;

		for (Player player : hud.getPlayers()) {
			if (!hud.isActive(player)) {
				hud.removePlayer(player);
				warHudUsers.remove(player);
			} else {
				Selection selection = warHudUsers.get(player);
				if (selection != null && selection.remoteTown() != null)
					SiegeWar.getSiegeWar().getScheduler().run(player, () -> {
						if (hud.isActive(player))
							updateSelection(player);
					});
				else if (selection != null)
					SiegeWarHud.updateHUD(player, selection.localSiege());
			}
		}
	}

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        warHudUsers.remove(event.getPlayer());
    }

    public static String checkLength(String string) {
        return string.length() > 32 ? string.substring(0, 32) + "..." : string;
    }
}
