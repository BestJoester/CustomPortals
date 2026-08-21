package com.joey.customportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.io.File;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

public class CommandHandler implements CommandExecutor, TabCompleter {

    private final CustomPortals plugin;
    private final WorldHelper worldHelper;

    public CommandHandler(CustomPortals plugin, WorldHelper worldHelper) {
        this.plugin = plugin;
        this.worldHelper = worldHelper;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("customportals.admin")) {
            sender.sendMessage(Component.text("You don't have permission.", NamedTextColor.RED));
            return true;
        }

        if (args.length == 0) {
            sendUsage(sender);
            return true;
        }

        switch (args[0].toLowerCase()) {
            case "create" -> handleCreate(sender, args);
            case "remove" -> handleRemove(sender, args);
            case "list" -> handleList(sender);
            case "detach" -> handleDetach(sender, args);
            case "delete" -> handleDelete(sender, args);
            case "reload" -> handleReload(sender);
            case "datapacks" -> handleDatapacks(sender);
            case "deleteworld" -> handleDeleteWorld(sender, args);
            case "renameworld" -> handleRenameWorld(sender, args);
            case "adddatapack" -> handleAddDatapack(sender, args);
            default -> sendUsage(sender);
        }

        return true;
    }

    private void handleCreate(CommandSender sender, String[] args) {
        // /cportal create <material> <world> [gamemode] [scale] [--server=name] [datapacks...]
        if (args.length < 3) {
            sender.sendMessage(Component.text("Usage: /cportal create <material> <world> [gamemode] [scale] [--server=name] [datapacks...]", NamedTextColor.RED));
            return;
        }

        // Scan for --server= flag and filter it out
        String server = null;
        List<String> filteredArgs = new ArrayList<>();
        for (String arg : args) {
            if (arg.startsWith("--server=")) {
                server = arg.substring("--server=".length());
                if (server.isEmpty()) server = null;
            } else {
                filteredArgs.add(arg);
            }
        }
        args = filteredArgs.toArray(new String[0]);

        Material material;
        try {
            material = Material.valueOf(args[1].toUpperCase());
            if (!material.isBlock()) {
                sender.sendMessage(Component.text(args[1] + " is not a block material.", NamedTextColor.RED));
                return;
            }
        } catch (IllegalArgumentException e) {
            sender.sendMessage(Component.text("Invalid material: " + args[1], NamedTextColor.RED));
            return;
        }

        String worldName = args[2];
        String gamemode = "survival";
        double scale = plugin.getDefaultScale();
        List<String> datapacks = new ArrayList<>();

        int nextArg = 3;

        // Parse optional gamemode
        if (args.length > nextArg) {
            String arg = args[nextArg].toLowerCase();
            if (arg.equals("survival") || arg.equals("creative") || arg.equals("adventure")) {
                gamemode = arg;
                nextArg++;
            }
        }

        // Parse optional scale
        if (args.length > nextArg) {
            try {
                scale = Double.parseDouble(args[nextArg]);
                if (scale <= 0) throw new NumberFormatException();
                nextArg++;
            } catch (NumberFormatException e) {
                // Not a number — might be a datapack name, handled below
            }
        }

        // Remaining args are datapack names
        for (int i = nextArg; i < args.length; i++) {
            datapacks.add(args[i]);
        }

        if (plugin.getPortalDefinition(material) != null) {
            sender.sendMessage(Component.text(material.name() + " is already linked to a world.", NamedTextColor.YELLOW));
            return;
        }

        // Auto-create the world if it doesn't exist
        if (Bukkit.getWorld(worldName) == null) {
            sender.sendMessage(Component.text("World '" + worldName + "' doesn't exist. Creating...", NamedTextColor.YELLOW));
            World created = worldHelper.createWorld(worldName, gamemode, datapacks.isEmpty() ? null : datapacks);
            if (created == null) {
                sender.sendMessage(Component.text("Failed to create world '" + worldName + "'.", NamedTextColor.RED));
                return;
            }
            // Add to inventory group if configured
            String invGroup = plugin.getDefaultInventoryGroup();
            if (!invGroup.isEmpty()) {
                worldHelper.addToInventoryGroup(worldName, invGroup, gamemode);
            }
            sender.sendMessage(Component.text("World '" + worldName + "' created.", NamedTextColor.GREEN));
        } else if (!gamemode.equals("survival")) {
            // World exists but set gamemode if specified
            worldHelper.setGamemode(worldName, gamemode);
        }

        PortalDefinition definition = new PortalDefinition(material, worldName, scale, gamemode, server);
        plugin.addPortalDefinition(definition);

        String serverInfo = server != null ? ", server: " + server : "";
        sender.sendMessage(
            Component.text("Created portal definition: ", NamedTextColor.GREEN)
                .append(Component.text(material.name(), NamedTextColor.AQUA))
                .append(Component.text(" → " + worldName + " (gamemode: " + gamemode + ", scale: " + scale + serverInfo + ")", NamedTextColor.GRAY))
        );
    }

    private void handleRemove(CommandSender sender, String[] args) {
        // /cportal remove <material>
        if (args.length < 2) {
            sender.sendMessage(Component.text("Usage: /cportal remove <material>", NamedTextColor.RED));
            return;
        }

        Material material;
        try {
            material = Material.valueOf(args[1].toUpperCase());
        } catch (IllegalArgumentException e) {
            sender.sendMessage(Component.text("Invalid material: " + args[1], NamedTextColor.RED));
            return;
        }

        if (plugin.getPortalDefinition(material) == null) {
            sender.sendMessage(Component.text(material.name() + " has no portal definition.", NamedTextColor.YELLOW));
            return;
        }

        plugin.removePortalDefinition(material);
        sender.sendMessage(Component.text("Removed portal definition for " + material.name() + ".", NamedTextColor.GREEN));
    }

    private void handleList(CommandSender sender) {
        sender.sendMessage(Component.text("=== Portal Definitions ===", NamedTextColor.GOLD));
        var definitions = plugin.getPortalDefinitions();
        if (definitions.isEmpty()) {
            sender.sendMessage(Component.text("  No portal definitions.", NamedTextColor.GRAY));
        } else {
            for (var entry : definitions.entrySet()) {
                PortalDefinition def = entry.getValue();
                sender.sendMessage(
                    Component.text("  " + def.frameMaterial().name(), NamedTextColor.AQUA)
                        .append(Component.text(" → " + def.worldName(), NamedTextColor.WHITE))
                        .append(Component.text(" (scale: " + def.scale() + ", gamemode: " + def.gamemode() + ")", NamedTextColor.GRAY))
                );
            }
        }

        sender.sendMessage(Component.text("=== Active Portals ===", NamedTextColor.GOLD));
        Collection<PortalInstance> portals = plugin.getDataManager().getAllPortals();
        if (portals.isEmpty()) {
            sender.sendMessage(Component.text("  No active portals.", NamedTextColor.GRAY));
        } else {
            for (PortalInstance portal : portals) {
                String status = portal.isLinked() ? "ACTIVE" : "INACTIVE";
                NamedTextColor statusColor = portal.isLinked() ? NamedTextColor.GREEN : NamedTextColor.RED;
                Location c1 = portal.getCorner1();
                String locStr = c1 != null ?
                    c1.getBlockX() + "," + c1.getBlockY() + "," + c1.getBlockZ() :
                    "unknown";
                sender.sendMessage(
                    Component.text("  [" + status + "] ", statusColor)
                        .append(Component.text(portal.getWorldName(), NamedTextColor.WHITE))
                        .append(Component.text(" → " + portal.getDestinationWorld(), NamedTextColor.AQUA))
                        .append(Component.text(" at " + locStr, NamedTextColor.GRAY))
                        .append(Component.text(" (" + portal.getFrameMaterial().name() + ")", NamedTextColor.DARK_GRAY))
                );
            }
        }
    }

    private void handleDetach(CommandSender sender, String[] args) {
        // /cportal detach <x> <y> <z> [world]
        if (args.length < 4) {
            sender.sendMessage(Component.text("Usage: /cportal detach <x> <y> <z> [world]", NamedTextColor.RED));
            return;
        }

        Location loc = parseLocation(sender, args, 1);
        if (loc == null) return;

        PortalInstance portal = plugin.getDataManager().getPortalAt(loc);
        if (portal == null) {
            // Also try finding by corner location
            portal = findPortalNear(loc);
        }

        if (portal == null) {
            sender.sendMessage(Component.text("No portal found at that location.", NamedTextColor.RED));
            return;
        }

        // Deactivate: remove portal blocks, mark unlinked
        for (Location interior : portal.getInteriorBlocks()) {
            Block block = interior.getBlock();
            if (block.getType() == Material.NETHER_PORTAL) {
                block.setType(Material.AIR, false);
            }
        }
        portal.setLinked(false);
        plugin.getDataManager().save();

        sender.sendMessage(Component.text("Portal detached (frame kept, portal blocks removed).", NamedTextColor.GREEN));
    }

    private void handleDelete(CommandSender sender, String[] args) {
        // /cportal delete <x> <y> <z> [world]
        if (args.length < 4) {
            sender.sendMessage(Component.text("Usage: /cportal delete <x> <y> <z> [world]", NamedTextColor.RED));
            return;
        }

        Location loc = parseLocation(sender, args, 1);
        if (loc == null) return;

        PortalInstance portal = plugin.getDataManager().getPortalAt(loc);
        if (portal == null) {
            portal = findPortalNear(loc);
        }

        if (portal == null) {
            sender.sendMessage(Component.text("No portal found at that location.", NamedTextColor.RED));
            return;
        }

        // If this portal points to another server, ask the coordinator to delete
        // the paired portal on the remote side too. We compute the paired portal's
        // coordinates the same way a teleport would (scaled source coords).
        String destServer = portal.getDestinationServer();
        if (destServer != null && !destServer.isEmpty() && plugin.isVelocityMode()) {
            CoordinatorClient coordinator = plugin.getCoordinatorClient();
            if (coordinator != null && coordinator.isConnected()) {
                double sourceScale = plugin.getWorldScale(portal.getWorldName());
                double destScale = plugin.getWorldScale(portal.getDestinationWorld());
                double ratio = destScale / sourceScale;
                int destX = (int) (portal.getCorner1().getBlockX() * ratio);
                int destZ = (int) (portal.getCorner1().getBlockZ() * ratio);
                coordinator.sendDelete(destServer, portal.getDestinationWorld(), destX, destZ);
                sender.sendMessage(Component.text("Sent delete request to ", NamedTextColor.GRAY)
                        .append(Component.text(destServer, NamedTextColor.AQUA))
                        .append(Component.text(" for paired portal.", NamedTextColor.GRAY)));
            } else {
                sender.sendMessage(Component.text(
                        "Coordinator offline — the paired portal on '" + destServer
                                + "' was NOT deleted. Run /cportal delete there manually.",
                        NamedTextColor.YELLOW));
            }
        }

        // Remove portal blocks
        for (Location interior : portal.getInteriorBlocks()) {
            Block block = interior.getBlock();
            if (block.getType() == Material.NETHER_PORTAL) {
                block.setType(Material.AIR, false);
            }
        }

        // Remove frame blocks around the portal
        for (Location interior : portal.getInteriorBlocks()) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        Block neighbor = interior.getBlock().getRelative(dx, dy, dz);
                        if (neighbor.getType() == portal.getFrameMaterial()) {
                            neighbor.setType(Material.AIR, false);
                        }
                    }
                }
            }
        }

        // Remove from data
        plugin.getDataManager().removePortal(portal.getId());

        sender.sendMessage(Component.text("Portal deleted (portal blocks and frame removed).", NamedTextColor.GREEN));
    }

    private void handleReload(CommandSender sender) {
        plugin.reloadConfig();
        plugin.loadPortalDefinitions();
        plugin.getDataManager().load();
        sender.sendMessage(Component.text("CustomPortals configuration reloaded.", NamedTextColor.GREEN));
    }

    private void handleDatapacks(CommandSender sender) {
        List<String> packs = worldHelper.getAvailableDatapacks();
        sender.sendMessage(Component.text("=== Available Datapacks ===", NamedTextColor.GOLD));
        if (packs.isEmpty()) {
            sender.sendMessage(Component.text("  None. Place datapacks in plugins/CustomPortals/datapacks/", NamedTextColor.GRAY));
        } else {
            for (String pack : packs) {
                sender.sendMessage(Component.text("  " + pack, NamedTextColor.AQUA));
            }
        }
    }

    private void handleDeleteWorld(CommandSender sender, String[] args) {
        // /cportal deleteworld <worldname> [--purge]
        if (args.length < 2) {
            sender.sendMessage(Component.text("Usage: /cportal deleteworld <worldname> [--purge]", NamedTextColor.RED));
            sender.sendMessage(Component.text("  --purge: also delete the world folder from disk", NamedTextColor.GRAY));
            return;
        }

        String worldName = args[1];
        boolean purge = false;
        for (int i = 2; i < args.length; i++) {
            if (args[i].equalsIgnoreCase("--purge")) {
                purge = true;
            }
        }

        // Safety: don't delete the main world
        World mainWorld = Bukkit.getWorlds().get(0);
        if (mainWorld.getName().equals(worldName)) {
            sender.sendMessage(Component.text("Cannot delete the main world.", NamedTextColor.RED));
            return;
        }

        // Remove all portal instances in or targeting this world
        List<PortalInstance> toRemove = new ArrayList<>();
        for (PortalInstance portal : plugin.getDataManager().getAllPortals()) {
            if (portal.getWorldName().equals(worldName) || portal.getDestinationWorld().equals(worldName)) {
                toRemove.add(portal);
            }
        }

        for (PortalInstance portal : toRemove) {
            // Remove portal blocks if the world is loaded, but keep frames
            World portalWorld = Bukkit.getWorld(portal.getWorldName());
            if (portalWorld != null) {
                for (Location interior : portal.getInteriorBlocks()) {
                    // Resolve block via world directly — Location's world ref may be null
                    Block block = portalWorld.getBlockAt(
                        interior.getBlockX(), interior.getBlockY(), interior.getBlockZ());
                    if (block.getType() == Material.NETHER_PORTAL) {
                        block.setType(Material.AIR, false);
                    }
                }
            }
            portal.setLinked(false);
        }
        plugin.getDataManager().save();

        // Remove portal definition that targets this world
        Material defMaterial = null;
        for (var entry : plugin.getPortalDefinitions().entrySet()) {
            if (entry.getValue().worldName().equals(worldName)) {
                defMaterial = entry.getKey();
                break;
            }
        }
        if (defMaterial != null) {
            plugin.removePortalDefinition(defMaterial);
            sender.sendMessage(Component.text("Removed portal definition for " + defMaterial.name() + ".", NamedTextColor.YELLOW));
        }

        // Always unload from Bukkit first (teleport any players out)
        World world = Bukkit.getWorld(worldName);
        if (world != null) {
            World fallback = Bukkit.getWorlds().get(0);
            for (Player p : world.getPlayers()) {
                p.teleport(fallback.getSpawnLocation());
                p.sendMessage(Component.text("World '" + worldName + "' is being removed.", NamedTextColor.YELLOW));
            }
            Bukkit.unloadWorld(world, true);
        }

        // Remove from Multiverse-Core (unregister from worlds.yml)
        if (plugin.isMultiverseCorePresent()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv remove " + worldName);
        }

        // Remove from Multiverse-Inventories groups
        if (plugin.isMultiverseInventoriesPresent()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mvinv removeworld " + worldName);
        }

        // If purging and folder still exists (MV didn't delete it, or no MV), delete manually
        if (purge) {
            // Schedule deletion for next tick to give Bukkit time to release file handles
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                java.io.File worldFolder = new java.io.File(Bukkit.getWorldContainer(), worldName);
                if (worldFolder.exists()) {
                    if (deleteDirectory(worldFolder)) {
                        sender.sendMessage(Component.text("World folder deleted.", NamedTextColor.GREEN));
                    } else {
                        sender.sendMessage(Component.text("Could not fully delete world folder. It may need manual removal after server restart.", NamedTextColor.YELLOW));
                    }
                }
            }, 20L); // 1 second delay
        }

        String action = purge ? "deleted" : "unloaded (files kept)";
        sender.sendMessage(
            Component.text("World '" + worldName + "' " + action + ". ", NamedTextColor.GREEN)
                .append(Component.text(toRemove.size() + " portal(s) deactivated.", NamedTextColor.GRAY))
        );
    }

    private boolean deleteDirectory(java.io.File dir) {
        java.io.File[] files = dir.listFiles();
        boolean success = true;
        if (files != null) {
            for (java.io.File file : files) {
                // Skip SMB lock files
                if (file.getName().startsWith(".__smb")) continue;
                if (file.isDirectory()) {
                    if (!deleteDirectory(file)) success = false;
                } else {
                    if (!file.delete()) success = false;
                }
            }
        }
        if (!dir.delete()) success = false;
        return success;
    }

    private void handleAddDatapack(CommandSender sender, String[] args) {
        // /cportal adddatapack <world> <datapack...>
        if (args.length < 3) {
            sender.sendMessage(Component.text("Usage: /cportal adddatapack <world> <datapack...>", NamedTextColor.RED));
            return;
        }

        String worldName = args[1];
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            sender.sendMessage(Component.text("World not found or not loaded: " + worldName, NamedTextColor.RED));
            return;
        }

        List<String> datapacks = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            datapacks.add(args[i]);
        }

        // Copy datapacks to the world folder and enable them
        worldHelper.copyDatapacks(worldName, datapacks);
        worldHelper.enableDatapacks(worldName, datapacks);

        sender.sendMessage(
            Component.text("Added " + datapacks.size() + " datapack(s) to world '" + worldName + "'. ", NamedTextColor.GREEN)
                .append(Component.text("You may need to reload the world for terrain datapacks to affect new chunks.", NamedTextColor.GRAY))
        );
    }

    private void handleRenameWorld(CommandSender sender, String[] args) {
        // /cportal renameworld <oldname> <newname>
        if (args.length < 3) {
            sender.sendMessage(Component.text("Usage: /cportal renameworld <oldname> <newname>", NamedTextColor.RED));
            return;
        }

        String oldName = args[1];
        String newName = args[2];

        // Safety checks
        World mainWorld = Bukkit.getWorlds().get(0);
        if (mainWorld.getName().equals(oldName)) {
            sender.sendMessage(Component.text("Cannot rename the main world.", NamedTextColor.RED));
            return;
        }
        if (Bukkit.getWorld(newName) != null) {
            sender.sendMessage(Component.text("A world named '" + newName + "' already exists.", NamedTextColor.RED));
            return;
        }
        File newFolder = new File(Bukkit.getWorldContainer(), newName);
        if (newFolder.exists()) {
            sender.sendMessage(Component.text("A folder named '" + newName + "' already exists on disk.", NamedTextColor.RED));
            return;
        }

        // Teleport players out and unload the world
        World world = Bukkit.getWorld(oldName);
        if (world != null) {
            World fallback = Bukkit.getWorlds().get(0);
            for (Player p : world.getPlayers()) {
                p.teleport(fallback.getSpawnLocation());
                p.sendMessage(Component.text("World '" + oldName + "' is being renamed to '" + newName + "'.", NamedTextColor.YELLOW));
            }
            Bukkit.unloadWorld(world, true);
        }

        // Remove from Multiverse if present
        if (plugin.isMultiverseCorePresent()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv remove " + oldName);
        }

        // Rename the folder on disk
        File oldFolder = new File(Bukkit.getWorldContainer(), oldName);
        if (!oldFolder.exists()) {
            sender.sendMessage(Component.text("World folder not found: " + oldName, NamedTextColor.RED));
            return;
        }
        if (!oldFolder.renameTo(newFolder)) {
            sender.sendMessage(Component.text("Failed to rename world folder. It may be locked by another process.", NamedTextColor.RED));
            return;
        }

        // Re-import under new name
        if (plugin.isMultiverseCorePresent()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv import " + newName + " NORMAL");
        } else {
            worldHelper.ensureWorldLoaded(newName);
        }

        // Update all portal instances that reference the old world name
        int updated = 0;
        for (PortalInstance portal : plugin.getDataManager().getAllPortals()) {
            boolean changed = false;
            if (portal.getWorldName().equals(oldName)) {
                portal.setWorldName(newName);
                changed = true;
            }
            if (portal.getDestinationWorld().equals(oldName)) {
                portal.setDestinationWorld(newName);
                changed = true;
            }
            if (changed) updated++;
        }
        plugin.getDataManager().save();

        // Update portal definitions in config
        for (var entry : plugin.getPortalDefinitions().entrySet()) {
            PortalDefinition def = entry.getValue();
            if (def.worldName().equals(oldName)) {
                plugin.removePortalDefinition(def.frameMaterial());
                plugin.addPortalDefinition(new PortalDefinition(
                    def.frameMaterial(), newName, def.scale(), def.gamemode(), def.server()
                ));
                break; // Map was modified, stop iterating
            }
        }

        sender.sendMessage(
            Component.text("World renamed: ", NamedTextColor.GREEN)
                .append(Component.text(oldName, NamedTextColor.YELLOW))
                .append(Component.text(" → ", NamedTextColor.GREEN))
                .append(Component.text(newName, NamedTextColor.AQUA))
                .append(Component.text(" (" + updated + " portal(s) updated)", NamedTextColor.GRAY))
        );
    }

    private void sendUsage(CommandSender sender) {
        sender.sendMessage(Component.text("=== CustomPortals Commands ===", NamedTextColor.GOLD));
        sender.sendMessage(Component.text("/cportal create <material> <world> [gamemode] [scale] [--server=name] [datapacks...]", NamedTextColor.YELLOW)
            .append(Component.text(" - Link a material to a world", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal remove <material>", NamedTextColor.YELLOW)
            .append(Component.text(" - Unlink a material", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal list", NamedTextColor.YELLOW)
            .append(Component.text(" - Show all definitions and portals", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal detach <x> <y> <z> [world]", NamedTextColor.YELLOW)
            .append(Component.text(" - Deactivate a portal", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal delete <x> <y> <z> [world]", NamedTextColor.YELLOW)
            .append(Component.text(" - Fully remove a portal", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal reload", NamedTextColor.YELLOW)
            .append(Component.text(" - Reload config", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal deleteworld <world> [--purge]", NamedTextColor.YELLOW)
            .append(Component.text(" - Unload world + deactivate portals (--purge deletes files)", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal renameworld <old> <new>", NamedTextColor.YELLOW)
            .append(Component.text(" - Rename a world and update all portal references", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal adddatapack <world> <datapacks...>", NamedTextColor.YELLOW)
            .append(Component.text(" - Add datapacks to an existing world", NamedTextColor.GRAY)));
        sender.sendMessage(Component.text("/cportal datapacks", NamedTextColor.YELLOW)
            .append(Component.text(" - List available datapacks", NamedTextColor.GRAY)));
    }

    private Location parseLocation(CommandSender sender, String[] args, int startIndex) {
        try {
            int x = Integer.parseInt(args[startIndex]);
            int y = Integer.parseInt(args[startIndex + 1]);
            int z = Integer.parseInt(args[startIndex + 2]);

            World world;
            if (args.length > startIndex + 3) {
                world = Bukkit.getWorld(args[startIndex + 3]);
                if (world == null) {
                    sender.sendMessage(Component.text("World not found: " + args[startIndex + 3], NamedTextColor.RED));
                    return null;
                }
            } else if (sender instanceof Player player) {
                world = player.getWorld();
            } else {
                sender.sendMessage(Component.text("Specify a world name when running from console.", NamedTextColor.RED));
                return null;
            }

            return new Location(world, x, y, z);
        } catch (NumberFormatException e) {
            sender.sendMessage(Component.text("Invalid coordinates.", NamedTextColor.RED));
            return null;
        }
    }

    private PortalInstance findPortalNear(Location loc) {
        for (PortalInstance portal : plugin.getDataManager().getAllPortals()) {
            Location c1 = portal.getCorner1();
            if (c1 != null && c1.getWorld() != null && loc.getWorld() != null
                    && c1.getWorld().getName().equals(loc.getWorld().getName())) {
                double dist = c1.distance(loc);
                if (dist < 5) {
                    return portal;
                }
            }
        }
        return null;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("customportals.admin")) return List.of();

        if (args.length == 1) {
            return filterCompletions(
                Arrays.asList("create", "remove", "list", "detach", "delete", "deleteworld", "renameworld", "adddatapack", "reload", "datapacks"),
                args[0]
            );
        }

        if (args.length == 2) {
            switch (args[0].toLowerCase()) {
                case "create" -> {
                    // Suggest block materials
                    return filterCompletions(
                        Arrays.stream(Material.values())
                            .filter(Material::isBlock)
                            .map(m -> m.name().toLowerCase())
                            .collect(Collectors.toList()),
                        args[1]
                    );
                }
                case "adddatapack" -> {
                    // Suggest world names
                    return filterCompletions(
                        Bukkit.getWorlds().stream()
                            .map(World::getName)
                            .collect(Collectors.toList()),
                        args[1]
                    );
                }
                case "deleteworld", "renameworld" -> {
                    // Suggest world names (excluding main world)
                    String mainWorld = Bukkit.getWorlds().get(0).getName();
                    return filterCompletions(
                        Bukkit.getWorlds().stream()
                            .map(World::getName)
                            .filter(n -> !n.equals(mainWorld))
                            .collect(Collectors.toList()),
                        args[1]
                    );
                }
                case "remove" -> {
                    // Suggest registered materials
                    return filterCompletions(
                        plugin.getPortalDefinitions().keySet().stream()
                            .map(m -> m.name().toLowerCase())
                            .collect(Collectors.toList()),
                        args[1]
                    );
                }
            }
        }

        if (args[0].equalsIgnoreCase("deleteworld") && args.length == 3) {
            return filterCompletions(Arrays.asList("--purge"), args[2]);
        }

        if (args[0].equalsIgnoreCase("adddatapack") && args.length >= 3) {
            return filterCompletions(worldHelper.getAvailableDatapacks(), args[args.length - 1]);
        }

        if (args[0].equalsIgnoreCase("create")) {
            if (args.length == 3) {
                // Suggest world names
                return filterCompletions(
                    Bukkit.getWorlds().stream()
                        .map(World::getName)
                        .collect(Collectors.toList()),
                    args[2]
                );
            }
            if (args.length == 4) {
                // Suggest gamemodes
                return filterCompletions(
                    Arrays.asList("survival", "creative", "adventure"),
                    args[3]
                );
            }
            if (args.length == 5) {
                // Suggest common scale values
                return filterCompletions(
                    Arrays.asList("0.125", "0.25", "0.5", "1.0", "2.0", "4.0", "8.0"),
                    args[4]
                );
            }
            if (args.length >= 6) {
                // Suggest available datapacks
                return filterCompletions(worldHelper.getAvailableDatapacks(), args[args.length - 1]);
            }
        }

        return List.of();
    }

    private List<String> filterCompletions(List<String> options, String input) {
        String lower = input.toLowerCase();
        return options.stream()
            .filter(s -> s.toLowerCase().startsWith(lower))
            .limit(50) // Don't send too many completions
            .collect(Collectors.toList());
    }
}
