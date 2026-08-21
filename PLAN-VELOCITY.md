# CustomPortals Velocity Network Extension — Implementation Plan

## Architecture Overview

```
Players → Velocity Proxy (25577)
              ├── Paper Server A "main" (25675) — vanilla datapacks
              │   └── worlds: world, world_nether, world_the_end
              ├── Paper Server B "terralith" (25676) — Terralith + custom datapacks
              │   └── worlds: newgameplus, amplified, etc.
              └── (more servers as needed)
          MySQL (3306) — LuckPerms, HuskSync
          Redis (6379) — HuskSync messaging
```

**Key Insight:** No custom Velocity plugin is needed. Velocity natively handles the BungeeCord
plugin messaging channel (`bungeecord:main`), which supports `Connect` (transfer player to
server), `Forward` (send custom data between backends), and more. CustomPortals only needs
changes on the Paper side.

---

## Phase 0: Documentation & API Reference

### Allowed APIs

**Velocity (built-in, no plugin needed):**
- BungeeCord plugin channel `Connect` subchannel — transfers player to named server
- BungeeCord plugin channel `Forward` subchannel — sends arbitrary data between backends
- BungeeCord plugin channel `GetServer` — queries current server name
- BungeeCord plugin channel `GetServers` — lists all registered servers

**Paper Plugin Messaging:**
- `Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, "BungeeCord")`
- `Bukkit.getMessenger().registerIncomingPluginChannel(plugin, "BungeeCord", listener)`
- `player.sendPluginMessage(plugin, "BungeeCord", data)` — sends to proxy
- `PluginMessageListener.onPluginMessageReceived(channel, player, message)` — receives from proxy
- Data encoding: `com.google.common.io.ByteStreams.newDataOutput()` / `newDataInput()`

**HuskSync:** Apache 2.0, handles all player state sync automatically via Redis.

**LuckPerms:** Switch from H2 to MySQL, add `messaging-service: sql` or `redis` for instant sync.

### Anti-Patterns
- Do NOT write a Velocity plugin — all cross-server logic goes through BungeeCord channel
- Do NOT use `player.teleport()` for cross-server — use plugin messaging `Connect`
- Do NOT assume `Bukkit.getWorld()` works for remote worlds — check server registry first
- Do NOT store server addresses in portal data — store server NAMES (matching velocity.toml)
- Do NOT break single-server mode — all cross-server code must be optional/conditional

---

## Phase 1: Infrastructure Setup

**Goal:** Get Velocity proxy running with the existing Paper server behind it. No plugin changes yet.

### Tasks

1. **Set up MariaDB as Docker container on 10.0.0.194**
   ```bash
   docker run -d --name mariadb --restart unless-stopped \
     -e MYSQL_ROOT_PASSWORD=<password> \
     -p 3306:3306 -v /opt/mariadb/data:/var/lib/mysql \
     mariadb:11
   ```
   - Create databases: `luckperms`, `husksync`, `plan` (for later)
   - Register as Database Host in Pelican admin panel

2. **Set up Redis as Docker container on 10.0.0.194**
   ```bash
   docker run -d --name redis --restart unless-stopped \
     -p 6379:6379 -v /opt/redis/data:/data \
     redis:7 redis-server --appendonly yes
   ```

3. **Create Velocity server in Pelican**
   - Import Velocity egg (from pelican-dev/eggs repository if not present)
   - Allocate port 25577
   - Configure `velocity.toml`:
     ```toml
     bind = "0.0.0.0:25577"
     online-mode = true
     player-info-forwarding-mode = "modern"

     [servers]
     main = "172.18.0.X:25675"
     try = ["main"]
     ```
   - Note the generated `forwarding.secret` content

4. **Configure existing Paper server for Velocity**
   - `server.properties`: `online-mode=false` (already set)
   - `config/paper-global.yml`:
     ```yaml
     proxies:
       velocity:
         enabled: true
         online-mode: true
         secret: "<contents of forwarding.secret>"
     ```

5. **Migrate LuckPerms to MySQL**
   - On Paper server, edit `plugins/LuckPerms/config.yml`:
     ```yaml
     storage-method: mysql
     data:
       address: 10.0.0.194:3306
       database: luckperms
       username: luckperms
       password: <password>
     messaging-service: sql
     ```
   - Export existing H2 data: `/lp export luckperms-export.json`
   - Restart, import: `/lp import luckperms-export.json`

6. **Install LuckPerms on Velocity**
   - Download LuckPerms-Velocity.jar
   - Place in Velocity plugins folder
   - Configure same MySQL connection

7. **Move proxy-appropriate plugins to Velocity**
   - Geyser-Velocity.jar + Floodgate-Velocity.jar (replace Spigot versions)
   - Remove Geyser-Spigot.jar and floodgate-spigot.jar from Paper
   - ViaVersion/ViaBackwards/ViaRewind — keep on Paper backends (Velocity versions optional)
   - TAB — install TAB on Velocity, remove from Paper backends

8. **Firewall Paper port** from external access (only Velocity should reach it)

### Verification
- [ ] Players connect via Velocity port and land on the Paper server
- [ ] Permissions work (LuckPerms via MySQL)
- [ ] Bedrock players connect (Geyser on Velocity)
- [ ] TAB list shows correctly
- [ ] All existing functionality works (portals, commands, etc.)
- [ ] `/lp info` shows MySQL storage on both Velocity and Paper

---

## Phase 2: Second Backend Server + HuskSync

**Goal:** Add a second Paper server with different datapacks and sync player state between them.

### Tasks

1. **Create second Paper server in Pelican**
   - Allocate port 25676
   - Install: Paper 1.21.11, same Java 21
   - Configure `paper-global.yml` with same Velocity forwarding secret
   - `server.properties`: `online-mode=false`
   - Install desired datapacks (e.g., Terralith) in `world/datapacks/`

2. **Register in Velocity**
   - Add to `velocity.toml`:
     ```toml
     [servers]
     main = "172.18.0.X:25675"
     terralith = "172.18.0.Y:25676"
     try = ["main"]
     ```

3. **Install HuskSync on both Paper backends**
   - Download or build from source (Apache 2.0: https://github.com/WiIIiam278/HuskSync)
   - Configure both with same MySQL + Redis:
     ```yaml
     database:
       type: MYSQL
       mysql:
         host: 10.0.0.194
         port: 3306
         database: husksync
         username: husksync
         password: <password>
     redis:
       host: 10.0.0.194
       port: 6379
     synchronization:
       mode: LOCKSTEP
     ```

4. **Install LuckPerms on second backend**
   - Same MySQL config as first backend

5. **Install shared plugins on second backend**
   - CustomPortals (same jar)
   - Multiverse-Core (for multi-world on that server)
   - WorldEdit, PlugManX, etc. as needed

6. **Test manual server switching**
   - Use `/server terralith` from Velocity to switch
   - Verify inventory, health, XP transfer via HuskSync
   - Verify permissions work on both backends

### Verification
- [ ] Player can switch between servers via `/server` command
- [ ] Inventory, health, XP, potion effects all sync correctly
- [ ] Permissions are identical on both servers
- [ ] Terralith terrain generates on server B but not server A
- [ ] No item duplication on server switch

---

## Phase 3: CustomPortals Cross-Server Support (Paper Plugin Changes)

**Goal:** Extend the existing Paper plugin to detect when a destination world is on another
server and transfer the player via Velocity instead of local teleportation.

### Data Model Changes

**PortalDefinition.java** — Add optional server field:
```java
// Current: (Material frameMaterial, String worldName, double scale, String gamemode)
// New:     (Material frameMaterial, String worldName, double scale, String gamemode, String server)
// server is null for local worlds, or a Velocity server name like "terralith"
```

**PortalInstance.java** — Add optional destination server:
```java
private String destinationServer;  // null = local, "terralith" = remote
// Add getter/setter
```

**PortalDataManager.java** — Persist server field:
```yaml
portals:
  abc12345:
    world: world
    destination-world: newgameplus
    destination-server: terralith    # NEW — null/empty = local
    frame-material: EMERALD_BLOCK
    ...
```

**config.yml** — Add server to portal definitions:
```yaml
portals:
  EMERALD_BLOCK:
    world: newgameplus
    scale: 1.0
    gamemode: survival
    server: terralith    # NEW — omit for local worlds
```

### Plugin Messaging Setup

**CustomPortals.java** — Register BungeeCord channel in `onEnable()`:
```java
if (isVelocityMode()) {
    getServer().getMessenger().registerOutgoingPluginChannel(this, "BungeeCord");
    getServer().getMessenger().registerIncomingPluginChannel(this, "BungeeCord", messageListener);
}
```

Detection of Velocity mode: check if `paper-global.yml` has velocity enabled,
or add a `velocity-mode: true` setting to CustomPortals config.

### Teleportation Logic Changes

**PortalTeleportListener.java** — Modify `calculateDestination()`:

```java
private Location calculateDestination(PortalInstance sourcePortal, Location from) {
    String destWorldName = sourcePortal.getDestinationWorld();
    String destServer = sourcePortal.getDestinationServer();

    // If destination is on another server, transfer via Velocity
    if (destServer != null && !destServer.isEmpty() && isVelocityMode()) {
        // Cancel the portal event
        // Send the player to the remote server via BungeeCord channel
        // The remote server's CustomPortals will handle arrival positioning
        transferToRemoteServer(player, destServer, destWorldName, destX, destZ, sourcePortal);
        return null;  // Signal that we handled it
    }

    // Otherwise, local teleport (existing logic)
    World destWorld = worldHelper.ensureWorldLoaded(destWorldName);
    // ... rest of existing code ...
}
```

**New method — transferToRemoteServer():**
```java
private void transferToRemoteServer(Player player, String server,
                                      String world, int x, int z,
                                      PortalInstance sourcePortal) {
    // 1. Store pending arrival data so the remote server knows where to put the player
    //    Send via Forward subchannel BEFORE transferring
    ByteArrayDataOutput forward = ByteStreams.newDataOutput();
    forward.writeUTF("Forward");
    forward.writeUTF(server);
    forward.writeUTF("CustomPortals");  // custom subchannel
    byte[] data = buildArrivalData(player, world, x, z, sourcePortal);
    forward.writeShort(data.length);
    forward.write(data);
    player.sendPluginMessage(plugin, "BungeeCord", forward.toByteArray());

    // 2. Transfer the player to the remote server
    ByteArrayDataOutput connect = ByteStreams.newDataOutput();
    connect.writeUTF("Connect");
    connect.writeUTF(server);
    player.sendPluginMessage(plugin, "BungeeCord", connect.toByteArray());
}
```

### Arrival Handling on Remote Server

**New class: CrossServerArrivalHandler.java** — Implements `PluginMessageListener`:

Listens for `Forward` messages on the `CustomPortals` subchannel. When a player is
about to arrive from another server:
1. Receives arrival data (destination world, coordinates, frame material, axis, source world)
2. Stores it in a `Map<UUID, ArrivalData> pendingArrivals`
3. On `PlayerJoinEvent` (or `PlayerChangedWorldEvent`), checks if player has pending arrival
4. Teleports player to correct world and coordinates
5. Finds or builds destination portal at those coordinates
6. Clears pending arrival data

```java
@EventHandler
public void onPlayerJoin(PlayerJoinEvent event) {
    ArrivalData arrival = pendingArrivals.remove(event.getPlayer().getUniqueId());
    if (arrival == null) return;

    // Teleport to the destination world at calculated coordinates
    World destWorld = worldHelper.ensureWorldLoaded(arrival.worldName());
    if (destWorld == null) return;

    // Find or build destination portal
    PortalInstance destPortal = dataManager.findNearbyPortal(
        arrival.worldName(), arrival.sourceWorld(), arrival.x(), arrival.z(), searchRadius);

    if (destPortal == null) {
        destPortal = portalBuilder.buildPortal(destWorld, arrival.x(), arrival.z(),
            arrival.frameMaterial(), arrival.scale(), arrival.axis(), arrival.sourceWorld());
    }

    Location teleportLoc = getTeleportLocation(destPortal, destWorld);
    // Delay 1 tick to let HuskSync finish applying inventory
    Bukkit.getScheduler().runTaskLater(plugin, () -> {
        event.getPlayer().teleport(teleportLoc);
    }, 5L);  // 5 ticks to be safe for HuskSync
}
```

### Command Changes

**CommandHandler.java** — Extend `/cportal create`:
```
/cportal create <material> <world> [gamemode] [scale] [server] [datapacks...]
```

New commands:
```
/cportal servers                    — List registered servers
/cportal setserver <world> <server> — Map an existing portal definition's world to a server
```

Server names come from Velocity's `velocity.toml` `[servers]` section. The plugin doesn't
manage Velocity config — the admin sets up servers in Velocity, then references them by name.

### Backward Compatibility

All cross-server logic is gated behind:
```java
public boolean isVelocityMode() {
    return getConfig().getBoolean("velocity-mode", false);
}
```

When `velocity-mode: false` (default), the plugin works exactly as it does today.
No BungeeCord channels registered, no server fields checked, all teleports are local.

### config.yml additions:
```yaml
# Enable cross-server portal support via Velocity
# Requires Velocity proxy with BungeeCord plugin messaging enabled
velocity-mode: false

# Portal definitions with optional server
portals:
  EMERALD_BLOCK:
    world: newgameplus
    scale: 1.0
    gamemode: survival
    server: terralith    # Velocity server name, omit for local
```

### Verification
- [ ] `velocity-mode: false` — everything works as before (single server)
- [ ] `velocity-mode: true` — local portals still work for same-server worlds
- [ ] Cross-server portal: player enters portal, transfers to remote server, lands at correct coordinates
- [ ] Destination portal is built on remote server on first use
- [ ] Return portal works (remote server → main server)
- [ ] Inventory/state preserved across transfer (HuskSync)
- [ ] Portal data persists correctly with server field in portals.yml
- [ ] Tab completion works for server names
- [ ] Entity teleportation: entities cannot cross servers (expected limitation — cancel event for remote portals)

### Anti-Pattern Guards
- [ ] Grep for `new ServerInfo` — should NOT exist (we don't manage Velocity config)
- [ ] Grep for `velocity-api` in build.gradle — should NOT exist (no Velocity dependency)
- [ ] Grep for hardcoded IPs/ports — should NOT exist (use server names only)
- [ ] Verify `isVelocityMode()` gates ALL cross-server code paths

---

## Phase 4: World Creation on Remote Servers

**Goal:** Allow `/cportal create` to trigger world creation on a remote backend server.

### Approach

Use the BungeeCord `Forward` channel to send world creation requests to remote servers.
The remote server's CustomPortals instance receives the request and creates the world locally.

**Sending server (admin runs command):**
```java
// /cportal create EMERALD_BLOCK newgameplus survival 1.0 terralith
// Sends a Forward message to "terralith" server with world creation params
ByteArrayDataOutput data = ByteStreams.newDataOutput();
data.writeUTF("CreateWorld");
data.writeUTF(worldName);
data.writeUTF(gamemode);
data.writeDouble(scale);
// Send via Forward subchannel to target server
```

**Receiving server (creates the world):**
```java
// In CrossServerArrivalHandler or new CrossServerCommandHandler
if (subchannel.equals("CustomPortals") && action.equals("CreateWorld")) {
    String worldName = dataIn.readUTF();
    String gamemode = dataIn.readUTF();
    double scale = dataIn.readDouble();
    worldHelper.createWorld(worldName, gamemode, null);
    // Datapacks are already on this server — admin installed them
}
```

**Limitation:** The `Forward` subchannel requires at least one player on the target server.
If the target server has no players, the message won't be delivered.

**Workaround options:**
1. Admin connects to the target server first, then runs the command
2. Use Redis pub/sub instead of BungeeCord Forward (requires adding Redis dependency)
3. Use RCON to the target server to run the command directly
4. Accept the limitation — worlds only created when server has players

### Verification
- [ ] `/cportal create` with server parameter sends creation request to remote server
- [ ] Remote server creates the world with correct gamemode
- [ ] Portal definition is saved with server field
- [ ] Error message if target server has no players (Forward limitation)
- [ ] Datapacks on remote server apply to newly created world

---

## Phase 5: Polish & Edge Cases

### Tasks

1. **Server availability checking** — When a player enters a cross-server portal, check if the
   target server is reachable first. Use `GetServers` subchannel to verify.

2. **Timeout handling** — If Forward message doesn't get a response within N seconds,
   cancel the transfer and notify the player.

3. **Entity handling** — Non-player entities cannot cross servers. Cancel EntityPortalEvent
   for cross-server portals and log a warning.

4. **World-to-server mapping sync** — Each backend needs to know the full world→server map.
   Options:
   - Shared MySQL table for world→server mappings
   - Redis key-value store
   - Manual config on each server (simplest, recommended for start)

5. **BlueMap** — Install on each backend. Each instance maps its own worlds.

6. **Plan** — Migrate to MySQL, install on each backend. Optionally install Plan on Velocity
   for network-wide analytics.

7. **Sign-based portal creation** — Signs should support a `server:` line for cross-server portals.

### Verification
- [ ] Player gets error message if target server is offline
- [ ] Entities don't cause errors at cross-server portals
- [ ] Portal definitions with server field survive plugin reload
- [ ] All commands show server info in `/cportal list`
- [ ] BlueMap works on both servers independently

---

## Summary: What Changes Per Phase

| Phase | What Changes | Effort |
|-------|-------------|--------|
| 1 | Infrastructure (Velocity, MySQL, Redis, LuckPerms migration) | ~4 hours setup |
| 2 | Second server + HuskSync | ~2 hours setup |
| 3 | CustomPortals cross-server teleportation | ~6 hours coding |
| 4 | Remote world creation via Forward channel | ~2 hours coding |
| 5 | Edge cases, polish, other plugins | ~3 hours |

Phases 1-2 are pure infrastructure — no code changes to CustomPortals.
Phase 3 is the main coding work.
Phases 4-5 are enhancements.

## Files Modified in Phase 3

| File | Change |
|------|--------|
| `PortalDefinition.java` | Add `String server` field |
| `PortalInstance.java` | Add `String destinationServer` field + getter/setter |
| `PortalDataManager.java` | Persist/load `destination-server` field |
| `CustomPortals.java` | Register BungeeCord channel, add `isVelocityMode()` |
| `PortalTeleportListener.java` | Check for remote destination, use plugin messaging |
| `PortalLightListener.java` | Set destination server from definition |
| `CommandHandler.java` | Add server parameter to create, add `servers`/`setserver` commands |
| `config.yml` | Add `velocity-mode`, `server` field in portal definitions |
| **NEW** `CrossServerHandler.java` | Plugin message listener + arrival handling |
