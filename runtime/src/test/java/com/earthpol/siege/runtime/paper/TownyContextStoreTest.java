package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.towny.TownyContext.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TownyContextStoreTest {
    @TempDir Path directory;
    private final UUID siege=UUID.randomUUID(),town=UUID.randomUUID(),player=UUID.randomUUID(),battle=UUID.randomUUID();

    @Test void latestRefreshSurvivesReloadAndNeverReplacesCurrentBattlePin() throws Exception {
        Projection first=context(1,"Original",true),second=context(2,"Refreshed",true);
        try(TownyContextStore store=new TownyContextStore(directory)) {
            store.apply(first,null);store.apply(first,battle);store.apply(second,null);
            assertEquals(second,store.view(siege,null).projection);
            assertEquals(first,store.view(siege,battle).projection);
        }
        try(TownyContextStore reopened=new TownyContextStore(directory)) {
            assertEquals(second,reopened.view(siege,null).projection);
            assertEquals(first,reopened.view(siege,battle).projection);
            reopened.apply(second,null);
            assertEquals(first,reopened.view(siege,battle).projection);
        }
    }

    @Test void revisionProtectionAndSameBattlePinConflictsLeavePublishedAndDurableFactsUnchanged() throws Exception {
        Projection first=context(1,"Original",true),second=context(2,"Refreshed",true);
        try(TownyContextStore store=new TownyContextStore(directory)) {
            store.apply(first,battle);
            assertThrows(IOException.class,()->store.apply(second,battle),"Battle facts are immutable even at a newer revision");
            assertEquals(first,store.view(siege,null).projection);
            store.apply(second,null);
            assertThrows(IOException.class,()->store.apply(first,null));
            assertThrows(IOException.class,()->store.apply(context(2,"Conflicting revision",true),null));
            assertThrows(IOException.class,()->store.apply(context(3,"Changed land",false),null));
            assertEquals(second,store.view(siege,null).projection);
            assertEquals(first,store.view(siege,battle).projection);
        }
        try(TownyContextStore reopened=new TownyContextStore(directory)) {
            assertEquals(second,reopened.view(siege,null).projection);
            assertEquals(first,reopened.view(siege,battle).projection);
        }
    }

    @Test void unknownActiveBattleFailsClosedInsteadOfUsingUnpinnedLatestFacts() throws Exception {
        Projection first=context(1,"Original",true);
        try(TownyContextStore store=new TownyContextStore(directory)) {
            assertNull(store.view(siege,battle));store.apply(first,null);
            assertNull(store.view(siege,battle));
            store.apply(first,battle);
            assertNotNull(store.view(siege,battle));
            assertNull(store.view(siege,UUID.randomUUID()));
            assertEquals(first,store.view(siege,null).projection);
        }
    }

    private Projection context(long revision,String townName,boolean allowed) {
        Set<Relation> relations=allowed?Set.of(Relation.RESIDENT):Set.of();
        Claim claim=new Claim(town,null,0,0,16,"residential",new Permissions(relations,relations,relations,relations),Set.of(),false,true,false,false);
        Town home=new Town(town,townName,null,player,Set.of(player),Set.of(),false,false);
        Resident resident=new Resident(player,"Player",town,Set.of(),Set.of(),Set.of(),true,false,true,true,true);
        return new Projection(siege,revision,revision,List.of(claim),List.of(home),List.of(),List.of(resident),
                new Settings(true,true,true,true,true,false,false,false,true),Map.of());
    }
}
