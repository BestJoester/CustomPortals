package com.joey.customportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPhysicsEvent;

public class PortalPhysicsListener implements Listener {

    private final CustomPortals plugin;

    public PortalPhysicsListener(CustomPortals plugin) {
        this.plugin = plugin;
    }

    /**
     * Prevent custom portal blocks from breaking due to physics updates.
     * Vanilla nether portal blocks break if they don't have a valid obsidian frame —
     * we need to cancel physics for our custom-framed portals.
     */
    @EventHandler(priority = EventPriority.HIGHEST)
    public void onBlockPhysics(BlockPhysicsEvent event) {
        Block block = event.getBlock();
        if (block.getType() != Material.NETHER_PORTAL) return;

        PortalInstance portal = plugin.getDataManager().getPortalAt(block.getLocation());
        if (portal != null) {
            event.setCancelled(true);
        }
    }

    /**
     * Handle frame block breaking:
     * - Admin: allow break, deactivate portal (remove portal blocks, mark unlinked)
     * - Non-admin: cancel break, send message
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onBlockBreak(BlockBreakEvent event) {
        Block block = event.getBlock();
        Location blockLoc = block.getLocation();

        // Check if this block is a portal interior block
        PortalInstance portalByInterior = plugin.getDataManager().getPortalAt(blockLoc);
        if (portalByInterior != null) {
            if (event.getPlayer().hasPermission("customportals.admin")) {
                // Admin breaking a portal block — deactivate the whole portal
                deactivatePortal(portalByInterior);
                event.getPlayer().sendMessage(
                    Component.text("Portal deactivated.", NamedTextColor.YELLOW)
                );
            } else {
                event.setCancelled(true);
                event.getPlayer().sendMessage(
                    Component.text("You cannot break this portal.", NamedTextColor.RED)
                );
            }
            return;
        }

        // Check if this block is a frame block of any portal
        PortalInstance portalByFrame = findPortalByFrameBlock(block);
        if (portalByFrame != null) {
            if (event.getPlayer().hasPermission("customportals.admin")) {
                // Admin breaking frame — allow it, deactivate portal
                deactivatePortal(portalByFrame);
                event.getPlayer().sendMessage(
                    Component.text("Portal frame broken. Portal deactivated.", NamedTextColor.YELLOW)
                );
            } else {
                event.setCancelled(true);
                event.getPlayer().sendMessage(
                    Component.text("You cannot break this portal frame.", NamedTextColor.RED)
                );
            }
        }
    }

    /**
     * Find a portal that has this block as part of its frame.
     * Frame blocks are the blocks immediately adjacent to interior blocks
     * that match the portal's frame material.
     */
    private PortalInstance findPortalByFrameBlock(Block block) {
        for (PortalInstance portal : plugin.getDataManager().getAllPortals()) {
            if (!portal.isLinked()) continue;
            if (block.getType() != portal.getFrameMaterial()) continue;
            if (!block.getWorld().getName().equals(portal.getWorldName())) continue;

            // Check if this block is adjacent to any interior block
            for (Location interior : portal.getInteriorBlocks()) {
                if (isAdjacent(block.getLocation(), interior)) {
                    return portal;
                }
            }
        }
        return null;
    }

    private boolean isAdjacent(Location a, Location b) {
        int dx = Math.abs(a.getBlockX() - b.getBlockX());
        int dy = Math.abs(a.getBlockY() - b.getBlockY());
        int dz = Math.abs(a.getBlockZ() - b.getBlockZ());
        // Adjacent means exactly 1 block away in exactly one axis
        return (dx + dy + dz) == 1;
    }

    /**
     * Deactivate a portal: remove all portal blocks and mark as unlinked.
     */
    private void deactivatePortal(PortalInstance portal) {
        for (Location loc : portal.getInteriorBlocks()) {
            Block block = loc.getBlock();
            if (block.getType() == Material.NETHER_PORTAL) {
                block.setType(Material.AIR, false);
            }
        }
        portal.setLinked(false);
        plugin.getDataManager().save();
    }
}
