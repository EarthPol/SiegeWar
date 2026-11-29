package com.gmail.goosius.siegewar.playeractions;

import com.gmail.goosius.siegewar.Messaging;
import com.gmail.goosius.siegewar.SiegeController;
import com.gmail.goosius.siegewar.SiegeWar;
import com.gmail.goosius.siegewar.enums.SiegeStatus;
import com.gmail.goosius.siegewar.enums.SiegeSide;
import com.gmail.goosius.siegewar.enums.SiegeType;
import com.gmail.goosius.siegewar.enums.SiegeWarPermissionNodes;
import com.gmail.goosius.siegewar.events.RemoteSiegeEndRequestEvent;
import com.gmail.goosius.siegewar.objects.Siege;
import com.gmail.goosius.siegewar.settings.SiegeWarSettings;
import com.gmail.goosius.siegewar.TownOccupationController;
import com.palmergames.bukkit.towny.TownyUniverse;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.confirmations.Confirmation;
import com.palmergames.bukkit.towny.exceptions.TownyException;
import com.palmergames.bukkit.towny.object.Translatable;
import org.bukkit.entity.Player;

/**
 * This class is responsible for processing requests to surrender siege defences
 *
 * @author Goosius
 */
public class SurrenderDefence {

	public static void processSurrenderDefenceRequest(Player player, Siege siege) throws TownyException {
		validateSurrenderRequest(player, siege);

		Confirmation
			.runOnAccept(() -> {
				if (siege.isRemoteControlled())
					SiegeWar.getSiegeWar().getScheduler().run(player, () -> confirmRemoteSurrender(player, siege));
				else
					surrenderDefence(siege);
			})
			.runOnCancel(() -> Messaging.sendMsg(player, Translatable.of("msg_surrender_action_cancelled")))
			.sendTo(player);
	}

	private static void validateSurrenderRequest(Player player, Siege siege) throws TownyException {
		if (!siege.isSiegeTypeAvailable())
			throw new TownyException(Translatable.of("msg_err_custom_siege_type_unavailable", siege.getSiegeTypeId()));

		if(!SiegeWarSettings.getWarSiegeSurrenderEnabled())
			throw new TownyException(Translatable.of("msg_err_town_surrender_disabled_in_the_config").forLocale(player));

		if (!TownyUniverse.getInstance().getPermissionSource().testPermission(player, SiegeWarPermissionNodes.SIEGEWAR_TOWN_SIEGE_SURRENDER.getNode()))
			throw new TownyException(Translatable.of("msg_err_action_disable_missing_node", SiegeWarPermissionNodes.SIEGEWAR_TOWN_SIEGE_SURRENDER.getNode()).forLocale(player));

		if (siege.getSiegeType() == SiegeType.CONQUEST && TownOccupationController.isTownOccupied(siege.getTown()))
			throw new TownyException(Translatable.of("msg_err_siege_occupied_towns_cannot_surrender_in_conquest_sieges").forLocale(player));
	}

	private static void confirmRemoteSurrender(Player player, Siege siege) {
		try {
			validateSurrenderRequest(player, siege);
			var resident = TownyAPI.getInstance().getResident(player);
			if (resident == null || resident.getTownOrNull() != siege.getTown())
				throw new TownyException(Translatable.of("msg_err_you_arent_able_to_abandon_or_surrender_this_siege"));
			RemoteSiegeEndRequestEvent.requestBanner(siege, player, RemoteSiegeEndRequestEvent.Action.DEFENDER_SURRENDER);
		} catch (TownyException exception) {
			Messaging.sendErrorMsg(player, exception.getMessage());
		}
	}

    public static void surrenderDefence(Siege siege) {
		if (!siege.isLocalGameplayActive() || !siege.isSiegeTypeAvailable())
			return;

		//Send global message
		//Do surrender
		if(!siege.hasCompletedAllBattleSessions()) {
			Messaging.sendGlobalMessage(getSurrenderMessage(siege));
			//Pending surrender
			siege.setStatus(SiegeStatus.PENDING_DEFENDER_SURRENDER);
			SiegeController.saveSiege(siege);
		} else {
			//Immediate surrender
			String previousMessage = siege.getEndMessage();
			if (!SiegeController.completeSiegeWithStatus(siege, SiegeSide.ATTACKERS,
					SiegeStatus.DEFENDER_SURRENDER, getSurrenderMessage(siege)))
				siege.setEndMessage(previousMessage);
		}
	}

	public static Translatable getSurrenderMessage(Siege siege) {
		if (siege.isCustomSiegeType()) {
			Translatable message = Translatable.of(siege.hasCompletedAllBattleSessions()
					? "msg_custom_siege_defender_surrender_confirmed" : "msg_custom_siege_defender_surrender",
					siege.getTranslatedSiegeTypeName(), siege.getTown().getName(), siege.getAttacker().getName());
			siege.setEndMessage(message.defaultLocale());
			return message;
		}
		Translatable message;
		String key;
		if (!siege.hasCompletedAllBattleSessions()) {
			key = String.format("msg_%s_siege_defender_surrender", siege.getSiegeType().toLowerCase());
			message = Translatable.of(key, siege.getTown().getName(), siege.getAttacker().getName());
		} else {
			key = String.format("msg_%s_siege_defender_surrender_confirmed", siege.getSiegeType().toLowerCase());
			message = Translatable.of(key, siege.getTown().getName());
			key = String.format("msg_%s_siege_attacker_win_result", siege.getSiegeType().toLowerCase());
			message.append(Translatable.of(key));
		}
		siege.setEndMessage(message.defaultLocale());
		return message;
	}
}
