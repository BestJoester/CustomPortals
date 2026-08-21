package com.joey.customportals;

import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.logging.Level;
import java.util.logging.Logger;

public class PortalDataManager {
    private final File dataFile;
    private final Logger logger;
    private final Map<String, PortalInstance> portals = new HashMap<>();

    public PortalDataManager(File dataFolder, Logger logger) {
        this.dataFile = new File(dataFolder, "portals.yml");
        this.logger = logger;
    }

    public void load() {
        portals.clear();
        if (!dataFile.exists()) return;

        YamlConfiguration config = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection section = config.getConfigurationSection("portals");
        if (section == null) return;

        for (String id : section.getKeys(false)) {
            ConfigurationSection ps = section.getConfigurationSection(id);
            if (ps == null) continue;

            try {
                String worldName = ps.getString("world", "");
                String destWorld = ps.getString("destination-world", "");
                Material material = Material.valueOf(ps.getString("frame-material", "OBSIDIAN"));
                double scale = ps.getDouble("scale", 1.0);
                Axis axis = Axis.valueOf(ps.getString("axis", "X"));
                String creatorStr = ps.getString("creator", "");
                UUID creator = creatorStr.isEmpty() ? null : UUID.fromString(creatorStr);
                long timestamp = ps.getLong("created", 0);
                boolean linked = ps.getBoolean("linked", true);
                String destServerRaw = ps.getString("destination-server", "");
                String destServer = (destServerRaw != null && !destServerRaw.isEmpty()) ? destServerRaw : null;

                Location corner1 = deserializeLocation(ps.getString("corner1", ""), worldName);
                Location corner2 = deserializeLocation(ps.getString("corner2", ""), worldName);

                List<Location> interiorBlocks = new ArrayList<>();
                List<String> interiorList = ps.getStringList("interior-blocks");
                for (String coords : interiorList) {
                    interiorBlocks.add(deserializeLocation(coords, worldName));
                }

                PortalInstance instance = new PortalInstance(
                    id, corner1, corner2, worldName, destWorld, destServer, material, scale,
                    axis, creator, timestamp, linked, interiorBlocks
                );
                portals.put(id, instance);
            } catch (Exception e) {
                logger.log(Level.WARNING, "Failed to load portal: " + id, e);
            }
        }
        logger.info("Loaded " + portals.size() + " portal(s).");
    }

    public void save() {
        YamlConfiguration config = new YamlConfiguration();
        ConfigurationSection section = config.createSection("portals");

        for (PortalInstance portal : portals.values()) {
            ConfigurationSection ps = section.createSection(portal.getId());
            ps.set("world", portal.getWorldName());
            ps.set("destination-world", portal.getDestinationWorld());
            ps.set("destination-server", portal.getDestinationServer() != null ? portal.getDestinationServer() : "");
            ps.set("frame-material", portal.getFrameMaterial().name());
            ps.set("scale", portal.getScale());
            ps.set("axis", portal.getAxis().name());
            ps.set("creator", portal.getCreatorUUID() != null ? portal.getCreatorUUID().toString() : "");
            ps.set("created", portal.getCreatedTimestamp());
            ps.set("linked", portal.isLinked());
            ps.set("corner1", serializeLocation(portal.getCorner1()));
            ps.set("corner2", serializeLocation(portal.getCorner2()));

            List<String> interiorList = new ArrayList<>();
            for (Location loc : portal.getInteriorBlocks()) {
                interiorList.add(loc.getBlockX() + ":" + loc.getBlockY() + ":" + loc.getBlockZ());
            }
            ps.set("interior-blocks", interiorList);
        }

        try {
            config.save(dataFile);
        } catch (IOException e) {
            logger.log(Level.SEVERE, "Failed to save portals data", e);
        }
    }

    public void addPortal(PortalInstance portal) {
        portals.put(portal.getId(), portal);
        save();
    }

    public void removePortal(String id) {
        portals.remove(id);
        save();
    }

    public PortalInstance getPortalAt(Location loc) {
        for (PortalInstance portal : portals.values()) {
            if (portal.isLinked() && portal.containsLocation(loc)) {
                return portal;
            }
        }
        return null;
    }

    public PortalInstance getPortalById(String id) {
        return portals.get(id);
    }

    public List<PortalInstance> getPortalsByWorld(String worldName) {
        List<PortalInstance> result = new ArrayList<>();
        for (PortalInstance portal : portals.values()) {
            if (portal.getWorldName().equals(worldName)) {
                result.add(portal);
            }
        }
        return result;
    }

    public List<PortalInstance> getPortalsByDestination(String destWorld) {
        List<PortalInstance> result = new ArrayList<>();
        for (PortalInstance portal : portals.values()) {
            if (portal.getDestinationWorld().equals(destWorld)) {
                result.add(portal);
            }
        }
        return result;
    }

    public Collection<PortalInstance> getAllPortals() {
        return portals.values();
    }

    public PortalInstance findNearbyPortal(String worldName, String destinationWorld, int x, int z, int searchRadius) {
        for (PortalInstance portal : portals.values()) {
            if (!portal.isLinked()) continue;
            if (!portal.getWorldName().equals(worldName)) continue;
            if (!portal.getDestinationWorld().equals(destinationWorld)) continue;
            Location c1 = portal.getCorner1();
            if (c1 == null) continue;
            double dx = c1.getBlockX() - x;
            double dz = c1.getBlockZ() - z;
            if (Math.sqrt(dx * dx + dz * dz) <= searchRadius) {
                return portal;
            }
        }
        return null;
    }

    private String serializeLocation(Location loc) {
        if (loc == null) return "";
        return loc.getBlockX() + ":" + loc.getBlockY() + ":" + loc.getBlockZ();
    }

    private Location deserializeLocation(String str, String worldName) {
        if (str == null || str.isEmpty()) return null;
        String[] parts = str.split(":");
        if (parts.length < 3) return null;
        World world = Bukkit.getWorld(worldName);
        return new Location(world,
            Integer.parseInt(parts[0]),
            Integer.parseInt(parts[1]),
            Integer.parseInt(parts[2])
        );
    }
}
