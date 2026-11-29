package com.earthpol.siege.runtime.paper;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeBattleGeometryTest {
    @Test void captureHasSeparateInclusiveHorizontalAndVerticalLimitsAtTheBannerBlock() {
        assertTrue(NativeBattleGeometry.withinCaptureRadius(-100, 80, -200, -116, 64, -200, 16, false));
        assertFalse(NativeBattleGeometry.withinCaptureRadius(-99.99, 64, -200, -116, 64, -200, 16, false));
        assertFalse(NativeBattleGeometry.withinCaptureRadius(-116, 80.01, -200, -116, 64, -200, 16, false));
    }

    @Test void optionalAltitudeFloorIsHalfABlockBelowTheBanner() {
        assertTrue(NativeBattleGeometry.withinCaptureRadius(-116, 63.5, -200, -116, 64, -200, 16, true));
        assertFalse(NativeBattleGeometry.withinCaptureRadius(-116, 63.49, -200, -116, 64, -200, 16, true));
        assertTrue(NativeBattleGeometry.withinCaptureRadius(-116, 48, -200, -116, 64, -200, 16, false));
    }

    @Test void deathZoneUsesTheHorizontalRadiusOnly() {
        assertTrue(NativeBattleGeometry.withinHorizontalRadius(4, -40, -116, -200, 200));
        assertFalse(NativeBattleGeometry.withinHorizontalRadius(4.01, -40, -116, -200, 200));
    }
}
