package com.joey.customportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Axis;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Orientable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;

import java.util.UUID;

public class PortalLightListener implements Listener {

    private final CustomPortals plugin;

    public PortalLightListener(CustomPortals plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onPlayerInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (event.getItem() == null || event.getItem().getType() != Material.FLINT_AND_STEEL) return;
        if (event.getClickedBlock() == null) return;

        Block clickedBlock = event.getClickedBlock();
        BlockFace clickedFace = event.getBlockFace();
        Material blockMaterial = clickedBlock.getType();

        // Check if the clicked block is a configured portal frame material
        PortalDefinition definition = plugin.getPortalDefinition(blockMaterial);
        if (definition == null) {
            // Also check surrounding blocks — player might click inside the frame
            // on an air block adjacent to frame blocks
            Block adjacentToFace = clickedBlock.getRelative(clickedFace);
            if (adjacentToFace.getType().isAir()) {
                definition = findFrameMaterialAround(adjacentToFace);
            }
            if (definition == null) return;
            // Use the frame material we found
            blockMaterial = definition.frameMaterial();
        }

        // Check permission
        if (!event.getPlayer().hasPermission("customportals.build")) {
            return; // Silently ignore — don't interfere with normal flint & steel use
        }

        // Detect frame
        PortalFrameDetector.PortalFrame frame = PortalFrameDetector.detectFrame(
            clickedBlock, clickedFace,
            plugin.getMinPortalWidth(), plugin.getMinPortalHeight(),
            plugin.getMaxPortalWidth(), plugin.getMaxPortalHeight()
        );

        if (frame == null) return;

        // Verify the detected frame material matches a portal definition
        definition = plugin.getPortalDefinition(frame.frameMaterial());
        if (definition == null) return;

        // Check if a portal already exists at this location
        for (org.bukkit.Location loc : frame.interiorBlocks()) {
            PortalInstance existing = plugin.getDataManager().getPortalAt(loc);
            if (existing != null) {
                event.getPlayer().sendMessage(
                    Component.text("A portal already exists here.", NamedTextColor.YELLOW)
                );
                event.setCancelled(true);
                return;
            }
        }

        // Fill interior with NETHER_PORTAL blocks — MUST set axis via Orientable
        for (org.bukkit.Location loc : frame.interiorBlocks()) {
            Block block = loc.getBlock();
            block.setType(Material.NETHER_PORTAL, false);
            if (block.getBlockData() instanceof Orientable orientable) {
                orientable.setAxis(frame.axis());
                block.setBlockData(orientable, false);
            }
        }

        // Determine destination world:
        // If we're already in the definition's destination world, reverse direction.
        String currentWorld = clickedBlock.getWorld().getName();
        String destinationWorld = definition.worldName();
        String destinationServer = definition.server();
        if (currentWorld.equals(destinationWorld)) {
            if (plugin.isVelocityMode() && destinationServer != null) {
                // Cross-server return: go back to the configured return server
                String returnServer = plugin.getDefaultReturnServer();
                String returnWorld = plugin.getDefaultReturnWorld();
                if (returnServer != null) {
                    destinationWorld = returnWorld;
                    destinationServer = returnServer;
                } else {
                    // No return server configured — fall back to local
                    destinationWorld = org.bukkit.Bukkit.getWorlds().get(0).getName();
                    destinationServer = null;
                }
            } else {
                // Local return: go back to the overworld
                destinationWorld = org.bukkit.Bukkit.getWorlds().get(0).getName();
                destinationServer = null;
            }
        }

        // Create and save the portal instance
        String portalId = UUID.randomUUID().toString().substring(0, 8);
        PortalInstance instance = new PortalInstance(
            portalId,
            frame.corner1(),
            frame.corner2(),
            currentWorld,
            destinationWorld,
            destinationServer,
            frame.frameMaterial(),
            definition.scale(),
            frame.axis(),
            event.getPlayer().getUniqueId(),
            System.currentTimeMillis(),
            true,
            frame.interiorBlocks()
        );

        plugin.getDataManager().addPortal(instance);

        event.getPlayer().sendMessage(
            Component.text("Portal activated! Destination: ", NamedTextColor.GREEN)
                .append(Component.text(destinationWorld, NamedTextColor.AQUA))
                .append(Component.text(" (scale: " + definition.scale() + ")", NamedTextColor.GRAY))
        );

        // Cancel the event to prevent fire placement inside the frame
        event.setCancelled(true);
    }

    /**
     * Check blocks around an air block to find a configured portal frame material.
     */
    private PortalDefinition findFrameMaterialAround(Block airBlock) {
        BlockFace[] faces = {BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST,
                             BlockFace.UP, BlockFace.DOWN};
        for (BlockFace face : faces) {
            Block neighbor = airBlock.getRelative(face);
            PortalDefinition def = plugin.getPortalDefinition(neighbor.getType());
            if (def != null) {
                return def;
            }
        }
        return null;
    }
}
