package com.gmail.goosius.siegewar;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import com.gmail.goosius.siegewar.enums.SiegeRemoveReason;
import com.gmail.goosius.siegewar.enums.SiegeSide;
import com.gmail.goosius.siegewar.enums.SiegeStatus;
import com.gmail.goosius.siegewar.enums.SiegeType;
import com.gmail.goosius.siegewar.events.PreSiegeCampEvent;
import com.gmail.goosius.siegewar.events.PreSiegeEndEvent;
import com.gmail.goosius.siegewar.events.RemoteSiegeEndRequestEvent;
import com.gmail.goosius.siegewar.events.RemoteSiegeEndRequestEvent.Action;
import com.gmail.goosius.siegewar.events.SiegePrepareEvent;
import com.gmail.goosius.siegewar.events.SiegeStartedEvent;
import com.gmail.goosius.siegewar.events.SiegeCompletedEvent;
import com.gmail.goosius.siegewar.events.SiegeRemoveEvent;
import com.gmail.goosius.siegewar.events.SiegeCampStartEvent;
import com.gmail.goosius.siegewar.events.SiegeWarStartEvent;
import com.gmail.goosius.siegewar.api.SiegeTypeDefinition;
import com.gmail.goosius.siegewar.settings.SiegeWarSettings;
import com.gmail.goosius.siegewar.utils.DataCleanupUtil;
import com.gmail.goosius.siegewar.timeractions.AttackerTimedWin;
import com.gmail.goosius.siegewar.timeractions.DefenderTimedWin;
import com.gmail.goosius.siegewar.timeractions.AttackerWin;
import com.gmail.goosius.siegewar.timeractions.DefenderWin;
import com.gmail.goosius.siegewar.utils.SiegeCampUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarDistanceUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarNationUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarSiegeCompletionUtil;
import com.palmergames.bukkit.towny.TownyEconomyHandler;
import com.palmergames.bukkit.towny.TownyMessaging;
import com.palmergames.bukkit.towny.object.Government;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Banner;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import com.gmail.goosius.siegewar.metadata.SiegeMetaDataController;
import com.gmail.goosius.siegewar.objects.Siege;
import com.gmail.goosius.siegewar.objects.SiegeCamp;
import com.gmail.goosius.siegewar.playeractions.AbandonAttack;
import com.gmail.goosius.siegewar.playeractions.SurrenderDefence;
import com.gmail.goosius.siegewar.playeractions.StartConquestSiege;
import com.gmail.goosius.siegewar.playeractions.StartRevoltSiege;
import com.gmail.goosius.siegewar.utils.SiegeWarImmunityUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarTownPeacefulnessUtil;
import com.gmail.goosius.siegewar.utils.SiegeWarMoneyUtil;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownyUniverse;
import com.palmergames.bukkit.towny.exceptions.TownyException;
import com.palmergames.bukkit.towny.object.Nation;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.TownBlock;
import com.palmergames.bukkit.towny.object.Translatable;

/**
 * 
 * @author LlmDl
 *
 */
public class SiegeController {

	////The key of this map is the town UUID
	//private final static Map<String, Siege> sieges = new ConcurrentHashMap<>();
	private static Map<UUID, Siege> townSiegeMap = new ConcurrentHashMap<>();
	private static List<Town> siegedTowns = new ArrayList<>();
	private static List<SiegeCamp> siegeCamps = new ArrayList<>();
	private static final Set<UUID> completingSieges = ConcurrentHashMap.newKeySet();

	public static void newSiege(Town town) {
		Siege siege = new Siege(town);
		townSiegeMap.put(town.getUUID(), siege);
		siegedTowns.add(town);
	}

	public static List<Siege> getSieges() {
		return new ArrayList<>(townSiegeMap.values());
	}

	public static void clearSieges() {
		townSiegeMap.clear();
		siegedTowns.clear();
	}

	public static void saveSiege(Siege siege) {
		if (siege.isRemoteControlled()) {
			SiegeMetaDataController.saveRemoteConquest(siege);
			return;
		}
		Town town = siege.getTown();
		SiegeMetaDataController.setPlayerSideOverrides(town, siege.isPlayerSideOverridesEnabled(), siege.getPlayerSideOverrides());
		if (siege.getStartedAtMillis() <= 0L)
			siege.setStartedAtMillis(System.currentTimeMillis());
		SiegeMetaDataController.setSiegeUUID(town, siege.getUUID().toString());
		SiegeMetaDataController.setSiegeStartedAtMillis(town, siege.getStartedAtMillis());
		SiegeMetaDataController.setSiegeEndedAtMillis(town, siege.getEndedAtMillis());
		SiegeMetaDataController.setTownUUID(town, siege.getTown().getUUID().toString());
		SiegeMetaDataController.setAttackerUUID(town, siege.getAttacker().getUUID().toString());
		SiegeMetaDataController.setDefenderUUID(town, siege.getDefender().getUUID().toString());
		if(siege.getAttackerName() != null)
			SiegeMetaDataController.setAttackerName(town, siege.getAttackerName());
		if(siege.getDefenderName() != null)
			SiegeMetaDataController.setDefenderName(town, siege.getDefenderName());
		SiegeMetaDataController.setFlagLocation(town, siege.getFlagLocation().getWorld().getName()
				+ "!" + siege.getFlagLocation().getX()
				+ "!" + siege.getFlagLocation().getY()
				+ "!" + siege.getFlagLocation().getZ());
		SiegeMetaDataController.setSiegeType(town, siege.getSiegeType().toString());
		SiegeMetaDataController.setCustomSiegeTypeId(town, siege.getCustomSiegeTypeId());
		SiegeMetaDataController.setCustomData(town, siege.getCustomData());
		SiegeMetaDataController.setBattleSessionsRequired(town, siege.getBattleSessionsRequiredOverride());
		SiegeMetaDataController.setCustomVictory(town, siege.getCustomVictoryId(), siege.getCustomVictoryName());
		SiegeMetaDataController.setSiegeStatus(town, siege.getStatus().toString());
		SiegeMetaDataController.setSiegeBalance(town, siege.getSiegeBalance());
		SiegeMetaDataController.setAttackerBattlePoints(town, siege.getAttackerBattlePoints());
		SiegeMetaDataController.setDefenderBattlePoints(town, siege.getDefenderBattlePoints());
		SiegeMetaDataController.setWarChestAmount(town, siege.getWarChestAmount());
		SiegeMetaDataController.setTownPlundered(town, siege.getTownPlundered());
		SiegeMetaDataController.setTownInvaded(town, siege.getTownInvaded());
		SiegeMetaDataController.setNumBattleSessionsCompleted(town, siege.getNumBattleSessionsCompleted());
		town.save();
	}

	public static boolean loadAll() {
		try {
			SiegeWar.info("Loading Siege Data...");
			clearSieges();
			SiegeWar.info("Loading Siege List Data...");
			loadSiegeList();
			SiegeWar.info("Loading Siege Detail Data...");
			if(!loadSieges())
				return false;
			SiegeWar.info("Siege Data Loaded Successfully.");
			SiegeWar.info(SiegeController.getSieges().size() + " siege(s) loaded.");
			return true;
		} catch (Exception e) {
			SiegeWar.severe("Problem Loading Siege Data...");
			e.printStackTrace();
			return false;
		}
	}

	public static void loadSiegeList() {
		for (Town town : TownyUniverse.getInstance().getTowns()) {
			if (SiegeMetaDataController.hasSiege(town)) {
				SiegeWar.info("Siege List Data: Found siege in Town " + town.getName());

				//Migration support. Only if this method returns true, do we load.
				if (DataCleanupUtil.handleLegacySiegeDataAndCheckForLoad(town)) {
					newSiege(town);
					setSiege(town, true);
				}
			}
		}
	}

	public static boolean loadSieges() {
		for (Siege siege : townSiegeMap.values()) {
			SiegeWar.info("Siege Detail Data: Loading siege data for town '" + siege.getTown().getName() + "'");
			if (!loadSiege(siege)) {
				SiegeWar.severe("Siege Detail Data: Loading Error: Could not read siege data for town '" + siege.getTown().getName() + "'.");
				return false;
			}
		}
		return true;
	}

	public static boolean loadSiege(Siege siege) {
		//Town will be already loaded
		Town town = siege.getTown();
		for (UUID playerUUID : siege.getPlayerSideOverrides().keySet())
			siege.setPlayerSideOverride(playerUUID, null);
		SiegeMetaDataController.getPlayerSideOverrides(town).forEach(siege::setPlayerSideOverride);
		siege.setPlayerSideOverridesEnabled(SiegeMetaDataController.isPlayerSideOverridesEnabled(town));

		boolean needsResave = false;
		try {
			String uuid = SiegeMetaDataController.getSiegeUUID(town);
			if (uuid == null || uuid.isEmpty()) {
				siege.setUUID(UUID.randomUUID());
				needsResave = true;
			} else {
				siege.setUUID(UUID.fromString(uuid));
			}
		} catch (Exception ex) {
			siege.setUUID(UUID.randomUUID());
			needsResave = true;
		}

		long startedAt = 0L;
		try {
			startedAt = SiegeMetaDataController.getSiegeStartedAtMillis(town);
		} catch (Exception ignored) {
		}
		if (startedAt <= 0L) {
			// Legacy records have no historical start time; use the migration time.
			startedAt = System.currentTimeMillis();
			needsResave = true;
		}
		siege.setStartedAtMillis(startedAt);
		try {
			siege.setEndedAtMillis(Math.max(0L, SiegeMetaDataController.getSiegeEndedAtMillis(town)));
		} catch (Exception ignored) {
		}

		//Load siege type
		String siegeTypeString = SiegeMetaDataController.getSiegeType(town);
		if (siegeTypeString== null || siegeTypeString.isEmpty())
			siege.setSiegeType(SiegeType.CONQUEST);
		else
			siege.setSiegeType(SiegeType.parseString(siegeTypeString));
		siege.setCustomSiegeTypeId(SiegeMetaDataController.getCustomSiegeTypeId(town));
		siege.setCustomData(SiegeMetaDataController.getCustomData(town));
		siege.setBattleSessionsRequired(SiegeMetaDataController.getBattleSessionsRequired(town));
		NamespacedKey victoryId = SiegeMetaDataController.getCustomVictoryId(town);
		if (victoryId != null)
			siege.setCustomVictory(victoryId, Translatable.literal(SiegeMetaDataController.getCustomVictoryName(town)));
		else
			siege.setCustomVictory(null, null);

		//Get nation
		UUID nationUUID = UUID.fromString(SiegeMetaDataController.getAttackerUUID(town));
		if (nationUUID == null)
			return false;
		Nation nation = TownyAPI.getInstance().getNation(nationUUID);
		if (nation == null)
			return false;

		//Set attacker and defender
		siege.setAttacker(nation);
		siege.setDefender(town);

		//Load Status
		if (SiegeMetaDataController.getSiegeStatus(town).isEmpty())
			return false;
		siege.setStatus(SiegeStatus.parseString(SiegeMetaDataController.getSiegeStatus(town)));
		siege.setRemoteControlled(SiegeMetaDataController.isRemoteControlled(town));
		if (siege.isRemoteControlled()) {
			siege.setRemoteOutcomeId(SiegeMetaDataController.getRemoteOutcomeId(town));
			if (!siege.getStatus().isActive())
				siege.setSiegeWinner(siege.getStatus().attackersWon() ? SiegeSide.ATTACKERS
						: siege.getStatus().defendersWon() ? SiegeSide.DEFENDERS : SiegeSide.NOBODY);
		}

		//Load siege progress
		siege.setNumBattleSessionsCompleted(SiegeMetaDataController.getNumBattleSessionsCompleted(town));

		//Load attacker & defender name
		if(!siege.getStatus().isActive() && SiegeMetaDataController.getAttackerName(town) == null) {
			/* 
			 * Migrate old data:
			 * 1. If the siege is over but there is no attacker & defender name, 
			 * then the data must be unavailable, 
			 * likely due to a pre-0.10.0 data source.
			 * 2. Thus, populate the fields now using the names of the current attacker and defender.
			 */
			siege.setAttackerName(siege.getAttacker().getName());
			siege.setDefenderName(siege.getDefender().getName());
		} else {
			siege.setAttackerName(SiegeMetaDataController.getAttackerName(town));
			siege.setDefenderName(SiegeMetaDataController.getDefenderName(town));
		}

		//Load flag location
		if(SiegeMetaDataController.getFlagLocation(town).isEmpty())
			return false;
		String[] location = SiegeMetaDataController.getFlagLocation(town).split("!");
		World world = Bukkit.getWorld(location[0]);
		double x = Double.parseDouble(location[1]);
		double y = Double.parseDouble(location[2]);
		double z = Double.parseDouble(location[3]);
		Location loc = new Location(world, x, y, z);
		siege.setFlagLocation(loc);

		siege.setSiegeBalance(SiegeMetaDataController.getSiegeBalance(town));
		siege.setAttackerBattlePoints(SiegeMetaDataController.getAttackerBattlePoints(town));
		siege.setDefenderBattlePoints(SiegeMetaDataController.getDefenderBattlePoints(town));
		siege.setWarChestAmount(SiegeMetaDataController.getWarChestAmount(town));
		siege.setTownPlundered(SiegeMetaDataController.townPlundered(town));
		siege.setTownInvaded(SiegeMetaDataController.townInvaded(town));

		if (needsResave)
			saveSiege(siege);

		return true;
	}

	/** Validate native ownership before reserving a remote conquest's costs on Towny. */
	public static void validateRemoteConquest(UUID siegeId, Town town) {
		validateRemoteSiege(siegeId, town, new NamespacedKey("siegewar", "conquest"));
	}

	public static void validateRemoteSiege(UUID siegeId, Town town, NamespacedKey typeId) {
		Siege existing = getSiege(town);
		boolean replacesHistory = !typeId.equals(new NamespacedKey("siegewar", "conquest"));
		if (town.isRuined() || (existing != null && (!existing.isRemoteControlled() || !existing.getUUID().equals(siegeId))
				&& (existing.getStatus().isActive() || !replacesHistory)))
			throw new IllegalStateException("Town already has another native siege or is ruined: " + town.getName());
	}

	private static SiegeType remoteSiegeType(NamespacedKey typeId) {
		if (typeId.getNamespace().equals("siegewar"))
			return SiegeType.parseString(typeId.getKey().toUpperCase(java.util.Locale.ROOT));
		var definition = SiegeTypeRegistry.getDefinition(typeId);
		if (definition == null || !SiegeTypeRegistry.isAvailable(typeId))
			throw new IllegalStateException("Remote siege type is unavailable: " + typeId);
		return definition.getBaseType();
	}

	/**
	 * Publish a remote-owned conquest to the native Towny/SiegeWar record.
	 * Call on the Towny global scheduler after confirming the declaration's economy effects.
	 */
	public static Siege registerRemoteConquest(UUID siegeId, Town town, Nation attacker, Location banner,
			long declaredAtMillis, int requiredSessions, double warChest, @Nullable Resident starter) {
		return registerRemoteConquest(siegeId, town, attacker, banner, declaredAtMillis, requiredSessions, warChest,
				starter, true);
	}

	public static Siege registerRemoteConquest(UUID siegeId, Town town, Nation attacker, Location banner,
			long declaredAtMillis, int requiredSessions, double warChest, @Nullable Resident starter, boolean announce) {
		return registerRemoteSiege(siegeId, town, attacker, banner, declaredAtMillis, requiredSessions, warChest,
				starter, new NamespacedKey("siegewar", "conquest"), Map.of(), announce);
	}

	/** Mirrors a coordinator-accepted declaration on Towny's global scheduler. */
	public static Siege registerRemoteSiege(UUID siegeId, Town town, Nation attacker, Location banner,
			long declaredAtMillis, int requiredSessions, double warChest, @Nullable Resident starter,
			NamespacedKey typeId, Map<String, String> customData, boolean announce) {
		validateRemoteSiege(siegeId, town, typeId);
		if (banner.getWorld() == null || declaredAtMillis <= 0L || !Double.isFinite(warChest) || warChest < 0)
			throw new IllegalArgumentException("Invalid remote siege declaration");
		Siege existing = getSiege(town);
		if (existing != null && siegeId.equals(existing.getUUID())) {
			if (!existing.getAttacker().getUUID().equals(attacker.getUUID())
					|| !existing.getSiegeTypeId().equals(typeId)
					|| !existing.getFlagLocation().equals(banner)
					|| existing.getStartedAtMillis() != declaredAtMillis
					|| existing.getBattleSessionsRequired() != requiredSessions
					|| Double.compare(existing.getWarChestAmount(), warChest) != 0)
				throw new IllegalStateException("Remote siege declaration conflicts with the native record");
			return existing;
		}
		Siege siege = new Siege(town);
		siege.setUUID(siegeId);
		siege.setRemoteControlled(true);
		siege.setSiegeType(remoteSiegeType(typeId));
		if (!typeId.getNamespace().equals("siegewar"))
			siege.setCustomSiegeTypeId(typeId);
		siege.setCustomData(customData);
		siege.setAttacker(attacker);
		siege.setDefender(town);
		siege.setStatus(SiegeStatus.IN_PROGRESS);
		siege.setFlagLocation(banner.clone());
		siege.setStartedAtMillis(declaredAtMillis);
		siege.setBattleSessionsRequired(requiredSessions);
		siege.setWarChestAmount(warChest);
		saveSiege(siege);
		putTownInSiegeMap(town, siege);
		if (existing == null)
			siegedTowns.add(town);
		if (announce) {
			Translatable message = getGlobalSiegeStartMessage(siege);
			announceRemoteSiege(message);
			Player starterPlayer = starter == null ? null : starter.getPlayer();
			Town starterTown = starter == null ? null : starter.getTownOrNull();
			if (starterPlayer == null || starterTown == null)
				Bukkit.getPluginManager().callEvent(new SiegeStartedEvent(siege, message));
			else
				Bukkit.getPluginManager().callEvent(new SiegeWarStartEvent(siege, starterTown, starterPlayer,
						message.defaultLocale()));
		}
		return siege;
	}

	/** Native revolt leaves the occupying nation once, after the remote declaration is accepted. */
	public static boolean releaseRemoteRevoltOccupation(UUID siegeId, Town town) {
		Siege siege = requireRemoteSiege(siegeId, town);
		if (siege.getSiegeType() != SiegeType.REVOLT || siege.isCustomSiegeType() || !siege.getStatus().isActive())
			throw new IllegalStateException("Occupation can only be released for an accepted built-in revolt");
		if (!town.hasNation() && !town.isConquered())
			return false;
		if (!TownOccupationController.isTownOccupied(town) || town.getNationOrNull() != siege.getAttacker())
			throw new IllegalStateException("Revolt town's occupying nation changed before release");
		TownOccupationController.removeTownOccupation(town);
		return true;
	}

	public static void markRemoteEnding(UUID siegeId, Town town, Action action) {
		SiegeStatus pending = switch (action) {
			case ATTACKER_ABANDON -> SiegeStatus.PENDING_ATTACKER_ABANDON;
			case DEFENDER_SURRENDER -> SiegeStatus.PENDING_DEFENDER_SURRENDER;
			case CUSTOM -> throw new IllegalArgumentException("Only banner actions have a pending native status");
		};
		Siege siege = requireRemoteSiege(siegeId, town);
		if (siege.getStatus() == pending)
			return;
		if (siege.getStatus() != SiegeStatus.IN_PROGRESS)
			throw new IllegalStateException("Remote siege already has a different outcome");
		siege.setStatus(pending);
		Translatable message = action == Action.ATTACKER_ABANDON
				? AbandonAttack.getAbandonMessage(siege) : SurrenderDefence.getSurrenderMessage(siege);
		saveSiege(siege);
		announceRemoteSiege(message);
	}

	/**
	 * Apply the accepted worker outcome to native history and immunity. The caller owns the
	 * journaled economy effects and must confirm them before publishing the native result.
	 */
	public static void completeRemoteConquest(UUID siegeId, Town town, UUID outcomeId, SiegeSide winner,
			int finalBalance, int sessionsCompleted, long endedAtMillis) {
		completeRemoteConquest(siegeId, town, outcomeId, winner, finalBalance, sessionsCompleted, endedAtMillis, true);
	}

	public static void completeRemoteConquest(UUID siegeId, Town town, UUID outcomeId, SiegeSide winner,
			int finalBalance, int sessionsCompleted, long endedAtMillis, boolean announce) {
		completeRemoteSiege(siegeId, town, outcomeId, winner, finalBalance, sessionsCompleted,
				endedAtMillis, null, null, null, announce);
	}

	public static void completeRemoteSiege(UUID siegeId, Town town, UUID outcomeId, SiegeSide winner,
			int finalBalance, int sessionsCompleted, long endedAtMillis, @Nullable Action action,
			@Nullable NamespacedKey victoryId, @Nullable Translatable victoryName, boolean announce) {
		Objects.requireNonNull(outcomeId, "outcomeId");
		Objects.requireNonNull(winner, "winner");
		if ((victoryId == null) != (victoryName == null) || (victoryId != null && action != Action.CUSTOM)
				|| (action == Action.ATTACKER_ABANDON && winner != SiegeSide.DEFENDERS)
				|| (action == Action.DEFENDER_SURRENDER && winner != SiegeSide.ATTACKERS))
			throw new IllegalArgumentException("Invalid remote siege outcome");
		Siege siege = requireRemoteSiege(siegeId, town);
		if (outcomeId.equals(siege.getRemoteOutcomeId())) {
			if (siege.getSiegeWinner() != winner || siege.getSiegeBalance() != finalBalance
					|| siege.getNumBattleSessionsCompleted() != sessionsCompleted || siege.getEndedAtMillis() != endedAtMillis
					|| !Objects.equals(siege.getCustomVictoryId(), victoryId)
					|| (victoryName != null && !siege.getCustomVictoryName().defaultLocale().equals(victoryName.defaultLocale()))
					|| (action == Action.ATTACKER_ABANDON) != (siege.getStatus() == SiegeStatus.ATTACKER_ABANDON)
					|| (action == Action.DEFENDER_SURRENDER) != (siege.getStatus() == SiegeStatus.DEFENDER_SURRENDER))
				throw new IllegalStateException("Remote siege outcome conflicts with the native record");
			return;
		}
		if (siege.getRemoteOutcomeId() != null || !siege.getStatus().isActive())
			throw new IllegalStateException("Remote siege already has a different native result");
		if (endedAtMillis < siege.getStartedAtMillis() || sessionsCompleted < 0
				|| sessionsCompleted > siege.getBattleSessionsRequired())
			throw new IllegalArgumentException("Invalid terminal remote siege progress");
		siege.setSiegeBalance(finalBalance);
		siege.setNumBattleSessionsCompleted(sessionsCompleted);
		siege.setAttackerBattlePoints(0);
		siege.setDefenderBattlePoints(0);
		siege.setEndedAtMillis(endedAtMillis);
		siege.setSiegeWinner(winner);
		Translatable message = remoteOutcomeMessage(siege, winner, action, victoryId, victoryName);
		siege.setEndMessage(message.defaultLocale());
		siege.setRemoteOutcomeId(outcomeId);
		SiegeWarSiegeCompletionUtil.completeRemoteConquest(siege, announce);
		if (announce) {
			announceRemoteSiege(message);
			Bukkit.getPluginManager().callEvent(new SiegeCompletedEvent(siege));
		}
	}

	private static Siege requireRemoteSiege(UUID siegeId, Town town) {
		Siege siege = getSiege(town);
		if (siege == null || !siege.isRemoteControlled() || !siege.getUUID().equals(siegeId))
			throw new IllegalStateException("No matching remote-owned native siege for " + town.getName());
		return siege;
	}

	static void requestRemoteCompletion(Siege siege, SiegeSide winner,
			@Nullable NamespacedKey victoryId, @Nullable Translatable victoryName) throws TownyException {
		requireRemoteSiege(siege.getUUID(), siege.getTown());
		if (siege.getStatus() != SiegeStatus.IN_PROGRESS)
			throw new TownyException(Translatable.of("msg_err_town_cannot_end_siege_as_finished"));
		if (!completingSieges.add(siege.getUUID()))
			return;
		try {
			PreSiegeEndEvent event = new PreSiegeEndEvent(siege, winner, victoryId, victoryName);
			Bukkit.getPluginManager().callEvent(event);
			if (!event.isCancelled())
				RemoteSiegeEndRequestEvent.requestCustom(siege, event.getSiegeWinner(), event.getCustomVictoryId(), event.getCustomVictoryName());
		} finally {
			completingSieges.remove(siege.getUUID());
		}
	}

	private static Translatable remoteOutcomeMessage(Siege siege, SiegeSide winner, @Nullable Action action,
			@Nullable NamespacedKey victoryId, @Nullable Translatable victoryName) {
		if (action == Action.ATTACKER_ABANDON) {
			siege.setStatus(SiegeStatus.ATTACKER_ABANDON);
			return AbandonAttack.getAbandonMessage(siege);
		}
		if (action == Action.DEFENDER_SURRENDER) {
			siege.setStatus(SiegeStatus.DEFENDER_SURRENDER);
			return SurrenderDefence.getSurrenderMessage(siege);
		}
		if (victoryId != null) {
			siege.setCustomVictory(victoryId, victoryName);
			siege.setStatus(switch (winner) {
				case ATTACKERS -> SiegeStatus.ATTACKER_CLOSE_WIN;
				case DEFENDERS -> SiegeStatus.DEFENDER_CLOSE_WIN;
				case NOBODY -> SiegeStatus.UNKNOWN;
			});
			return winner == SiegeSide.NOBODY
					? Translatable.of("msg_siege_custom_result", siege.getTranslatedSiegeTypeName(), siege.getTown().getName(), victoryName)
					: Translatable.of("msg_siege_custom_victory", siege.getTranslatedSiegeTypeName(), siege.getTown().getName(),
							(winner == SiegeSide.ATTACKERS ? siege.getAttacker() : siege.getDefender()).getName(), victoryName);
		}
		return switch (winner) {
			case ATTACKERS -> AttackerTimedWin.prepareTimedWin(siege);
			case DEFENDERS -> DefenderTimedWin.prepareTimedWin(siege);
			case NOBODY -> {
				siege.setStatus(SiegeStatus.UNKNOWN);
				yield Translatable.literal("The siege of " + siege.getTown().getName() + " was cancelled.");
			}
		};
	}

	private static void announceRemoteSiege(Translatable message) {
		SiegeWar.info(message.defaultLocale());
		for (Player player : Bukkit.getOnlinePlayers()) {
			SiegeWar.getSiegeWar().getScheduler().runLater(player, () -> {
				if (TownyAPI.getInstance().isTownyWorld(player.getWorld()))
					Messaging.sendMsg(player, message);
			}, 1L);
		}
	}

	/**
	 * End the given siege
	 * 
	 * This method will:
	 * - End the siege, giving a timed win to whoever the balance currently favours
	 * - Award the warchest if there is one
	 * - Generate siege immunity 
	 * 
	 * @param siege the siege to end
	 */
	public static void endSiegeWithTimedWin(Siege siege) {
		completeSiege(siege, siege.getSiegeBalance() < 1 ? SiegeSide.DEFENDERS : SiegeSide.ATTACKERS, null, null);
	}

	public static boolean completeSiege(Siege siege, SiegeSide winner, NamespacedKey victoryId, Translatable victoryName) {
		return completeSiege(siege, winner, victoryId, victoryName, null, null);
	}

	public static boolean completeSiegeWithStatus(Siege siege, SiegeSide winner, SiegeStatus status, Translatable message) {
		return completeSiege(siege, winner, null, null, status, message);
	}

	private static boolean completeSiege(Siege siege, SiegeSide winner, NamespacedKey victoryId,
			Translatable victoryName, SiegeStatus standardStatus, Translatable standardMessage) {
		if (getSiege(siege.getTown()) != siege || !siege.isLocalGameplayActive() || !siege.isSiegeTypeAvailable()
				|| !completingSieges.add(siege.getUUID()))
			return false;
		try {
			PreSiegeEndEvent event = new PreSiegeEndEvent(siege, winner, victoryId, victoryName);
			Bukkit.getPluginManager().callEvent(event);
			if (event.isCancelled() || getSiege(siege.getTown()) != siege
					|| !siege.getStatus().isActive() || !siege.isSiegeTypeAvailable())
				return false;
			SiegeSide standardWinner = winner;
			winner = event.getSiegeWinner();
			victoryId = event.getCustomVictoryId();
			siege.setCustomVictory(victoryId, event.getCustomVictoryName());
			if (victoryId == null && standardStatus != null && winner == standardWinner) {
				Messaging.sendGlobalMessage(standardMessage);
				siege.setStatus(standardStatus);
				if (winner == SiegeSide.ATTACKERS)
					AttackerWin.attackerWin(siege);
				else
					DefenderWin.defenderWin(siege);
			} else if (victoryId == null) {
				switch (winner) {
					case ATTACKERS -> AttackerTimedWin.attackerTimedWin(siege);
					case DEFENDERS -> DefenderTimedWin.defenderTimedWin(siege);
					case NOBODY -> endSiegeWithNoWinner(siege);
				}
			} else {
				siege.setStatus(switch (winner) {
					case ATTACKERS -> SiegeStatus.ATTACKER_CLOSE_WIN;
					case DEFENDERS -> SiegeStatus.DEFENDER_CLOSE_WIN;
					case NOBODY -> SiegeStatus.UNKNOWN;
				});
				Translatable message = winner == SiegeSide.NOBODY
						? Translatable.of("msg_siege_custom_result", siege.getTranslatedSiegeTypeName(),
								siege.getTown().getName(), event.getCustomVictoryName())
						: Translatable.of("msg_siege_custom_victory", siege.getTranslatedSiegeTypeName(),
								siege.getTown().getName(),
								(winner == SiegeSide.ATTACKERS ? siege.getAttacker() : siege.getDefender()).getName(),
								event.getCustomVictoryName());
				siege.setEndMessage(message.defaultLocale());
				Messaging.sendGlobalMessage(message);
				switch (winner) {
					case ATTACKERS -> AttackerWin.attackerWin(siege);
					case DEFENDERS -> DefenderWin.defenderWin(siege);
					case NOBODY -> endSiegeWithNoWinner(siege);
				}
			}
			return true;
		} finally {
			completingSieges.remove(siege.getUUID());
		}
	}

	/**
	 * End the given siege with no winner
	 * This is useful for drastic situations such as "swa siege remove", or town/nation deletion 
	 * 
	 * @param siege
	 */
	public static void endSiegeWithNoWinner(Siege siege) {
		if (siege.isRemoteControlled())
			return;
		siege.setSiegeWinner(SiegeSide.NOBODY);
		siege.setStatus(SiegeStatus.UNKNOWN);
		SiegeWarSiegeCompletionUtil.setCommonSiegeCompletionValues(siege);
		SiegeWarMoneyUtil.handleWarChest(siege, siege.getAttacker());
		Bukkit.getPluginManager().callEvent(new SiegeCompletedEvent(siege));
	}

	/**
	 * Remove the given siege from the system, and all associate data
	 * Ensure that the siege is ended before calling this method
	 * 
	 * @param siege the siege
	 */
	public static void removeSiege(Siege siege, SiegeRemoveReason reason) {
		if (siege.isRemoteControlled() && siege.getStatus().isActive() && reason == SiegeRemoveReason.ADMIN_COMMAND)
			return;
		//End a local siege if it is not already ended.
		if (siege.isLocalGameplayActive()) {
			try {
				endSiegeWithNoWinner(siege);
			} catch (Exception e) {
				SiegeWar.severe("Problem Ending Siege. Proceeding to Remove."); //Very unlikely. But we catch so that we can proceed to remove
				e.printStackTrace();
			}
		}

		// SiegeRemoveEvent doesn't take a null siegewinner well.
		if (siege.getSiegeWinner() == null)
			siege.setSiegeWinner(SiegeSide.NOBODY);

		//Remove siege from town
		Town town = siege.getTown();
		setSiege(town, false);
		SiegeMetaDataController.removeSiegeMeta(town);
		//Remove siege from collections
		townSiegeMap.remove(town.getUUID());
		siegedTowns.remove(siege.getTown());
		//Save town
		town.save();
		//Call event
		Bukkit.getPluginManager().callEvent(new SiegeRemoveEvent(siege, reason));
	}

	public static void putTownInSiegeMap(Town town, Siege siege) {
		townSiegeMap.put(town.getUUID(), siege);
	}

	public static boolean hasSiege(Town town) {
		return hasSiege(town.getUUID());
	}

	public static boolean hasSiege(UUID uuid) {
		return townSiegeMap.containsKey(uuid);
	}

	public static boolean hasActiveSiege(Town town) {
		return hasSiege(town) && getSiege(town).getStatus().isActive();
	}

	public static boolean hasLocalGameplayActive(Town town) {
		Siege siege = getSiege(town);
		return siege != null && siege.isLocalGameplayActive();
	}

	public static Collection<Town> getSiegedTowns() {
		return Collections.unmodifiableCollection(siegedTowns);
	}

	public static Collection<String> getNamesOfSiegedTowns() {
		Set<String> result = new HashSet<>();
		for(Siege siege: getSieges()) {
			result.add(siege.getTown().getName());
		}
		return result;
	}

	public static Collection<String> getNamesOfActivelySiegedTowns() {
		Set<String> result = new HashSet<>();
		for(Siege siege: getSieges()) {
			if(siege.getStatus().isActive())
				result.add(siege.getTown().getName());
		}
		return result;
	}

	@Nullable
	public static Siege getSiege(Town town) {
		if (hasSiege(town.getUUID()))
			return townSiegeMap.get(town.getUUID());
		return null;
	}

	@Nullable
	public static Siege getSiegeByTownUUID(UUID townUUID) {
		if (hasSiege(townUUID))
			return townSiegeMap.get(townUUID);
		return null;
	}

	/**
	 * Get the active siege at the given player's location
	 * If more than one active siege is found, return the closest one
	 * If no active sieges are found, return null
	 *
	 * @param player Given player
	 * @return active siege at player's location
	 */
	@Nullable
	public static Siege getActiveSiegeAtLocation(Player player) {
		return getActiveSiegeAtLocation(player.getLocation());
	}

	/**
	 * Get the active siege at the given location
	 * If more than one active siege is found, return the closest one
	 * If no active sieges are found, return null
	 *
	 * @param loc Given location
	 * @return active siege at given location
	 */
	@Nullable
	public static Siege getActiveSiegeAtLocation(Location loc) {
		Siege resultSiege = null;
		int distanceToResultSiege = 0;
		int distanceToCandidateSiege = 0;
		for (Siege candidateSiege : getSieges()) {
			if (candidateSiege.isSiegeTypeAvailable() && candidateSiege.isLocalGameplayActive()) {
				Block flagBlock = candidateSiege.getFlagBlock();
				if (flagBlock == null || !flagBlock.getWorld().getName().equals(loc.getWorld().getName()))
					continue;
				distanceToCandidateSiege = SiegeWarDistanceUtil.getDistanceToSiege(loc, candidateSiege);
				if(distanceToCandidateSiege < SiegeWarSettings.getWarSiegeZoneRadiusBlocks()) {
					if(resultSiege == null || distanceToCandidateSiege < distanceToResultSiege) {
						resultSiege = candidateSiege;
						distanceToResultSiege = distanceToCandidateSiege;
					}
				}
			}
		}
		return resultSiege;
	}

	public static void setSiege(Town town, boolean bool) {
		SiegeMetaDataController.setSiege(town, bool);
	}

	public static Set<Player> getPlayersInBannerControlSessions() {
		Set<Player> result = new HashSet<>();
		for (Siege siege : townSiegeMap.values()) {
			result.addAll(siege.getBannerControlSessions().keySet());
		}
		return result;
	}

	/**
	 * Gets a list of towns with an active siege that have a certain nation
	 *
	 * @param nation The nation that the town must be in.
	 * @return The list of towns that are under siege in that nation.
	 */
	public static List<Town> getSiegedTowns(Nation nation) {
		return getSiegedTowns().stream()
				.filter(t -> t.hasNation())
				.filter(t -> getSiege(t).getStatus().isActive())
				.filter(t -> TownyAPI.getInstance().getTownNationOrNull(t).equals(nation))
				.collect(Collectors.toList());


	}

	public static Map<Siege, Town> getActiveOffensiveSieges(Nation nation) {
		Map<Siege, Town> result = new HashMap<>();
		for(Siege siege : SiegeController.getSieges()) {
			if(siege.getStatus().isActive()
				&& siege.getAttacker() == nation) {
					result.put(siege, siege.getTown());
			}
		}
		return result;
	}

	public static int getNumActiveConquestAttackSieges(Nation nation) {
		int result = 0;
		Map<Siege, Town> activeOffensiveSieges = getActiveOffensiveSieges(nation);
		for(Map.Entry<Siege,Town> mapEntry: activeOffensiveSieges.entrySet()) {
			if(mapEntry.getKey().getSiegeType() == SiegeType.CONQUEST) {
				result ++;
			}
		}
		return result;
	}

	public static Map<Siege, Town> getActiveDefensiveSieges(Nation nation) {
		Map<Siege, Town> result = new HashMap<>();
		for(Siege siege : SiegeController.getSieges()) {
			if(siege.getStatus().isActive()) {
				if(siege.getDefender() instanceof Nation) {
					if(siege.getDefender() == nation) {
						//Defender is the given nation
						result.put(siege, siege.getTown());
					}
				} else {
					if(siege.getTown().hasNation()
						&& TownyAPI.getInstance().getTownNationOrNull(siege.getTown()) == nation) {
						//Defender is a town belonging to the given nation
						result.put(siege, siege.getTown());
					}
				}
			}
		}
		return result;
	}

	/**
	 * Start a siege
	 *
	 * @param bannerBlock banner block
	 * @param siegeType the siege type
	 * @param targetTown the target town
	 * @param attacker the attacking government
	 * @param defender the defending government
	 * @param townOfSiegeStarter the town of the siege starter
     * @param siegeStarter the starter of the siege
	 * @param useWarchest true if warchest should be used
	 */
	public static void startSiege(Block bannerBlock,
								   SiegeType siegeType,
								   Town targetTown,
								   Government attacker,
								   Government defender,
								   Town townOfSiegeStarter,
                                   Player siegeStarter,
								   boolean useWarchest) {
		startSiege(bannerBlock, siegeType, targetTown, attacker, defender, townOfSiegeStarter, siegeStarter, useWarchest, null);
	}

	public static void startSiege(SiegeCamp camp) {
		startSiege(camp.getBannerBlock(), camp.getSiegeType(), camp.getTargetTown(), camp.getAttacker(),
				camp.getDefender(), camp.getTownOfSiegeStarter(), camp.getPlayer(), camp.getSiegeType().paysWarChest(), camp);
	}

	private static void startSiege(Block bannerBlock, SiegeType siegeType, Town targetTown, Government attacker,
			Government defender, Town townOfSiegeStarter, Player siegeStarter, boolean useWarchest, SiegeCamp camp) {
		//Create Siege
		SiegeController.newSiege(targetTown);
		Siege siege = SiegeController.getSiege(targetTown);

		//Set values in siege object
		siege.setSiegeType(siegeType);
		if (camp != null) {
			siege.setCustomSiegeTypeId(camp.getCustomSiegeTypeId());
			siege.setCustomData(camp.getCustomData());
			siege.setBattleSessionsRequired(camp.getBattleSessionsRequired());
		}
		siege.setTown(targetTown);
		siege.setAttacker(attacker);
		siege.setDefender(defender);
		siege.setStatus(SiegeStatus.IN_PROGRESS);
		//Add siege balance penalty due to demoralization
		if(siegeType == SiegeType.CONQUEST) {
			int siegeBalancePenalty = SiegeWarNationUtil.getDemoralizationAmount((Nation)attacker);
			if(siegeBalancePenalty != 0) {
				int newSiegeBalance = siege.getSiegeBalance() + siegeBalancePenalty;
				siege.setSiegeBalance(newSiegeBalance);
			}
		}
		siege.setTownPlundered(false);
		siege.setTownInvaded(false);
		siege.setNumberOfBannerControlReversals(0);
		siege.setNumBattleSessionsCompleted(0);
		siege.setFlagLocation(bannerBlock.getLocation());

		SiegeController.setSiege(targetTown, true);
		SiegeController.putTownInSiegeMap(targetTown, siege);


		Translatable startMessage = getGlobalSiegeStartMessage(siege);
		Messaging.sendGlobalMessage(startMessage);

		SiegeWarMoneyUtil.payUpfrontSiegeStartCost(siege);

		//Pay into warchest
		if (useWarchest) {
			siege.setWarChestAmount(SiegeWarMoneyUtil.calculateWarchestCost(targetTown));
			if (TownyEconomyHandler.isActive()) {
				attacker.getAccount().withdraw(siege.getWarChestAmount(), "Siege Warchest Cost.");
				Translatable moneyMessage =
						Translatable.of("msg_siege_war_attack_pay_war_chest",
								attacker.getName(),
								TownyEconomyHandler.getFormattedBalance(siege.getWarChestAmount()));

				TownyMessaging.sendPrefixedNationMessage((Nation)attacker, moneyMessage);
				if(defender instanceof Nation) {
					TownyMessaging.sendPrefixedNationMessage((Nation)defender, moneyMessage);
				} else {
					TownyMessaging.sendPrefixedTownMessage((Town)defender, moneyMessage);
				}
			}
	 	} else {
			siege.setWarChestAmount(0);
		}

		//Save to DB
		SiegeController.saveSiege(siege);

		//Call event
		if (camp == null || camp.isLegacyPlayerEventsEnabled())
			Bukkit.getPluginManager().callEvent(new SiegeWarStartEvent(siege, townOfSiegeStarter, siegeStarter, startMessage.defaultLocale()));
		else
			Bukkit.getPluginManager().callEvent(new SiegeStartedEvent(siege, startMessage));
	}

	public static Translatable getGlobalSiegeStartMessage(Siege siege) {
		if (siege.isCustomSiegeType())
			return Translatable.of("msg_custom_siege_started", siege.getTranslatedSiegeTypeName(),
					siege.getAttacker().getName(), siege.getTown().getName());
		switch (siege.getSiegeType()) {
			case REVOLT:
				return
						Translatable.of("msg_revolt_siege_started",
								siege.getTown().getName(),
								siege.getAttacker().getName()
						);
			default:
			case CONQUEST:
				if (siege.getTown().hasNation()) {
					return
							Translatable.of("msg_conquest_siege_started_nation_town",
									siege.getAttacker().getName(),
									TownyAPI.getInstance().getTownNationOrNull(siege.getTown()).getName(),
									siege.getTown().getName()
							);
				} else {
					return
							Translatable.of("msg_conquest_siege_started_neutral_town",
									siege.getAttacker().getName(),
									siege.getTown().getName()
							);
				}


		}
	}
	
	/**
	 * List of {@link SiegeCamp}s, objects which precede a Siege.
	 */
	public static List<SiegeCamp> getSiegeCamps() {
		return Collections.unmodifiableList(siegeCamps);
	}
	
	/**
	 * Add a {@link SiegeCamp} to the SiegeCamp list.
	 * @param camp {@link SiegeCamp} to add.
	 */
	public static void addSiegeCamp(SiegeCamp camp) {
		siegeCamps.add(camp);
	}
	
	/**
	 * Remove a {@link SiegeCamp} from the SiegeCamp list.
	 * @param camp {@link SiegeCamp} to remove.
	 */
	public static void removeSiegeCamp(SiegeCamp camp) {
		siegeCamps.remove(camp);
	}
	
	/**
	 * Called internally from the StartTYPESiege classes, to begin a Siege,
	 * potentially starting with the SiegeCamp minigame.
	 * 
	 * Note: SiegeCamps are called SiegeAssemblies in the config and ingame lingo.
	 * 
	 * @param player             Player starting the siege using a Banner.
	 * @param bannerBlock        Block which is the Banner.
	 * @param siegeType          SiegeType that the Siege will be.
	 * @param targetTown         Town about to be Sieged.
	 * @param attacker           Government which is attacking the town.
	 * @param defender           Government which is defending the town.
	 * @param townOfSiegeStarter Town of the player who started the siege.
	 * @param townBlock          TownBlock of the Town which is adjacent to the
	 *                           banner.
	 * @throws TownyException if the PreSiegeCampEvent is cancelled or if the
	 *                        SiegeCamp is unable to start.
	 */
	public static void startSiegeCampProcess (Player player,
											  Block bannerBlock,
											  SiegeType siegeType,
											  Town targetTown,
											  Government attacker,
											  Government defender,
											  Town townOfSiegeStarter,
											  TownBlock townBlock) throws TownyException {
		SiegeCamp camp = new SiegeCamp(player, bannerBlock, siegeType, targetTown, attacker, defender, townOfSiegeStarter, townBlock);
		startSiegeCampProcess(camp);
	}

	public static void prepareSiegeCamp(SiegeCamp camp) throws TownyException {
		SiegePrepareEvent event = new SiegePrepareEvent(camp);
		Bukkit.getPluginManager().callEvent(event);
		if (event.isCancelled())
			throw new TownyException(event.getCancellationMessage());
		validateCustomSiegeType(camp);
	}

	private static void validateCustomSiegeType(SiegeCamp camp) throws TownyException {
		if (camp.getCustomSiegeTypeId() == null)
			return;
		SiegeTypeDefinition definition = SiegeTypeRegistry.getDefinition(camp.getCustomSiegeTypeId());
		if (definition == null || !SiegeTypeRegistry.isAvailable(camp.getCustomSiegeTypeId())
				|| definition.getBaseType() != camp.getSiegeType())
			throw new TownyException(Translatable.of("msg_err_custom_siege_type_unavailable", camp.getCustomSiegeTypeId()));
		if (!(camp.getAttacker() instanceof Nation) || camp.getDefender() != camp.getTargetTown())
			throw new IllegalArgumentException("Siege attacker must be a nation and defender must be the target town");
	}

	public static void validatePreparedSiegeCamp(SiegeCamp camp) throws TownyException {
		if (camp.getBannerBlock() == null || !(camp.getBannerBlock().getState() instanceof Banner)
				|| camp.getBannerBlock().getType().name().endsWith("_WALL_BANNER") || camp.getTargetTown() == null)
			throw new IllegalArgumentException("Siege requires a standing banner and target town");
		validateCustomSiegeType(camp);
		Town targetTown = camp.getTargetTown();
		if (targetTown.isRuined())
			throw new TownyException(Translatable.of("msg_err_cannot_start_siege_at_ruined_town"));
		if (hasActiveSiege(targetTown))
			throw new TownyException(Translatable.of("msg_err_cannot_start_siege_due_to_siege_immunity"));
		if (hasSiegeCamp(targetTown))
			throw new TownyException(Translatable.of("msg_err_town_already_has_a_siege_assembly"));
		if (!(camp.getAttacker() instanceof Nation) || camp.getDefender() != targetTown)
			throw new IllegalArgumentException("Siege attacker must be a nation and defender must be the target town");
		if (camp.isLegacyPlayerEventsEnabled() && (camp.getPlayer() == null || camp.getTownOfSiegeStarter() == null
				|| camp.getTownBlock() == null || camp.getTownBlock().getTown() != targetTown))
			throw new TownyException(Translatable.of("msg_err_invalid_siege_starter_context"));
		Resident starter = camp.getPlayer() == null ? null : TownyAPI.getInstance().getResident(camp.getPlayer());
		if (camp.getPlayer() != null && (starter == null || starter.getTownOrNull() != camp.getTownOfSiegeStarter()))
			throw new TownyException(Translatable.of("msg_err_invalid_siege_starter_context"));
		if (camp.isSkipSiegeValidation())
			return;
		if (camp.getPlayer() == null || camp.getTownOfSiegeStarter() == null)
			throw new TownyException(Translatable.of("msg_err_siege_start_requires_player"));
		if ((camp.getSiegeType() == SiegeType.REVOLT && (camp.getTownOfSiegeStarter() != targetTown
						|| camp.getAttacker() != targetTown.getNationOrNull()))
				|| (camp.getSiegeType() == SiegeType.CONQUEST && camp.getAttacker() != camp.getTownOfSiegeStarter().getNationOrNull()))
			throw new TownyException(Translatable.of("msg_err_invalid_siege_starter_context"));
		if (camp.getSiegeType() == SiegeType.CONQUEST && camp.getTownOfSiegeStarter() == targetTown)
			throw new TownyException(Translatable.of("msg_err_siege_war_cannot_attack_own_town"));
		if (!targetTown.isAllowedToWar())
			throw new TownyException(Translatable.of("msg_err_this_town_is_not_allowed_to_be_attacked"));
		if (SiegeWarTownPeacefulnessUtil.isTownPeaceful(camp.getTownOfSiegeStarter()))
			throw new TownyException(Translatable.of("msg_err_cannot_start_siege_as_a_peaceful_town"));
		if (!SiegeWarSettings.doesTodayAllowASiegeToStart())
			throw new TownyException(Translatable.of("msg_err_cannot_start_sieges_today"));
		if (camp.getSiegeType() == SiegeType.REVOLT) {
			SiegeWarMoneyUtil.throwIfTownCannotAffordToStartSiege(targetTown);
			StartRevoltSiege.validateStartSiegeRequest(camp);
		} else {
			if (SiegeWarTownPeacefulnessUtil.isTownPeaceful(targetTown))
				throw new TownyException(Translatable.of("msg_err_this_town_is_not_allowed_to_be_attacked"));
			if (SiegeWarImmunityUtil.isTownSiegeImmune(targetTown))
				throw new TownyException(Translatable.of("msg_err_cannot_start_siege_due_to_siege_immunity"));
			Nation attacker = (Nation) camp.getAttacker();
			SiegeWarMoneyUtil.throwIfNationCannotAffordToStartSiege(attacker, targetTown);
			if (SiegeWarSettings.doesThisNationHaveTooManyActiveSieges(attacker))
				throw new TownyException(Translatable.of("msg_err_siege_war_nation_has_too_many_active_siege_attacks"));
			StartConquestSiege.validateStartSiegeRequest(camp);
		}
	}

	public static void startSiegeCampProcess(SiegeCamp camp) throws TownyException {
		if (camp.isInstanceTakeover())
			return;
		SiegeType preparedType = camp.getSiegeType();
		if (camp.isLegacyPlayerEventsEnabled()) {
			PreSiegeCampEvent event = new PreSiegeCampEvent(camp);
			Bukkit.getPluginManager().callEvent(event);
			if (event.isCancelled())
				throw new TownyException(event.getCancellationMessage());
		}
		if (camp.getSiegeType() != preparedType)
			validatePreparedSiegeCamp(camp);
		validateCustomSiegeType(camp);
		if (hasActiveSiege(camp.getTargetTown()))
			throw new TownyException(Translatable.of("msg_err_cannot_start_siege_due_to_siege_immunity"));
		if (hasSiegeCamp(camp.getTargetTown()))
			throw new TownyException(Translatable.of("msg_err_town_already_has_a_siege_assembly"));
		if (camp.isLegacyPlayerEventsEnabled() && camp.getPlayer() != null || camp.getCustomSiegeTypeId() != null) {
			com.gmail.goosius.siegewar.events.SiegeInstanceTakeoverEvent takeover =
					new com.gmail.goosius.siegewar.events.SiegeInstanceTakeoverEvent(camp);
			Bukkit.getPluginManager().callEvent(takeover);
			if (takeover.isHandled()) {
				camp.markInstanceTakeover();
				return;
			}
			if (SiegeWarSettings.areInstancedSiegesRequired())
				throw new TownyException(Translatable.literal("The siege instance controller is unavailable. Please try again later."));
		}
		if (SiegeWarSettings.areSiegeCampsEnabled() && !camp.isSkipSiegeCamp()) {
			if (camp.getPlayer() == null || camp.getTownOfSiegeStarter() == null)
				throw new TownyException(Translatable.of("msg_err_siege_start_requires_player"));
			// Launch a SiegeCamp, a (by default) 10 minute minigame. If successful the Siege will be initiated in ernest. 
			SiegeController.beginSiegeCamp(camp);
		} else 
			// SiegeCamps are disabled, just do the Siege.
			camp.startSiege();
	}
	
	private static boolean hasSiegeCamp(Town targetTown) {
		for (SiegeCamp camp : getSiegeCamps())
			if (camp.getTargetTown().equals(targetTown))
				return true;
		return false;
	}

	/**
	 * Initiates a {@link SiegeCamp}, leads to a {@link Siege} if successfully camped.
	 * @param camp {@link SiegeCamp} to begin.
	 * @throws TownyException if SiegeCamp is denied.
	 */
	public static void beginSiegeCamp(SiegeCamp camp) throws TownyException {
		// Another SiegeCamp is already present.
		if (SiegeWarDistanceUtil.campTooClose(camp.getBannerBlock().getLocation()))
			throw new TownyException(Translatable.of("msg_err_siegecamp_too_close_to_another_siegecamp"));
		
		// Town initiating the SiegeCamp has a failed SiegeCamp on this 
		// town and not enough time has passed. 
		if (SiegeCampUtil.hasFailedCamp(camp.getTargetTown(), camp.getTownOfSiegeStarter()))
			throw new TownyException(Translatable.of("msg_err_too_soon_since_your_last_siegecamp"));

		Translatable translatable = Translatable.of("attacker_has_begun_a_siegecamp_session", camp.getTownOfSiegeStarter(), camp.getTargetTown(), SiegeWarSettings.getSiegeCampPointsForSuccess(), SiegeWarSettings.getSiegeCampDurationInMinutes());

		// Broadcast a message
		Messaging.sendGlobalMessage(translatable);
		// Add to SiegeCamp list and begin Evaluating this SiegeCamp for success.
		addSiegeCamp(camp);
		SiegeWar.getSiegeWar().getScheduler().run(camp.getBannerBlock().getLocation(), ()-> SiegeCampUtil.evaluateCamp(camp, true));
		// Call event
		Bukkit.getPluginManager().callEvent(new SiegeCampStartEvent(camp, translatable.defaultLocale()));
	}
}
