package com.joey.customportals;

import org.bukkit.Axis;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * TCP client that connects to the CustomPortals Velocity coordinator.
 * Handles both outgoing prepare requests (when this server is the source)
 * and incoming prepare requests (when this server is the destination).
 *
 * Line-delimited JSON protocol. After HELLO auth, each message is a single
 * JSON object on its own line with fields: type, requestId, target, source,
 * and a payload specific to the type.
 */
public class CoordinatorClient {

    private final CustomPortals plugin;
    private final String host;
    private final int port;
    private final String secret;
    private final String thisServerName;

    private volatile Socket socket;
    private volatile BufferedReader in;
    private volatile BufferedWriter out;
    private volatile boolean shuttingDown;
    private Thread readerThread;

    private final Map<String, CompletableFuture<PrepareResult>> pending = new ConcurrentHashMap<>();

    public CoordinatorClient(CustomPortals plugin, String host, int port, String secret, String thisServerName) {
        this.plugin = plugin;
        this.host = host;
        this.port = port;
        this.secret = secret;
        this.thisServerName = thisServerName;
    }

    public void start() {
        connectAsync();
    }

    public void stop() {
        shuttingDown = true;
        closeSocket();
    }

    public boolean isConnected() {
        Socket s = socket;
        return s != null && s.isConnected() && !s.isClosed();
    }

    /**
     * Ask the target server to prepare a destination portal and return the exact
     * teleport location. Completes with a PrepareResult on success, or exceptionally
     * if the target is unreachable or times out.
     */
    public CompletableFuture<PrepareResult> sendPrepare(String targetServer, String destWorld,
                                                         int destX, int destZ,
                                                         String frameMaterial, String axis,
                                                         String sourceWorld, double scale,
                                                         UUID playerUuid) {
        CompletableFuture<PrepareResult> future = new CompletableFuture<>();
        if (!isConnected()) {
            future.completeExceptionally(new IllegalStateException("Not connected to coordinator"));
            return future;
        }
        String requestId = UUID.randomUUID().toString();
        pending.put(requestId, future);

        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        appendField(sb, "type", "prepare"); sb.append(',');
        appendField(sb, "requestId", requestId); sb.append(',');
        appendField(sb, "target", targetServer); sb.append(',');
        appendField(sb, "source", thisServerName); sb.append(',');
        appendField(sb, "world", destWorld); sb.append(',');
        sb.append("\"x\":").append(destX).append(',');
        sb.append("\"z\":").append(destZ).append(',');
        appendField(sb, "frame", frameMaterial); sb.append(',');
        appendField(sb, "axis", axis); sb.append(',');
        appendField(sb, "sourceWorld", sourceWorld); sb.append(',');
        appendField(sb, "playerUuid", playerUuid.toString()); sb.append(',');
        sb.append("\"scale\":").append(scale);
        sb.append('}');

        if (!writeLine(sb.toString())) {
            pending.remove(requestId);
            future.completeExceptionally(new IOException("Failed to write to coordinator"));
            return future;
        }

        // Time out after 5 seconds
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            CompletableFuture<PrepareResult> f = pending.remove(requestId);
            if (f != null && !f.isDone()) {
                f.completeExceptionally(new IOException("Prepare request timed out"));
            }
        }, 100L);

        return future;
    }

    private void connectAsync() {
        Thread t = new Thread(this::connectLoop, "CustomPortals-Coordinator-Client");
        t.setDaemon(true);
        t.start();
    }

    private void connectLoop() {
        long backoffMs = 1000;
        while (!shuttingDown) {
            try {
                Socket s = new Socket(host, port);
                s.setTcpNoDelay(true);
                BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                BufferedWriter w = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));

                // HELLO <serverName> <hmac-hex>
                String hmac = hmacHex(secret, thisServerName);
                w.write("HELLO " + thisServerName + " " + hmac);
                w.write('\n');
                w.flush();

                String reply = r.readLine();
                if (reply == null || !reply.equals("OK")) {
                    plugin.getLogger().warning("Coordinator rejected HELLO: " + reply);
                    s.close();
                    Thread.sleep(backoffMs);
                    backoffMs = Math.min(backoffMs * 2, 30000);
                    continue;
                }

                this.socket = s;
                this.in = r;
                this.out = w;
                backoffMs = 1000;
                plugin.getLogger().info("Connected to CustomPortals coordinator at " + host + ":" + port);

                readerThread = new Thread(this::readLoop, "CustomPortals-Coordinator-Reader");
                readerThread.setDaemon(true);
                readerThread.start();
                readerThread.join();
            } catch (IOException | InterruptedException e) {
                if (shuttingDown) return;
                plugin.getLogger().warning("Coordinator connection lost: " + e.getMessage() + " — retrying");
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ignored) {
                return;
            }
            backoffMs = Math.min(backoffMs * 2, 30000);
        }
    }

    private void readLoop() {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                handleLine(line);
            }
        } catch (IOException e) {
            if (!shuttingDown) plugin.getLogger().warning("Coordinator read error: " + e.getMessage());
        } finally {
            closeSocket();
        }
    }

    private void handleLine(String line) {
        String type = extractString(line, "type");
        if (type == null) return;

        switch (type) {
            case "prepare" -> handlePrepare(line);
            case "prepareArrival" -> handlePrepareArrival(line);
            case "ready" -> handleReady(line);
            case "error" -> handleError(line);
            case "delete" -> handleDelete(line);
            default -> plugin.getLogger().warning("Unknown coordinator message type: " + type);
        }
    }

    /**
     * Ask the target server to prepare for a player arrival at an exact location
     * (no portal building). Used by bed cross-server respawn: the player is about
     * to be transferred to {@code targetServer} and should land at the precise
     * bed coordinates. Destination preloads chunks, stores the pending arrival,
     * and replies ready once it's safe to transfer.
     */
    public CompletableFuture<PrepareResult> sendPrepareArrival(String targetServer, String world,
                                                                double tx, double ty, double tz,
                                                                float yaw, float pitch,
                                                                UUID playerUuid, boolean bedRespawn) {
        CompletableFuture<PrepareResult> future = new CompletableFuture<>();
        if (!isConnected()) {
            future.completeExceptionally(new IllegalStateException("Not connected to coordinator"));
            return future;
        }
        String requestId = UUID.randomUUID().toString();
        pending.put(requestId, future);

        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        appendField(sb, "type", "prepareArrival"); sb.append(',');
        appendField(sb, "requestId", requestId); sb.append(',');
        appendField(sb, "target", targetServer); sb.append(',');
        appendField(sb, "source", thisServerName); sb.append(',');
        appendField(sb, "world", world); sb.append(',');
        sb.append("\"tx\":").append(tx).append(',');
        sb.append("\"ty\":").append(ty).append(',');
        sb.append("\"tz\":").append(tz).append(',');
        sb.append("\"tyaw\":").append(yaw).append(',');
        sb.append("\"tpitch\":").append(pitch).append(',');
        sb.append("\"bedRespawn\":").append(bedRespawn ? 1 : 0).append(',');
        appendField(sb, "playerUuid", playerUuid.toString());
        sb.append('}');

        if (!writeLine(sb.toString())) {
            pending.remove(requestId);
            future.completeExceptionally(new IOException("Failed to write to coordinator"));
            return future;
        }

        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, () -> {
            CompletableFuture<PrepareResult> f = pending.remove(requestId);
            if (f != null && !f.isDone()) {
                f.completeExceptionally(new IOException("PrepareArrival request timed out"));
            }
        }, 100L);

        return future;
    }

    private void handlePrepareArrival(String line) {
        // We are the destination: preload chunks around the target and stash
        // the arrival record. No portal building — the caller (bed respawn)
        // wants the player to land at exact coordinates.
        String requestId = extractString(line, "requestId");
        String source = extractString(line, "source");
        String worldName = extractString(line, "world");
        String playerUuidStr = extractString(line, "playerUuid");
        Double tx = extractDouble(line, "tx");
        Double ty = extractDouble(line, "ty");
        Double tz = extractDouble(line, "tz");
        Double yaw = extractDouble(line, "tyaw");
        Double pitch = extractDouble(line, "tpitch");
        Integer bedRespawnInt = extractInt(line, "bedRespawn");

        if (requestId == null || source == null || worldName == null || playerUuidStr == null
                || tx == null || ty == null || tz == null) {
            plugin.getLogger().warning("Malformed prepareArrival request: " + line);
            return;
        }
        final UUID playerUuid;
        try {
            playerUuid = UUID.fromString(playerUuidStr);
        } catch (IllegalArgumentException e) {
            sendError(requestId, source, "invalid_player_uuid");
            return;
        }
        final float fyaw = yaw == null ? 0f : yaw.floatValue();
        final float fpitch = pitch == null ? 0f : pitch.floatValue();
        final double fx = tx;
        final double fy = ty;
        final double fz = tz;
        final String freqId = requestId;
        final String fsource = source;
        final String fworldName = worldName;
        final boolean fbedRespawn = bedRespawnInt != null && bedRespawnInt != 0;

        Bukkit.getScheduler().runTask(plugin, () -> {
            World destWorld = Bukkit.getWorld(fworldName);
            if (destWorld == null) {
                WorldHelper helper = plugin.getWorldHelper();
                if (helper != null) destWorld = helper.getOrCreateWorld(fworldName, null, 1.0);
            }
            if (destWorld == null) {
                sendError(freqId, fsource, "world_not_loaded");
                return;
            }
            final World fDestWorld = destWorld;

            int cx = ((int) Math.floor(fx)) >> 4;
            int cz = ((int) Math.floor(fz)) >> 4;
            java.util.List<CompletableFuture<Chunk>> futures = new java.util.ArrayList<>();
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    futures.add(fDestWorld.getChunkAtAsync(cx + dx, cz + dz, true));
                }
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> {
                        plugin.putPendingArrival(playerUuid, new CustomPortals.PendingArrival(
                                fworldName, fx, fy, fz, fyaw, fpitch,
                                fbedRespawn, System.currentTimeMillis()));
                        plugin.expireStalePendingArrivals();
                        plugin.getLogger().info("Pending bed arrival stored for " + playerUuid
                                + " at " + fworldName + " "
                                + (int) fx + "," + (int) fy + "," + (int) fz
                                + (fbedRespawn ? " (bedRespawn=true)" : ""));
                        Location loc = new Location(fDestWorld, fx, fy, fz, fyaw, fpitch);
                        sendReady(freqId, fsource, loc);
                    }));
        });
    }

    /**
     * Ask the target server to delete the twin of a cross-server portal.
     * Fire-and-forget: we don't wait for a reply. The target finds any
     * PortalInstance in destWorld whose corner is within 5 blocks of
     * (destX, destZ) and removes it.
     */
    public void sendDelete(String targetServer, String destWorld, int destX, int destZ) {
        if (!isConnected()) return;
        StringBuilder sb = new StringBuilder(200);
        sb.append('{');
        appendField(sb, "type", "delete"); sb.append(',');
        appendField(sb, "requestId", UUID.randomUUID().toString()); sb.append(',');
        appendField(sb, "target", targetServer); sb.append(',');
        appendField(sb, "source", thisServerName); sb.append(',');
        appendField(sb, "world", destWorld); sb.append(',');
        sb.append("\"x\":").append(destX).append(',');
        sb.append("\"z\":").append(destZ);
        sb.append('}');
        writeLine(sb.toString());
    }

    private void handleDelete(String line) {
        String worldName = extractString(line, "world");
        Integer x = extractInt(line, "x");
        Integer z = extractInt(line, "z");
        if (worldName == null || x == null || z == null) {
            plugin.getLogger().warning("Malformed delete request: " + line);
            return;
        }
        final int fx = x;
        final int fz = z;
        Bukkit.getScheduler().runTask(plugin, () -> {
            World w = Bukkit.getWorld(worldName);
            if (w == null) {
                WorldHelper helper = plugin.getWorldHelper();
                if (helper != null) w = helper.getOrCreateWorld(worldName, null, 1.0);
            }
            if (w == null) {
                plugin.getLogger().warning("Cross-server delete: world not loaded: " + worldName);
                return;
            }
            PortalInstance found = null;
            double best = Double.MAX_VALUE;
            for (PortalInstance p : plugin.getDataManager().getAllPortals()) {
                if (!p.getWorldName().equals(worldName)) continue;
                Location c1 = p.getCorner1();
                if (c1 == null) continue;
                double dx = c1.getBlockX() - fx;
                double dz = c1.getBlockZ() - fz;
                double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist < 16 && dist < best) {
                    best = dist;
                    found = p;
                }
            }
            if (found == null) {
                plugin.getLogger().info("Cross-server delete: no matching portal near "
                        + worldName + " " + fx + "," + fz);
                return;
            }
            for (Location interior : found.getInteriorBlocks()) {
                org.bukkit.block.Block block = w.getBlockAt(
                        interior.getBlockX(), interior.getBlockY(), interior.getBlockZ());
                if (block.getType() == Material.NETHER_PORTAL) {
                    block.setType(Material.AIR, false);
                }
                for (int ddx = -1; ddx <= 1; ddx++) {
                    for (int ddy = -1; ddy <= 1; ddy++) {
                        for (int ddz = -1; ddz <= 1; ddz++) {
                            if (ddx == 0 && ddy == 0 && ddz == 0) continue;
                            org.bukkit.block.Block nb = block.getRelative(ddx, ddy, ddz);
                            if (nb.getType() == found.getFrameMaterial()) {
                                nb.setType(Material.AIR, false);
                            }
                        }
                    }
                }
            }
            plugin.getDataManager().removePortal(found.getId());
            plugin.getLogger().info("Cross-server delete: removed portal " + found.getId()
                    + " in " + worldName + " at " + found.getCorner1().getBlockX()
                    + "," + found.getCorner1().getBlockZ());
        });
    }

    private void handlePrepare(String line) {
        // We are the destination: preload chunks, build portal, reply ready
        String requestId = extractString(line, "requestId");
        String source = extractString(line, "source");
        String worldName = extractString(line, "world");
        String frameMat = extractString(line, "frame");
        String axisStr = extractString(line, "axis");
        String sourceWorld = extractString(line, "sourceWorld");
        String playerUuidStr = extractString(line, "playerUuid");
        Integer x = extractInt(line, "x");
        Integer z = extractInt(line, "z");
        Double scale = extractDouble(line, "scale");

        if (requestId == null || source == null || worldName == null || frameMat == null
                || axisStr == null || sourceWorld == null || playerUuidStr == null
                || x == null || z == null || scale == null) {
            plugin.getLogger().warning("Malformed prepare request: " + line);
            return;
        }
        final UUID playerUuid;
        try {
            playerUuid = UUID.fromString(playerUuidStr);
        } catch (IllegalArgumentException e) {
            sendError(requestId, source, "invalid_player_uuid");
            return;
        }

        final int fx = x;
        final int fz = z;
        final double fscale = scale;
        final String freqId = requestId;
        final String fsource = source;

        Bukkit.getScheduler().runTask(plugin, () -> {
            // If restore-logout-position is enabled, check if the player logged
            // out on this server. If so, skip portal building and send them to
            // their last position instead.
            if (plugin.isRestoreLogoutPosition()) {
                DepartureTracker tracker = plugin.getDepartureTracker();
                if (tracker != null) {
                    DepartureTracker.DepartureRecord departure = tracker.getAndClearDeparture(playerUuid);
                    if (departure != null) {
                        WorldHelper depHelper = plugin.getWorldHelper();
                        World depWorld = Bukkit.getWorld(departure.world());
                        if (depWorld == null && depHelper != null) {
                            depWorld = depHelper.getOrCreateWorld(departure.world(), null, 1.0);
                        }
                        if (depWorld != null) {
                            final World fDepWorld = depWorld;
                            int dcx = ((int) Math.floor(departure.x())) >> 4;
                            int dcz = ((int) Math.floor(departure.z())) >> 4;
                            java.util.List<CompletableFuture<Chunk>> depFutures = new java.util.ArrayList<>();
                            for (int dx = -2; dx <= 2; dx++) {
                                for (int dz = -2; dz <= 2; dz++) {
                                    depFutures.add(fDepWorld.getChunkAtAsync(dcx + dx, dcz + dz, true));
                                }
                            }
                            CompletableFuture.allOf(depFutures.toArray(new CompletableFuture[0]))
                                    .thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> {
                                        // Auto-register return portal definition even though we
                                        // skip building a portal — the player may want to build
                                        // one manually later.
                                        Material frame = Material.matchMaterial(frameMat);
                                        if (frame != null && plugin.getPortalDefinition(frame) == null) {
                                            PortalDefinition returnDef = new PortalDefinition(
                                                    frame, sourceWorld, fscale, "survival", fsource);
                                            plugin.addPortalDefinition(returnDef);
                                            plugin.getLogger().info("Auto-registered return portal: "
                                                    + frame.name() + " → " + sourceWorld + " on " + fsource);
                                        }
                                        plugin.putPendingArrival(playerUuid, new CustomPortals.PendingArrival(
                                                departure.world(), departure.x(), departure.y(), departure.z(),
                                                departure.yaw(), departure.pitch(),
                                                false, System.currentTimeMillis()));
                                        plugin.expireStalePendingArrivals();
                                        Location loc = new Location(fDepWorld,
                                                departure.x(), departure.y(), departure.z(),
                                                departure.yaw(), departure.pitch());
                                        plugin.getLogger().info("Restoring logout position for " + playerUuid
                                                + " at " + departure.world() + " "
                                                + (int) departure.x() + "," + (int) departure.y()
                                                + "," + (int) departure.z()
                                                + " (skipping portal build)");
                                        sendReady(freqId, fsource, loc);
                                    }));
                            return;
                        }
                        plugin.getLogger().warning("Could not load departure world '"
                                + departure.world() + "' for " + playerUuid
                                + " — falling back to normal portal build");
                    }
                }
            }

            WorldHelper helper = plugin.getWorldHelper();
            if (helper == null) {
                sendError(freqId, fsource, "world_helper_unavailable");
                return;
            }
            World destWorld = helper.getOrCreateWorld(worldName, null, fscale);
            if (destWorld == null) {
                sendError(freqId, fsource, "world_not_loaded");
                return;
            }
            Material frame = Material.matchMaterial(frameMat);
            if (frame == null) {
                sendError(freqId, fsource, "invalid_frame_material");
                return;
            }
            Axis portalAxis;
            try {
                portalAxis = Axis.valueOf(axisStr);
            } catch (IllegalArgumentException e) {
                sendError(freqId, fsource, "invalid_axis");
                return;
            }

            // Preload a 5x5 chunk area around the destination asynchronously,
            // then build the portal and reply with the final teleport location.
            int cx = fx >> 4;
            int cz = fz >> 4;
            java.util.List<CompletableFuture<Chunk>> futures = new java.util.ArrayList<>();
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    futures.add(destWorld.getChunkAtAsync(cx + dx, cz + dz, true));
                }
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenRun(() -> Bukkit.getScheduler().runTask(plugin, () -> {
                        DestinationPortalBuilder builder = new DestinationPortalBuilder(plugin);
                        Location loc = builder.findOrBuildDestinationPortal(
                                destWorld, fx, fz, frame, portalAxis, sourceWorld, fscale, fsource);
                        if (loc == null) {
                            sendError(freqId, fsource, "portal_build_failed");
                            return;
                        }
                        // Face away from the portal plane so the camera doesn't snap after arrival.
                        // Matches PortalTeleportListener.getTeleportLocation() for local teleports.
                        float arrivalYaw = (portalAxis == Axis.X) ? 0f : 90f;
                        float arrivalPitch = 0f;
                        loc.setYaw(arrivalYaw);
                        loc.setPitch(arrivalPitch);
                        // Auto-register a return portal definition so players can manually
                        // build portals with this material to go back to the source server.
                        // Without this, the frame material is unrecognized on this backend
                        // and flint & steel won't light the portal.
                        if (plugin.getPortalDefinition(frame) == null) {
                            PortalDefinition returnDef = new PortalDefinition(
                                frame, sourceWorld, fscale, "survival", fsource);
                            plugin.addPortalDefinition(returnDef);
                            plugin.getLogger().info("Auto-registered return portal: "
                                + frame.name() + " → " + sourceWorld + " on " + fsource);
                        }

                        // Authoritative arrival record: when the player joins this server,
                        // we look up by UUID instead of trusting PDC (HuskSync race-prone).
                        plugin.putPendingArrival(playerUuid, new CustomPortals.PendingArrival(
                                loc.getWorld().getName(), loc.getX(), loc.getY(), loc.getZ(),
                                arrivalYaw, arrivalPitch,
                                false, System.currentTimeMillis()));
                        plugin.expireStalePendingArrivals();
                        plugin.getLogger().info("Pending arrival stored for " + playerUuid
                                + " at " + loc.getWorld().getName() + " "
                                + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ()
                                + " yaw=" + arrivalYaw);
                        sendReady(freqId, fsource, loc);
                    }));
        });
    }

    private void handleReady(String line) {
        String requestId = extractString(line, "requestId");
        if (requestId == null) return;
        CompletableFuture<PrepareResult> future = pending.remove(requestId);
        if (future == null) return;

        String world = extractString(line, "world");
        Double x = extractDouble(line, "tx");
        Double y = extractDouble(line, "ty");
        Double z = extractDouble(line, "tz");
        if (world == null || x == null || y == null || z == null) {
            future.completeExceptionally(new IOException("Malformed ready response"));
            return;
        }
        Double yaw = extractDouble(line, "tyaw");
        Double pitch = extractDouble(line, "tpitch");
        float fyaw = yaw == null ? 0f : yaw.floatValue();
        float fpitch = pitch == null ? 0f : pitch.floatValue();
        future.complete(new PrepareResult(world, x, y, z, fyaw, fpitch));
    }

    private void handleError(String line) {
        String requestId = extractString(line, "requestId");
        if (requestId == null) return;
        CompletableFuture<PrepareResult> future = pending.remove(requestId);
        if (future == null) return;
        String reason = extractString(line, "reason");
        future.completeExceptionally(new IOException("Prepare failed: " + reason));
    }

    private void sendReady(String requestId, String target, Location loc) {
        StringBuilder sb = new StringBuilder(220);
        sb.append('{');
        appendField(sb, "type", "ready"); sb.append(',');
        appendField(sb, "requestId", requestId); sb.append(',');
        appendField(sb, "target", target); sb.append(',');
        appendField(sb, "source", thisServerName); sb.append(',');
        appendField(sb, "world", loc.getWorld().getName()); sb.append(',');
        sb.append("\"tx\":").append(loc.getX()).append(',');
        sb.append("\"ty\":").append(loc.getY()).append(',');
        sb.append("\"tz\":").append(loc.getZ()).append(',');
        sb.append("\"tyaw\":").append(loc.getYaw()).append(',');
        sb.append("\"tpitch\":").append(loc.getPitch());
        sb.append('}');
        writeLine(sb.toString());
    }

    private void sendError(String requestId, String target, String reason) {
        StringBuilder sb = new StringBuilder(150);
        sb.append('{');
        appendField(sb, "type", "error"); sb.append(',');
        appendField(sb, "requestId", requestId); sb.append(',');
        appendField(sb, "target", target); sb.append(',');
        appendField(sb, "source", thisServerName); sb.append(',');
        appendField(sb, "reason", reason);
        sb.append('}');
        writeLine(sb.toString());
    }

    private synchronized boolean writeLine(String line) {
        BufferedWriter w = out;
        if (w == null) return false;
        try {
            w.write(line);
            w.write('\n');
            w.flush();
            return true;
        } catch (IOException e) {
            closeSocket();
            return false;
        }
    }

    private void closeSocket() {
        try { if (socket != null) socket.close(); } catch (IOException ignored) {}
        socket = null;
        in = null;
        out = null;
    }

    private static void appendField(StringBuilder sb, String key, String value) {
        sb.append('"').append(key).append("\":\"").append(escape(value)).append('"');
    }

    private static String escape(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String extractString(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) return null;
        int colon = json.indexOf(':', k + needle.length());
        if (colon < 0) return null;
        // skip whitespace
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length() || json.charAt(i) != '"') return null;
        int start = i + 1;
        StringBuilder sb = new StringBuilder();
        while (start < json.length()) {
            char c = json.charAt(start);
            if (c == '\\' && start + 1 < json.length()) {
                char n = json.charAt(start + 1);
                switch (n) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    default -> sb.append(n);
                }
                start += 2;
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
                start++;
            }
        }
        return null;
    }

    private static Integer extractInt(String json, String key) {
        String num = extractNumberString(json, key);
        if (num == null) return null;
        try { return Integer.parseInt(num); } catch (NumberFormatException e) { return null; }
    }

    private static Double extractDouble(String json, String key) {
        String num = extractNumberString(json, key);
        if (num == null) return null;
        try { return Double.parseDouble(num); } catch (NumberFormatException e) { return null; }
    }

    private static String extractNumberString(String json, String key) {
        String needle = "\"" + key + "\"";
        int k = json.indexOf(needle);
        if (k < 0) return null;
        int colon = json.indexOf(':', k + needle.length());
        if (colon < 0) return null;
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        int start = i;
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '-' || c == '+' || c == '.' || c == 'e' || c == 'E' || (c >= '0' && c <= '9')) {
                i++;
            } else break;
        }
        if (i == start) return null;
        return json.substring(start, i);
    }

    private static String hmacHex(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(out);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public record PrepareResult(String world, double x, double y, double z, float yaw, float pitch) {}
}
