package com.joey.customportals;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks how players last departed this server: normal logout vs portal/bed
 * transfer. When a player logs out normally, their position is saved. If they
 * later return via a cross-server portal (e.g. because this server was offline
 * and they were rerouted to a fallback), they can be teleported to their logout
 * position instead of the portal destination.
 *
 * <p>Transfers via {@link CrossServerHandler#transferPlayer} are marked as
 * portal transfers and NOT recorded — the player intentionally used a portal,
 * so they should arrive at the portal destination next time.
 */
public class DepartureTracker implements Listener {

    private final CustomPortals plugin;
    private final File dataFile;
    private final Map<UUID, DepartureRecord> departures = new ConcurrentHashMap<>();
    private final Set<UUID> portalTransfers = ConcurrentHashMap.newKeySet();

    public record DepartureRecord(String world, double x, double y, double z, float yaw, float pitch) {}

    public DepartureTracker(CustomPortals plugin) {
        this.plugin = plugin;
        this.dataFile = new File(plugin.getDataFolder(), "departures.yml");
        load();
    }

    /**
     * Mark a player as currently transferring via portal or bed respawn.
     * When their {@link PlayerQuitEvent} fires (from the Velocity transfer),
     * it will NOT be recorded as a logout.
     */
    public void markPortalTransfer(UUID uuid) {
        portalTransfers.add(uuid);
    }

    /**
     * Get and consume the departure record for a player. Returns null if no
     * logout record exists (either they never logged out here, or their last
     * departure was a portal transfer). Consuming the record ensures that
     * subsequent portal arrivals use normal portal behavior.
     */
    public DepartureRecord getAndClearDeparture(UUID uuid) {
        DepartureRecord record = departures.remove(uuid);
        if (record != null) {
            saveAsync();
        }
        return record;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (portalTransfers.remove(uuid)) {
            // Left via portal/bed transfer — not a real logout.
            // Clear any existing departure record so stale positions
            // don't get restored on future portal arrivals.
            if (departures.remove(uuid) != null) {
                saveAsync();
            }
            return;
        }
        // Real disconnect — save their position
        Player player = event.getPlayer();
        Location loc = player.getLocation();
        if (loc.getWorld() == null) return;
        departures.put(uuid, new DepartureRecord(
                loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(),
                loc.getYaw(), loc.getPitch()));
        saveAsync();
    }

    private void load() {
        if (!dataFile.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(dataFile);
        for (String key : yaml.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(key);
                ConfigurationSection section = yaml.getConfigurationSection(key);
                if (section == null) continue;
                String world = section.getString("world");
                if (world == null) continue;
                departures.put(uuid, new DepartureRecord(
                        world,
                        section.getDouble("x"),
                        section.getDouble("y"),
                        section.getDouble("z"),
                        (float) section.getDouble("yaw"),
                        (float) section.getDouble("pitch")));
            } catch (IllegalArgumentException ignored) {}
        }
        plugin.getLogger().info("Loaded " + departures.size() + " departure record(s).");
    }

    public void save() {
        YamlConfiguration yaml = new YamlConfiguration();
        for (Map.Entry<UUID, DepartureRecord> entry : departures.entrySet()) {
            String key = entry.getKey().toString();
            DepartureRecord rec = entry.getValue();
            yaml.set(key + ".world", rec.world());
            yaml.set(key + ".x", rec.x());
            yaml.set(key + ".y", rec.y());
            yaml.set(key + ".z", rec.z());
            yaml.set(key + ".yaw", (double) rec.yaw());
            yaml.set(key + ".pitch", (double) rec.pitch());
        }
        try {
            yaml.save(dataFile);
        } catch (IOException e) {
            plugin.getLogger().warning("Failed to save departures: " + e.getMessage());
        }
    }

    private void saveAsync() {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, this::save);
    }
}
