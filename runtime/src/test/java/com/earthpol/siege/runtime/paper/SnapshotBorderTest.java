package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.control.Protocol;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SnapshotBorderTest {
    @Test void exactBorderUsesLogicalSquareRatherThanMcaPaddingOrOldConfiguredSize() {
        var bounds=new Protocol.Bounds(UUID.randomUUID(),-1537,-64,-1025,2048,384,2048);
        var border=InstanceManager.snapshotBorder(bounds,-513,-1,512);
        assertEquals(-513,border.centerX());
        assertEquals(-1,border.centerZ());
        assertEquals(2048,border.size());
        assertEquals(bounds.minX(),border.centerX()-border.size()/2);
        assertEquals(bounds.minX()+bounds.sizeX(),border.centerX()+border.size()/2);
        assertEquals(bounds.minZ(),border.centerZ()-border.size()/2);
        assertEquals(bounds.minZ()+bounds.sizeZ(),border.centerZ()+border.size()/2);
    }

    @Test void legacyLocalWorldRetainsConfiguredBorderWithoutSnapshotBounds() {
        assertEquals(new InstanceManager.Border(-512.5,-.5,512),InstanceManager.snapshotBorder(null,-513,-1,512));
    }
}
