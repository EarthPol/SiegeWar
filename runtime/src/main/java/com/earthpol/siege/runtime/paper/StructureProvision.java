package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.runtime.core.SiegeEngine;

import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

/** Already authenticated assignment and downloaded declaration artifact. Bounds are inclusive. */
public record StructureProvision(UUID siegeId, UUID snapshotId, SiegeEngine.Rules rules, Path artifact,
                                 String sha256, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                 int bannerX, int bannerY, int bannerZ, double captureRadius,
                                 double minimumHeightOffset, double worldSize) {
    public StructureProvision {
        Objects.requireNonNull(siegeId, "siegeId");
        Objects.requireNonNull(snapshotId, "snapshotId");
        Objects.requireNonNull(rules, "rules");
        Objects.requireNonNull(artifact, "artifact");
        if (sha256 == null || !sha256.matches("[0-9a-f]{64}") || minX > maxX || minY > maxY || minZ > maxZ
                || bannerX < minX || bannerX > maxX || bannerY < minY || bannerY > maxY
                || bannerZ < minZ || bannerZ > maxZ)
            throw new IllegalArgumentException("Invalid structure manifest");
    }

    public long volume() {
        return Math.multiplyExact(Math.multiplyExact((long) maxX - minX + 1, (long) maxY - minY + 1),
                (long) maxZ - minZ + 1);
    }
}
