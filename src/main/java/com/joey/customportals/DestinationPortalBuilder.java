package com.joey.customportals;

import org.bukkit.Axis;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Orientable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class DestinationPortalBuilder {

    private final CustomPortals plugin;

    public DestinationPortalBuilder(CustomPortals plugin) {
        this.plugin = plugin;
    }

    /**
     * Build a destination portal at the given coordinates.
     * Loads chunks, finds a safe Y, builds frame + portal blocks,
     * and registers as a PortalInstance linked back to the source world.
     */
    public PortalInstance buildPortal(World destWorld, int x, int z,
                                       Material frameMaterial, double scale,
                                       Axis axis, String sourceWorldName) {
        return buildPortal(destWorld, x, z, frameMaterial, scale, axis, sourceWorldName, null);
    }

    /**
     * Build a destination portal with an optional source server name.
     * The sourceServer is stored as the built portal's destinationServer so
     * that the return trip (stepping through the portal on the remote server)
     * knows which server to send the player back to.
     */
    public PortalInstance buildPortal(World destWorld, int x, int z,
                                       Material frameMaterial, double scale,
                                       Axis axis, String sourceWorldName, String sourceServer) {
        // Ensure chunks are loaded around the destination
        destWorld.getChunkAt(x >> 4, z >> 4).load(true);
        destWorld.getChunkAt((x >> 4) + 1, z >> 4).load(true);
        destWorld.getChunkAt((x >> 4) - 1, z >> 4).load(true);
        destWorld.getChunkAt(x >> 4, (z >> 4) + 1).load(true);
        destWorld.getChunkAt(x >> 4, (z >> 4) - 1).load(true);

        int safeY = findSafeY(destWorld, x, z);

        // Portal axis determines which direction the portal extends:
        // Axis.X = extends east-west (width along X), walk through on Z
        // Axis.Z = extends north-south (width along Z), walk through on X
        int dx = (axis == Axis.X) ? 1 : 0; // width direction X component
        int dz = (axis == Axis.Z) ? 1 : 0; // width direction Z component

        // Register the portal instance BEFORE placing blocks so physics
        // cancellation works immediately
        List<Location> interiorBlocks = new ArrayList<>();
        for (int w = 0; w < 2; w++) {
            for (int h = 0; h < 3; h++) {
                interiorBlocks.add(new Location(destWorld,
                    x + w * dx, safeY + h, z + w * dz));
            }
        }

        Location corner1 = new Location(destWorld, x, safeY, z);
        Location corner2 = new Location(destWorld, x + dx, safeY + 2, z + dz);

        String portalId = UUID.randomUUID().toString().substring(0, 8);
        PortalInstance instance = new PortalInstance(
            portalId, corner1, corner2,
            destWorld.getName(), sourceWorldName, sourceServer,
            frameMaterial, scale, axis,
            null, System.currentTimeMillis(),
            true, interiorBlocks
        );
        plugin.getDataManager().addPortal(instance);

        // Now build the frame and portal blocks
        // Bottom row (floor)
        for (int w = -1; w <= 2; w++) {
            setBlock(destWorld, x + w * dx, safeY - 1, z + w * dz, frameMaterial);
        }
        // Top row (ceiling)
        for (int w = -1; w <= 2; w++) {
            setBlock(destWorld, x + w * dx, safeY + 3, z + w * dz, frameMaterial);
        }
        // Left column
        for (int h = 0; h < 3; h++) {
            setBlock(destWorld, x - dx, safeY + h, z - dz, frameMaterial);
        }
        // Right column
        for (int h = 0; h < 3; h++) {
            setBlock(destWorld, x + 2 * dx, safeY + h, z + 2 * dz, frameMaterial);
        }

        // Fill interior with portal blocks
        for (Location loc : interiorBlocks) {
            Block block = loc.getBlock();
            block.setType(Material.NETHER_PORTAL, false);
            if (block.getBlockData() instanceof Orientable orientable) {
                orientable.setAxis(axis);
                block.setBlockData(orientable, false);
            }
        }

        // Ensure ground and clearance in front of portal (both sides)
        for (int side = -1; side <= 1; side += 2) {
            int frontX = (axis == Axis.Z) ? x + side : x;
            int frontZ = (axis == Axis.X) ? z + side : z;
            for (int w = 0; w < 2; w++) {
                // Ground block
                Block ground = destWorld.getBlockAt(frontX + w * dx, safeY - 1, frontZ + w * dz);
                if (!ground.getType().isSolid()) {
                    ground.setType(frameMaterial, false);
                }
                // Clear standing space
                for (int h = 0; h < 3; h++) {
                    Block air = destWorld.getBlockAt(frontX + w * dx, safeY + h, frontZ + w * dz);
                    if (air.getType() != Material.NETHER_PORTAL && !air.getType().isAir()) {
                        air.setType(Material.AIR, false);
                    }
                }
            }
        }

        return instance;
    }

    /**
     * Find safe Y for portal placement. Needs 5 blocks of vertical clearance
     * (3 interior + 1 floor + 1 ceiling) with solid ground below.
     */
    private int findSafeY(World destWorld, int x, int z) {
        // Use the world's heightmap — this is the highest non-air block
        int surfaceY = destWorld.getHighestBlockYAt(x, z);

        // Clamp to reasonable range
        if (surfaceY < 1) surfaceY = 63;
        if (surfaceY > 250) surfaceY = 250;

        // Place portal on top of the surface
        // The portal interior starts at surfaceY + 1 (one above ground)
        return surfaceY + 1;
    }

    /**
     * Find an existing destination portal nearby, or build a new one.
     * Used by cross-server handler when a player arrives from another server.
     * Returns the Location to teleport the player to, or null on failure.
     */
    public Location findOrBuildDestinationPortal(World destWorld, int x, int z,
                                                  Material frameMaterial, Axis axis,
                                                  String sourceWorldName, double scale,
                                                  String sourceServer) {
        int searchRadius = plugin.getPortalSearchRadius();

        // Check for existing portal nearby
        PortalInstance existing = plugin.getDataManager().findNearbyPortal(
                destWorld.getName(), sourceWorldName, x, z, searchRadius);
        if (existing != null && existing.getCorner1() != null) {
            // Update destinationServer in case it was previously built without one
            if (sourceServer != null && existing.getDestinationServer() == null) {
                existing.setDestinationServer(sourceServer);
                plugin.getDataManager().save();
            }
            Location loc = existing.getCorner1().clone();
            loc.add(0.5, 0, 0.5);
            return loc;
        }

        // Build a new one
        PortalInstance instance = buildPortal(destWorld, x, z, frameMaterial, scale, axis,
                sourceWorldName, sourceServer);
        if (instance == null || instance.getCorner1() == null) return null;
        Location loc = instance.getCorner1().clone();
        loc.add(0.5, 0, 0.5);
        return loc;
    }

    private void setBlock(World world, int x, int y, int z, Material material) {
        world.getBlockAt(x, y, z).setType(material, false);
    }
}
