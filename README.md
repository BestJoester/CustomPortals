# CustomPortals

A Minecraft server plugin that allows players to create custom portal systems with interchangeable frame materials and world scaling. Build portals with emerald blocks, gold blocks, or any material you configure - no obsidian required!

## Features

- **Custom Frame Materials** - Configure any block material as a portal frame (emerald, gold, diamond blocks, etc.)
- **World Scaling** - Set different scale factors for each portal type just like the Nether's 8x scaling
- **Automatic Portal Generation** - Portals automatically generate matching return portals at destinations
- **Sign-Based World Creation** - Place a sign on a portal frame to create new worlds instantly
- **Multiverse Integration** - Seamlessly works with Multiverse-Core and Multiverse-Inventories
- **Portal Protection** - Prevent accidental destruction of active portal frames

## Commands

| Command | Permission | Description |
|---------|------------|-------------|
| `/cportal list` | customportals.admin | Show all registered portal definitions and instances |
| `/cportal create <material> <world> [scale]` | customportals.admin | Add a new material→world mapping |
| `/cportal remove <material>` | customportals.admin | Remove a material mapping |
| `/cportal detach <x> <y> <z> [world]` | customportals.admin | Deactivate a portal without destroying the frame |
| `/cportal delete <x> <y> <z> [world]` | customportals.admin | Fully remove a portal and its frame |
| `/cportal reload` | customportals.admin | Reload configuration files |

## Permissions

- `customportals.use` - Can walk through custom portals (default: true)
- `customportals.build` - Can build and light custom portals with flint & steel (default: true)
- `customportals.create` - Can create new worlds via sign method (default: op)
- `customportals.admin` - Full admin access to commands (default: op)

## Usage

### Building a Custom Portal

1. Build a rectangular frame from your configured material (minimum 2×3 interior)
2. Right-click inside the frame with flint & steel
3. The portal activates automatically and teleports you to its destination world

### Creating a New World with Signs

1. Build a portal frame from the desired material
2. Place a sign on any block adjacent to the frame
3. Write:
   - Line 1: `[Portal]`
   - Line 2: World name (alphanumeric + underscores)
   - Line 3: Gamemode (survival/creative/adventure) - optional
   - Line 4: Scale factor (e.g., `8.0`) - optional

## Configuration

Edit `config.yml` in the plugin folder to add custom portal definitions:

```yaml
portals:
  EMERALD_BLOCK:
    world: "emerald-world"
    scale: 1.0
    gamemode: survival
  GOLD_BLOCK:
    world: "gold-dimension"
    scale: 4.0
    gamemode: creative
```

## Installation

1. Download the latest JAR from [Releases](https://github.com/BestJoester/CustomPortals/releases)
2. Place in your server's `plugins/` folder
3. Restart or reload your server
4. Configure portal definitions in `plugins/CustomPortals/config.yml`

## Requirements

- Minecraft 1.21+
- Java 21+
- Multiverse-Core (optional, for advanced world management)
- Multiverse-Inventories (optional, for inventory groups)

## Building from Source

```bash
./gradlew build
```

The JAR will be in `build/libs/`.
