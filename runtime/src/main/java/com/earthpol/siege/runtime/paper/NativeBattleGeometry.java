package com.earthpol.siege.runtime.paper;

/** Native SiegeWar measures from the banner block, with a separate vertical capture limit. */
final class NativeBattleGeometry {
    private NativeBattleGeometry() { }

    static boolean withinHorizontalRadius(double x, double z, int bannerX, int bannerZ, double radius) {
        double dx = x - bannerX;
        double dz = z - bannerZ;
        return dx * dx + dz * dz <= radius * radius;
    }

    static boolean withinCaptureRadius(double x, double y, double z, int bannerX, int bannerY, int bannerZ,
                                       double radius, boolean restrictAltitude) {
        double dy = y - bannerY;
        return Math.abs(dy) <= radius && (!restrictAltitude || dy >= -0.5)
                && withinHorizontalRadius(x, z, bannerX, bannerZ, radius);
    }
}
