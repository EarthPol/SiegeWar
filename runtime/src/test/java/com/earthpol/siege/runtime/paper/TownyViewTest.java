package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.towny.TownyContext.*;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class TownyViewTest {
    @Test void interactionClassificationUsesNativePlotListsInsteadOfTreatingEveryHeldBlockAsItemUse() {
        TownyView base=view(List.of(),settings(true,true),true,Set.of());
        var original=base.projection;
        Claim plot=new Claim(TOWN,null,0,0,16,"residential",permissions(Set.of(Relation.RESIDENT)),Set.of(),false,true,false,false,
                Map.of(),Set.of(),Set.of("CHEST"),Set.of("WATER_BUCKET"));
        Settings world=new Settings(true,true,true,true,true,false,false,false,true,true,true,Set.of("LEVER"),Set.of("ENDER_PEARL"));
        TownyView classified=new TownyView(new Projection(original.siegeId(),1,0,List.of(plot),original.towns(),original.nations(),original.residents(),world,Map.of()));
        assertTrue(classified.requiresAction(Action.SWITCH,1,1,"CHEST"));
        assertFalse(classified.requiresAction(Action.SWITCH,1,1,"STONE"));
        assertFalse(classified.requiresAction(Action.SWITCH,1,1,"LEVER"));
        assertTrue(classified.requiresAction(Action.SWITCH,40,40,"LEVER"));
        assertTrue(classified.requiresAction(Action.ITEM_USE,1,1,"WATER_BUCKET"));
        assertFalse(classified.requiresAction(Action.ITEM_USE,1,1,"DIRT"));
        assertTrue(classified.requiresAction(Action.ITEM_USE,40,40,"ENDER_PEARL"));
    }
    private static final UUID SIEGE=id("siege"), TOWN=id("town"), SAME_TOWN=id("same-nation-town"),
            ALLY_TOWN=id("ally-town"), ENEMY_TOWN=id("enemy-town"), NATION=id("nation"),
            ALLY_NATION=id("ally-nation"), ENEMY_NATION=id("enemy-nation"), OWNER=id("owner"),
            MAYOR=id("mayor"), MEMBER=id("member"), NATIONAL=id("national"), ALLY=id("ally"),
            FRIEND=id("friend"), ENEMY=id("enemy"), OUTSIDER=id("outsider"), TRUSTED=id("trusted");

    @Test void indexesOriginalGridAtNegativeCoordinatesAndDoesNotAliasFarCoordinates() {
        Claim negative=claim(null,permissions(Set.of()),Set.of(),Map.of(),Set.of(),-16,-32);
        Claim positive=claim(null,permissions(Set.of()),Set.of(),Map.of(),Set.of(),16,0);
        TownyView view=view(List.of(negative,positive),settings(true,true),true,Set.of());
        assertSame(negative,view.claim(-16,-32)); assertSame(negative,view.claim(-1,-17));
        assertNull(view.claim(0,-17)); assertNull(view.claim(-17,-32)); assertNull(view.claim(-1,-16));
        assertSame(positive,view.claim(31,15)); assertNull(view.claim(32,15));
        assertNull(view.claim(Integer.MAX_VALUE,Integer.MIN_VALUE));
        assertThrows(IllegalArgumentException.class,()->view(List.of(claim(null,permissions(Set.of()),Set.of(),Map.of(),Set.of(),1,0)),settings(true,true),true,Set.of()));
    }

    @Test void ownersAndMayorsBypassPlotDenialsAndMaterialRestrictionsButUnknownResidentsFailClosed() {
        Claim claim=claim(OWNER,permissions(Set.of()),Set.of(),Map.of(OWNER,Map.of(Action.BUILD,false),MAYOR,Map.of(Action.BUILD,false)),Set.of("STONE"),0,0);
        TownyView view=view(List.of(claim),settings(true,true),true,Set.of());
        assertTrue(view.allows(OWNER,Action.BUILD,1,1,"DIRT"));
        assertTrue(view.allows(MAYOR,Action.DESTROY,1,1,"DIRT"));
        assertFalse(view.allows(id("missing"),Action.BUILD,1,1,"STONE"));
        assertFalse(view.allows(id("missing"),Action.SWITCH,50,50,"CHEST"));
    }

    @Test void explicitPlotOverrideRunsBeforeClaimAndTownTrust() {
        Claim claim=claim(OWNER,permissions(Set.of()),Set.of(TRUSTED),
                Map.of(TRUSTED,Map.of(Action.BUILD,false,Action.SWITCH,true)),Set.of(),0,0);
        TownyView view=view(List.of(claim),settings(true,true),true,Set.of(TRUSTED));
        assertFalse(view.allows(TRUSTED,Action.BUILD,1,1,"STONE"));
        assertTrue(view.allows(TRUSTED,Action.DESTROY,1,1,"STONE"));
        assertTrue(view.allows(TRUSTED,Action.SWITCH,1,1,"CHEST"));
    }

    @Test void townTrustOnOwnedLandRespectsConfiguredNativeException() {
        Claim personal=claim(OWNER,permissions(Set.of()),Set.of(),Map.of(),Set.of(),0,0);
        assertTrue(view(List.of(personal),settings(true,true),true,Set.of(TRUSTED)).allows(TRUSTED,Action.BUILD,1,1,"STONE"));
        assertFalse(view(List.of(personal),settings(false,true),true,Set.of(TRUSTED)).allows(TRUSTED,Action.BUILD,1,1,"STONE"));
        Claim communal=claim(null,permissions(Set.of()),Set.of(),Map.of(),Set.of(),0,0);
        assertTrue(view(List.of(communal),settings(false,true),true,Set.of(TRUSTED)).allows(TRUSTED,Action.BUILD,1,1,"STONE"));
    }

    @Test void personallyOwnedPlotsUseFriendThenOwnersTownThenAlliesAndOutsiders() {
        assertRelation(OWNER,Relation.RESIDENT,FRIEND,true);
        assertRelation(OWNER,Relation.NATION,MEMBER,true);
        assertRelation(OWNER,Relation.ALLY,ALLY,true);
        assertRelation(OWNER,Relation.ALLY,NATIONAL,true);
        assertRelation(OWNER,Relation.OUTSIDER,OUTSIDER,true);
        assertRelation(OWNER,Relation.RESIDENT,ENEMY,false);
        assertRelation(OWNER,Relation.OUTSIDER,ENEMY,true);
        assertRelation(OWNER,Relation.NATION,FRIEND,false);
    }

    @Test void townOwnedPlotsUseTownNationMutualAlliesAndOutsiders() {
        assertRelation(null,Relation.RESIDENT,MEMBER,true);
        assertRelation(null,Relation.NATION,NATIONAL,true);
        assertRelation(null,Relation.ALLY,ALLY,true);
        assertRelation(null,Relation.OUTSIDER,OUTSIDER,true);
        assertRelation(null,Relation.ALLY,NATIONAL,false);
        var alliedClaim=claim(null,permissions(Set.of(Relation.ALLY)),Set.of(),Map.of(),Set.of(),0,0);
        TownyView oneSided=view(List.of(alliedClaim),settings(true,true),false,Set.of());
        assertFalse(oneSided.allows(ALLY,Action.BUILD,1,1,"STONE"));
        assertFalse(oneSided.friendly(MEMBER,ALLY));
        TownyView mutual=view(List.of(alliedClaim),settings(true,true),true,Set.of());
        assertTrue(mutual.friendly(MEMBER,ALLY)); assertTrue(mutual.friendly(MEMBER,NATIONAL));
        assertFalse(mutual.friendly(MEMBER,ENEMY)); assertFalse(mutual.friendly(MEMBER,OUTSIDER));
    }

    @Test void materialRestrictionsApplyToBuildDestroyAfterRelationButDoNotAffectSwitchOrTrustedPlayers() {
        Claim restricted=claim(null,permissions(Set.of(Relation.RESIDENT)),Set.of(TRUSTED),Map.of(),Set.of("STONE"),0,0);
        TownyView view=view(List.of(restricted),settings(true,true),true,Set.of());
        assertTrue(view.allows(MEMBER,Action.BUILD,1,1,"STONE"));
        assertFalse(view.allows(MEMBER,Action.BUILD,1,1,"DIRT"));
        assertFalse(view.allows(MEMBER,Action.DESTROY,1,1,"DIRT"));
        assertTrue(view.allows(MEMBER,Action.SWITCH,1,1,"CHEST"));
        assertTrue(view.allows(MEMBER,Action.ITEM_USE,1,1,"FLINT_AND_STEEL"));
        assertTrue(view.allows(TRUSTED,Action.BUILD,1,1,"DIRT"));
    }

    @Test void wildernessFlagsAndPerClaimEnvironmentalRulesRemainIndependent() {
        Settings settings=new Settings(true,false,true,false,true,false,true,false,false,true,true);
        Claim protectedClaim=new Claim(TOWN,null,0,0,16,"residential",permissions(Set.of()),Set.of(),false,false,true,false);
        TownyView view=view(List.of(protectedClaim),settings,true,Set.of());
        assertTrue(view.allows(OUTSIDER,Action.BUILD,40,40,"STONE"));
        assertFalse(view.allows(OUTSIDER,Action.DESTROY,40,40,"STONE"));
        assertTrue(view.allows(OUTSIDER,Action.SWITCH,40,40,"CHEST"));
        assertFalse(view.allows(OUTSIDER,Action.ITEM_USE,40,40,"POTION"));
        assertFalse(view.pvp(1,1)); assertTrue(view.pvp(40,40));
        assertTrue(view.fire(1,1)); assertFalse(view.fire(40,40));
        assertFalse(view.explosions(1,1)); assertTrue(view.explosions(40,40));
        TownyView siege = view(List.of(protectedClaim), settings(true,true), true, Set.of());
        assertTrue(siege.pvp(protectedClaim, true));
        assertFalse(siege.pvp(protectedClaim, false));
    }

    private void assertRelation(UUID owner,Relation relation,UUID player,boolean allowed) {
        Claim claim=claim(owner,permissions(Set.of(relation)),Set.of(),Map.of(),Set.of(),0,0);
        assertEquals(allowed,view(List.of(claim),settings(true,true),true,Set.of()).allows(player,Action.BUILD,1,1,"STONE"),relation+" for "+player);
    }
    private static Claim claim(UUID owner,Permissions permissions,Set<UUID> trusted,Map<UUID,Map<Action,Boolean>> overrides,Set<String> materials,int x,int z) {
        return new Claim(TOWN,owner,x,z,16,"residential",permissions,trusted,false,true,false,false,overrides,materials);
    }
    private static Permissions permissions(Set<Relation> relations){return new Permissions(relations,relations,relations,relations);}
    private static Settings settings(boolean trusted,boolean nation){return new Settings(true,true,true,true,true,false,false,false,true,trusted,nation);}
    private static TownyView view(List<Claim> claims,Settings settings,boolean mutual,Set<UUID> trusted) {
        List<Town> towns=List.of(new Town(TOWN,"Town",NATION,MAYOR,Set.of(OWNER,MAYOR,MEMBER),trusted,false,false),
                new Town(SAME_TOWN,"SameNationTown",NATION,null,Set.of(NATIONAL),Set.of(),false,false),
                new Town(ALLY_TOWN,"AllyTown",ALLY_NATION,null,Set.of(ALLY,FRIEND),Set.of(),false,false),
                new Town(ENEMY_TOWN,"EnemyTown",ENEMY_NATION,null,Set.of(ENEMY,TRUSTED),Set.of(),false,false));
        List<Nation> nations=List.of(new Nation(NATION,"Nation",Set.of(TOWN,SAME_TOWN),Set.of(ALLY_NATION),Set.of(ENEMY_NATION)),
                new Nation(ALLY_NATION,"AllyNation",Set.of(ALLY_TOWN),mutual?Set.of(NATION):Set.of(),Set.of()),
                new Nation(ENEMY_NATION,"EnemyNation",Set.of(ENEMY_TOWN),Set.of(),Set.of(NATION)));
        List<Resident> residents=List.of(resident(OWNER,TOWN,Set.of(FRIEND,ENEMY)),resident(MAYOR,TOWN,Set.of()),
                resident(MEMBER,TOWN,Set.of()),resident(NATIONAL,SAME_TOWN,Set.of()),resident(ALLY,ALLY_TOWN,Set.of()),
                resident(FRIEND,ALLY_TOWN,Set.of()),resident(ENEMY,ENEMY_TOWN,Set.of()),resident(TRUSTED,ENEMY_TOWN,Set.of()),resident(OUTSIDER,null,Set.of()));
        return new TownyView(new Projection(SIEGE,1,1,claims,towns,nations,residents,settings,Map.of()));
    }
    private static Resident resident(UUID id,UUID town,Set<UUID> friends){return new Resident(id,id.toString(),town,friends,Set.of(),Set.of(),false,false,true,true,true);}
    private static UUID id(String name){return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));}
}
