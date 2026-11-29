package com.earthpol.siege.bridge.paper;

import com.google.gson.Gson;
import com.earthpol.siege.transfer.paper.BackendScheduler;
import com.earthpol.siege.storage.CanvasRegionExport;
import com.earthpol.siege.runtime.persistence.RegionSnapshotBundle;
import com.earthpol.siege.control.Protocol;
import com.earthpol.siege.towny.TownyContext;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownySettings;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.TownBlock;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Captures Towny facts globally and exports only the selected native region files. */
public final class SnapshotCapture {
    public record Bounds(UUID worldId, String worldName, int minX, int minY, int minZ,
                         int sizeX, int sizeY, int sizeZ, int bannerX, int bannerY, int bannerZ,
                         long capturedAtMillis) {}
    public record Claim(int townX, int townZ, UUID townId, UUID nationId, UUID ownerId,
                        String plotType, String permissions, boolean pvp, boolean fire, boolean explosions) {}
    public record Manifest(UUID declarationId, UUID targetTownId, Bounds bounds, List<Claim> claims,
                           List<TownyContext.Claim> contextClaims) {
        public Manifest { claims = List.copyOf(claims); contextClaims = List.copyOf(contextClaims); }
    }
    public record Captured(Path file, Manifest manifest) { }
    public record Artifact(Path file, String sha256, long bytes, Manifest manifest) {}
    public record Plan(World world,Manifest manifest,long maximumBytes) { }
    private SnapshotCapture() {}

    public static Plan plan(UUID declarationId,Town town,Location banner,int surroundBlocks,long maximumBlocks,long maximumBytes) {
        return plan(declarationId,town,banner,surroundBlocks,maximumBlocks,maximumBytes,2048);
    }

    public static Plan plan(UUID declarationId,Town town,Location banner,int surroundBlocks,long maximumBlocks,long maximumBytes,int areaSize) {
        BackendScheduler.requireGlobal();
        if (surroundBlocks < 0 || maximumBlocks <= 0 || maximumBytes <= 0)
            throw new IllegalArgumentException("Invalid snapshot bounds configuration");
        World world = banner.getWorld();
        if (world == null) throw new IllegalArgumentException("Banner world is unavailable");
        int blockSize = TownySettings.getTownBlockSize();
        if (town.getTownBlocks().stream().noneMatch(block -> block.getWorld().getName().equals(world.getName())))
            throw new IllegalArgumentException("Target town has no claims in this world");
        // Retain the legacy surround argument for callers; the fixed square has no extra playable padding.
        Protocol.Bounds selected = bannerBounds(world.getUID(),world.getMinHeight(),world.getMaxHeight(),
                banner.getBlockX(),banner.getBlockZ(),areaSize,maximumBlocks);
        int minX=selected.minX(),minZ=selected.minZ();
        int maxX=Math.addExact(minX,selected.sizeX()),maxZ=Math.addExact(minZ,selected.sizeZ());
        List<Claim> claims = new ArrayList<>();
        List<TownyContext.Claim> contextClaims = new ArrayList<>();
        for (int x = Math.floorDiv(minX, blockSize); x <= Math.floorDiv(maxX - 1, blockSize); x++) {
            for (int z = Math.floorDiv(minZ, blockSize); z <= Math.floorDiv(maxZ - 1, blockSize); z++) {
                TownBlock block = TownyAPI.getInstance().getTownBlock(new Location(world, (double) x * blockSize, world.getMinHeight(), (double) z * blockSize));
                if (block == null || !block.hasTown()) continue;
                Town owner = block.getTownOrNull();
                var permissions = block.getPermissions();
                contextClaims.add(TownyContextFactory.claim(block, blockSize));
                claims.add(new Claim(x, z, owner.getUUID(), owner.hasNation() ? owner.getNationOrNull().getUUID() : null,
                        block.hasResident() ? block.getResidentOrNull().getUUID() : null,
                        block.getTypeName(), permissions.toString(), permissions.pvp, permissions.fire, permissions.explosion));
            }
        }
        Bounds bounds = new Bounds(world.getUID(), world.getName(), minX, world.getMinHeight(), minZ,
                selected.sizeX(), selected.sizeY(), selected.sizeZ(), banner.getBlockX(), banner.getBlockY(), banner.getBlockZ(), System.currentTimeMillis());
        return new Plan(world,new Manifest(declarationId,town.getUUID(),bounds,claims,contextClaims),maximumBytes);
    }

    static Protocol.Bounds bannerBounds(UUID worldId,int minY,int maxY,int bannerX,int bannerZ,int areaSize,long maximumBlocks) {
        if(areaSize<=0 || maxY<=minY || maximumBlocks<=0)
            throw new IllegalArgumentException("Invalid snapshot bounds configuration");
        Protocol.Bounds bounds=new Protocol.Bounds(worldId,Math.subtractExact(bannerX,areaSize/2),minY,
                Math.subtractExact(bannerZ,areaSize/2),areaSize,Math.subtractExact(maxY,minY),areaSize);
        if(bounds.blocks()>maximumBlocks)
            throw new IllegalArgumentException("Snapshot needs "+bounds.blocks()+" blocks; configured maximum is "+maximumBlocks);
        return bounds;
    }

    public static CompletableFuture<Captured> captureAsync(Plugin plugin, Plan plan, Executor io) {
        Bounds bounds = plan.manifest().bounds();
        Protocol.Bounds regionBounds = new Protocol.Bounds(bounds.worldId(), bounds.minX(), bounds.minY(),
                bounds.minZ(), bounds.sizeX(), bounds.sizeY(), bounds.sizeZ());
        Path directory = plugin.getDataFolder().toPath().resolve("artifacts").toAbsolutePath().normalize();
        Path staging = directory.resolve(".region-export-" + plan.manifest().declarationId());
        Path packed = directory.resolve(".capture-" + plan.manifest().declarationId() + ".region");
        return CompletableFuture.runAsync(() -> {
            try {
                Files.createDirectories(directory);
                if (!directory.equals(directory.toRealPath())) throw new IOException("Redirected declaration artifact directory");
                if (Files.exists(directory.resolve(plan.manifest().declarationId() + ".nbt")))
                    throw new IOException("Original declaration artifact already exists; refusing to recapture");
            } catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
        }, io).thenCompose(ignored -> CanvasRegionExport.exportAsync(plugin, plan.world(), regionBounds,
                staging, plan.maximumBytes(), io)).thenApplyAsync(exported -> {
            try {
                List<RegionSnapshotBundle.SourceFile> files = exported.files().stream().map(file ->
                        new RegionSnapshotBundle.SourceFile(file.relativePath(), exported.directory().resolve(file.relativePath()),
                                file.length(), file.sha256())).toList();
                RegionSnapshotBundle.write(packed, regionBounds, exported.dataVersion(), files, plan.maximumBytes());
                // Cleanup cannot invalidate a completed bundle. Only explicit, owned names are visited.
                try {
                    for (var file : exported.files()) Files.delete(exported.directory().resolve(file.relativePath()));
                    Files.deleteIfExists(exported.directory().resolve("region"));
                    Files.deleteIfExists(exported.directory().resolve("poi"));
                    Files.deleteIfExists(exported.directory().resolve("export-manifest.json"));
                    Files.delete(exported.directory());
                } catch (IOException cleanup) {
                    plugin.getLogger().warning("Native snapshot staging retained: " + cleanup.getMessage());
                }
                return new Captured(packed, plan.manifest());
            } catch (IOException error) { throw new java.util.concurrent.CompletionException(error); }
        }, io).toCompletableFuture();
    }

    /** Publishes the already detached native bundle; never reads live world files. */
    public static Artifact write(Captured captured, Path directory) throws IOException {
        Files.createDirectories(directory);
        if (!directory.toAbsolutePath().normalize().equals(directory.toRealPath()))
            throw new IOException("Redirected declaration artifact directory");
        Path destination = directory.resolve(captured.manifest().declarationId() + ".nbt");
        if (Files.exists(destination, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Original declaration artifact already exists; refusing to recapture");
        if (!captured.file().toAbsolutePath().normalize().getParent().equals(directory.toAbsolutePath().normalize())
                || Files.isSymbolicLink(captured.file()) || !Files.isRegularFile(captured.file()))
            throw new IOException("Captured native artifact is outside its declaration directory");
        Files.move(captured.file(), destination, StandardCopyOption.ATOMIC_MOVE);
        Path manifestFile = directory.resolve(captured.manifest().declarationId() + ".claims.json");
        try (FileChannel file = FileChannel.open(manifestFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer bytes = java.nio.ByteBuffer.wrap(new Gson().toJson(captured.manifest()).getBytes(StandardCharsets.UTF_8));
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
        return new Artifact(destination, sha256(destination), Files.size(destination), captured.manifest());
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var stream = Files.newInputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                for (int read; (read = stream.read(buffer)) != -1;) digest.update(buffer, 0, read);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
}
