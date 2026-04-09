package com.joey.customportals;

import org.bukkit.Axis;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.Set;

public class PortalFrameDetector {

    public record PortalFrame(
        Location corner1,
        Location corner2,
        Axis axis,
        List<Location> interiorBlocks,
        Material frameMaterial,
        int width,
        int height
    ) {}

    /**
     * Detect a valid rectangular portal frame from a clicked block.
     * The air block adjacent to the clicked face is used as the starting point
     * for flood-filling the interior, then the frame is validated.
     */
    public static PortalFrame detectFrame(Block clickedBlock, BlockFace clickedFace,
                                           int minWidth, int minHeight,
                                           int maxWidth, int maxHeight) {
        Material frameMaterial = clickedBlock.getType();
        Block airBlock = clickedBlock.getRelative(clickedFace);

        // The air block must be air (or replaceable) to be a valid interior
        if (!airBlock.getType().isAir()) {
            return null;
        }

        // Determine portal plane orientation from the clicked face
        // Portal is a flat plane: we need to know which axis it's on
        Axis portalAxis;
        BlockFace widthDir;
        BlockFace heightDir = BlockFace.UP;

        // Figure out the plane of the portal based on the clicked face.
        // The clicked face points toward the interior air block.
        // NORTH/SOUTH click = air is along Z = portal is in Z-Y plane = extends along Z
        // EAST/WEST click = air is along X = portal is in X-Y plane = extends along X
        // widthDir must scan along the same axis as the portal extends.
        switch (clickedFace) {
            case NORTH, SOUTH -> {
                // Air is north/south of frame → portal in Z-Y plane, extends along Z
                portalAxis = Axis.Z;
                widthDir = BlockFace.SOUTH;
            }
            case EAST, WEST -> {
                // Air is east/west of frame → portal in X-Y plane, extends along X
                portalAxis = Axis.X;
                widthDir = BlockFace.EAST;
            }
            case UP, DOWN -> {
                // Clicking top/bottom of a frame block — try both orientations
                PortalFrame resultX = tryDetectInPlane(airBlock, frameMaterial, Axis.X,
                    BlockFace.EAST, BlockFace.UP, minWidth, minHeight, maxWidth, maxHeight);
                if (resultX != null) return resultX;
                return tryDetectInPlane(airBlock, frameMaterial, Axis.Z,
                    BlockFace.SOUTH, BlockFace.UP, minWidth, minHeight, maxWidth, maxHeight);
            }
            default -> {
                return null;
            }
        }

        return tryDetectInPlane(airBlock, frameMaterial, portalAxis,
            widthDir, heightDir, minWidth, minHeight, maxWidth, maxHeight);
    }

    /**
     * Try to detect a portal frame in a specific plane defined by widthDir and heightDir.
     */
    private static PortalFrame tryDetectInPlane(Block startAir, Material frameMaterial,
                                                  Axis portalAxis, BlockFace widthDir,
                                                  BlockFace heightDir,
                                                  int minWidth, int minHeight,
                                                  int maxWidth, int maxHeight) {
        // Flood fill from startAir to find all connected air blocks in this plane
        Set<Block> interior = new HashSet<>();
        Queue<Block> queue = new LinkedList<>();
        queue.add(startAir);
        interior.add(startAir);

        BlockFace negWidthDir = getOppositeFace(widthDir);
        BlockFace negHeightDir = getOppositeFace(heightDir);

        int maxBlocks = (maxWidth + 2) * (maxHeight + 2); // Safety limit

        while (!queue.isEmpty()) {
            Block current = queue.poll();

            if (interior.size() > maxBlocks) {
                return null; // Too large, bail
            }

            // Check 4 neighbors in the portal plane (widthDir, -widthDir, heightDir, -heightDir)
            for (BlockFace dir : new BlockFace[]{widthDir, negWidthDir, heightDir, negHeightDir}) {
                Block neighbor = current.getRelative(dir);
                if (interior.contains(neighbor)) continue;

                if (neighbor.getType().isAir()) {
                    interior.add(neighbor);
                    queue.add(neighbor);
                } else if (neighbor.getType() != frameMaterial) {
                    // Non-frame, non-air block found — invalid frame
                    return null;
                }
                // If it's frame material, that's the border — don't add to interior
            }
        }

        if (interior.isEmpty()) {
            return null;
        }

        // Determine bounding box of interior blocks
        int minW = Integer.MAX_VALUE, maxW = Integer.MIN_VALUE;
        int minH = Integer.MAX_VALUE, maxH = Integer.MIN_VALUE;

        for (Block b : interior) {
            int w = getCoordInDirection(b, widthDir);
            int h = getCoordInDirection(b, heightDir);
            minW = Math.min(minW, w);
            maxW = Math.max(maxW, w);
            minH = Math.min(minH, h);
            maxH = Math.max(maxH, h);
        }

        int width = maxW - minW + 1;
        int height = maxH - minH + 1;

        // Validate dimensions
        if (width < minWidth || height < minHeight) {
            return null;
        }
        if (width > maxWidth || height > maxHeight) {
            return null;
        }

        // Verify it's actually rectangular (all cells in bounding box must be interior)
        if (interior.size() != width * height) {
            return null; // Non-rectangular shape
        }

        // Verify the frame: all blocks surrounding the interior must be frameMaterial
        for (Block b : interior) {
            for (BlockFace dir : new BlockFace[]{widthDir, negWidthDir, heightDir, negHeightDir}) {
                Block neighbor = b.getRelative(dir);
                if (!interior.contains(neighbor)) {
                    if (neighbor.getType() != frameMaterial) {
                        return null;
                    }
                }
            }
        }

        // Also verify corner blocks of the frame exist
        // The frame corners are at (minW-1, minH-1), (maxW+1, minH-1), etc.
        // We don't strictly require corners since nether portals don't, but let's
        // just verify the border is complete which we did above.

        // Build location lists
        List<Location> interiorLocations = new ArrayList<>();
        Location corner1 = null;
        Location corner2 = null;

        for (Block b : interior) {
            interiorLocations.add(b.getLocation());
            int w = getCoordInDirection(b, widthDir);
            int h = getCoordInDirection(b, heightDir);
            if (w == minW && h == minH) {
                corner1 = b.getLocation();
            }
            if (w == maxW && h == maxH) {
                corner2 = b.getLocation();
            }
        }

        if (corner1 == null || corner2 == null) {
            return null;
        }

        return new PortalFrame(corner1, corner2, portalAxis, interiorLocations,
            frameMaterial, width, height);
    }

    private static int getCoordInDirection(Block block, BlockFace face) {
        return switch (face) {
            case EAST, WEST -> block.getX();
            case UP, DOWN -> block.getY();
            case SOUTH, NORTH -> block.getZ();
            default -> 0;
        };
    }

    private static BlockFace getOppositeFace(BlockFace face) {
        return switch (face) {
            case EAST -> BlockFace.WEST;
            case WEST -> BlockFace.EAST;
            case NORTH -> BlockFace.SOUTH;
            case SOUTH -> BlockFace.NORTH;
            case UP -> BlockFace.DOWN;
            case DOWN -> BlockFace.UP;
            default -> face;
        };
    }
}
