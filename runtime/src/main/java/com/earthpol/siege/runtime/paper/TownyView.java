package com.earthpol.siege.runtime.paper;

import com.earthpol.siege.towny.TownyContext.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/** One immutable indexed view; event handlers do no Towny queries, file I/O or network calls. */
final class TownyView {
    final Projection projection;
    final Map<UUID,Town> towns;
    final Map<UUID,Nation> nations;
    final Map<UUID,Resident> residents;
    private final Map<UUID,Set<UUID>> townAllies;
    private final Map<UUID,Set<UUID>> nationAllies;
    private final boolean conqueredTownsAllied;
    private final Map<Long,Claim> claims;
    private final Set<Long> nativePlotPvpOverrides;
    final int blockSize;

    TownyView(Projection projection) {
        this.projection=Objects.requireNonNull(projection);
        towns=index(projection.towns(),Town::id);nations=index(projection.nations(),Nation::id);residents=index(projection.residents(),Resident::id);
        townAllies = directAllies(projection, "town-allies.", towns.keySet());
        nationAllies = directAllies(projection, "nation-allies.", nations.keySet());
        conqueredTownsAllied = Boolean.parseBoolean(projection.messages().getOrDefault("towny.combat.conquered-towns-allied", "true"));
        blockSize=projection.claims().isEmpty()?16:projection.claims().getFirst().size();
        Map<Long,Claim> byCoord=new HashMap<>();
        for(Claim claim:projection.claims()) {
            if(claim.size()!=blockSize||Math.floorMod(claim.minX(),blockSize)!=0||Math.floorMod(claim.minZ(),blockSize)!=0)
                throw new IllegalArgumentException("Towny claims must retain their original uniform town-block grid");
            if(byCoord.put(key(claim.minX(),claim.minZ()),claim)!=null)throw new IllegalArgumentException("Overlapping Towny claims");
        }
        claims=Map.copyOf(byCoord);
        String overrides = projection.messages().get("towny.combat.plot-pvp-overrides");
        if (overrides == null || overrides.isBlank()) nativePlotPvpOverrides = Set.of();
        else {
            Set<Long> plotOverrides = new HashSet<>();
            for (String entry : overrides.split(",")) {
                String[] point = entry.split(":", -1);
                if (point.length != 2) throw new IllegalArgumentException("Invalid native PvP plot coordinate");
                plotOverrides.add(key(Integer.parseInt(point[0]), Integer.parseInt(point[1])));
            }
            nativePlotPvpOverrides = Set.copyOf(plotOverrides);
        }
    }
    private static Map<UUID,Set<UUID>> directAllies(Projection projection, String kind, Set<UUID> identities) {
        Map<UUID,Set<UUID>> allies = new HashMap<>();
        for (UUID id : identities) {
            String projected = projection.messages().get("towny.combat." + kind + id);
            if (projected != null && !projected.isBlank())
                allies.put(id, Arrays.stream(projected.split(",")).map(UUID::fromString).collect(Collectors.toUnmodifiableSet()));
        }
        return Map.copyOf(allies);
    }
    private static <T> Map<UUID,T> index(List<T> values,Function<T,UUID> id){return values.stream().collect(Collectors.toUnmodifiableMap(id,Function.identity()));}
    private static long key(int x,int z){return ((long)x<<32)|(z&0xffffffffL);}
    Claim claim(int x,int z){return claims.get(key(Math.floorDiv(x,blockSize)*blockSize,Math.floorDiv(z,blockSize)*blockSize));}
    private Town town(UUID id){return id==null?null:towns.get(id);}
    Town home(UUID player){Resident resident=residents.get(player);return resident==null?null:town(resident.townId());}
    Nation nation(Town town){return town==null||town.nationId()==null?null:nations.get(town.nationId());}
    boolean sameNation(Town first,Town second){return first!=null&&second!=null&&first.nationId()!=null&&first.nationId().equals(second.nationId());}
    boolean allied(Nation first,Nation second){return first!=null&&second!=null&&(first.id().equals(second.id())||first.allies().contains(second.id())&&second.allies().contains(first.id()));}
    boolean enemies(Nation first,Nation second){return first!=null&&second!=null&&(first.enemies().contains(second.id())||second.enemies().contains(first.id()));}
    boolean friendly(UUID first,UUID second){Town a=home(first),b=home(second);return a!=null&&b!=null&&(a.id().equals(b.id())||allied(nation(a),nation(b)));}

    /** Towny's native combat ally check is directional, including town-level alliances. */
    boolean townyAllied(Town first, Town second) {
        if (first == null || second == null) return false;
        if (first.id().equals(second.id()) || townAllies.getOrDefault(first.id(), Set.of()).contains(second.id())) return true;
        if (sameNation(first, second)) return conqueredTownsAllied || first.occupied() == second.occupied();
        Nation nation = nation(first);
        return nation != null && second.nationId() != null
                && nationAllies.getOrDefault(nation.id(), nation.allies()).contains(second.nationId());
    }

    boolean allows(UUID player,Action action,int x,int z,String material) {
        Resident resident=residents.get(player);if(resident==null)return false;
        Claim claim=claim(x,z);
        if(claim==null)return wilderness(action);
        Town town=towns.get(claim.townId());if(town==null)return false;
        if(player.equals(claim.ownerId())||player.equals(town.mayorId()))return true;
        Boolean override=claim.overrides().getOrDefault(player,Map.of()).get(action);if(override!=null)return override;
        if(claim.trusted().contains(player)||town.trusted().contains(player)&&(claim.ownerId()==null||projection.settings().trustedOnOwnedLand()))return true;
        Relation relation=relation(resident,town,claim);
        Set<Relation> allowed=switch(action){case BUILD->claim.permissions().build();case DESTROY->claim.permissions().destroy();case SWITCH->claim.permissions().switchUse();case ITEM_USE->claim.permissions().itemUse();};
        if(!allowed.contains(relation))return false;
        return material==null||action!=Action.BUILD&&action!=Action.DESTROY||claim.allowedBlocks().isEmpty()||claim.allowedBlocks().contains(material);
    }
    boolean requiresAction(Action action,int x,int z,String material) {
        Claim claim=claim(x,z);
        return switch(action){
            case SWITCH->(claim==null?projection.settings().switchMaterials():claim.switchMaterials()).contains(material);
            case ITEM_USE->(claim==null?projection.settings().itemUseMaterials():claim.itemUseMaterials()).contains(material);
            default->true;
        };
    }
    private Relation relation(Resident player,Town town,Claim claim) {
        Town own=town(player.townId());
        if(claim.ownerId()!=null) {
            Resident owner=residents.get(claim.ownerId());Town ownersTown=owner==null?town:town(owner.townId());
            if(owner!=null&&owner.friends().contains(player.id())&&!enemies(nation(own),nation(ownersTown)))return Relation.RESIDENT;
            if(own!=null&&ownersTown!=null&&own.id().equals(ownersTown.id()))return Relation.NATION;
            return allied(nation(own),nation(ownersTown))?Relation.ALLY:Relation.OUTSIDER;
        }
        if(town.residentIds().contains(player.id())||town.id().equals(player.townId()))return Relation.RESIDENT;
        if(sameNation(own,town)&&projection.settings().nationPermissions())return Relation.NATION;
        return allied(nation(own),nation(town))?Relation.ALLY:Relation.OUTSIDER;
    }
    private boolean wilderness(Action action){return switch(action){case BUILD->projection.settings().wildernessBuild();case DESTROY->projection.settings().wildernessDestroy();case SWITCH->projection.settings().wildernessSwitch();case ITEM_USE->projection.settings().wildernessItemUse();};}
    boolean pvp(int x,int z){return pvp(claim(x,z), true);}
    boolean pvp(Claim claim, boolean allowSiegeOverride) {
        return allowSiegeOverride && projection.settings().siegePvp()
                || (claim == null ? projection.settings().wildernessPvp() : claim.pvp());
    }
    boolean nativePlotPvp(Claim claim) {
        return claim.pvp() != nativePlotPvpOverrides.contains(key(claim.minX(), claim.minZ()));
    }
    boolean nativeSideOverrides() {
        return Boolean.parseBoolean(projection.messages().get("towny.combat.side-overrides"));
    }
    boolean nativeForceExplosions() {
        return Boolean.parseBoolean(projection.messages().get("towny.combat.force-explosions"));
    }
    boolean fire(int x,int z){Claim claim=claim(x,z);return claim==null?projection.settings().wildernessFire():claim.fire();}
    boolean explosions(int x,int z){Claim claim=claim(x,z);return claim==null?projection.settings().wildernessExplosions():claim.explosions();}
}
