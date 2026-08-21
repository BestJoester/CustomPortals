package com.joey.customportals;

import org.bukkit.event.player.PlayerSpawnChangeEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks player bed / respawn-anchor spawn points across the cluster and
 * enables cross-server bed respawns.
 *
 * <p>HuskSync has {@code location: false}, so bed spawns aren't synced via
 * HuskSync itself. Instead we stash the spawn location plus the owning
 * server's name in PDC (which HuskSync DOES sync via {@code persistent_data}),
 * and on respawn we either let Bukkit handle it locally or transfer the
 * player to the owning server using the same arrival-keys plumbing the
 * portal system already uses.
 *
 * <p>On join, if the player has a Bukkit respawn location but no bed-tracking
 * PDC keys (e.g. their bed was set before this plugin was installed), we
 * backfill PDC from their current Bukkit spawn so the cross-server path
 * becomes available immediately.
 */
public class BedSpawnListener implements Listener {

    private final CustomPortals plugin;
    private final NamespacedKey bedServerKey;
    private final NamespacedKey bedWorldKey;
    private final NamespacedKey bedXKey;
    private final NamespacedKey bedYKey;
    private final NamespacedKey bedZKey;
    private final NamespacedKey bedYawKey;

    /**
     * Pre-staged coordinator prepareArrival futures, keyed by player UUID.
     * Populated in {@link #onDeath} so the destination is already ready by
     * the time the player clicks respawn — letting {@link #onRespawn} fire
     * the transfer synchronously in the same tick, with zero visible flicker.
     */
    private final Map<UUID, PendingRespawn> pendingRespawns = new ConcurrentHashMap<>();

    private record PendingRespawn(String targetServer, String bedWorld,
                                  double x, double y, double z, float yaw,
                                  CompletableFuture<CoordinatorClient.PrepareResult> future) {}

    private boolean isSyncedWorld(World world) {
        if (world == null) return false;
        Set<String> synced = plugin.getHuskSyncSyncedWorlds();
        return synced.contains(world.getName());
    }

    public BedSpawnListener(CustomPortals plugin) {
        this.plugin = plugin;
        this.bedServerKey = new NamespacedKey(plugin, "bed_server");
        this.bedWorldKey = new NamespacedKey(plugin, "bed_world");
        this.bedXKey = new NamespacedKey(plugin, "bed_x");
        this.bedYKey = new NamespacedKey(plugin, "bed_y");
        this.bedZKey = new NamespacedKey(plugin, "bed_z");
        this.bedYawKey = new NamespacedKey(plugin, "bed_yaw");
    }

    private void writeBedPdc(Player player, Location loc, String serverName) {
        PersistentDataContainer pdc = player.getPersistentDataContainer();
        pdc.set(bedServerKey, PersistentDataType.STRING, serverName);
        pdc.set(bedWorldKey, PersistentDataType.STRING, loc.getWorld().getName());
        pdc.set(bedXKey, PersistentDataType.DOUBLE, loc.getX());
        pdc.set(bedYKey, PersistentDataType.DOUBLE, loc.getY());
        pdc.set(bedZKey, PersistentDataType.DOUBLE, loc.getZ());
        pdc.set(bedYawKey, PersistentDataType.FLOAT, loc.getYaw());
    }

    private void clearBedPdc(PersistentDataContainer pdc) {
        pdc.remove(bedServerKey);
        pdc.remove(bedWorldKey);
        pdc.remove(bedXKey);
        pdc.remove(bedYKey);
        pdc.remove(bedZKey);
        pdc.remove(bedYawKey);
    }

    /**
     * Fires whenever a player's spawn point changes (bed sleep, respawn
     * anchor use, or /spawnpoint). We only track spawns set in worlds on
     * the HuskSync synced-worlds allowlist: non-synced worlds (e.g. creative
     * on this backend) are local-only, their beds aren't meaningful across
     * the cluster, and their PDC writes would get overwritten by the
     * HuskSync save-event override anyway.
     *
     * <p>Spawns in non-synced worlds are ignored entirely — we neither
     * write nor clear PDC, so any existing synced-world bed survives the
     * player going to sleep in creative.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawnChange(PlayerSpawnChangeEvent event) {
        String thisServer = plugin.getThisServerName();
        if (thisServer == null) return;

        Player player = event.getPlayer();
        Location newSpawn = event.getNewSpawn();

        if (newSpawn == null || newSpawn.getWorld() == null) {
            // Spawn cleared — only clear PDC if it was ours (this-server bed
            // in a synced world). Leave cross-server beds alone.
            PersistentDataContainer pdc = player.getPersistentDataContainer();
            String bedServer = pdc.get(bedServerKey, PersistentDataType.STRING);
            if (bedServer != null && bedServer.equals(thisServer)) {
                clearBedPdc(pdc);
                plugin.getLogger().info("[BedSpawn] Cleared local spawn for " + player.getName()
                        + " (cause: " + event.getCause() + ")");
            }
            return;
        }

        if (!isSyncedWorld(newSpawn.getWorld())) {
            plugin.getLogger().info("[BedSpawn] Ignoring spawn in non-synced world "
                    + newSpawn.getWorld().getName() + " for " + player.getName()
                    + " (cause: " + event.getCause() + ")");
            return;
        }

        writeBedPdc(player, newSpawn, thisServer);
        plugin.getLogger().info("[BedSpawn] " + player.getName()
                + " spawn set on " + thisServer + ":" + newSpawn.getWorld().getName()
                + " at " + newSpawn.getBlockX() + "," + newSpawn.getBlockY() + "," + newSpawn.getBlockZ()
                + " (cause: " + event.getCause() + ")");
    }

    /**
     * On join, backfill the bed-tracking PDC from the player's Bukkit
     * respawn location if we don't already have data. This picks up spawn
     * points that existed before this feature was installed.
     *
     * <p>Only writes if the Bukkit respawn location's world is loaded on
     * THIS server — if it isn't, the spawn was set on a different server
     * and the Bukkit respawn location we see here is either null or stale.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        String thisServer = plugin.getThisServerName();
        if (thisServer == null) return;

        Player player = event.getPlayer();
        PersistentDataContainer pdc = player.getPersistentDataContainer();

        // Give HuskSync a moment to restore PDC before we decide whether to backfill.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            if (pdc.has(bedServerKey, PersistentDataType.STRING)) return;

            Location respawn = player.getRespawnLocation();
            if (respawn == null || respawn.getWorld() == null) return;

            // Only backfill if the existing spawn is in a synced world —
            // non-synced spawns are local to this backend and shouldn't
            // propagate through the cluster.
            if (!isSyncedWorld(respawn.getWorld())) return;

            writeBedPdc(player, respawn, thisServer);
            plugin.getLogger().info("[BedSpawn] Backfilled existing spawn for " + player.getName()
                    + " on " + thisServer + ":" + respawn.getWorld().getName()
                    + " at " + respawn.getBlockX() + "," + respawn.getBlockY() + "," + respawn.getBlockZ());
        }, 30L); // 1.5s after join — after HuskSync sync completes
    }

    /**
     * Pre-stage the coordinator prepareArrival as soon as the player dies,
     * so by the time they click respawn, the destination server already has
     * the bed-arrival record waiting in memory. This lets {@link #onRespawn}
     * fire the transfer synchronously — the plugin message goes out in the
     * same tick as the respawn event, eliminating the "alive for 1 tick at
     * death location" visual flicker.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        String thisServer = plugin.getThisServerName();
        if (thisServer == null) return;

        Player player = event.getEntity();
        PersistentDataContainer pdc = player.getPersistentDataContainer();

        String bedServer = pdc.get(bedServerKey, PersistentDataType.STRING);
        if (bedServer == null || bedServer.equals(thisServer)) return;

        String bedWorld = pdc.get(bedWorldKey, PersistentDataType.STRING);
        Double bx = pdc.get(bedXKey, PersistentDataType.DOUBLE);
        Double by = pdc.get(bedYKey, PersistentDataType.DOUBLE);
        Double bz = pdc.get(bedZKey, PersistentDataType.DOUBLE);
        Float byawRaw = pdc.get(bedYawKey, PersistentDataType.FLOAT);
        if (bedWorld == null || bx == null || by == null || bz == null) return;

        CoordinatorClient coord = plugin.getCoordinatorClient();
        if (coord == null || !coord.isConnected()) return;

        float byaw = byawRaw == null ? 0f : byawRaw;
        CompletableFuture<CoordinatorClient.PrepareResult> future =
                coord.sendPrepareArrival(bedServer, bedWorld, bx, by, bz, byaw, 0f,
                        player.getUniqueId(), true);
        pendingRespawns.put(player.getUniqueId(),
                new PendingRespawn(bedServer, bedWorld, bx, by, bz, byaw, future));
        plugin.getLogger().info("[BedSpawn] Pre-staged cross-server respawn for "
                + player.getName() + " → " + bedServer + ":" + bedWorld
                + " at " + bx.intValue() + "," + by.intValue() + "," + bz.intValue());
    }

    /**
     * If the player died with a cross-server bed, transfer them one tick
     * after the respawn event. The coordinator prepareArrival was already
     * fired in {@link #onDeath}, so by now the destination is ready.
     *
     * <p>Before transferring we (a) override the respawn location to the
     * player's current (death) location so the respawn teleport is a no-op
     * visually, and (b) on the NEXT tick — after vanilla respawn has
     * completed — capture a fresh snapshot of the live Bukkit state and
     * push it to the HuskSync cluster. The one-tick delay is critical:
     * at {@link PlayerRespawnEvent} time the player entity is still in
     * its pre-reset death state ({@code getHealth() == 0}, death location),
     * so capturing then would write HP=0 to Redis and the destination
     * server's arrival apply would instantly kill the player again.
     * Deferring by a single tick lets Bukkit complete the vanilla
     * respawn reset (max health, empty inventory, cleared effects) before
     * we serialize the player.
     *
     * <p>If the coordinator is unavailable, we fall back to the legacy PDC
     * arrival keys so bed respawn still works (albeit race-prone).
     */
    @EventHandler(priority = EventPriority.HIGH)
    public void onRespawn(PlayerRespawnEvent event) {
        String thisServer = plugin.getThisServerName();
        if (thisServer == null) return;

        Player player = event.getPlayer();
        PendingRespawn pending = pendingRespawns.remove(player.getUniqueId());

        // No pre-stage: either no cross-server bed, or death handler didn't run
        // (e.g., coordinator was down at death time). Fall back to the current
        // state of bed PDC + on-respawn prepare.
        if (pending == null) {
            PersistentDataContainer pdc = player.getPersistentDataContainer();
            String bedServer = pdc.get(bedServerKey, PersistentDataType.STRING);
            if (bedServer == null || bedServer.equals(thisServer)) return;
            String bedWorld = pdc.get(bedWorldKey, PersistentDataType.STRING);
            Double bx = pdc.get(bedXKey, PersistentDataType.DOUBLE);
            Double by = pdc.get(bedYKey, PersistentDataType.DOUBLE);
            Double bz = pdc.get(bedZKey, PersistentDataType.DOUBLE);
            if (bedWorld == null || bx == null || by == null || bz == null) return;
            overrideRespawnToDeathLoc(event);
            plugin.getLogger().info("[BedSpawn] Late-path cross-server respawn for "
                    + player.getName() + " → " + bedServer + ":" + bedWorld);
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                refreshIsolatorStash(player);
                seedPdcArrivalAndTransfer(player, bedServer, bedWorld, bx, by, bz, thisServer);
            });
            return;
        }

        overrideRespawnToDeathLoc(event);
        player.sendMessage(Component.text("Returning to bed on ", NamedTextColor.GREEN)
                .append(Component.text(pending.targetServer(), NamedTextColor.AQUA))
                .append(Component.text("...", NamedTextColor.GREEN)));

        // Defer capture + transfer one tick so vanilla respawn finishes first.
        // If we captured here, we'd serialize health=0 and kill the player on
        // arrival at the destination.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline()) return;
            refreshIsolatorStash(player);

            // Coordinator pre-stage was fired on death. If it's already ready,
            // we can transfer immediately. Otherwise wait on the future.
            if (pending.future().isDone() && !pending.future().isCompletedExceptionally()) {
                transferNow(player, pending.targetServer());
                return;
            }

            pending.future().whenComplete((result, err) -> Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                if (err != null) {
                    plugin.getLogger().warning("[BedSpawn] Coordinator prepareArrival failed for "
                            + player.getName() + ": " + err.getMessage() + " — falling back to PDC path");
                    seedPdcArrivalAndTransfer(player, pending.targetServer(), pending.bedWorld(),
                            pending.x(), pending.y(), pending.z(), thisServer);
                    return;
                }
                transferNow(player, pending.targetServer());
            }));
        });
    }

    private void overrideRespawnToDeathLoc(PlayerRespawnEvent event) {
        // Override Bukkit's respawn location (which would otherwise be the local
        // world spawn, since the bed is on another server) with the player's
        // death location. Since PlayerRespawnEvent fires before the respawn
        // teleport, player.getLocation() is still the death location.
        Location deathLoc = event.getPlayer().getLocation();
        if (deathLoc != null && deathLoc.getWorld() != null) {
            event.setRespawnLocation(deathLoc);
        }
    }

    /**
     * Capture the player's current (post-respawn) Bukkit state and push it
     * to the HuskSync cluster SYNCHRONOUSLY — the Redis LATEST_SNAPSHOT key
     * is written before this method returns. We must do this before calling
     * {@code transferPlayer}, because Velocity transfers the player the
     * instant we ask it to, and the destination server reads Redis on the
     * ensuing join. HuskSync's own disconnect save path is async and loses
     * that race by ~400 ms, which is what caused bed-respawn to roll players
     * back to their pre-portal inventory.
     *
     * <p>Only runs on backends where the isolator is active (i.e., HuskSync
     * is installed); otherwise silently no-ops.
     */
    private void refreshIsolatorStash(Player player) {
        HuskSyncWorldIsolator isolator = plugin.getHuskSyncIsolator();
        if (isolator == null) return;
        isolator.pushStashToClusterSync(player);
    }

    private void transferNow(Player player, String targetServer) {
        CrossServerHandler handler = plugin.getCrossServerHandler();
        if (handler != null) {
            handler.transferPlayer(player, targetServer);
        } else {
            plugin.getLogger().warning("[BedSpawn] No CrossServerHandler available; "
                    + player.getName() + " cannot be returned to bed on " + targetServer);
        }
    }

    private void seedPdcArrivalAndTransfer(Player player, String targetServer, String bedWorld,
                                           double bx, double by, double bz, String thisServer) {
        PersistentDataContainer pdc = player.getPersistentDataContainer();
        pdc.set(new NamespacedKey(plugin, "arrival_world"), PersistentDataType.STRING, bedWorld);
        pdc.set(new NamespacedKey(plugin, "arrival_tx"), PersistentDataType.DOUBLE, bx);
        pdc.set(new NamespacedKey(plugin, "arrival_ty"), PersistentDataType.DOUBLE, by);
        pdc.set(new NamespacedKey(plugin, "arrival_tz"), PersistentDataType.DOUBLE, bz);
        pdc.set(new NamespacedKey(plugin, "arrival_timestamp"), PersistentDataType.LONG, System.currentTimeMillis());
        pdc.set(new NamespacedKey(plugin, "arrival_source_server"), PersistentDataType.STRING, thisServer);

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            CrossServerHandler handler = plugin.getCrossServerHandler();
            if (handler != null) {
                handler.transferPlayer(player, targetServer);
            } else {
                plugin.getLogger().warning("[BedSpawn] No CrossServerHandler available; "
                        + player.getName() + " cannot be returned to bed on " + targetServer);
            }
        }, 20L);
    }
}
