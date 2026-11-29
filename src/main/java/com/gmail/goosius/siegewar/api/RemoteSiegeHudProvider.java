package com.gmail.goosius.siegewar.api;

import com.gmail.goosius.siegewar.enums.SiegeSide;
import org.bukkit.NamespacedKey;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Read-only SiegeWar HUD integration for a siege played on another server. */
public interface RemoteSiegeHudProvider {
	/** Returns the current immutable view or null. Implementations must use cached data only. */
	View find(UUID townId);

	/** Returns cached town names for command suggestions. */
	default Collection<String> townNames() {
		return List.of();
	}

	enum Phase {
		PROVISIONING, PREPARATION, INTERMISSION, BATTLE, ATTACKER_ABANDON_PENDING, DEFENDER_SURRENDER_PENDING,
		ATTACKER_WIN, DEFENDER_WIN, FINISHED, CANCELED;

		public boolean isActive() {
			return switch (this) {
				case PROVISIONING, PREPARATION, INTERMISSION, BATTLE, ATTACKER_ABANDON_PENDING, DEFENDER_SURRENDER_PENDING -> true;
				case ATTACKER_WIN, DEFENDER_WIN, FINISHED, CANCELED -> false;
			};
		}
	}

	record Details(int pendingBalanceAdjustment, int bannerX, int bannerY, int bannerZ, List<UUID> bannerControllingResidents) {
		public Details {
			bannerControllingResidents = List.copyOf(bannerControllingResidents);
		}
	}

	record View(UUID siegeId, String townName, String attackerName, String defenderName,
				int siegeBalance, int battlesCompleted, int battlesRequired, Phase phase, long warChestMinor,
				SiegeSide bannerSide, int bannerControllers, int attackerPoints, int defenderPoints,
				long battleEndsAtMillis, NamespacedKey siegeTypeId, Details details) {
		public View(UUID siegeId, String townName, String attackerName, String defenderName,
					int siegeBalance, int battlesCompleted, int battlesRequired, Phase phase, long warChestMinor,
					SiegeSide bannerSide, int bannerControllers, int attackerPoints, int defenderPoints,
					long battleEndsAtMillis, NamespacedKey siegeTypeId) {
			this(siegeId, townName, attackerName, defenderName, siegeBalance, battlesCompleted, battlesRequired, phase,
					warChestMinor, bannerSide, bannerControllers, attackerPoints, defenderPoints, battleEndsAtMillis, siegeTypeId, null);
		}

		public View(UUID siegeId, String townName, String attackerName, String defenderName,
					int siegeBalance, int battlesCompleted, int battlesRequired, Phase phase, long warChestMinor,
					SiegeSide bannerSide, int bannerControllers, int attackerPoints, int defenderPoints,
					long battleEndsAtMillis) {
			this(siegeId, townName, attackerName, defenderName, siegeBalance, battlesCompleted, battlesRequired, phase,
					warChestMinor, bannerSide, bannerControllers, attackerPoints, defenderPoints, battleEndsAtMillis,
					new NamespacedKey("siegewar", "conquest"));
		}

		public long battleTimeRemainingMillis(long now) {
			return switch (phase) {
				case BATTLE, ATTACKER_ABANDON_PENDING, DEFENDER_SURRENDER_PENDING -> Math.max(0, battleEndsAtMillis - now);
				default -> 0;
			};
		}

		public String formattedAttackerPoints() {
			return attackerPoints == 0 ? "0" : "+" + attackerPoints;
		}

		public String formattedDefenderPoints() {
			return defenderPoints == 0 ? "0" : "-" + defenderPoints;
		}
	}
}
