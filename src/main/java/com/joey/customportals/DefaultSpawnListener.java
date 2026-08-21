package com.joey.customportals;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerRespawnEvent;

/**
 * When enabled, redirects players who die without a bed or respawn anchor
 * to the spawn point of a configured default world, instead of the spawn
 * of whatever world they died in.
 *
 * <p>Runs at NORMAL priority so cross-server bed respawn (HIGH) can
 * override it when appropriate.
 */
public class DefaultSpawnListener implements Listener {

    private final CustomPortals plugin;

    public DefaultSpawnListener(CustomPortals plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onRespawn(PlayerRespawnEvent event) {
        if (!plugin.isDefaultSpawnWorldEnabled()) return;
        if (event.isBedSpawn() || event.isAnchorSpawn()) return;

        String worldName = plugin.getDefaultSpawnWorld();
        if (worldName == null || worldName.isEmpty()) return;

        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            plugin.getLogger().warning("[DefaultSpawn] Configured default-spawn-world '"
                    + worldName + "' is not loaded — skipping redirect for " + event.getPlayer().getName());
            return;
        }

        Player player = event.getPlayer();
        Location currentRespawn = event.getRespawnLocation();

        // Already respawning in the default world — no need to override
        if (currentRespawn.getWorld() != null && currentRespawn.getWorld().equals(world)) return;

        Location spawnLoc = world.getSpawnLocation().add(0.5, 0, 0.5);
        spawnLoc.setYaw(0f);
        spawnLoc.setPitch(0f);
        event.setRespawnLocation(spawnLoc);

        plugin.getLogger().info("[DefaultSpawn] Redirected " + player.getName()
                + " to default spawn world '" + worldName + "' (no bed/anchor spawn)");
    }
}
