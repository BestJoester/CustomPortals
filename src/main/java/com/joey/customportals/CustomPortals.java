package com.joey.customportals;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.Map;

public class CustomPortals extends JavaPlugin {

    private final Map<Material, PortalDefinition> portalDefinitions = new HashMap<>();
    private PortalDataManager dataManager;
    private boolean multiverseCorePresent;
    private boolean multiverseInventoriesPresent;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        // Create datapacks directory if it doesn't exist
        new java.io.File(getDataFolder(), "datapacks").mkdirs();

        multiverseCorePresent = getServer().getPluginManager().getPlugin("Multiverse-Core") != null;
        multiverseInventoriesPresent = getServer().getPluginManager().getPlugin("Multiverse-Inventories") != null;

        if (multiverseCorePresent) {
            getLogger().info("Multiverse-Core detected.");
        }
        if (multiverseInventoriesPresent) {
            getLogger().info("Multiverse-Inventories detected.");
        }

        loadPortalDefinitions();

        dataManager = new PortalDataManager(getDataFolder(), getLogger());
        dataManager.load();

        // Register listeners
        getServer().getPluginManager().registerEvents(new PortalLightListener(this), this);
        getServer().getPluginManager().registerEvents(new PortalPhysicsListener(this), this);
        PortalTeleportListener teleportListener = new PortalTeleportListener(this);
        getServer().getPluginManager().registerEvents(teleportListener, this);
        WorldHelper worldHelper = teleportListener.getWorldHelper();
        getServer().getPluginManager().registerEvents(new SignPortalListener(this, worldHelper), this);

        // Register commands
        CommandHandler cmdHandler = new CommandHandler(this, worldHelper);
        getCommand("cportal").setExecutor(cmdHandler);
        getCommand("cportal").setTabCompleter(cmdHandler);

        getLogger().info("CustomPortals enabled. " + portalDefinitions.size() + " portal definition(s) loaded.");
    }

    @Override
    public void onDisable() {
        if (dataManager != null) {
            dataManager.save();
        }
        getLogger().info("CustomPortals disabled.");
    }

    public void loadPortalDefinitions() {
        portalDefinitions.clear();
        ConfigurationSection section = getConfig().getConfigurationSection("portals");
        if (section == null) return;

        for (String key : section.getKeys(false)) {
            try {
                Material material = Material.valueOf(key.toUpperCase());
                if (!material.isBlock()) {
                    getLogger().warning("Portal material " + key + " is not a block, skipping.");
                    continue;
                }
                ConfigurationSection ps = section.getConfigurationSection(key);
                if (ps == null) continue;

                String world = ps.getString("world", "");
                double scale = ps.getDouble("scale", getConfig().getDouble("default-scale", 1.0));
                String gamemode = ps.getString("gamemode", "survival");

                if (world.isEmpty()) {
                    getLogger().warning("Portal definition " + key + " has no world, skipping.");
                    continue;
                }

                portalDefinitions.put(material, new PortalDefinition(material, world, scale, gamemode));
                getLogger().info("Loaded portal definition: " + key + " -> " + world + " (scale: " + scale + ")");
            } catch (IllegalArgumentException e) {
                getLogger().warning("Invalid material in portal config: " + key);
            }
        }
    }

    public void addPortalDefinition(PortalDefinition definition) {
        portalDefinitions.put(definition.frameMaterial(), definition);
        // Save to config
        String key = definition.frameMaterial().name();
        getConfig().set("portals." + key + ".world", definition.worldName());
        getConfig().set("portals." + key + ".scale", definition.scale());
        getConfig().set("portals." + key + ".gamemode", definition.gamemode());
        saveConfig();
    }

    public void removePortalDefinition(Material material) {
        portalDefinitions.remove(material);
        getConfig().set("portals." + material.name(), null);
        saveConfig();
    }

    public PortalDefinition getPortalDefinition(Material material) {
        return portalDefinitions.get(material);
    }

    public Map<Material, PortalDefinition> getPortalDefinitions() {
        return portalDefinitions;
    }

    public PortalDataManager getDataManager() {
        return dataManager;
    }

    public boolean isMultiverseCorePresent() {
        return multiverseCorePresent;
    }

    public boolean isMultiverseInventoriesPresent() {
        return multiverseInventoriesPresent;
    }

    /**
     * Look up a world's scale factor. Checks portal definitions that target this world,
     * then falls back to default-scale (1.0). The overworld defaults to 1.0.
     */
    public double getWorldScale(String worldName) {
        for (PortalDefinition def : portalDefinitions.values()) {
            if (def.worldName().equals(worldName)) {
                return def.scale();
            }
        }
        return getDefaultScale();
    }

    public int getMaxPortalWidth() { return getConfig().getInt("max-portal-width", 21); }
    public int getMaxPortalHeight() { return getConfig().getInt("max-portal-height", 21); }
    public int getMinPortalWidth() { return getConfig().getInt("min-portal-width", 2); }
    public int getMinPortalHeight() { return getConfig().getInt("min-portal-height", 3); }
    public int getPortalSearchRadius() { return getConfig().getInt("portal-search-radius", 128); }
    public double getDefaultScale() { return getConfig().getDouble("default-scale", 1.0); }
    public int getTeleportDelay() { return getConfig().getInt("teleport-delay", 80); }
    public boolean isPlayerWorldCreationAllowed() { return getConfig().getBoolean("allow-player-world-creation", true); }
    public String getDefaultInventoryGroup() { return getConfig().getString("default-inventory-group", ""); }
}
