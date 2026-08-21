package com.joey.customportals;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.logging.Logger;

public class WorldHelper {

    private final CustomPortals plugin;
    private final Logger logger;

    public WorldHelper(CustomPortals plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();
    }

    /**
     * Ensure a world is loaded. Try Bukkit.getWorld first, then Multiverse mv load, then log error.
     * Returns the World if loaded, null otherwise.
     */
    public World ensureWorldLoaded(String worldName) {
        World world = Bukkit.getWorld(worldName);
        if (world != null) return world;

        // Try Multiverse load if available
        if (plugin.isMultiverseCorePresent()) {
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv load " + worldName);
            world = Bukkit.getWorld(worldName);
            if (world != null) {
                logger.info("Loaded world '" + worldName + "' via Multiverse.");
                return world;
            }
        }

        logger.warning("Could not load world: " + worldName);
        return null;
    }

    /**
     * Get or create a world. If the world is already loaded, returns it.
     * Otherwise creates it with the given gamemode. Used by cross-server handler.
     */
    public World getOrCreateWorld(String name, String gamemode, double scale) {
        World world = Bukkit.getWorld(name);
        if (world != null) return world;

        // Try to load it first
        world = ensureWorldLoaded(name);
        if (world != null) return world;

        // Create it
        return createWorld(name, gamemode != null ? gamemode : "survival");
    }

    /**
     * Create a new world. Uses Multiverse if available, otherwise vanilla WorldCreator.
     */
    public World createWorld(String name, String gamemode) {
        return createWorld(name, gamemode, null);
    }

    /**
     * Create a new world with optional datapacks from the global datapacks folder.
     * @param datapacks list of datapack names to copy from plugins/CustomPortals/datapacks/, or null for none
     */
    public World createWorld(String name, String gamemode, java.util.List<String> datapacks) {
        World existing = Bukkit.getWorld(name);
        if (existing != null) return existing;

        boolean hasDatapacks = datapacks != null && !datapacks.isEmpty();

        // Copy specified datapacks before world creation
        if (hasDatapacks) {
            copyDatapacks(name, datapacks);
        }

        if (hasDatapacks) {
            // Datapacks must be discovered and enabled BEFORE world creation
            // so terrain generation datapacks affect the initial spawn chunks.
            // 1. Copy packs to world folder
            // 2. Refresh pack discovery so server sees them
            // 3. Enable each pack
            // 4. Create the world
            enableDatapacks(name, datapacks);

            World world = createWorldVanilla(name);
            if (world != null) {
                if (plugin.isMultiverseCorePresent()) {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv import " + name + " NORMAL");
                }
                if (gamemode != null && !gamemode.isEmpty()) {
                    setGamemode(name, gamemode);
                }
            }
            return world;
        }

        if (plugin.isMultiverseCorePresent()) {
            // Try mv create first; if world folder already exists, try mv import instead
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv create " + name + " NORMAL");
            World world = Bukkit.getWorld(name);
            if (world == null) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv import " + name + " NORMAL");
                world = Bukkit.getWorld(name);
            }
            if (world != null) {
                if (gamemode != null && !gamemode.isEmpty()) {
                    setGamemode(name, gamemode);
                }
                logger.info("Created world '" + name + "' via Multiverse.");
                return world;
            }
        }

        return createWorldVanilla(name);
    }

    private World createWorldVanilla(String name) {
        try {
            World world = new WorldCreator(name)
                .environment(World.Environment.NORMAL)
                .createWorld();
            if (world != null) {
                logger.info("Created world '" + name + "' via vanilla WorldCreator.");
            }
            return world;
        } catch (Exception e) {
            logger.warning("Failed to create world '" + name + "': " + e.getMessage());
            return null;
        }
    }

    /**
     * Copy specific datapacks from the plugin's datapacks/ folder into a world's datapacks/ folder.
     * Order is preserved — datapacks are copied in the order they appear in the list.
     */
    public void copyDatapacks(String worldName, java.util.List<String> datapackNames) {
        File globalDatapacks = new File(plugin.getDataFolder(), "datapacks");
        if (!globalDatapacks.exists() || !globalDatapacks.isDirectory()) {
            logger.warning("Global datapacks folder not found: " + globalDatapacks.getPath());
            return;
        }

        // Create the world folder and datapacks subfolder
        File serverRoot = Bukkit.getWorldContainer();
        File worldDatapacks = new File(new File(serverRoot, worldName), "datapacks");
        if (!worldDatapacks.mkdirs() && !worldDatapacks.exists()) {
            logger.warning("Could not create datapacks directory for world: " + worldName);
            return;
        }

        for (String packName : datapackNames) {
            // Try as zip file first, then as directory
            File pack = new File(globalDatapacks, packName + ".zip");
            if (!pack.exists()) {
                pack = new File(globalDatapacks, packName);
            }
            if (!pack.exists()) {
                logger.warning("Datapack not found: " + packName);
                continue;
            }

            try {
                Path source = pack.toPath();
                Path dest = worldDatapacks.toPath().resolve(pack.getName());
                if (pack.isDirectory()) {
                    copyDirectory(source, dest);
                } else {
                    Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
                }
                logger.info("Copied datapack '" + pack.getName() + "' to world '" + worldName + "'");
            } catch (IOException e) {
                logger.warning("Failed to copy datapack '" + pack.getName() + "': " + e.getMessage());
            }
        }
    }

    /**
     * Discover and enable datapacks using Paper's DatapackManager API.
     * Must be called after copyDatapacks and before world creation so terrain
     * generation datapacks affect the initial spawn chunks.
     * Order is preserved — datapacks are enabled in the order they appear in the list.
     */
    public void enableDatapacks(String worldName, java.util.List<String> datapackNames) {
        File globalDatapacks = new File(plugin.getDataFolder(), "datapacks");

        // Tell Paper to re-scan for datapacks so it finds our newly copied ones
        io.papermc.paper.datapack.DatapackManager dm = Bukkit.getDatapackManager();
        dm.refreshPacks();
        logger.info("Refreshed datapack discovery for world '" + worldName + "'");

        // Enable each pack in order
        for (String packName : datapackNames) {
            File zipFile = new File(globalDatapacks, packName + ".zip");
            String fileName = zipFile.exists() ? packName + ".zip" : packName;
            String packId = "file/" + fileName;

            io.papermc.paper.datapack.Datapack pack = dm.getPack(packId);
            if (pack != null) {
                if (!pack.isEnabled()) {
                    pack.setEnabled(true);
                    logger.info("Enabled datapack '" + packId + "' for world '" + worldName + "'");
                } else {
                    logger.info("Datapack '" + packId + "' already enabled for world '" + worldName + "'");
                }
            } else {
                // Fallback to command if API can't find it
                logger.warning("DatapackManager couldn't find '" + packId + "', trying command fallback");
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                    "minecraft:datapack enable \"" + packId + "\"");
            }
        }
    }

    /**
     * List available datapacks in the global datapacks folder.
     */
    public java.util.List<String> getAvailableDatapacks() {
        java.util.List<String> result = new java.util.ArrayList<>();
        File globalDatapacks = new File(plugin.getDataFolder(), "datapacks");
        if (!globalDatapacks.exists() || !globalDatapacks.isDirectory()) return result;

        File[] packs = globalDatapacks.listFiles();
        if (packs == null) return result;

        for (File pack : packs) {
            String name = pack.getName();
            if (pack.isDirectory()) {
                result.add(name);
            } else if (name.endsWith(".zip")) {
                result.add(name.substring(0, name.length() - 4));
            }
        }
        return result;
    }

    private void copyDirectory(Path source, Path dest) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(dest.resolve(source.relativize(dir)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.copy(file, dest.resolve(source.relativize(file)), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Set gamemode on a world via Multiverse.
     */
    public void setGamemode(String worldName, String gamemode) {
        if (!plugin.isMultiverseCorePresent()) return;
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
            "mv modify set gamemode " + gamemode + " " + worldName);
    }

    /**
     * Add a world to the appropriate Multiverse-Inventories group based on gamemode.
     * If the gamemode is in the shared-inventory-gamemodes list, it joins the default group.
     * Otherwise it gets its own separate group (named after the gamemode, e.g. "creative").
     */
    public void addToInventoryGroup(String worldName, String groupName, String gamemode) {
        if (!plugin.isMultiverseInventoriesPresent()) return;
        if (groupName == null || groupName.isEmpty()) return;

        java.util.List<String> sharedGamemodes = plugin.getConfig().getStringList("shared-inventory-gamemodes");

        if (sharedGamemodes.isEmpty() || sharedGamemodes.contains(gamemode.toLowerCase())) {
            // Gamemode is allowed in the shared group
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                "mvinv add-worlds " + groupName + " " + worldName);
            logger.info("Added world '" + worldName + "' to inventory group '" + groupName + "'");
        } else {
            // Different gamemode — create group if needed, then add world
            String separateGroup = gamemode.toLowerCase();
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                "mvinv create-group " + separateGroup + " all");
            Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                "mvinv add-worlds " + separateGroup + " " + worldName);
            logger.info("Added world '" + worldName + "' to separate inventory group '" + separateGroup + "' (gamemode: " + gamemode + ")");
        }
    }

    /**
     * Add a world to a Multiverse-Inventories group (no gamemode check).
     */
    public void addToInventoryGroup(String worldName, String groupName) {
        addToInventoryGroup(worldName, groupName, "survival");
    }
}
