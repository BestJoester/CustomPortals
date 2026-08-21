package com.joey.customportals;

import com.google.common.io.ByteArrayDataInput;
import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.messaging.PluginMessageListener;

import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class CrossServerHandler implements PluginMessageListener, Listener {

    private final CustomPortals plugin;
    private final Map<UUID, ArrivalData> pendingArrivals = new ConcurrentHashMap<>();

    private record ArrivalData(String worldName, int x, int z, String frameMaterial, String axis,
                               String sourceWorld, double scale, long timestamp) {}

    public CrossServerHandler(CustomPortals plugin) {
        this.plugin = plugin;
    }

    public void register() {
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, "BungeeCord");
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, "BungeeCord", this);
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
    }

    public void unregister() {
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, "BungeeCord");
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, "BungeeCord", this);
    }

    public void transferPlayer(Player player, String serverName) {
        // Mark as portal transfer so DepartureTracker records this as a
        // transfer, not a logout — the player used a portal or bed respawn.
        DepartureTracker tracker = plugin.getDepartureTracker();
        if (tracker != null) {
            tracker.markPortalTransfer(player.getUniqueId());
        }

        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF("Connect");
        out.writeUTF(serverName);
        player.sendPluginMessage(plugin, "BungeeCord", out.toByteArray());

        // If the player is still on this server after 5 seconds, the transfer failed
        UUID uuid = player.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p != null && p.isOnline()) {
                p.sendMessage(net.kyori.adventure.text.Component.text(
                        "Could not connect to server '" + serverName + "'. It may be offline.",
                        net.kyori.adventure.text.format.NamedTextColor.RED));
            }
        }, 100L); // 5 seconds
    }

    public void sendArrivalData(Player player, String targetServer, String worldName,
                                int x, int z, String frameMaterial, String axis,
                                String sourceWorld, double scale) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF("Forward");
        out.writeUTF(targetServer);
        out.writeUTF("CustomPortals");

        ByteArrayDataOutput data = ByteStreams.newDataOutput();
        data.writeUTF("PortalArrival");
        data.writeUTF(player.getUniqueId().toString());
        data.writeUTF(worldName);
        data.writeInt(x);
        data.writeInt(z);
        data.writeUTF(frameMaterial);
        data.writeUTF(axis);
        data.writeUTF(sourceWorld);
        data.writeDouble(scale);

        byte[] dataBytes = data.toByteArray();
        out.writeShort(dataBytes.length);
        out.write(dataBytes);

        player.sendPluginMessage(plugin, "BungeeCord", out.toByteArray());
    }

    public void sendWorldCreationRequest(Player player, String targetServer, String worldName,
                                         String gamemode, double scale) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF("Forward");
        out.writeUTF(targetServer);
        out.writeUTF("CustomPortals");

        ByteArrayDataOutput data = ByteStreams.newDataOutput();
        data.writeUTF("CreateWorld");
        data.writeUTF(worldName);
        data.writeUTF(gamemode);
        data.writeDouble(scale);

        byte[] dataBytes = data.toByteArray();
        out.writeShort(dataBytes.length);
        out.write(dataBytes);

        player.sendPluginMessage(plugin, "BungeeCord", out.toByteArray());
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!channel.equals("BungeeCord")) return;

        ByteArrayDataInput in = ByteStreams.newDataInput(message);
        String subchannel = in.readUTF();

        if (!subchannel.equals("CustomPortals")) return;

        short len = in.readShort();
        byte[] msgBytes = new byte[len];
        in.readFully(msgBytes);

        ByteArrayDataInput data = ByteStreams.newDataInput(msgBytes);
        String action = data.readUTF();

        switch (action) {
            case "PortalArrival" -> {
                UUID playerUUID = UUID.fromString(data.readUTF());
                String worldName = data.readUTF();
                int x = data.readInt();
                int z = data.readInt();
                String frameMaterial = data.readUTF();
                String axis = data.readUTF();
                String sourceWorld = data.readUTF();
                double scale = data.readDouble();

                pendingArrivals.put(playerUUID, new ArrivalData(
                        worldName, x, z, frameMaterial, axis, sourceWorld, scale, System.currentTimeMillis()));

                cleanupStaleEntries();
            }
            case "CreateWorld" -> {
                String worldName = data.readUTF();
                String gamemode = data.readUTF();
                double scale = data.readDouble();

                Bukkit.getScheduler().runTask(plugin, () -> {
                    WorldHelper worldHelper = plugin.getWorldHelper();
                    if (worldHelper != null) {
                        worldHelper.getOrCreateWorld(worldName, gamemode, scale);
                    }
                });
            }
        }
    }

    /**
     * Place the player directly at the coordinator-stored pending arrival on
     * their very first spawn-in. Without this, the player loads at their last
     * known location on this server (e.g. the portal block they originally
     * left from, or a stale respawn point), and {@link #handlePlayerArrival}
     * then visibly teleports them to the real destination. Setting spawn
     * location here eliminates that intermediate flicker.
     *
     * <p>We peek (not take) so {@code handlePlayerArrival} can still take
     * the pending and set portal cooldown / sticky-arrival state.
     */
    @EventHandler
    public void onSpawnLocation(PlayerSpawnLocationEvent event) {
        CustomPortals.PendingArrival pending = plugin.peekPendingArrival(event.getPlayer().getUniqueId());
        if (pending == null) return;
        if (System.currentTimeMillis() - pending.timestamp() > 60000) return;
        World world = Bukkit.getWorld(pending.worldName());
        if (world == null) {
            WorldHelper helper = plugin.getWorldHelper();
            if (helper != null) world = helper.getOrCreateWorld(pending.worldName(), null, 1.0);
        }
        if (world == null) return;
        Location loc = new Location(world, pending.x(), pending.y(), pending.z(),
                pending.yaw(), pending.pitch());
        event.setSpawnLocation(loc);
        plugin.getLogger().info("Initial spawn location set to pending arrival for "
                + event.getPlayer().getName() + ": " + world.getName()
                + " " + (int) pending.x() + "," + (int) pending.y() + "," + (int) pending.z());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        handlePlayerArrival(event.getPlayer());
    }

    public void handlePlayerArrival(Player player) {
        // Path 1 (authoritative): coordinator-stored pending arrival. The source
        // server's prepare request caused this destination to stash the target
        // coords in memory keyed by this player's UUID. This is immune to HuskSync
        // PDC sync races, so we teleport IMMEDIATELY on join — any delay here is
        // visible to the player as a "land then snap" reorientation.
        CustomPortals.PendingArrival pending = plugin.takePendingArrival(player.getUniqueId());
        if (pending != null) {
            if (System.currentTimeMillis() - pending.timestamp() > 60000) {
                plugin.getLogger().info("Ignoring stale pending arrival for " + player.getName());
                return;
            }
            World destWorld = Bukkit.getWorld(pending.worldName());
            if (destWorld == null) {
                WorldHelper helper = plugin.getWorldHelper();
                if (helper != null) destWorld = helper.getOrCreateWorld(pending.worldName(), null, 1.0);
            }
            if (destWorld == null) {
                plugin.getLogger().warning("Pending arrival: world not loaded: " + pending.worldName());
                return;
            }
            Location dest = new Location(destWorld, pending.x(), pending.y(), pending.z(),
                    pending.yaw(), pending.pitch());
            player.setPortalCooldown(200);
            plugin.markStickyArrival(player.getUniqueId());
            // Also clear any stale PDC arrival keys that HuskSync may have restored,
            // so the legacy path below never runs for this player.
            clearAllArrivalKeys(player.getPersistentDataContainer());
            final boolean isBedRespawn = pending.bedRespawn();
            player.teleportAsync(dest).thenAccept(success -> {
                if (success) {
                    player.setPortalCooldown(200);
                    plugin.markStickyArrival(player.getUniqueId());
                    plugin.getLogger().info("Coordinator pending arrival: " + player.getName()
                            + " teleported to " + pending.worldName() + " at "
                            + dest.getBlockX() + "," + dest.getBlockY() + "," + dest.getBlockZ()
                            + (isBedRespawn ? " (bedRespawn)" : ""));
                    // Forcibly reapply the HuskSync cluster snapshot 10 ticks
                    // after the teleport. PlayerJoinEvent has by now given MVI
                    // a chance to restore its per-world-group profile, which
                    // may have clobbered the fresh cluster state that HuskSync
                    // applied on PreSync. The isolator captured that PreSync
                    // snapshot and we now reapply it authoritatively, undoing
                    // MVI's clobber. Works for both normal portal arrivals
                    // (returning to the state you had when you left) and bed
                    // respawn (the source server pre-pushed the post-death
                    // state into Redis, which is what the destination reads).
                    scheduleClusterSnapshotReapply(player);
                }
            });
            return;
        }

        // Legacy PDC-based paths (Path 2 and Path 3): delay by 20 ticks to give HuskSync
        // a chance to finish restoring the player's PDC before we read from it, since PDC
        // is part of persistent_data which HuskSync syncs.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            PersistentDataContainer pdc = player.getPersistentDataContainer();

            NamespacedKey worldKey = new NamespacedKey(plugin, "arrival_world");
            if (!pdc.has(worldKey, PersistentDataType.STRING)) {
                return; // No pending arrival
            }

            String worldName = pdc.get(worldKey, PersistentDataType.STRING);
            Long timestamp = pdc.get(new NamespacedKey(plugin, "arrival_timestamp"), PersistentDataType.LONG);

            // Coordinator path: precise teleport location was already computed on the
            // destination server before we were transferred. Just read it and teleport.
            NamespacedKey txKey = new NamespacedKey(plugin, "arrival_tx");
            if (pdc.has(txKey, PersistentDataType.DOUBLE)) {
                Double tx = pdc.get(txKey, PersistentDataType.DOUBLE);
                Double ty = pdc.get(new NamespacedKey(plugin, "arrival_ty"), PersistentDataType.DOUBLE);
                Double tz = pdc.get(new NamespacedKey(plugin, "arrival_tz"), PersistentDataType.DOUBLE);

                clearAllArrivalKeys(pdc);

                if (worldName == null || tx == null || ty == null || tz == null) {
                    plugin.getLogger().warning("Incomplete coordinator arrival data for " + player.getName());
                    return;
                }
                if (timestamp != null && System.currentTimeMillis() - timestamp > 30000) {
                    plugin.getLogger().info("Ignoring stale arrival data for " + player.getName());
                    return;
                }

                World destWorld = Bukkit.getWorld(worldName);
                if (destWorld == null) {
                    WorldHelper helper = plugin.getWorldHelper();
                    if (helper != null) destWorld = helper.getOrCreateWorld(worldName, null, 1.0);
                }
                if (destWorld == null) {
                    plugin.getLogger().warning("Coordinator arrival: world not loaded: " + worldName);
                    return;
                }

                Location dest = new Location(destWorld, tx, ty, tz);
                // Prevent the arriving player from re-triggering the portal they land inside.
                // Vanilla nether portals work this way — you spawn in the portal block and
                // have to step out and back in before it can teleport you again. We combine
                // a portal cooldown with a "sticky" flag that is cleared when the player
                // steps off the portal block (see PortalTeleportListener.onPlayerMove).
                player.setPortalCooldown(200);
                plugin.markStickyArrival(player.getUniqueId());
                player.teleportAsync(dest).thenAccept(success -> {
                    if (success) {
                        player.setPortalCooldown(200);
                        plugin.markStickyArrival(player.getUniqueId());
                        plugin.getLogger().info("Coordinator arrival: " + player.getName()
                                + " teleported to " + worldName + " at " + dest.getBlockX()
                                + "," + dest.getBlockY() + "," + dest.getBlockZ());
                    }
                });
                return;
            }

            // Legacy path: no precise location — fall back to building the portal on arrival.
            // (Used if the coordinator was unreachable on the source side and the old arrival
            // keys were written instead.)
            Integer x = pdc.get(new NamespacedKey(plugin, "arrival_x"), PersistentDataType.INTEGER);
            Integer z = pdc.get(new NamespacedKey(plugin, "arrival_z"), PersistentDataType.INTEGER);
            String frameMaterial = pdc.get(new NamespacedKey(plugin, "arrival_frame"), PersistentDataType.STRING);
            String axisStr = pdc.get(new NamespacedKey(plugin, "arrival_axis"), PersistentDataType.STRING);
            String sourceWorld = pdc.get(new NamespacedKey(plugin, "arrival_source_world"), PersistentDataType.STRING);
            Double scale = pdc.get(new NamespacedKey(plugin, "arrival_scale"), PersistentDataType.DOUBLE);
            String sourceServer = pdc.get(new NamespacedKey(plugin, "arrival_source_server"), PersistentDataType.STRING);

            clearAllArrivalKeys(pdc);

            if (worldName == null || x == null || z == null || frameMaterial == null
                    || axisStr == null || sourceWorld == null || scale == null) {
                plugin.getLogger().warning("Incomplete legacy arrival data on PDC for " + player.getName());
                return;
            }
            if (timestamp != null && System.currentTimeMillis() - timestamp > 30000) {
                plugin.getLogger().info("Ignoring stale arrival data for " + player.getName());
                return;
            }

            WorldHelper worldHelper = plugin.getWorldHelper();
            if (worldHelper == null) return;

            World destWorld = worldHelper.getOrCreateWorld(worldName, null, scale);
            if (destWorld == null) {
                plugin.getLogger().warning("Failed to load destination world: " + worldName);
                return;
            }

            Material frameMat = Material.matchMaterial(frameMaterial);
            if (frameMat == null) {
                plugin.getLogger().warning("Invalid frame material: " + frameMaterial);
                return;
            }

            Axis portalAxis = Axis.valueOf(axisStr);
            final String capturedSourceServer = sourceServer;
            final Double capturedScale = scale;

            int cx = x >> 4;
            int cz = z >> 4;
            java.util.List<java.util.concurrent.CompletableFuture<org.bukkit.Chunk>> futures = new java.util.ArrayList<>();
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    futures.add(destWorld.getChunkAtAsync(cx + dx, cz + dz, true));
                }
            }

            java.util.concurrent.CompletableFuture.allOf(futures.toArray(new java.util.concurrent.CompletableFuture[0]))
                    .thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> {
                        DestinationPortalBuilder builder = new DestinationPortalBuilder(plugin);
                        Location destination = builder.findOrBuildDestinationPortal(
                                destWorld, x, z, frameMat, portalAxis, sourceWorld, capturedScale, capturedSourceServer);

                        if (destination != null) {
                            player.setPortalCooldown(200);
                            plugin.markStickyArrival(player.getUniqueId());
                            player.teleportAsync(destination).thenAccept(success -> {
                                if (success) {
                                    player.setPortalCooldown(200);
                                    plugin.markStickyArrival(player.getUniqueId());
                                    plugin.getLogger().info("Legacy arrival: " + player.getName()
                                            + " teleported to " + worldName + " at " + x + "," + z);
                                }
                            });
                        } else {
                            plugin.getLogger().warning("Failed to find or build destination portal for " + player.getName());
                        }
                    }));
        }, 20L);
    }

    /**
     * Re-apply HuskSync's cluster snapshot to the player 10 ticks after a
     * cross-server arrival teleport. By this point {@code PlayerJoinEvent} has
     * fired and Multiverse-Inventories (if managing the destination world) has
     * restored its stored per-world-group profile, potentially clobbering the
     * fresh cluster state that HuskSync applied on its {@code PreSyncEvent}.
     * The isolator stashed that snapshot at PreSync time; here we make it
     * authoritative again.
     *
     * <p>10 ticks (~500ms) is long enough for MVI's join handlers to finish
     * but short enough that the player barely glimpses the wrong inventory.
     * The reapply is a no-op if HuskSync isn't installed on this backend.
     */
    private void scheduleClusterSnapshotReapply(Player player) {
        HuskSyncWorldIsolator isolator = plugin.getHuskSyncIsolator();
        if (isolator == null) return;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!player.isOnline()) return;
            isolator.reapplyClusterSnapshot(player);
        }, 10L);
    }

    private void clearAllArrivalKeys(PersistentDataContainer pdc) {
        pdc.remove(new NamespacedKey(plugin, "arrival_world"));
        pdc.remove(new NamespacedKey(plugin, "arrival_x"));
        pdc.remove(new NamespacedKey(plugin, "arrival_z"));
        pdc.remove(new NamespacedKey(plugin, "arrival_tx"));
        pdc.remove(new NamespacedKey(plugin, "arrival_ty"));
        pdc.remove(new NamespacedKey(plugin, "arrival_tz"));
        pdc.remove(new NamespacedKey(plugin, "arrival_frame"));
        pdc.remove(new NamespacedKey(plugin, "arrival_axis"));
        pdc.remove(new NamespacedKey(plugin, "arrival_source_world"));
        pdc.remove(new NamespacedKey(plugin, "arrival_scale"));
        pdc.remove(new NamespacedKey(plugin, "arrival_timestamp"));
        pdc.remove(new NamespacedKey(plugin, "arrival_source_server"));
    }

    private void cleanupStaleEntries() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<UUID, ArrivalData>> it = pendingArrivals.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, ArrivalData> entry = it.next();
            if (now - entry.getValue().timestamp() > 30000) {
                it.remove();
            }
        }
    }
}
