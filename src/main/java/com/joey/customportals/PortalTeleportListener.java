package com.joey.customportals;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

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

        // Sticky-arrival suppression: if the player just arrived via a portal
        // and hasn't stepped out yet, don't retrigger. Mirrors vanilla nether
        // portals — you have to walk out and back in to portal again.
        if (plugin.isStickyArrival(player.getUniqueId())) {
            event.setCancelled(true);
            return;
        }

        PortalInstance sourcePortal = plugin.getDataManager().getPortalAt(from);
        if (sourcePortal == null) return;

        if (!player.hasPermission("customportals.use")) {
            event.setCancelled(true);
            player.sendMessage(Component.text("You don't have permission to use this portal.", NamedTextColor.RED));
            return;
        }

        // Cross-server portal handling
        String destServer = sourcePortal.getDestinationServer();
        if (destServer != null && !destServer.isEmpty()) {
            if (!plugin.isVelocityMode()) {
                // Server field set but velocity mode is off — treat as local portal
                // (the world might exist locally too, so just let it fall through)
            } else {
                CrossServerHandler handler = plugin.getCrossServerHandler();
                if (handler != null) {
                    event.setCancelled(true);
                    handleCrossServerPortal(player, sourcePortal, from, destServer, handler);
                    return;
                }
            }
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
        // Mark the player as a sticky arrival so the destination portal doesn't immediately
        // re-trigger on them. Cleared once they step off the portal block.
        plugin.markStickyArrival(player.getUniqueId());

        plugin.getLogger().info(player.getName() + " teleporting from " +
            sourcePortal.getWorldName() + " to " + sourcePortal.getDestinationWorld() +
            " at " + destLoc.getBlockX() + ", " + destLoc.getBlockY() + ", " + destLoc.getBlockZ());
    }

    /**
     * Handle a cross-server portal trigger. Asks the coordinator to have the
     * destination backend preload chunks and build the portal; only once we get
     * a "ready" response back do we transfer the player. If the coordinator is
     * unavailable or the request fails, the player stays put and gets an error.
     */
    private void handleCrossServerPortal(Player player, PortalInstance sourcePortal, Location from,
                                         String destServer, CrossServerHandler handler) {
        String sourceWorldName = sourcePortal.getWorldName();
        String destWorldName = sourcePortal.getDestinationWorld();
        double sourceScale = plugin.getWorldScale(sourceWorldName);
        double destScale = plugin.getWorldScale(destWorldName);
        double ratio = destScale / sourceScale;
        int destX = (int) (from.getBlockX() * ratio);
        int destZ = (int) (from.getBlockZ() * ratio);

        CoordinatorClient coordinator = plugin.getCoordinatorClient();
        String thisServerName = plugin.getThisServerName();

        if (coordinator == null || !coordinator.isConnected() || thisServerName == null) {
            player.sendMessage(Component.text(
                    "Cross-server portal is not available right now (coordinator offline).",
                    NamedTextColor.RED));
            plugin.getLogger().warning("Coordinator unavailable — cannot transfer " + player.getName()
                    + " to server '" + destServer + "'");
            return;
        }

        player.sendMessage(Component.text("Preparing destination on ", NamedTextColor.GREEN)
                .append(Component.text(destServer, NamedTextColor.AQUA))
                .append(Component.text("...", NamedTextColor.GREEN)));

        coordinator.sendPrepare(
                destServer, destWorldName, destX, destZ,
                sourcePortal.getFrameMaterial().name(),
                sourcePortal.getAxis().name(),
                sourceWorldName, sourcePortal.getScale(),
                player.getUniqueId()
        ).whenComplete((result, error) -> Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            if (error != null || result == null) {
                player.sendMessage(Component.text(
                        "Destination server isn't ready — try again in a moment.",
                        NamedTextColor.RED));
                plugin.getLogger().warning("Prepare request failed for " + player.getName() + ": "
                        + (error != null ? error.getMessage() : "null result"));
                return;
            }

            // Destination is ready. Store the precise teleport location in PDC —
            // HuskSync will sync it to the destination server, and CrossServerHandler
            // will pick it up on join and teleport the player exactly there.
            PersistentDataContainer pdc = player.getPersistentDataContainer();
            pdc.set(new NamespacedKey(plugin, "arrival_world"), PersistentDataType.STRING, result.world());
            pdc.set(new NamespacedKey(plugin, "arrival_tx"), PersistentDataType.DOUBLE, result.x());
            pdc.set(new NamespacedKey(plugin, "arrival_ty"), PersistentDataType.DOUBLE, result.y());
            pdc.set(new NamespacedKey(plugin, "arrival_tz"), PersistentDataType.DOUBLE, result.z());
            pdc.set(new NamespacedKey(plugin, "arrival_timestamp"), PersistentDataType.LONG, System.currentTimeMillis());
            pdc.set(new NamespacedKey(plugin, "arrival_source_server"), PersistentDataType.STRING, thisServerName);

            // Synchronously push the player's live state to Redis LATEST_SNAPSHOT
            // BEFORE handing them to Velocity. HuskSync's disconnect save runs on
            // an async scheduler ~1s after PlayerQuitEvent, but Velocity transfers
            // immediately — so without this, the destination server reads the
            // previous cluster snapshot (the state from the LAST time the player
            // was on the source backend) and the player sees their pre-portal
            // inventory. Same fix we use for cross-server bed respawn.
            HuskSyncWorldIsolator isolator = plugin.getHuskSyncIsolator();
            if (isolator != null) {
                isolator.pushStashToClusterSync(player);
            }

            handler.transferPlayer(player, destServer);
            player.sendMessage(Component.text("Destination ready — transferring...", NamedTextColor.GREEN));
            plugin.getLogger().info(player.getName() + " transferring to '" + destServer
                    + "' for world " + destWorldName);
        }));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        Entity entity = event.getEntity();
        if (entity instanceof Player) return;

        Location from = event.getFrom();
        PortalInstance sourcePortal = plugin.getDataManager().getPortalAt(from);
        if (sourcePortal == null) return;

        // Entities can't cross servers — block them on cross-server portals
        String destServer = sourcePortal.getDestinationServer();
        if (destServer != null && !destServer.isEmpty() && plugin.isVelocityMode()) {
            event.setCancelled(true);
            return;
        }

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

    /**
     * Clear the sticky-arrival flag as soon as the player steps off the portal block.
     * After that, re-entering a portal will trigger a teleport normally.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!event.hasChangedBlock()) return;
        java.util.UUID uuid = event.getPlayer().getUniqueId();
        if (!plugin.isStickyArrival(uuid)) return;
        Location to = event.getTo();
        if (to == null) return;
        // If the player is no longer standing inside a registered portal block, clear the flag.
        if (plugin.getDataManager().getPortalAt(to) == null) {
            plugin.clearStickyArrival(uuid);
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        plugin.clearStickyArrival(event.getPlayer().getUniqueId());
    }

    public WorldHelper getWorldHelper() {
        return worldHelper;
    }
}
