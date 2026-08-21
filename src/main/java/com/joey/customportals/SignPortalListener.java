package com.joey.customportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;

import java.util.regex.Pattern;

public class SignPortalListener implements Listener {

    private static final Pattern VALID_WORLD_NAME = Pattern.compile("^[a-zA-Z0-9_]+$");
    private final CustomPortals plugin;
    private final WorldHelper worldHelper;

    public SignPortalListener(CustomPortals plugin, WorldHelper worldHelper) {
        this.plugin = plugin;
        this.worldHelper = worldHelper;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onSignChange(SignChangeEvent event) {
        // Read line 0 using Adventure API
        String line0 = PlainTextComponentSerializer.plainText().serialize(event.line(0));
        if (!line0.equalsIgnoreCase("[Portal]")) return;

        // Check permission
        if (!event.getPlayer().hasPermission("customportals.create")) {
            event.getPlayer().sendMessage(
                Component.text("You don't have permission to create portal worlds.", NamedTextColor.RED)
            );
            return;
        }

        // Check if world creation is allowed
        if (!plugin.isPlayerWorldCreationAllowed()) {
            event.getPlayer().sendMessage(
                Component.text("World creation via signs is disabled.", NamedTextColor.RED)
            );
            return;
        }

        // Parse sign lines
        String worldName = PlainTextComponentSerializer.plainText().serialize(event.line(1)).trim();
        String gamemode = PlainTextComponentSerializer.plainText().serialize(event.line(2)).trim();
        String scaleStr = PlainTextComponentSerializer.plainText().serialize(event.line(3)).trim();

        if (worldName.isEmpty()) {
            event.getPlayer().sendMessage(
                Component.text("Line 2 must contain a world name.", NamedTextColor.RED)
            );
            return;
        }

        // Validate world name
        if (!VALID_WORLD_NAME.matcher(worldName).matches()) {
            event.getPlayer().sendMessage(
                Component.text("Invalid world name. Use only letters, numbers, and underscores.", NamedTextColor.RED)
            );
            return;
        }

        // Default gamemode
        if (gamemode.isEmpty()) {
            gamemode = "survival";
        }
        gamemode = gamemode.toLowerCase();
        if (!gamemode.equals("survival") && !gamemode.equals("creative") && !gamemode.equals("adventure")) {
            event.getPlayer().sendMessage(
                Component.text("Invalid gamemode. Use: survival, creative, or adventure.", NamedTextColor.RED)
            );
            return;
        }

        // Parse scale
        double scale = plugin.getDefaultScale();
        if (!scaleStr.isEmpty()) {
            try {
                scale = Double.parseDouble(scaleStr);
                if (scale <= 0) throw new NumberFormatException();
            } catch (NumberFormatException e) {
                event.getPlayer().sendMessage(
                    Component.text("Invalid scale. Must be a positive number.", NamedTextColor.RED)
                );
                return;
            }
        }

        // Find the portal frame adjacent to this sign
        Block signBlock = event.getBlock();
        Material frameMaterial = findAdjacentFrameMaterial(signBlock);

        if (frameMaterial == null) {
            event.getPlayer().sendMessage(
                Component.text("Sign must be placed on or adjacent to a portal frame.", NamedTextColor.RED)
            );
            return;
        }

        // Check if this material already has a portal definition
        PortalDefinition existingDef = plugin.getPortalDefinition(frameMaterial);
        if (existingDef != null) {
            event.getPlayer().sendMessage(
                Component.text(frameMaterial.name() + " is already linked to world '" + existingDef.worldName() + "'.", NamedTextColor.YELLOW)
            );
            return;
        }

        // Create the world if it doesn't exist
        if (Bukkit.getWorld(worldName) == null) {
            org.bukkit.World created = worldHelper.createWorld(worldName, gamemode);
            if (created == null) {
                event.getPlayer().sendMessage(
                    Component.text("Failed to create world '" + worldName + "'.", NamedTextColor.RED)
                );
                return;
            }

            // Add to inventory group if configured
            String invGroup = plugin.getDefaultInventoryGroup();
            if (!invGroup.isEmpty()) {
                worldHelper.addToInventoryGroup(worldName, invGroup, gamemode);
            }
        }

        // Register the portal definition
        PortalDefinition definition = new PortalDefinition(frameMaterial, worldName, scale, gamemode, null);
        plugin.addPortalDefinition(definition);

        // Remove the sign — schedule for next tick to avoid issues
        final Block signBlockFinal = signBlock;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            signBlockFinal.setType(Material.AIR, false);
        }, 1L);

        event.getPlayer().sendMessage(
            Component.text("Portal definition created! ", NamedTextColor.GREEN)
                .append(Component.text(frameMaterial.name(), NamedTextColor.AQUA))
                .append(Component.text(" → ", NamedTextColor.GRAY))
                .append(Component.text(worldName, NamedTextColor.AQUA))
                .append(Component.text(" (gamemode: " + gamemode + ", scale: " + scale + ")", NamedTextColor.GRAY))
        );

        event.getPlayer().sendMessage(
            Component.text("Use flint & steel on the frame to activate the portal.", NamedTextColor.YELLOW)
        );
    }

    /**
     * Find a configured-eligible frame material adjacent to the sign block.
     * Checks if the sign is a wall sign (attached to a block) and also checks
     * all neighboring blocks for valid block materials.
     */
    private Material findAdjacentFrameMaterial(Block signBlock) {
        // If it's a wall sign, check the block it's attached to
        if (signBlock.getBlockData() instanceof WallSign wallSign) {
            Block attachedTo = signBlock.getRelative(wallSign.getFacing().getOppositeFace());
            if (attachedTo.getType().isBlock() && attachedTo.getType().isSolid()
                    && attachedTo.getType() != Material.AIR) {
                return attachedTo.getType();
            }
        }

        // Check all adjacent blocks for solid block materials
        BlockFace[] faces = {BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST,
                             BlockFace.UP, BlockFace.DOWN};
        for (BlockFace face : faces) {
            Block neighbor = signBlock.getRelative(face);
            Material mat = neighbor.getType();
            if (mat.isBlock() && mat.isSolid() && mat != Material.AIR) {
                return mat;
            }
        }

        return null;
    }
}
