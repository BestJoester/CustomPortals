package com.joey.customportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;

public class PortalTeleportListener implements Listener {

    private final CustomPortals plugin;
    private final WorldHelper worldHelper;
    private final DestinationPortalBuilder portalBuilder;

    public PortalTeleportListener(CustomPortals plugin) {
        this.plugin = plugin;
        this.worldHelper = new WorldHelper(plugin);
        this.portalBuilder = new DestinationPortalBuilder(plugin);
    }

    /**
     * Use HIGHEST priority to run after Multiverse-Portals and other plugins.
     * Instead of cancelling and manually teleporting, we redirect vanilla's
     * teleport logic by setting the destination. This preserves the nether
     * portal delay, overlay effects, and proper chunk loading.
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent event) {
        if (event.getCause() != TeleportCause.NETHER_PORTAL) return;

        Player player = event.getPlayer();
        Location from = event.getFrom();

        PortalInstance sourcePortal = plugin.getDataManager().getPortalAt(from);
        if (sourcePortal == null) return;

        if (!player.hasPermission("customportals.use")) {
            event.setCancelled(true);
            player.sendMessage(Component.text("You don't have permission to use this portal.", NamedTextColor.RED));
            return;
        }

        Location destLoc = calculateDestination(sourcePortal, from);
        if (destLoc == null) {
            event.setCancelled(true);
            player.sendMessage(
                Component.text("Destination world '", NamedTextColor.RED)
                    .append(Component.text(sourcePortal.getDestinationWorld(), NamedTextColor.YELLOW))
                    .append(Component.text("' could not be loaded.", NamedTextColor.RED))
            );
            return;
        }

        // Redirect vanilla teleport to our destination — preserves portal delay and overlay
        event.setTo(destLoc);
        // Small search radius so Paper can find the portal blocks we placed at destination
        event.setSearchRadius(5);
        event.setCanCreatePortal(false);

        plugin.getLogger().info(player.getName() + " teleporting from " +
            sourcePortal.getWorldName() + " to " + sourcePortal.getDestinationWorld() +
            " at " + destLoc.getBlockX() + ", " + destLoc.getBlockY() + ", " + destLoc.getBlockZ());
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Player) return;

        Location from = event.getFrom();
        PortalInstance sourcePortal = plugin.getDataManager().getPortalAt(from);
        if (sourcePortal == null) return;

        Location destLoc = calculateDestination(sourcePortal, from);
        if (destLoc == null) {
            event.setCancelled(true);
            return;
        }

        event.setTo(destLoc);
        event.setSearchRadius(5);
        event.setCanCreatePortal(false);
    }

    /**
     * Calculate the destination location for a portal teleport.
     * Finds or builds a destination portal and returns the safe teleport location.
     */
    private Location calculateDestination(PortalInstance sourcePortal, Location from) {
        String destWorldName = sourcePortal.getDestinationWorld();
        String sourceWorldName = sourcePortal.getWorldName();

        World destWorld = worldHelper.ensureWorldLoaded(destWorldName);
        if (destWorld == null) return null;

        // Calculate destination coordinates using world scale ratio
        double sourceScale = plugin.getWorldScale(sourceWorldName);
        double destScale = plugin.getWorldScale(destWorldName);
        double ratio = destScale / sourceScale;
        int destX = (int) (from.getBlockX() * ratio);
        int destZ = (int) (from.getBlockZ() * ratio);

        // Search for existing destination portal nearby
        int searchRadius = plugin.getPortalSearchRadius();
        PortalInstance destPortal = plugin.getDataManager().findNearbyPortal(
            destWorldName, sourceWorldName, destX, destZ, searchRadius
        );

        if (destPortal == null) {
            // Load the chunk first before building
            destWorld.getChunkAt(destX >> 4, destZ >> 4).load(true);

            destPortal = portalBuilder.buildPortal(
                destWorld, destX, destZ,
                sourcePortal.getFrameMaterial(),
                destScale,
                sourcePortal.getAxis(),
                sourceWorldName
            );

            if (destPortal == null) return null;
        }

        return getTeleportLocation(destPortal, destWorld);
    }

    /**
     * Get a teleport location inside the destination portal.
     * Must be inside the portal blocks so Paper's portal search can find them.
     */
    private Location getTeleportLocation(PortalInstance portal, World world) {
        Location corner1 = portal.getCorner1();
        if (corner1 == null) {
            return world.getSpawnLocation();
        }

        // Place the player inside the portal (center of the bottom-left portal block)
        double x = corner1.getBlockX() + 0.5;
        double y = corner1.getBlockY();
        double z = corner1.getBlockZ() + 0.5;

        Location loc = new Location(world, x, y, z);
        // Face away from the portal plane
        if (portal.getAxis() == org.bukkit.Axis.X) {
            loc.setYaw(0); // Face south
        } else {
            loc.setYaw(90); // Face east
        }
        loc.setPitch(0);
        return loc;
    }

    public WorldHelper getWorldHelper() {
        return worldHelper;
    }
}
