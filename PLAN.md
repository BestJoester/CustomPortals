# CustomPortals Plugin - Implementation Plan

## Phase 0: API Reference

### Allowed APIs (verified)
- **Portal blocks**: `Material.NETHER_PORTAL`, cast `BlockData` to `Orientable`, call `setAxis(Axis.X/Z)`
- **Portal events**: `PlayerPortalEvent` (setTo, setSearchRadius, setCanCreatePortal, setCreationRadius, getCause)
- **Lighting detection**: `PlayerInteractEvent` (Action.RIGHT_CLICK_BLOCK, getItem() for FLINT_AND_STEEL)
- **Block breaking**: `BlockBreakEvent` (getBlock, getPlayer)
- **Portal physics**: `BlockPhysicsEvent` (cancel to prevent portal blocks from breaking)
- **Portal enter**: `EntityPortalEnterEvent` (getEntity, getLocation)
- **Portal cooldown**: `Entity.setPortalCooldown(int ticks)`
- **Block orientation**: `Orientable.setAxis(Axis)`, `Orientable.getAxes()`
- **World creation**: `WorldCreator.name(String).environment(env).seed(long).createWorld()`
- **Signs (Paper 1.21)**: `SignChangeEvent.line(int)` returns `Component`, `SignChangeEvent.lines()` returns `List<Component>`
- **Adventure API**: `Component.text()`, `NamedTextColor`, `ClickEvent`, `HoverEvent`
- **Config**: `saveDefaultConfig()`, `reloadConfig()`, `getConfig().getConfigurationSection()`
- **Data persistence**: `YamlConfiguration.loadConfiguration(File)`, `.save(File)`
- **Scheduling**: `Bukkit.getScheduler().runTaskLater(plugin, runnable, ticks)`
- **Multiverse integration**: Use `Bukkit.dispatchCommand(Bukkit.getConsoleSender(), "mv create ...")` — NO direct API import

### Anti-Patterns
- Do NOT import any `org.mvplugins.*` or `com.onarandombox.*` classes
- Do NOT use legacy `Sign.getLine(int)` — use Adventure `line(int)` returning Component
- Do NOT place NETHER_PORTAL without setting axis — block will break immediately
- Do NOT assume BlockPhysicsEvent won't fire on placed portals — must cancel for custom portals
- Do NOT use `paper-plugin.yml` — use Bukkit-style `plugin.yml`

### Reference Files
- **Gradle scaffold**: `/home/joey/Documents/ClaudeProjects/LegacyMapRestrictionPaper/build.gradle.kts`
- **Plugin.yml pattern**: `/home/joey/Documents/ClaudeProjects/LegacyMapRestrictionPaper/src/main/resources/plugin.yml`
- **Event listener pattern**: `/home/joey/Documents/ClaudeProjects/DeathHandicap/src/main/java/com/joey/deathhandicap/DeathListener.java`
- **Command handler pattern**: `/home/joey/Documents/ClaudeProjects/DeathHandicap/src/main/java/com/joey/deathhandicap/CommandHandler.java`
- **Config/data persistence pattern**: `/home/joey/Documents/ClaudeProjects/DeathHandicap/src/main/java/com/joey/deathhandicap/DeathHandicap.java`

---

## Phase 1: Project Scaffold & Data Model

### What to implement
1. **Gradle project** — Copy from LegacyMapRestrictionPaper:
   - `build.gradle.kts`: Java 21 toolchain, `paper-api:1.21.4-R0.1-SNAPSHOT` compileOnly, jar name "CustomPortals"
   - `settings.gradle.kts`: `rootProject.name = "CustomPortals"`
   - Copy `gradle/wrapper/` directory from LegacyMapRestrictionPaper

2. **plugin.yml**:
   ```yaml
   name: CustomPortals
   version: '${version}'
   main: com.joey.customportals.CustomPortals
   api-version: '1.21'
   softdepend: [Multiverse-Core, Multiverse-Inventories]
   commands:
     cportal:
       description: Manage custom portals
       usage: /cportal <create|remove|list|detach|delete|reload>
       permission: customportals.admin
   permissions:
     customportals.use:
       description: Can use custom portals
       default: true
     customportals.build:
       description: Can build and light custom portals
       default: true
     customportals.create:
       description: Can create new worlds via sign method
       default: op
     customportals.admin:
       description: Full admin access
       default: op
   ```

3. **config.yml** with all settings and default portal definitions

4. **Main plugin class** `CustomPortals.java`:
   - `onEnable()`: load config, load portal data, register listeners, register commands
   - `onDisable()`: save portal data
   - Config accessors for all settings
   - Check for Multiverse-Core/Inventories presence via `getServer().getPluginManager().getPlugin()`

5. **Data model classes**:
   - `PortalDefinition`: material, world name, scale, gamemode (from config)
   - `PortalInstance`: location (corner1, corner2), destination world, frame material, scale, creator UUID, timestamp, axis orientation, linked (boolean)
   - `PortalDataManager`: load/save portal instances to `portals.yml` using YamlConfiguration

### Verification checklist
- [ ] `./gradlew build` succeeds
- [ ] Plugin jar is generated in `build/libs/`
- [ ] Plugin loads on server without errors
- [ ] config.yml generates with defaults
- [ ] portals.yml generates empty

### Anti-pattern guards
- No Multiverse imports in any file
- No paper-plugin.yml

---

## Phase 2: Portal Frame Detection & Validation

### What to implement
1. **PortalFrameDetector.java** — Utility class:
   - `detectFrame(Block clickedBlock, BlockFace face, Material frameMaterial)` → `PortalFrame` or null
   - Scan outward from clicked position to find rectangular frame
   - Algorithm: From the air block adjacent to clicked face, flood-fill to find interior, verify rectangular, verify all border blocks match material
   - Validate dimensions: min 2x3, max configurable
   - Determine axis orientation (X or Z) based on frame plane
   - Return `PortalFrame` record: corner1, corner2, axis, interiorBlocks list, frameMaterial

2. **PortalLightListener.java** — Event listener:
   - `@EventHandler` on `PlayerInteractEvent`:
     - Check `Action.RIGHT_CLICK_BLOCK` and item is `FLINT_AND_STEEL`
     - Get the block face that was clicked
     - Get the air block where fire would be placed (clicked block + face direction)
     - Check surrounding blocks for a configured frame material
     - Call `PortalFrameDetector.detectFrame()`
     - If valid frame found:
       - Check player has `customportals.build` permission
       - Look up `PortalDefinition` for this material
       - Fill interior with `NETHER_PORTAL` blocks (set correct axis via `Orientable`)
       - Create `PortalInstance` and save to data
       - Cancel the event (prevent fire placement)
       - Send player confirmation message

3. **PortalPhysicsListener.java** — Prevent custom portal blocks from breaking:
   - `@EventHandler` on `BlockPhysicsEvent`:
     - If block is `NETHER_PORTAL`, check if it belongs to a registered `PortalInstance`
     - If yes, cancel the event
   - `@EventHandler` on `BlockBreakEvent`:
     - If a frame block is broken that belongs to a portal:
       - If player has `customportals.admin`: allow, deactivate portal (remove portal blocks, mark instance as unlinked)
       - If player doesn't: cancel break, send message

### Verification checklist
- [ ] Building an emerald block frame (2x3 interior) and using flint & steel fills it with portal blocks
- [ ] Portal blocks don't break from physics updates
- [ ] Invalid frames (too small, non-rectangular, mixed materials) are rejected
- [ ] Portal instance is saved to portals.yml
- [ ] Breaking a frame block as non-admin is prevented
- [ ] Breaking as admin removes portal blocks

### Anti-pattern guards
- Always set axis on NETHER_PORTAL before placing
- Don't assume frame orientation — detect from block positions
- Cancel PlayerInteractEvent to prevent fire placement inside frame

---

## Phase 3: Teleportation & Destination Portal Generation

### What to implement
1. **PortalTeleportListener.java** — Handle portal entry:
   - `@EventHandler` on `PlayerPortalEvent`:
     - Check `getCause() == TeleportCause.NETHER_PORTAL`
     - Check if `getFrom()` location is inside a registered PortalInstance
     - If yes and player has `customportals.use`:
       - Cancel vanilla behavior: `setCancelled(true)`
       - Look up destination world and scale
       - Calculate destination coordinates: `destX = fromX * scale`, `destZ = fromZ * scale`
       - Load/create destination world if needed
       - Search for existing destination portal nearby (within `portal-search-radius`)
       - If no existing portal: generate one via `DestinationPortalBuilder`
       - Teleport player to destination portal location
       - Set portal cooldown: `player.setPortalCooldown(teleport-delay)`
     - If not a custom portal: let vanilla handle it

2. **DestinationPortalBuilder.java** — Generate portal at destination:
   - `buildPortal(World destWorld, int x, int y, int z, Material frameMaterial, Axis axis)` → Location
   - Find safe Y coordinate (scan for solid ground with air above)
   - Build frame from the same material as source portal
   - Fill interior with NETHER_PORTAL blocks (correct axis)
   - Register as a PortalInstance linked back to the source world
   - Return the teleport-safe location (inside portal, on ground level)

3. **Portal search logic**:
   - Search `portal-search-radius` blocks around destination coords
   - Look for existing PortalInstances linked to the source world
   - If found, use that instead of building new

4. **World loading**:
   - If destination world not loaded: try `Bukkit.getWorld(name)` first
   - If null and Multiverse present: `Bukkit.dispatchCommand(consoleSender, "mv load " + worldName)`
   - If still null: log error, cancel teleport, message player

### Verification checklist
- [ ] Walking into custom portal teleports to correct world
- [ ] Destination coordinates are scaled correctly
- [ ] A return portal is generated at the destination
- [ ] Walking through return portal brings you back (with correct scaling)
- [ ] Vanilla nether portals still work normally
- [ ] Portal search finds existing portals instead of creating duplicates
- [ ] Teleport works when destination world needs loading

### Anti-pattern guards
- Don't modify vanilla nether portal behavior — only intercept portals that match registered instances
- Don't teleport async — all teleportation must be on main thread
- Don't forget to create return portal instance in data
- Handle case where destination world doesn't exist gracefully

---

## Phase 4: Sign-Based World Creation

### What to implement
1. **SignPortalListener.java** — Handle sign placement on frames:
   - `@EventHandler` on `SignChangeEvent`:
     - Check if sign is placed adjacent to a valid portal frame
     - Read lines using Adventure API:
       - `line(0)`: Must contain "[Portal]" (case-insensitive, strip formatting)
       - `line(1)`: World name
       - `line(2)`: Gamemode (survival/creative/adventure) — optional, default survival
       - `line(3)`: Scale factor — optional, default from config
     - Check player has `customportals.create` permission
     - Validate world name (alphanumeric + underscores only)
     - If world doesn't exist:
       - Create it (Multiverse command or vanilla WorldCreator)
       - Set gamemode if Multiverse present
       - Add to inventory group if configured
     - Register the frame material → world mapping as a new PortalDefinition
     - Activate the portal (fill with portal blocks)
     - Remove the sign block
     - Send confirmation to player

2. **World creation logic** (in a utility class `WorldHelper.java`):
   - `createWorld(String name, String gamemode)`:
     - If Multiverse-Core present: `Bukkit.dispatchCommand(consoleSender, "mv create " + name + " NORMAL")`
     - Else: `new WorldCreator(name).environment(World.Environment.NORMAL).createWorld()`
   - `setGamemode(String worldName, String gamemode)`:
     - If MV: `Bukkit.dispatchCommand(consoleSender, "mv modify set gamemode " + gamemode + " " + worldName)`
   - `addToInventoryGroup(String worldName, String groupName)`:
     - If MV-Inventories: `Bukkit.dispatchCommand(consoleSender, "mvinv addworld " + worldName + " " + groupName)`

3. **Component text parsing for sign lines**:
   ```java
   String plainText = PlainTextComponentSerializer.plainText().serialize(event.line(0));
   if (plainText.equalsIgnoreCase("[Portal]")) { ... }
   ```

### Verification checklist
- [ ] Placing a sign with "[Portal]" on line 1 adjacent to a frame creates a world
- [ ] World is created via Multiverse if available, vanilla otherwise
- [ ] Gamemode is set correctly on the new world
- [ ] World is added to configured inventory group
- [ ] Portal activates and sign is removed
- [ ] Invalid world names are rejected with a message
- [ ] Permission check works (non-ops can't create worlds)

### Anti-pattern guards
- Use `PlainTextComponentSerializer` to extract plain text from sign Component lines
- Don't create worlds on async thread
- Sanitize world names (no spaces, special chars, path traversal)
- Don't assume Multiverse commands succeed — check if world exists after creation

---

## Phase 5: Command Handler

### What to implement
1. **CommandHandler.java** — implements CommandExecutor and TabCompleter:
   - `/cportal create <material> <world> [scale]` — Add a material→world mapping to config, save
   - `/cportal remove <material>` — Remove mapping from config, save
   - `/cportal list` — Show all registered portal definitions and active instances
   - `/cportal detach <x> <y> <z> [world]` — Find portal at coords, mark as unlinked, remove portal blocks
   - `/cportal delete <x> <y> <z> [world]` — Find portal at coords, remove portal blocks AND frame blocks, delete from data
   - `/cportal reload` — Reload config.yml and portals.yml
   - All commands require `customportals.admin`

2. **Tab completion**:
   - Subcommand names for first arg
   - Material names (filtered to valid block materials) for `create`
   - Loaded world names for `create`
   - Registered material names for `remove`

### Verification checklist
- [ ] `/cportal create EMERALD_BLOCK testworld 1.0` adds definition
- [ ] `/cportal remove EMERALD_BLOCK` removes definition
- [ ] `/cportal list` shows all definitions and portal instances
- [ ] `/cportal detach` deactivates a portal without destroying frame
- [ ] `/cportal delete` fully removes portal and frame
- [ ] `/cportal reload` reloads config
- [ ] Tab completion works for all subcommands
- [ ] Non-admins can't use commands

### Anti-pattern guards
- Validate Material.valueOf() with try-catch (invalid material names)
- Verify scale is positive number
- Don't save config with comments stripped — use a separate data file for runtime definitions

---

## Phase 6: Build & Deploy

### What to implement
1. Run `./gradlew build`
2. Verify jar in `build/libs/CustomPortals.jar`
3. Copy to server plugins: `/mnt/network/nas/Share/Joey/Servers/Pelican/d8161ca0-dd46-4c12-9977-2db151628324/plugins/`
4. Load via PlugManX or server restart
5. Verify no errors in logs
6. Test end-to-end:
   - Build emerald block frame, light with flint & steel
   - Walk through, verify teleport to destination world
   - Verify return portal exists
   - Walk back through
   - Test sign-based world creation
   - Test all commands

### Verification checklist
- [ ] Plugin loads without errors
- [ ] Config generates correctly
- [ ] Full portal round-trip works
- [ ] Sign world creation works
- [ ] Commands work
- [ ] Vanilla nether portals unaffected
- [ ] No console errors or warnings

---

## File Structure
```
CustomPortals/
  build.gradle.kts
  settings.gradle.kts
  gradle/wrapper/gradle-wrapper.properties
  src/main/java/com/joey/customportals/
    CustomPortals.java          (main plugin class)
    PortalDefinition.java       (material → world config record)
    PortalInstance.java          (active portal data record)
    PortalDataManager.java       (persistence to portals.yml)
    PortalFrameDetector.java     (frame shape validation)
    PortalLightListener.java     (flint & steel detection)
    PortalPhysicsListener.java   (prevent portal block breaking)
    PortalTeleportListener.java  (handle portal entry & teleport)
    DestinationPortalBuilder.java (generate portal at destination)
    SignPortalListener.java      (sign-based world creation)
    WorldHelper.java             (MV command dispatch, vanilla fallback)
    CommandHandler.java          (admin commands + tab complete)
  src/main/resources/
    plugin.yml
    config.yml
```
