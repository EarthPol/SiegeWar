package com.earthpol.siege.storage;

import com.earthpol.siege.transfer.paper.DurabilityAdapter.Boundary;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CanvasCheckpointPlanTest {
    @Test void onlyAnUnchangedFrozenDrainImmediatelyAfterItsOwnBeforeProofMayReuseWorldSerialization() {
        UUID player=UUID.randomUUID(),transfer=UUID.randomUUID();
        var before=new CanvasStorageProvider.Last(Boundary.SOURCE_BEFORE,player,transfer);
        assertTrue(CanvasStorageProvider.playerOnly(Boundary.SOURCE_DRAINED,player,transfer,true,before));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_DRAINED,player,transfer,false,before));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_DRAINED,player,UUID.randomUUID(),true,before));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_DRAINED,UUID.randomUUID(),transfer,true,before));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_DRAINED,player,transfer,true,null));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_DRAINED,player,transfer,true,
                new CanvasStorageProvider.Last(Boundary.DESTINATION_STAGED,player,transfer)));
        for(Boundary boundary:Boundary.values())if(boundary!=Boundary.SOURCE_DRAINED)
            assertFalse(CanvasStorageProvider.playerOnly(boundary,player,transfer,true,before));
    }
    @Test void stagedDestinationProofIsKeptPerPlayerAcrossInterleavedActivations() {
        UUID alice=UUID.randomUUID(),bob=UUID.randomUUID(),aliceTransfer=UUID.randomUUID(),bobTransfer=UUID.randomUUID();
        Map<UUID,CanvasStorageProvider.Last> last=new HashMap<>();
        last.put(alice,new CanvasStorageProvider.Last(Boundary.DESTINATION_STAGED,alice,aliceTransfer));
        last.put(bob,new CanvasStorageProvider.Last(Boundary.DESTINATION_STAGED,bob,bobTransfer));
        assertTrue(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_ACTIVATED,alice,aliceTransfer,true,last.get(alice)));
        last.put(alice,new CanvasStorageProvider.Last(Boundary.DESTINATION_ACTIVATED,alice,aliceTransfer));
        assertTrue(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_ACTIVATED,bob,bobTransfer,true,last.get(bob)));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_ACTIVATED,bob,bobTransfer,false,last.get(bob)));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_ACTIVATED,bob,aliceTransfer,true,last.get(bob)));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_ACTIVATED,bob,bobTransfer,true,last.get(alice)));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_ACTIVATED,bob,bobTransfer,true,null));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.DESTINATION_STAGED,bob,bobTransfer,true,last.get(bob)));
    }
    @org.junit.jupiter.api.Test void explicitPlayerOperationNeverDiscardsObservedWorldChanges() {
        var player=java.util.UUID.randomUUID();var transfer=java.util.UUID.randomUUID();
        for(var boundary:java.util.List.of(Boundary.SOURCE_BEFORE,Boundary.SOURCE_DRAINED,Boundary.DESTINATION_STAGED)) {
            org.junit.jupiter.api.Assertions.assertTrue(CanvasStorageProvider.playerOnly(boundary,player,transfer,true,null,true));
            org.junit.jupiter.api.Assertions.assertFalse(CanvasStorageProvider.playerOnly(boundary,player,transfer,false,null,true));
            org.junit.jupiter.api.Assertions.assertFalse(CanvasStorageProvider.playerOnly(boundary,player,transfer,true,null,false));
        }
        for(var boundary:java.util.List.of(Boundary.DEATH_BEFORE,Boundary.DEATH_AFTER,Boundary.RECOVERY_OBSERVED,Boundary.INSTANCE_RETIRED))
            org.junit.jupiter.api.Assertions.assertFalse(CanvasStorageProvider.playerOnly(boundary,player,transfer,true,null,true));
    }
    @Test void playerCheckpointRequiresAllActorsAbsentAndNeverClearsForeignActors() {
        UUID alice=UUID.randomUUID(),bob=UUID.randomUUID();Set<UUID> actors=new HashSet<>(Set.of(bob));
        assertEquals(Set.of(alice),CanvasStorageProvider.checkpointPlayers(alice,actors,true));assertEquals(Set.of(bob),actors);
        assertEquals(Set.of(alice,bob),CanvasStorageProvider.checkpointPlayers(alice,actors,false));
        assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_BEFORE,alice,UUID.randomUUID(),actors.isEmpty(),null,true));
        assertTrue(CanvasStorageProvider.playerOnly(Boundary.SOURCE_BEFORE,alice,UUID.randomUUID(),Set.of().isEmpty(),null,true));
        actors.add(alice);assertFalse(CanvasStorageProvider.playerOnly(Boundary.SOURCE_BEFORE,alice,UUID.randomUUID(),actors.isEmpty(),null,true));
    }
}
