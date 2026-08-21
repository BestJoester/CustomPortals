package com.joey.customportals;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.WorldUnloadEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class WorldCleanupListener implements Listener {

    private final CustomPortals plugin;

    public WorldCleanupListener(CustomPortals plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onWorldUnload(WorldUnloadEvent event) {
        String worldName = event.getWorld().getName();

        // Skip default worlds — they unload on shutdown, not deletion
        if (worldName.equals("world") || worldName.equals("world_nether") || worldName.equals("world_the_end")) {
            return;
        }

        // Schedule cleanup for next tick (after world is fully unloaded)
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            // Only clean up if the world is truly gone (not just temporarily unloaded)
            if (plugin.getServer().getWorld(worldName) != null) {
                return;
            }

            PortalDataManager dataManager = plugin.getDataManager();

            // Remove portals that are IN the deleted world
            List<PortalInstance> inWorld = new ArrayList<>(dataManager.getPortalsByWorld(worldName));
            for (PortalInstance portal : inWorld) {
                dataManager.removePortal(portal.getId());
            }

            // Unlink portals that TARGET the deleted world
            List<PortalInstance> targeting = dataManager.getPortalsByDestination(worldName);
            for (PortalInstance portal : targeting) {
                portal.setLinked(false);
            }
            if (!targeting.isEmpty()) {
                dataManager.save();
            }

            // Remove portal definitions that target the deleted world
            List<Material> defsToRemove = new ArrayList<>();
            for (Map.Entry<Material, PortalDefinition> entry : plugin.getPortalDefinitions().entrySet()) {
                if (entry.getValue().worldName().equals(worldName)) {
                    defsToRemove.add(entry.getKey());
                }
            }
            for (Material mat : defsToRemove) {
                plugin.removePortalDefinition(mat);
            }

            // Clean up Multiverse-Core registration
            if (plugin.isMultiverseCorePresent()) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv remove " + worldName);
            }

            // Clean up Multiverse-Inventories groups
            if (plugin.isMultiverseInventoriesPresent()) {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mvinv removeworld " + worldName);
            }

            int total = inWorld.size() + targeting.size() + defsToRemove.size();
            if (total > 0) {
                plugin.getLogger().info("World '" + worldName + "' unloaded — cleaned up "
                        + inWorld.size() + " portal(s), unlinked " + targeting.size()
                        + ", removed " + defsToRemove.size() + " definition(s).");
            }
        }, 1L);
    }
}
