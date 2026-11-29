package com.gmail.goosius.siegewar.hud;

import com.gmail.goosius.siegewar.SiegeWar;
import com.gmail.goosius.siegewar.SiegeWarAPI;
import com.gmail.goosius.siegewar.api.RemoteSiegeHudProvider;
import com.gmail.goosius.siegewar.enums.SiegeSide;
import com.gmail.goosius.siegewar.enums.SiegeType;
import com.gmail.goosius.siegewar.objects.Siege;
import com.palmergames.bukkit.towny.TownyEconomyHandler;
import com.palmergames.bukkit.towny.huds.HUDImplementer;
import com.palmergames.bukkit.towny.huds.HUDManager;
import com.palmergames.bukkit.towny.huds.providers.HUD;
import com.palmergames.bukkit.towny.huds.providers.ServerHUD;
import com.palmergames.bukkit.towny.object.Translator;
import com.palmergames.bukkit.towny.utils.TownyComponents;
import com.palmergames.bukkit.util.Colors;
import com.palmergames.util.TimeMgmt;

import net.kyori.adventure.text.Component;

import java.util.LinkedList;
import java.util.UUID;

import org.bukkit.entity.Player;

public class SiegeWarHud implements HUDImplementer {
	private static final String GRAY = Colors.GRAY;
	final HUD hud;

	public SiegeWarHud(HUD hud) {
		this.hud = hud;
	}

	@Override
	public HUD getHUD() {
		return hud;
	}

	public static void updateHUD(Player player) {
		if (!SiegeHUDManager.updateSelection(player))
			updateHUD(player, SiegeWarAPI.getSiegeOrNull(player));
	}

	public static void updateHUD(Player player, Siege siege) {
		if (siege == null)
			return;

		ServerHUD hud = HUDManager.getHUD("siegeWarHUD");
		if (hud == null) {
			SiegeWar.getSiegeWar().getLogger().warning("SiegeHUD could not find siegeHUD from HUDManager for player: " + player.getName());
			return;
		}
		final Translator translator = Translator.locale(player);

		UUID uuid = player.getUniqueId();
		hud.setTitle(uuid, miniMessage(translator.of("hud_title", SiegeHUDManager.checkLength(siege.getTown().getName()))));

		LinkedList<Component> sbComponents = new LinkedList<>();
		sbComponents.add(miniMessage(translator.of("hud_siege_type"), SiegeHUDManager.checkLength(siege.getTranslatedSiegeTypeName().forLocale(player))));
		sbComponents.add(miniMessage(translator.of("hud_attackers"), SiegeHUDManager.checkLength(siege.getAttackerNameForDisplay())));
		sbComponents.add(miniMessage(translator.of("hud_defenders"), SiegeHUDManager.checkLength(siege.getDefenderNameForDisplay())));
		sbComponents.add(miniMessage(translator.of("hud_siege_balance"), siege.getSiegeBalance().toString()));
		sbComponents.add(miniMessage(translator.of("hud_siege_progress"), siege.getNumBattleSessionsCompleted() + "/" + siege.getBattleSessionsRequired()));
		sbComponents.add(miniMessage(translator.of("hud_siege_status"), siege.getTranslatedStatusName().forLocale(player)));
		sbComponents.add(miniMessage(translator.of("hud_warchest"), (TownyEconomyHandler.isActive() ? TownyEconomyHandler.getFormattedBalance(siege.getWarChestAmount()) : "-")));
		sbComponents.add(miniMessage(translator.of("hud_banner_control"), (siege.getBannerControllingSide().getFormattedName().forLocale(player)
				+ (siege.getBannerControllingSide() == SiegeSide.NOBODY ? "" : " (" + siege.getBannerControllingResidents().size() + ")"))));
		sbComponents.add(miniMessage(translator.of("hud_battle_attacker_points"), siege.getFormattedAttackerBattlePoints()));
		sbComponents.add(miniMessage(translator.of("hud_battle_defender_points"), siege.getFormattedDefenderBattlePoints()));
		sbComponents.add(miniMessage(translator.of("hud_battle_time_remaining"), siege.isRemoteControlled()
				? translator.of("msg_na") : siege.getFormattedBattleTimeRemaining(translator)));
		hud.setLines(uuid, sbComponents);
	}

	public static void updateHUD(Player player, RemoteSiegeHudProvider.View siege) {
		ServerHUD hud = HUDManager.getHUD("siegeWarHUD");
		if (hud == null)
			return;

		final Translator translator = Translator.locale(player);
		UUID uuid = player.getUniqueId();
		hud.setTitle(uuid, miniMessage(translator.of("hud_title", SiegeHUDManager.checkLength(siege.townName()))));

		String status = switch (siege.phase()) {
			case PROVISIONING -> "hud_remote_provisioning";
			case PREPARATION -> "hud_remote_preparation";
			case INTERMISSION -> "hud_remote_intermission";
			case BATTLE -> "siege_status_in_progress";
			case ATTACKER_ABANDON_PENDING -> "siege_status_pending_attacker_abandon";
			case DEFENDER_SURRENDER_PENDING -> "siege_status_pending_defender_surrender";
			case ATTACKER_WIN -> "hud_remote_attacker_win";
			case DEFENDER_WIN -> "hud_remote_defender_win";
			case FINISHED -> "hud_remote_finished";
			case CANCELED -> "hud_remote_canceled";
		};
		long remainingMillis = switch (siege.phase()) {
			case BATTLE, ATTACKER_ABANDON_PENDING, DEFENDER_SURRENDER_PENDING -> siege.battleEndsAtMillis() - System.currentTimeMillis();
			default -> 0L;
		};
		String remaining = remainingMillis > 0L ? TimeMgmt.getFormattedTimeValue(remainingMillis) : translator.of("msg_na");
		String banner = siege.bannerSide().getFormattedName().forLocale(player);
		if (siege.bannerSide() != SiegeSide.NOBODY)
			banner += " (" + siege.bannerControllers() + ")";

		LinkedList<Component> lines = new LinkedList<>();
		var typeId = siege.siegeTypeId();
		var customType = com.gmail.goosius.siegewar.SiegeTypeRegistry.getDefinition(typeId);
		String typeName = customType != null ? customType.getTranslatedName().forLocale(player)
				: typeId.equals(new org.bukkit.NamespacedKey("siegewar", "revolt"))
				? SiegeType.REVOLT.getTranslatedName().forLocale(player)
				: typeId.equals(new org.bukkit.NamespacedKey("siegewar", "conquest"))
				? SiegeType.CONQUEST.getTranslatedName().forLocale(player)
				: translator.of("siege_type_unavailable", typeId.toString());
		lines.add(miniMessage(translator.of("hud_siege_type"), typeName));
		lines.add(miniMessage(translator.of("hud_attackers"), SiegeHUDManager.checkLength(siege.attackerName())));
		lines.add(miniMessage(translator.of("hud_defenders"), SiegeHUDManager.checkLength(siege.defenderName())));
		lines.add(miniMessage(translator.of("hud_siege_balance"), Integer.toString(siege.siegeBalance())));
		lines.add(miniMessage(translator.of("hud_siege_progress"), siege.battlesCompleted() + "/" + siege.battlesRequired()));
		lines.add(miniMessage(translator.of("hud_siege_status"), translator.of(status)));
		lines.add(miniMessage(translator.of("hud_warchest"), TownyEconomyHandler.isActive()
				? TownyEconomyHandler.getFormattedBalance(siege.warChestMinor() / 100.0) : "-"));
		lines.add(miniMessage(translator.of("hud_banner_control"), banner));
		lines.add(miniMessage(translator.of("hud_battle_attacker_points"), siege.attackerPoints() == 0 ? "0" : "+" + siege.attackerPoints()));
		lines.add(miniMessage(translator.of("hud_battle_defender_points"), siege.defenderPoints() == 0 ? "0" : "-" + siege.defenderPoints()));
		lines.add(miniMessage(translator.of("hud_battle_time_remaining"), remaining));
		hud.setLines(uuid, lines);
	}

	private static Component miniMessage(String string) {
		return TownyComponents.miniMessage(string);
	}

	private static Component miniMessage(String string1, String string2) {
		return TownyComponents.miniMessage(GRAY + string1 + " " + string2);
	}
}
