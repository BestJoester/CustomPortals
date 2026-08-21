package com.joey.customportals;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class CustomPortals extends JavaPlugin {

    private final Map<Material, PortalDefinition> portalDefinitions = new HashMap<>();
    private PortalDataManager dataManager;
    private WorldHelper worldHelper;
    private CrossServerHandler crossServerHandler;
    private CoordinatorClient coordinatorClient;
    private HuskSyncWorldIsolator huskSyncIsolator;
    private DepartureTracker departureTracker;
    private boolean multiverseCorePresent;
    private boolean multiverseInventoriesPresent;
    private boolean huskSyncPresent;

    /**
     * Players who arrived via a portal and haven't stepped out of it yet.
     * While a player is in this set, portal events are suppressed for them —
     * they must walk out of the portal block before it can teleport them again.
     * This mirrors vanilla nether portal behavior.
     */
    private final Set<UUID> stickyArrivals = ConcurrentHashMap.newKeySet();

    public void markStickyArrival(UUID uuid) { stickyArrivals.add(uuid); }
    public void clearStickyArrival(UUID uuid) { stickyArrivals.remove(uuid); }
    public boolean isStickyArrival(UUID uuid) { return stickyArrivals.contains(uuid); }

    /**
     * Coordinator-tracked pending arrivals. When a remote source server asks
     * this server (via prepare) to build a destination portal, we store the
     * final teleport target here keyed by player UUID. This is the authoritative
     * source of arrival data — PDC is unreliable because HuskSync can race and
     * restore a stale snapshot over the fresh data the source server just wrote.
     */
    /**
     * @param bedRespawn true when this arrival is a cross-server bed respawn
     *                   after death. The destination server will forcibly reset
     *                   the player to vanilla post-death state (empty inventory,
     *                   full health, 0 XP, etc) after the teleport, AFTER
     *                   Multiverse-Inventories has had a chance to restore its
     *                   stored per-world profile on join. Without this flag,
     *                   MVI's stored profile (which remembers the pre-portal
     *                   state from when the player last left the destination
     *                   world) clobbers HuskSync's post-death snapshot and the
     *                   player sees their pre-portal inventory.
     */
    public record PendingArrival(String worldName, double x, double y, double z, float yaw, float pitch,
                                 boolean bedRespawn, long timestamp) {}
    private final Map<UUID, PendingArrival> pendingCoordinatorArrivals = new ConcurrentHashMap<>();

    public void putPendingArrival(UUID uuid, PendingArrival arrival) {
        pendingCoordinatorArrivals.put(uuid, arrival);
    }
    public PendingArrival takePendingArrival(UUID uuid) {
        return pendingCoordinatorArrivals.remove(uuid);
    }
    /** Read without removing — used by PlayerSpawnLocationEvent to place the
     *  player at the correct spot on initial login, so {@link CrossServerHandler#handlePlayerArrival}
     *  can then take+teleport to the same spot without visible movement. */
    public PendingArrival peekPendingArrival(UUID uuid) {
        return pendingCoordinatorArrivals.get(uuid);
    }
    public void expireStalePendingArrivals() {
        long now = System.currentTimeMillis();
        pendingCoordinatorArrivals.entrySet().removeIf(e -> now - e.getValue().timestamp() > 60000);
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();

        // Create datapacks directory if it doesn't exist
        new java.io.File(getDataFolder(), "datapacks").mkdirs();

        multiverseCorePresent = getServer().getPluginManager().getPlugin("Multiverse-Core") != null;
        multiverseInventoriesPresent = getServer().getPluginManager().getPlugin("Multiverse-Inventories") != null;
        huskSyncPresent = getServer().getPluginManager().getPlugin("HuskSync") != null;

        if (multiverseCorePresent) {
            getLogger().info("Multiverse-Core detected.");
        }
        if (multiverseInventoriesPresent) {
            getLogger().info("Multiverse-Inventories detected.");
        }
        if (huskSyncPresent) {
            getLogger().info("HuskSync detected.");
        }

        loadPortalDefinitions();

        dataManager = new PortalDataManager(getDataFolder(), getLogger());
        dataManager.load();

        // Register listeners
        getServer().getPluginManager().registerEvents(new PortalLightListener(this), this);
        getServer().getPluginManager().registerEvents(new PortalPhysicsListener(this), this);
        PortalTeleportListener teleportListener = new PortalTeleportListener(this);
        getServer().getPluginManager().registerEvents(teleportListener, this);
        worldHelper = teleportListener.getWorldHelper();
        getServer().getPluginManager().registerEvents(new SignPortalListener(this, worldHelper), this);
        getServer().getPluginManager().registerEvents(new WorldCleanupListener(this), this);

        if (isDefaultSpawnWorldEnabled()) {
            getServer().getPluginManager().registerEvents(new DefaultSpawnListener(this), this);
            getLogger().info("Default spawn world enabled: " + getDefaultSpawnWorld());
        }

        // Register HuskSync world isolator whenever HuskSync is installed.
        // If the synced-worlds list is empty, ALL worlds on this backend are
        // treated as non-synced — the isolator will stash the incoming cluster
        // snapshot on join and override quit-saves with it, so this backend
        // never pushes any state into the HuskSync cluster. That's exactly the
        // behavior we want for fully-isolated backends like "newgameplus".
        // Deferred into a separate method so HuskSync class references don't
        // load unless the plugin is present.
        if (huskSyncPresent) {
            registerHuskSyncIsolator();
        }

        // Register cross-server handler if velocity mode is enabled
        if (isVelocityMode()) {
            crossServerHandler = new CrossServerHandler(this);
            crossServerHandler.register();
            getLogger().info("Velocity mode enabled — cross-server portals active.");

            departureTracker = new DepartureTracker(this);
            getServer().getPluginManager().registerEvents(departureTracker, this);
            getLogger().info("Departure tracker enabled (restore-logout-position: "
                    + isRestoreLogoutPosition() + ").");

            // Cross-server bed spawn tracking (PDC-based, synced via HuskSync).
            if (getThisServerName() != null) {
                getServer().getPluginManager().registerEvents(new BedSpawnListener(this), this);
                getLogger().info("Cross-server bed spawn tracking enabled.");
            }

            String coordHost = getConfig().getString("coordinator-host", "");
            int coordPort = getConfig().getInt("coordinator-port", 0);
            String coordSecret = getConfig().getString("coordinator-secret", "");
            String thisName = getThisServerName();
            if (coordHost != null && !coordHost.isEmpty() && coordPort > 0
                    && coordSecret != null && !coordSecret.isEmpty() && thisName != null) {
                coordinatorClient = new CoordinatorClient(this, coordHost, coordPort, coordSecret, thisName);
                coordinatorClient.start();
                getLogger().info("Connecting to coordinator at " + coordHost + ":" + coordPort + " as '" + thisName + "'");
            } else {
                getLogger().warning("Velocity mode is on but coordinator settings are incomplete — "
                        + "cross-server portals will fall back to the legacy PDC arrival path.");
            }
        }

        // Register commands
        CommandHandler cmdHandler = new CommandHandler(this, worldHelper);
        getCommand("cportal").setExecutor(cmdHandler);
        getCommand("cportal").setTabCompleter(cmdHandler);

        getLogger().info("CustomPortals enabled. " + portalDefinitions.size() + " portal definition(s) loaded.");
    }

    @Override
    public void onDisable() {
        if (coordinatorClient != null) {
            coordinatorClient.stop();
        }
        if (crossServerHandler != null) {
            crossServerHandler.unregister();
        }
        if (departureTracker != null) {
            departureTracker.save();
        }
        if (dataManager != null) {
            dataManager.save();
        }
        getLogger().info("CustomPortals disabled.");
    }

    public CoordinatorClient getCoordinatorClient() {
        return coordinatorClient;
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
                String serverRaw = ps.getString("server", "");
                String server = (serverRaw != null && !serverRaw.isEmpty()) ? serverRaw : null;

                if (world.isEmpty()) {
                    getLogger().warning("Portal definition " + key + " has no world, skipping.");
                    continue;
                }

                portalDefinitions.put(material, new PortalDefinition(material, world, scale, gamemode, server));
                getLogger().info("Loaded portal definition: " + key + " -> " + world + " (scale: " + scale + (server != null ? ", server: " + server : "") + ")");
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
        if (definition.server() != null) {
            getConfig().set("portals." + key + ".server", definition.server());
        }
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

    public boolean isHuskSyncPresent() {
        return huskSyncPresent;
    }

    /**
     * Allowlist of worlds whose state is synced via HuskSync across the
     * cluster. Worlds NOT in this list are treated as "local to this backend":
     * their state is stored in {@code plugins/CustomPortals/local-world-data/}
     * and is never pushed to the HuskSync cluster. See
     * {@link HuskSyncWorldIsolator} for the full data-flow.
     */
    public Set<String> getHuskSyncSyncedWorlds() {
        List<String> list = getConfig().getStringList("husksync-synced-worlds");
        return new HashSet<>(list);
    }

    private void registerHuskSyncIsolator() {
        try {
            huskSyncIsolator = new HuskSyncWorldIsolator(this);
            getServer().getPluginManager().registerEvents(huskSyncIsolator, this);
            getLogger().info("HuskSync world isolator registered. Synced worlds: "
                    + getHuskSyncSyncedWorlds());
        } catch (Throwable t) {
            getLogger().warning("Failed to register HuskSync world isolator: " + t.getMessage());
        }
    }

    public HuskSyncWorldIsolator getHuskSyncIsolator() {
        return huskSyncIsolator;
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

    /**
     * Get the WorldHelper instance. Returns null if not yet initialized (before teleport listener setup).
     */
    public WorldHelper getWorldHelper() {
        // WorldHelper is created during teleport listener setup in onEnable
        // This is a convenience accessor for cross-server handler usage
        return worldHelper;
    }
    public boolean isVelocityMode() { return getConfig().getBoolean("velocity-mode", false); }

    /**
     * The server to return to when a player builds a return portal on this backend.
     * For backend servers, this is typically "main". For the main server itself,
     * this is left empty (return portals go to local overworld instead).
     */
    public String getDefaultReturnServer() {
        String s = getConfig().getString("default-return-server", "");
        return (s != null && !s.isEmpty()) ? s : null;
    }

    /**
     * The world to land in on the return server (default: "world").
     */
    public String getDefaultReturnWorld() {
        return getConfig().getString("default-return-world", "world");
    }

    /**
     * This server's name as registered with the Velocity proxy.
     * Required for cross-server return portals: a portal built on the destination
     * server stores this name as its destinationServer so the return trip knows
     * which server to send the player back to.
     */
    public String getThisServerName() {
        String name = getConfig().getString("this-server-name", "");
        return (name != null && !name.isEmpty()) ? name : null;
    }

    public CrossServerHandler getCrossServerHandler() { return crossServerHandler; }
    public DepartureTracker getDepartureTracker() { return departureTracker; }
    public boolean isRestoreLogoutPosition() { return getConfig().getBoolean("restore-logout-position", true); }

    public boolean isDefaultSpawnWorldEnabled() { return getConfig().getBoolean("default-spawn-world.enabled", false); }
    public String getDefaultSpawnWorld() { return getConfig().getString("default-spawn-world.world", "world"); }
}
