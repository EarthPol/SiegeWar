package com.earthpol.siege.transfer.paper;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntBinaryOperator;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Bounded safe-location checks on the owning Paper main thread. */
public final class SafeArrival {
    private SafeArrival() {}
    /** Each chunk is loaded asynchronously and inspected only by its owning region. */
    public static CompletionStage<Location> nearAsync(Plugin plugin,Location location) {
        if(location==null || location.getWorld()==null || !Double.isFinite(location.getX())
                || !Double.isFinite(location.getY()) || !Double.isFinite(location.getZ()))return CompletableFuture.completedFuture(null);
        World world=location.getWorld();int x=location.getBlockX()>>4,z=location.getBlockZ()>>4;
        var preferred=new CompletableFuture<Location>();
        world.getChunkAtAsync(x,z,true).whenComplete((chunk,error)-> {
            if(error!=null){preferred.completeExceptionally(error);return;}
            try{BackendScheduler.region(plugin,new Location(world,(x<<4)+.5,location.getY(),(z<<4)+.5),()-> {
                try{preferred.complete(preferred(location,SafeArrival::safe,world::getHighestBlockYAt));}
                catch(Throwable failure){preferred.completeExceptionally(failure);}
            });}catch(Throwable failure){preferred.completeExceptionally(failure);}
        });
        return firstOrFallback(preferred,()->nearbyAsync(plugin,location));
    }

    /** Rank zero and the existing radius-zero ground candidate are both in the current owning chunk. */
    static Location preferred(Location origin,Predicate<Location> safe,IntBinaryOperator highest) {
        if(safe.test(origin))return origin.clone();
        int x=origin.getBlockX(),z=origin.getBlockZ();
        Location ground=new Location(origin.getWorld(),x+.5,highest.applyAsInt(x,z)+1,z+.5,origin.getYaw(),origin.getPitch());
        return safe.test(ground)?ground:null;
    }

    static <T> CompletionStage<T> firstOrFallback(CompletionStage<T> preferred,Supplier<CompletionStage<T>> fallback) {
        return preferred.thenCompose(value->value!=null?CompletableFuture.completedFuture(value):fallback.get());
    }

    private static CompletionStage<Location> nearbyAsync(Plugin plugin,Location location) {
        World world=location.getWorld();record Candidate(int rank,int x,int z,boolean original){}record Found(int rank,Location location){}
        Map<Long,List<Candidate>> chunks=new LinkedHashMap<>();
        java.util.function.Consumer<Candidate> add=candidate->{long key=((long)(candidate.x()>>4)<<32)|((candidate.z()>>4)&0xffffffffL);chunks.computeIfAbsent(key,ignored->new ArrayList<>()).add(candidate);};
        add.accept(new Candidate(0,location.getBlockX(),location.getBlockZ(),true));int rank=1;
        for(int radius=0;radius<=8;radius++)for(int x=-radius;x<=radius;x++)for(int z=-radius;z<=radius;z++)
            if(Math.max(Math.abs(x),Math.abs(z))==radius)add.accept(new Candidate(rank++,location.getBlockX()+x,location.getBlockZ()+z,false));
        List<CompletableFuture<Found>> searches=new ArrayList<>();
        chunks.forEach((key,candidates)-> {
            var result=new CompletableFuture<Found>();searches.add(result);int cx=(int)(key>>32),cz=(int)(long)key;
            world.getChunkAtAsync(cx,cz,true).whenComplete((chunk,error)-> {
                if(error!=null){result.completeExceptionally(error);return;}
                try{BackendScheduler.region(plugin,new Location(world,(cx<<4)+.5,location.getY(),(cz<<4)+.5),()-> {
                    try {
                        for(var candidate:candidates) {
                            Location at=candidate.original()?location.clone():new Location(world,candidate.x()+.5,
                                    world.getHighestBlockYAt(candidate.x(),candidate.z())+1,candidate.z()+.5,location.getYaw(),location.getPitch());
                            if(safe(at)){result.complete(new Found(candidate.rank(),at));return;}
                        }
                        result.complete(null);
                    }catch(Throwable failure){result.completeExceptionally(failure);}
                });}catch(Throwable failure){result.completeExceptionally(failure);}
            });
        });
        return CompletableFuture.allOf(searches.toArray(CompletableFuture[]::new)).thenApply(ignored->searches.stream().map(CompletableFuture::join)
                .filter(Objects::nonNull).min(Comparator.comparingInt(Found::rank)).map(Found::location).orElse(null));
    }
    public static Location near(Location location) {
        if (location == null || location.getWorld() == null || !Double.isFinite(location.getX())
                || !Double.isFinite(location.getY()) || !Double.isFinite(location.getZ())) return null;
        if (safe(location)) return location.clone();
        World world = location.getWorld();
        for (int radius = 0; radius <= 8; radius++)
            for (int x = -radius; x <= radius; x++)
                for (int z = -radius; z <= radius; z++) {
                    if (Math.max(Math.abs(x), Math.abs(z)) != radius) continue;
                    int bx = location.getBlockX() + x, bz = location.getBlockZ() + z;
                    if(!BackendScheduler.owns(new Location(world,bx+.5,location.getY(),bz+.5)))continue;
                    Location candidate = new Location(world, bx + .5, world.getHighestBlockYAt(bx, bz) + 1,
                            bz + .5, location.getYaw(), location.getPitch());
                    if (safe(candidate)) return candidate;
                }
        return null;
    }
    private static boolean safe(Location at) {
        if(!BackendScheduler.owns(at))return false;
        World world = at.getWorld();
        if (at.getY() <= world.getMinHeight() || at.getY() + 1 >= world.getMaxHeight()
                || !world.getWorldBorder().isInside(at)) return false;
        var feet = at.getBlock(); var head = feet.getRelative(0, 1, 0); var floor = feet.getRelative(0, -1, 0);
        return feet.isPassable() && head.isPassable() && !feet.isLiquid() && !head.isLiquid()
                && floor.getType().isSolid() && !hazard(feet.getType()) && !hazard(head.getType()) && !hazard(floor.getType());
    }
    private static boolean hazard(Material type) {
        return switch (type) {
            case FIRE, SOUL_FIRE, LAVA, MAGMA_BLOCK, CACTUS, POWDER_SNOW, SWEET_BERRY_BUSH, CAMPFIRE, SOUL_CAMPFIRE -> true;
            default -> false;
        };
    }
}
