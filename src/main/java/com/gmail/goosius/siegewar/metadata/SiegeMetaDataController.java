package com.gmail.goosius.siegewar.metadata;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.jetbrains.annotations.Nullable;
import org.bukkit.NamespacedKey;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import com.gmail.goosius.siegewar.SiegeWar;
import com.gmail.goosius.siegewar.enums.SiegeSide;
import com.gmail.goosius.siegewar.objects.Siege;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.Translatable;
import com.palmergames.bukkit.towny.object.metadata.BooleanDataField;
import com.palmergames.bukkit.towny.object.metadata.DecimalDataField;
import com.palmergames.bukkit.towny.object.metadata.IntegerDataField;
import com.palmergames.bukkit.towny.object.metadata.StringDataField;
import com.palmergames.bukkit.towny.utils.MetaDataUtil;

/**
 * 
 * 
 * @author LlmDl
 *
 */
public class SiegeMetaDataController {

	@SuppressWarnings("unused")
	private SiegeWar plugin;
	private static BooleanDataField hasSiege = new BooleanDataField("siegewar_hasSiege", false);

	private static StringDataField siegeName = new StringDataField("siegewar_name", "");
	private static StringDataField siegeNationUUID = new StringDataField("siegewar_nationUUID", "");

	private static StringDataField siegeTownUUID = new StringDataField("siegewar_townUUID", "");
	private static StringDataField siegeAttackerUUID = new StringDataField("siegewar_attackerUUID", "");
	private static StringDataField siegeDefenderUUID = new StringDataField("siegewar_defenderUUID", "");
	private static StringDataField siegeAttackerName = new StringDataField("siegewar_attackerName", "");
	private static StringDataField siegeDefenderName = new StringDataField("siegewar_defenderName", "");
	
	private static StringDataField siegeFlagLocation = new StringDataField("siegewar_flagLocation", "");
	private static StringDataField siegeStatus = new StringDataField("siegewar_status", "");
	private static StringDataField siegeType = new StringDataField("siegewar_type", "");
	//In metadata, siegeBalance still uses the old name of points
	private static IntegerDataField siegeBalance = new IntegerDataField("siegewar_points", 0);
	private static IntegerDataField attackerBattlePoints = new IntegerDataField("siegewar_attackerBattlePoints", 0);
	private static IntegerDataField defenderBattlePoints = new IntegerDataField("siegewar_defenderBattlePoints", 0);
	
	private static DecimalDataField siegeWarChestAmount = new DecimalDataField("siegewar_warChestAmount", 0.0);
	private static BooleanDataField townPlundered = new BooleanDataField("siegewar_townPlundered", false);
	private static BooleanDataField townInvaded = new BooleanDataField("siegewar_townInvaded", false);
	private static IntegerDataField numBattleSessionsCompleted = new IntegerDataField("siegewar_numBattleSessionsCompleted", 0);
	private static StringDataField siegeUUID = new StringDataField("siegewar_siegeUUID", "");
	private static DecimalDataField siegeStartedAtMillis = new DecimalDataField("siegewar_startedAtMillis", 0.0);
	private static DecimalDataField siegeEndedAtMillis = new DecimalDataField("siegewar_endedAtMillis", 0.0);
	private static final BooleanDataField playerSideOverridesEnabled = new BooleanDataField("siegewar_playerSideOverridesEnabled", false);
	private static final StringDataField playerSideOverrides = new StringDataField("siegewar_playerSideOverrides", "");
	private static final StringDataField customSiegeTypeId = new StringDataField("siegewar_customTypeId", "");
	private static final StringDataField customData = new StringDataField("siegewar_customData", "");
	private static final IntegerDataField battleSessionsRequired = new IntegerDataField("siegewar_battleSessionsRequired", 0);
	private static final StringDataField customVictoryId = new StringDataField("siegewar_customVictoryId", "");
	private static final StringDataField customVictoryName = new StringDataField("siegewar_customVictoryName", "");
	private static final BooleanDataField remoteControlled = new BooleanDataField("siegewar_remoteControlled", false);
	private static final StringDataField remoteOutcomeId = new StringDataField("siegewar_remoteOutcomeId", "");
	private static final Gson gson = new Gson();
	
	public SiegeMetaDataController(SiegeWar plugin) {
		this.plugin = plugin;
	}

	public static boolean hasSiege(Town town) {
		BooleanDataField bdf = (BooleanDataField) hasSiege.clone();
		if (town.hasMeta(bdf.getKey())) {
			return MetaDataUtil.getBoolean(town, bdf);
		}
		return false;
	}
	
	public static void setSiege(Town town, boolean bool) {
		BooleanDataField bdf = (BooleanDataField) hasSiege.clone();
		if (town.hasMeta(bdf.getKey()))
			MetaDataUtil.setBoolean(town, bdf, bool, true);
		else
			town.addMetaData(new BooleanDataField("siegewar_hasSiege", bool));
	}

	public static boolean isRemoteControlled(Town town) {
		return town.hasMeta(remoteControlled.getKey()) && MetaDataUtil.getBoolean(town, remoteControlled);
	}

	@Nullable
	public static UUID getRemoteOutcomeId(Town town) {
		if (!town.hasMeta(remoteOutcomeId.getKey()))
			return null;
		return UUID.fromString(MetaDataUtil.getString(town, remoteOutcomeId));
	}

	/**
	 * Write the remote-owned native record as one Towny save, with any immunity values
	 * already staged in the town. Towny queues a snapshot of the metadata when saving.
	 */
	public static void saveRemoteConquest(Siege siege) {
		Town town = siege.getTown();
		var flag = siege.getFlagLocation();
		MetaDataUtil.setBoolean(town, hasSiege, true, false);
		MetaDataUtil.setBoolean(town, remoteControlled, true, false);
		MetaDataUtil.setString(town, siegeUUID, siege.getUUID().toString(), false);
		MetaDataUtil.setDouble(town, siegeStartedAtMillis, siege.getStartedAtMillis(), false);
		MetaDataUtil.setDouble(town, siegeEndedAtMillis, siege.getEndedAtMillis(), false);
		MetaDataUtil.setString(town, siegeTownUUID, town.getUUID().toString(), false);
		MetaDataUtil.setString(town, siegeAttackerUUID, siege.getAttacker().getUUID().toString(), false);
		MetaDataUtil.setString(town, siegeDefenderUUID, siege.getDefender().getUUID().toString(), false);
		MetaDataUtil.setString(town, siegeAttackerName, siege.getAttackerName(), false);
		MetaDataUtil.setString(town, siegeDefenderName, siege.getDefenderName(), false);
		MetaDataUtil.setString(town, siegeFlagLocation,
				flag.getWorld().getName() + "!" + flag.getX() + "!" + flag.getY() + "!" + flag.getZ(), false);
		MetaDataUtil.setString(town, siegeType, siege.getSiegeType().toString(), false);
		setCustomSiegeTypeId(town, siege.getCustomSiegeTypeId());
		setCustomVictory(town, siege.getCustomVictoryId(), siege.getCustomVictoryName());
		MetaDataUtil.setString(town, siegeStatus, siege.getStatus().toString(), false);
		MetaDataUtil.setInt(town, siegeBalance, siege.getSiegeBalance(), false);
		MetaDataUtil.setInt(town, attackerBattlePoints, siege.getAttackerBattlePoints(), false);
		MetaDataUtil.setInt(town, defenderBattlePoints, siege.getDefenderBattlePoints(), false);
		MetaDataUtil.setInt(town, numBattleSessionsCompleted, siege.getNumBattleSessionsCompleted(), false);
		setBattleSessionsRequired(town, siege.getBattleSessionsRequiredOverride());
		MetaDataUtil.setDouble(town, siegeWarChestAmount, siege.getWarChestAmount(), false);
		MetaDataUtil.setBoolean(town, townPlundered, siege.isTownPlundered(), false);
		MetaDataUtil.setBoolean(town, townInvaded, siege.isTownInvaded(), false);
		setCustomData(town, siege.getCustomData());
		setPlayerSideOverrides(town, siege.isPlayerSideOverridesEnabled(), siege.getPlayerSideOverrides());
		if (siege.getRemoteOutcomeId() != null)
			MetaDataUtil.setString(town, remoteOutcomeId, siege.getRemoteOutcomeId().toString(), false);
		else if (town.hasMeta(remoteOutcomeId.getKey()))
			town.removeMetaData(remoteOutcomeId, false);
		town.save();
	}

	@Nullable
	public static String getAttackerUUID(Town town) {
		StringDataField sdf = (StringDataField) siegeAttackerUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}

	public static void setAttackerUUID(Town town, String uuid) {
		StringDataField sdf = (StringDataField) siegeAttackerUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, uuid, true);
		else
			town.addMetaData(new StringDataField("siegewar_attackerUUID", uuid));
	}

	@Nullable
	public static String getAttackerName(Town town) {
		StringDataField sdf = (StringDataField) siegeAttackerName.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}

	public static void setAttackerName(Town town, String name) {
		StringDataField sdf = (StringDataField) siegeAttackerName.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, name, true);
		else
			town.addMetaData(new StringDataField("siegewar_attackerName", name));
	}

	@Nullable
	public static String getDefenderUUID(Town town) {
		StringDataField sdf = (StringDataField) siegeDefenderUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}

	public static void setDefenderUUID(Town town, String uuid) {
		StringDataField sdf = (StringDataField) siegeDefenderUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, uuid, true);
		else
			town.addMetaData(new StringDataField("siegewar_defenderUUID", uuid));
	}

	@Nullable
	public static String getDefenderName(Town town) {
		StringDataField sdf = (StringDataField) siegeDefenderName.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}

	public static void setDefenderName(Town town, String name) {
		StringDataField sdf = (StringDataField) siegeDefenderName.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, name, true);
		else
			town.addMetaData(new StringDataField("siegewar_defenderName", name));
	}
	
	public static void setTownUUID(Town town, String uuid) {
		StringDataField sdf = (StringDataField) siegeTownUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, uuid, true);
		else
			town.addMetaData(new StringDataField("siegewar_townUUID", uuid));
	}

	@Nullable
	public static String getFlagLocation(Town town) {
		StringDataField sdf = (StringDataField) siegeFlagLocation.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}
	
	public static void setFlagLocation(Town town, String loc) {
		StringDataField sdf = (StringDataField) siegeFlagLocation.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, loc, true);
		else
			town.addMetaData(new StringDataField("siegewar_flagLocation", loc));
	}
	
	@Nullable
	public static String getSiegeStatus(Town town) {
		StringDataField sdf = (StringDataField) siegeStatus.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}
	
	public static void setSiegeStatus(Town town, String status) {
		StringDataField sdf = (StringDataField) siegeStatus.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, status, true);
		else
			town.addMetaData(new StringDataField("siegewar_status", status));
	}

	@Nullable
	public static String getSiegeType(Town town) {
		StringDataField sdf = (StringDataField) siegeType.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}

	public static void setSiegeType(Town town, String status) {
		StringDataField sdf = (StringDataField) siegeType.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, status, true);
		else
			town.addMetaData(new StringDataField("siegewar_type", status));
	}

	public static int getSiegeBalance(Town town) {
		IntegerDataField idf = (IntegerDataField) siegeBalance.clone();
		if (town.hasMeta(idf.getKey()))
			return MetaDataUtil.getInt(town, idf);
		return 0;
	}

	public static int getAttackerBattlePoints(Town town) {
		IntegerDataField idf = (IntegerDataField) attackerBattlePoints.clone();
		if (town.hasMeta(idf.getKey()))
			return MetaDataUtil.getInt(town, idf);
		return 0;		
	}

	public static int getDefenderBattlePoints(Town town) {
		IntegerDataField idf = (IntegerDataField) defenderBattlePoints.clone();
		if (town.hasMeta(idf.getKey()))
			return MetaDataUtil.getInt(town, idf);
		return 0;		
	}

	public static void setSiegeBalance(Town town, int num) {
		IntegerDataField idf = (IntegerDataField) siegeBalance.clone();
		if (town.hasMeta(idf.getKey()))
			MetaDataUtil.setInt(town, idf, num, true);
		else
			town.addMetaData(new IntegerDataField("siegewar_points", num));
	}

	public static void setAttackerBattlePoints(Town town, int num) {
		IntegerDataField idf = (IntegerDataField) attackerBattlePoints.clone();
		if (town.hasMeta(idf.getKey()))
			MetaDataUtil.setInt(town, idf, num, true);
		else
			town.addMetaData(new IntegerDataField("siegewar_attackerBattlePoints", num));
	}

	public static void setDefenderBattlePoints(Town town, int num) {
		IntegerDataField idf = (IntegerDataField) defenderBattlePoints.clone();
		if (town.hasMeta(idf.getKey()))
			MetaDataUtil.setInt(town, idf, num, true);
		else
			town.addMetaData(new IntegerDataField("siegewar_defenderBattlePoints", num));
	}

	public static double getWarChestAmount(Town town) {
		DecimalDataField ddf = (DecimalDataField) siegeWarChestAmount.clone();
		if (town.hasMeta(ddf.getKey()))
			return MetaDataUtil.getDouble(town, ddf);
		return 0.0;
	}
	
	public static void setWarChestAmount(Town town, double num) {
		DecimalDataField ddf = (DecimalDataField) siegeWarChestAmount.clone();
		if (town.hasMeta(ddf.getKey()))
			MetaDataUtil.setDouble(town, ddf, num, true);
		else
			town.addMetaData(new DecimalDataField("siegewar_warChestAmount", num));
	}
	
	public static boolean townPlundered(Town town) {
		BooleanDataField bdf = (BooleanDataField) townPlundered.clone();
		if (town.hasMeta(bdf.getKey()))
			return MetaDataUtil.getBoolean(town, bdf);
		return false;
	}
	
	public static void setTownPlundered(Town town, boolean bool) {
		BooleanDataField bdf = (BooleanDataField) townPlundered.clone();
		if (town.hasMeta(bdf.getKey()))
			MetaDataUtil.setBoolean(town, bdf, bool, true);
		else
			town.addMetaData(new BooleanDataField("siegewar_townPlundered", bool));
	}
	
	public static boolean townInvaded(Town town) {
		BooleanDataField bdf = (BooleanDataField) townInvaded.clone();
		if (town.hasMeta(bdf.getKey()))
			return MetaDataUtil.getBoolean(town, bdf);
		return false;
	}
	
	public static void setTownInvaded(Town town, boolean bool) {
		BooleanDataField bdf = (BooleanDataField) townInvaded.clone();
		if (town.hasMeta(bdf.getKey()))
			MetaDataUtil.setBoolean(town, bdf, bool, true);
		else
			town.addMetaData(new BooleanDataField("siegewar_townInvaded", bool));
	}

	public static int getNumBattleSessionsCompleted(Town town) {
		IntegerDataField idf = (IntegerDataField) numBattleSessionsCompleted.clone();
		if (town.hasMeta(idf.getKey()))
			return MetaDataUtil.getInt(town, idf);
		return 0;
	}

	public static void setNumBattleSessionsCompleted(Town town, int num) {
		IntegerDataField idf = (IntegerDataField) numBattleSessionsCompleted.clone();
		if (town.hasMeta(idf.getKey()))
			MetaDataUtil.setInt(town, idf, num, true);
		else
			town.addMetaData(new IntegerDataField("siegewar_numBattleSessionsCompleted", num));
	}

	public static boolean hasSiegeUUID(Town town) {
		return town.hasMeta(siegeUUID.getKey());
	}

	@Nullable
	public static String getSiegeUUID(Town town) {
		StringDataField sdf = (StringDataField) siegeUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			return MetaDataUtil.getString(town, sdf);
		return null;
	}

	public static void setSiegeUUID(Town town, String uuid) {
		StringDataField sdf = (StringDataField) siegeUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			MetaDataUtil.setString(town, sdf, uuid, true);
		else
			town.addMetaData(new StringDataField("siegewar_siegeUUID", uuid));
	}

	public static long getSiegeStartedAtMillis(Town town) {
		DecimalDataField ddf = (DecimalDataField) siegeStartedAtMillis.clone();
		if (town.hasMeta(ddf.getKey()))
			return (long) MetaDataUtil.getDouble(town, ddf);
		return 0L;
	}

	public static void setSiegeStartedAtMillis(Town town, long millis) {
		DecimalDataField ddf = (DecimalDataField) siegeStartedAtMillis.clone();
		if (town.hasMeta(ddf.getKey()))
			MetaDataUtil.setDouble(town, ddf, (double) millis, true);
		else
			town.addMetaData(new DecimalDataField("siegewar_startedAtMillis", (double) millis));
	}

	public static long getSiegeEndedAtMillis(Town town) {
		DecimalDataField ddf = (DecimalDataField) siegeEndedAtMillis.clone();
		if (town.hasMeta(ddf.getKey()))
			return (long) MetaDataUtil.getDouble(town, ddf);
		return 0L;
	}

	public static void setSiegeEndedAtMillis(Town town, long millis) {
		DecimalDataField ddf = (DecimalDataField) siegeEndedAtMillis.clone();
		if (town.hasMeta(ddf.getKey()))
			MetaDataUtil.setDouble(town, ddf, (double) millis, true);
		else
			town.addMetaData(new DecimalDataField("siegewar_endedAtMillis", (double) millis));
	}

	public static boolean isPlayerSideOverridesEnabled(Town town) {
		return town.hasMeta(playerSideOverridesEnabled.getKey()) && MetaDataUtil.getBoolean(town, playerSideOverridesEnabled);
	}

	public static Map<UUID, SiegeSide> getPlayerSideOverrides(Town town) {
		Map<UUID, SiegeSide> overrides = new HashMap<>();
		if (!town.hasMeta(playerSideOverrides.getKey()))
			return overrides;
		String stored = MetaDataUtil.getString(town, playerSideOverrides);
		if (stored.isEmpty())
			return overrides;
		for (String entry : stored.split(";")) {
			String[] parts = entry.split("=", 2);
			if (parts.length != 2)
				throw new IllegalArgumentException("Invalid siege player side override for town " + town.getName());
			overrides.put(UUID.fromString(parts[0]), SiegeSide.valueOf(parts[1]));
		}
		return overrides;
	}

	public static void setPlayerSideOverrides(Town town, boolean enabled, Map<UUID, SiegeSide> overrides) {
		MetaDataUtil.setBoolean(town, playerSideOverridesEnabled, enabled, false);
		String stored = overrides.entrySet().stream().sorted(Map.Entry.comparingByKey())
				.map(entry -> entry.getKey() + "=" + entry.getValue().name()).collect(Collectors.joining(";"));
		MetaDataUtil.setString(town, playerSideOverrides, stored, false);
	}

	public static void removeSiegeMeta (Town town) {
		town.removeMetaData(remoteControlled, false);
		town.removeMetaData(remoteOutcomeId, false);
		if (town.hasMeta(battleSessionsRequired.getKey()))
			town.removeMetaData(battleSessionsRequired);
		if (town.hasMeta(customVictoryId.getKey()))
			town.removeMetaData(customVictoryId);
		if (town.hasMeta(customVictoryName.getKey()))
			town.removeMetaData(customVictoryName);
		if (town.hasMeta(customSiegeTypeId.getKey()))
			town.removeMetaData(customSiegeTypeId);
		if (town.hasMeta(customData.getKey()))
			town.removeMetaData(customData);
		if (town.hasMeta(playerSideOverridesEnabled.getKey()))
			town.removeMetaData(playerSideOverridesEnabled);
		if (town.hasMeta(playerSideOverrides.getKey()))
			town.removeMetaData(playerSideOverrides);
		StringDataField sdf = (StringDataField) siegeName.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);

		sdf = (StringDataField) siegeType.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeAttackerUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeDefenderUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeAttackerName.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeDefenderName.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);

		sdf = (StringDataField) siegeNationUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeTownUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeFlagLocation.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);
		sdf = (StringDataField) siegeStatus.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);

		sdf = (StringDataField) siegeUUID.clone();
		if (town.hasMeta(sdf.getKey()))
			town.removeMetaData(sdf);

		IntegerDataField idf = (IntegerDataField) siegeBalance.clone();
		if (town.hasMeta(idf.getKey()))
			town.removeMetaData(idf);
		idf = (IntegerDataField) attackerBattlePoints.clone();
		if (town.hasMeta(idf.getKey()))
			town.removeMetaData(idf);
		idf = (IntegerDataField) defenderBattlePoints.clone();
		if (town.hasMeta(idf.getKey()))
			town.removeMetaData(idf);

		DecimalDataField ddf = (DecimalDataField) siegeWarChestAmount.clone();
		if (town.hasMeta(ddf.getKey()))
			town.removeMetaData(ddf);
		ddf = (DecimalDataField) siegeStartedAtMillis.clone();
		if (town.hasMeta(ddf.getKey()))
			town.removeMetaData(ddf);
		ddf = (DecimalDataField) siegeEndedAtMillis.clone();
		if (town.hasMeta(ddf.getKey()))
			town.removeMetaData(ddf);

		BooleanDataField bdf = (BooleanDataField) townPlundered.clone();
		if (town.hasMeta(bdf.getKey()))
			town.removeMetaData(bdf);
		bdf = (BooleanDataField) townInvaded.clone();
		if (town.hasMeta(bdf.getKey()))
			town.removeMetaData(bdf);
		bdf = (BooleanDataField) hasSiege.clone();
		if (town.hasMeta(bdf.getKey()))
			town.removeMetaData(bdf);

		idf = (IntegerDataField) numBattleSessionsCompleted.clone();
		if (town.hasMeta(idf.getKey()))
			town.removeMetaData(idf);
	}

	public static NamespacedKey getCustomSiegeTypeId(Town town) {
		if (!town.hasMeta(customSiegeTypeId.getKey()))
			return null;
		String stored = MetaDataUtil.getString(town, customSiegeTypeId);
		NamespacedKey id = NamespacedKey.fromString(stored);
		if (id == null)
			throw new IllegalArgumentException("Invalid custom siege type for town " + town.getName());
		return id;
	}

	public static Integer getBattleSessionsRequired(Town town) {
		return town.hasMeta(battleSessionsRequired.getKey()) ? MetaDataUtil.getInt(town, battleSessionsRequired) : null;
	}

	public static void setBattleSessionsRequired(Town town, Integer sessions) {
		if (sessions != null) {
			if (sessions <= 0)
				throw new IllegalArgumentException("Required battle sessions must be positive");
			MetaDataUtil.setInt(town, battleSessionsRequired, sessions, false);
		} else if (town.hasMeta(battleSessionsRequired.getKey()))
			town.removeMetaData(battleSessionsRequired);
	}

	public static NamespacedKey getCustomVictoryId(Town town) {
		if (!town.hasMeta(customVictoryId.getKey()))
			return null;
		NamespacedKey id = NamespacedKey.fromString(MetaDataUtil.getString(town, customVictoryId));
		if (id == null)
			throw new IllegalArgumentException("Invalid custom victory for town " + town.getName());
		return id;
	}

	public static String getCustomVictoryName(Town town) {
		return MetaDataUtil.getString(town, customVictoryName);
	}

	public static void setCustomVictory(Town town, NamespacedKey id, Translatable name) {
		if (id != null) {
			String displayName = name.defaultLocale();
			MetaDataUtil.setString(town, customVictoryId, id.toString(), false);
			MetaDataUtil.setString(town, customVictoryName, displayName, false);
		} else {
			if (town.hasMeta(customVictoryId.getKey()))
				town.removeMetaData(customVictoryId, false);
			if (town.hasMeta(customVictoryName.getKey()))
				town.removeMetaData(customVictoryName, false);
		}
	}

	public static void setCustomSiegeTypeId(Town town, NamespacedKey id) {
		if (id != null)
			MetaDataUtil.setString(town, customSiegeTypeId, id.toString(), false);
		else if (town.hasMeta(customSiegeTypeId.getKey()))
			town.removeMetaData(customSiegeTypeId, false);
	}

	public static Map<String, String> getCustomData(Town town) {
		if (!town.hasMeta(customData.getKey()))
			return Map.of();
		Map<String, String> data = gson.fromJson(MetaDataUtil.getString(town, customData),
				new TypeToken<Map<String, String>>() {}.getType());
		return Map.copyOf(data);
	}

	public static void setCustomData(Town town, Map<String, String> data) {
		if (!data.isEmpty())
			MetaDataUtil.setString(town, customData, gson.toJson(data), false);
		else if (town.hasMeta(customData.getKey()))
			town.removeMetaData(customData);
	}
	
}
