package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.runtime.core.SiegeEngine;
import com.earthpol.siege.runtime.core.NativeBattleRules;
import com.earthpol.siege.runtime.core.NativeCombatRules;

import java.util.UUID;

/** World metadata and the immutable core checkpoint are persisted together. */
public record InstanceRecord(UUID instanceId, String snapshotName, String snapshotHash,
                             String worldName, int bannerX, int bannerY, int bannerZ,
                             double captureRadius, double minimumHeightOffset,
                             double worldSize, Provisioning provisioning, SiegeEngine.State state,
                             UUID cleanupOutcomeId, long cleanupEpoch, String retirementReceipt,
                             NativeBattleRules nativeBattleRules, Protocol.VictoryDecision victoryDecision,
                             NativeCombatRules nativeCombatRules) {
    public enum Provisioning { PROVISIONING, FAILED, READY, CANCELLED, DELETION_PENDING, DELETED }

    public InstanceRecord(UUID instanceId, String snapshotName, String snapshotHash, String worldName,
                          int bannerX, int bannerY, int bannerZ, double captureRadius, double minimumHeightOffset,
                          double worldSize, Provisioning provisioning, SiegeEngine.State state) {
        this(instanceId, snapshotName, snapshotHash, worldName, bannerX, bannerY, bannerZ, captureRadius,
                minimumHeightOffset, worldSize, provisioning, state, null, 0, null, null);
    }

    public InstanceRecord(UUID instanceId, String snapshotName, String snapshotHash,
                          String worldName, int bannerX, int bannerY, int bannerZ,
                          double captureRadius, double minimumHeightOffset,
                          double worldSize, Provisioning provisioning, SiegeEngine.State state,
                          UUID cleanupOutcomeId, long cleanupEpoch, String retirementReceipt) {
        this(instanceId, snapshotName, snapshotHash, worldName, bannerX, bannerY, bannerZ, captureRadius,
                minimumHeightOffset, worldSize, provisioning, state, cleanupOutcomeId, cleanupEpoch, retirementReceipt, null);
    }

    public InstanceRecord(UUID instanceId, String snapshotName, String snapshotHash,
                          String worldName, int bannerX, int bannerY, int bannerZ,
                          double captureRadius, double minimumHeightOffset, double worldSize, Provisioning provisioning,
                          SiegeEngine.State state, UUID cleanupOutcomeId, long cleanupEpoch,
                          String retirementReceipt, NativeBattleRules nativeBattleRules) {
        this(instanceId, snapshotName, snapshotHash, worldName, bannerX, bannerY, bannerZ, captureRadius,
                minimumHeightOffset, worldSize, provisioning, state, cleanupOutcomeId, cleanupEpoch, retirementReceipt, nativeBattleRules, null);
    }

    public InstanceRecord(UUID instanceId, String snapshotName, String snapshotHash, String worldName,
                          int bannerX, int bannerY, int bannerZ, double captureRadius, double minimumHeightOffset,
                          double worldSize, Provisioning provisioning, SiegeEngine.State state,
                          UUID cleanupOutcomeId, long cleanupEpoch, String retirementReceipt,
                          NativeBattleRules nativeBattleRules, Protocol.VictoryDecision victoryDecision) {
        this(instanceId, snapshotName, snapshotHash, worldName, bannerX, bannerY, bannerZ, captureRadius,
                minimumHeightOffset, worldSize, provisioning, state, cleanupOutcomeId, cleanupEpoch, retirementReceipt,
                nativeBattleRules, victoryDecision, null);
    }

    public InstanceRecord {
        if (instanceId == null || snapshotName == null || snapshotHash == null || state == null
                || worldName == null || provisioning == null
                || !instanceId.equals(state.spec().siegeId())
                || !worldName.equals("siege_" + instanceId)
                || !Double.isFinite(captureRadius) || captureRadius <= 0
                || !Double.isFinite(minimumHeightOffset)
                || !Double.isFinite(worldSize) || worldSize < captureRadius * 2 + 2) {
            throw new IllegalArgumentException("Invalid instance checkpoint");
        }
        if ((provisioning == Provisioning.DELETION_PENDING || provisioning == Provisioning.DELETED)
                && (state.phase() != SiegeEngine.Phase.RETURN_ONLY || cleanupOutcomeId == null || cleanupEpoch <= 0
                || provisioning == Provisioning.DELETED && (retirementReceipt == null || retirementReceipt.isBlank())))
            throw new IllegalArgumentException("Deletion requires a terminal instance and cleanup identity");
        if (provisioning == Provisioning.CANCELLED && (state.phase() != SiegeEngine.Phase.RETURN_ONLY
                || state.cancellationId() == null && (victoryDecision == null || !victoryDecision.immediate())))
            throw new IllegalArgumentException("Unloaded instance requires a sealed terminal checkpoint");
        if (victoryDecision != null && (state.cancellationId() != null
                || victoryDecision.immediate() && state.phase() != SiegeEngine.Phase.RETURN_ONLY))
            throw new IllegalArgumentException("Victory decision conflicts with its sealed checkpoint");
        if (nativeCombatRules != null && nativeBattleRules == null)
            throw new IllegalArgumentException("Native combat rules require native battle geometry");
    }
}
