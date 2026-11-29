package com.earthpol.siege.runtime.paper;

import org.bukkit.generator.ChunkGenerator;

/** Imported declaration blocks are the only terrain; unexplored chunks remain empty. */
final class VoidGenerator extends ChunkGenerator {
    private final int x, y, z;
    VoidGenerator(int x, int y, int z) { this.x = x; this.y = y; this.z = z; }
    @Override public org.bukkit.Location getFixedSpawnLocation(org.bukkit.World world, java.util.Random random) {
        return new org.bukkit.Location(world, x + .5, y, z + .5);
    }
    @Override public boolean shouldGenerateNoise() { return false; }
    @Override public boolean shouldGenerateSurface() { return false; }
    @Override public boolean shouldGenerateBedrock() { return false; }
    @Override public boolean shouldGenerateCaves() { return false; }
    @Override public boolean shouldGenerateDecorations() { return false; }
    @Override public boolean shouldGenerateMobs() { return false; }
    @Override public boolean shouldGenerateStructures() { return false; }
}
