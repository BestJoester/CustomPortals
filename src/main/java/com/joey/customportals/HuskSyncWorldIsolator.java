package com.joey.customportals;

import net.william278.husksync.api.BukkitHuskSyncAPI;
import net.william278.husksync.api.HuskSyncAPI;
import net.william278.husksync.data.BukkitData;
import net.william278.husksync.data.Data;
import net.william278.husksync.data.DataSnapshot;
import net.william278.husksync.data.Identifier;
import net.william278.husksync.event.BukkitDataSaveEvent;
import net.william278.husksync.event.BukkitPreSyncEvent;
import net.william278.husksync.event.BukkitSyncCompleteEvent;
import net.william278.husksync.user.BukkitUser;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Splits player data between HuskSync's cluster-wide sync and per-backend
 * local storage, based on a configured allowlist of "synced" worlds.
 *
 * <p><b>The model:</b>
 * <ul>
 *   <li>Worlds listed in {@code husksync-synced-worlds} are part of the
 *       HuskSync cluster — their state is shared across every backend
 *       running HuskSync with the same cluster_id.</li>
 *   <li>Every other world on this backend is "local" — its state stays on
 *       this backend only, in {@code plugins/CustomPortals/local-world-data/
 *       &lt;world&gt;/&lt;uuid&gt;.yml}, and never touches the HuskSync
 *       cluster.</li>
 * </ul>
 *
 * <p><b>How it works:</b>
 * <ul>
 *   <li>When a player crosses from a synced world into a non-synced world,
 *       we capture two parallel stashes: a {@link DataSnapshot.Packed} for
 *       use in {@link BukkitDataSaveEvent} overrides, and a
 *       {@link StashedState} for fast in-memory restoration.</li>
 *   <li>While the player is in a non-synced world, every
 *       {@link BukkitDataSaveEvent} has its snapshot overwritten with the
 *       stashed synced-world data, so the HuskSync cluster never sees
 *       non-synced inventory/XP/health/etc.</li>
 *   <li>Non-synced state is flushed to the local file on every save event
 *       so it survives disconnects and crashes.</li>
 *   <li>On the return trip (non-synced → synced), we restore the stashed
 *       synced-world state instantly from the in-memory Bukkit stash.</li>
 *   <li>If a non-synced world is managed by a Multiverse-Inventories world
 *       group, we defer inventory management entirely to MVI — but we still
 *       stash the synced state for the save-event override, so HuskSync
 *       still never sees the MVI-managed data.</li>
 * </ul>
 */
public class HuskSyncWorldIsolator implements Listener {

    private final CustomPortals plugin;
    private final File localDataRoot;
    private final EnchantmentShadow enchantmentShadow;
    private final AdvancementShadow advancementShadow;

    // Parallel stashes keyed by player UUID. Both are populated together at the
    // synced→non-synced boundary and cleared together at the reverse boundary.
    // stashedSnapshots: used inside BukkitDataSaveEvent.editData() to overwrite
    //   the outgoing HuskSync snapshot with the player's pre-creative state.
    // stashedBukkit: used for instant in-process restoration when the player
    //   crosses back into a synced world. We keep this separate because
    //   HuskSync's setCurrentData is async (DB roundtrip) and would leave the
    //   player briefly in their creative inventory during the transition.
    private final Map<UUID, DataSnapshot.Packed> stashedSnapshots = new ConcurrentHashMap<>();
    private final Map<UUID, StashedState> stashedBukkit = new ConcurrentHashMap<>();

    // Fresh cluster data captured on every PreSync (synced or non-synced
    // world). Consumed by {@link #reapplyClusterSnapshot} after a cross-server
    // arrival to forcibly overwrite whatever Multiverse-Inventories (or anything
    // else) applied on PlayerJoinEvent.
    //
    // We store the already-unpacked {@code Map<Identifier, Data>} (defensively
    // copied) rather than the {@link DataSnapshot.Packed} reference because
    // Packed is mutable: its internal {@code data} field gets replaced whenever
    // anything calls {@code Packed.edit(...)} downstream of the PreSync event.
    // On our second cross-server arrival, a downstream HuskSync code path (or
    // another listener's editData call) was replacing the map before our
    // +10-tick reapply fired, causing unpack() to return 0 entries. Unpacking
    // immediately at MONITOR priority and holding our own HashMap decouples us
    // from any later Packed mutation.
    private final Map<UUID, Map<Identifier, Data>> crossServerArrivalSnapshots = new ConcurrentHashMap<>();

    public HuskSyncWorldIsolator(CustomPortals plugin) {
        this.plugin = plugin;
        this.localDataRoot = new File(plugin.getDataFolder(), "local-world-data");
        this.enchantmentShadow = new EnchantmentShadow(plugin);
        this.advancementShadow = new AdvancementShadow(plugin);
    }

    // ---- Helpers ----------------------------------------------------------

    private boolean isSynced(World world) {
        if (world == null) return true; // fail safe: treat unknown as synced
        return plugin.getHuskSyncSyncedWorlds().contains(world.getName());
    }

    /**
     * Check if this world belongs to a Multiverse-Inventories world group.
     * Uses reflection so CustomPortals doesn't have a hard dep on MVI. Logs
     * the reason on failure so we can diagnose if the API shape changes.
     *
     * <p>Note: we use {@code getGroupsForWorld(name)} (not
     * {@code hasConfiguredGroup} which checks group-name existence, not world
     * membership).
     */
    private boolean isMviManaged(World world) {
        Plugin mvi = Bukkit.getPluginManager().getPlugin("Multiverse-Inventories");
        if (mvi == null || !mvi.isEnabled()) return false;
        try {
            Class<?> apiClass = Class.forName(
                    "org.mvplugins.multiverse.inventories.MultiverseInventoriesApi");
            // Resolve via the interface class — the concrete implementation
            // (AbstractWorldGroupManager) is package-private, so reflecting
            // off getClass() trips IllegalAccessException in Java 9+.
            Class<?> wgmClass = Class.forName(
                    "org.mvplugins.multiverse.inventories.profile.group.WorldGroupManager");
            Object api = apiClass.getMethod("get").invoke(null);
            Object gm = apiClass.getMethod("getWorldGroupManager").invoke(api);
            java.util.List<?> groups = (java.util.List<?>) wgmClass
                    .getMethod("getGroupsForWorld", String.class)
                    .invoke(gm, world.getName());
            return groups != null && !groups.isEmpty();
        } catch (Throwable t) {
            plugin.getLogger().warning("[WorldIsolator] MVI detection failed for "
                    + world.getName() + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
            return false;
        }
    }

    private BukkitHuskSyncAPI api() {
        return (BukkitHuskSyncAPI) HuskSyncAPI.getInstance();
    }

    /**
     * Build a fresh HuskSync snapshot from the player's live Bukkit state.
     *
     * <p><b>Do not</b> use {@code api().createSnapshot(user)} here — that
     * method is broken in HuskSync 3.8.7+1.21.8: its implementation at
     * {@code HuskSyncAPI.java:134} reads
     * {@code snapshotBuilder().saveCause(API).buildAndPack()} and never passes
     * the {@code user} argument to the builder, so it always returns a
     * snapshot with zero data entries. Silently losing inventory/XP/health.
     *
     * <p>We call {@link net.william278.husksync.data.UserDataHolder#createSnapshot(DataSnapshot.SaveCause)}
     * on the BukkitUser directly. That default method does
     * {@code DataSnapshot.builder(plugin).data(this.getData()).saveCause(...).buildAndPack()},
     * where {@code getData()} iterates every enabled {@code Identifier} and
     * pulls live state from the player (inventory, XP, health, attributes,
     * advancements, persistent data, etc) via {@code BukkitUserDataHolder}.
     */
    private DataSnapshot.Packed captureSnapshot(Player player) {
        BukkitUser user = BukkitUser.adapt(player, api().getPlugin());
        return user.createSnapshot(DataSnapshot.SaveCause.API);
    }

    /**
     * Captures the player's CURRENT live Bukkit state as a fresh HuskSync
     * snapshot, installs it as their stashed snapshot, AND writes it
     * synchronously to Redis so the cluster LATEST_SNAPSHOT is authoritatively
     * up to date before this call returns.
     *
     * <p>Called by {@link BedSpawnListener} right before firing a cross-server
     * death/respawn transfer. The player at that point has already been
     * respawned by Bukkit (empty inventory per vanilla, full health, XP reset
     * per gamerule), and we need the destination server to read THAT state
     * on arrival — not the pre-portal state that was stashed at
     * {@link #onPreSync join time}.
     *
     * <p>Why the Redis write must be synchronous: HuskSync's normal
     * disconnect save path dispatches its Redis write to a Craft Scheduler
     * async thread that runs ~1 second after {@link PlayerQuitEvent}. Velocity
     * does NOT wait for this — it transfers the player immediately, and the
     * destination server reads LATEST_SNAPSHOT from Redis the moment the
     * player connects. That read typically arrives ~400 ms before the async
     * write lands, so the destination reads the stale pre-death snapshot.
     * By writing to Redis synchronously from the main thread via
     * {@code RedisManager.setUserData} — which is a blocking {@code Jedis.setex}
     * call — we guarantee LATEST_SNAPSHOT is fresh before {@code transferPlayer}
     * is ever called. Net effect: cross-server bed respawn gives vanilla
     * death semantics.
     */
    public void pushStashToClusterSync(Player player) {
        UUID uuid = player.getUniqueId();
        try {
            // Diagnostic: log the live Bukkit state at capture time so we can
            // see exactly what createSnapshot is going to serialize.
            int invNonNull = 0;
            String firstItem = "empty";
            for (org.bukkit.inventory.ItemStack it : player.getInventory().getContents()) {
                if (it != null && !it.getType().isAir()) {
                    if (invNonNull == 0) firstItem = it.getType().name() + "x" + it.getAmount();
                    invNonNull++;
                }
            }
            plugin.getLogger().info("[WorldIsolator] pre-capture live state for " + player.getName()
                    + ": invItems=" + invNonNull + " first=" + firstItem
                    + " xp=" + player.getLevel() + "(" + player.getExp() + ")"
                    + " hp=" + player.getHealth()
                    + " gm=" + player.getGameMode()
                    + " fire=" + player.getFireTicks()
                    + " freeze=" + player.getFreezeTicks()
                    + " world=" + player.getWorld().getName());

            // Write transient entity state to PDC BEFORE capturing the snapshot,
            // so the values ride along in HuskSync's persistent_data sync.
            writeTransientStateToPdc(player);

            DataSnapshot.Packed fresh = captureSnapshot(player);

            // Strip non-vanilla enchants from the captured snapshot in-place
            // BEFORE the Redis write. The setUserData reflection call below
            // bypasses BukkitDataSaveEvent entirely, so onDataSave's strip
            // pass never runs on this snapshot. Without this step the
            // destination backend reads unstripped data on Velocity arrival
            // (which races ahead of any normal disconnect-time save) and
            // fails NBT deserialization on items carrying datapack enchants
            // it doesn't have registered. {@link DataSnapshot.Packed#edit}
            // mutates the packed snapshot in place via the same Consumer
            // interface as BukkitDataSaveEvent.editData.
            fresh.edit(api().getPlugin(), this::stripSnapshotItems);

            stashedSnapshots.put(uuid, fresh);

            // Diagnostic: verify the packed snapshot actually contains data.
            // HuskSyncAPI.createSnapshot(OnlineUser) is broken and returns an
            // empty snapshot — this log line is how we spot a regression to
            // the broken path.
            int packedEntries = -1;
            try {
                packedEntries = fresh.unpack(api().getPlugin()).getData().size();
            } catch (Throwable ignored) {}

            // Synchronously write LATEST_SNAPSHOT to Redis. This is a blocking
            // Jedis.setex call; on a LAN it's sub-millisecond, so running it
            // on the main thread for a one-off bed-respawn event is fine.
            //
            // RedisManager extends JedisPubSub, and we don't have Jedis on our
            // compile classpath, so we invoke setUserData via reflection to
            // dodge the transitive type reference.
            BukkitUser user = BukkitUser.adapt(player, api().getPlugin());
            Object redisManager = api().getPlugin().getClass()
                    .getMethod("getRedisManager")
                    .invoke(api().getPlugin());
            redisManager.getClass()
                    .getMethod("setUserData",
                            Class.forName("net.william278.husksync.user.User"),
                            DataSnapshot.Packed.class)
                    .invoke(redisManager, user, fresh);

            plugin.getLogger().info("[WorldIsolator] Pushed fresh snapshot to cluster for "
                    + player.getName() + " (sync Redis write, " + packedEntries + " data entries)");
        } catch (Throwable t) {
            plugin.getLogger().warning("[WorldIsolator] failed to push fresh snapshot for "
                    + player.getName() + ": " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private File localFile(World world, UUID uuid) {
        return new File(new File(localDataRoot, world.getName()), uuid + ".yml");
    }

    // PDC keys used to carry transient entity state through cross-server transfers.
    // Written by writeTransientStateToPdc() on the source server right before the
    // HuskSync snapshot is captured; read and applied by applyTransientStateFromPdc()
    // on the destination after reapplyClusterSnapshot finishes applying HuskSync data.
    private static final String PDC_FIRE = "transfer_fire_ticks";
    private static final String PDC_FREEZE = "transfer_freeze_ticks";
    private static final String PDC_FALL = "transfer_fall_distance";
    private static final String PDC_AIR = "transfer_remaining_air";
    private static final String PDC_ARROWS = "transfer_arrows_in_body";

    /**
     * Snapshot the player's transient entity state into their PDC so HuskSync
     * carries it to the destination via {@code persistent_data}. Must be called
     * BEFORE {@link #captureSnapshot} so the PDC keys are included in the packed
     * snapshot that gets written to Redis.
     */
    private void writeTransientStateToPdc(Player player) {
        PersistentDataContainer pdc = player.getPersistentDataContainer();
        pdc.set(new NamespacedKey(plugin, PDC_FIRE), PersistentDataType.INTEGER, player.getFireTicks());
        pdc.set(new NamespacedKey(plugin, PDC_FREEZE), PersistentDataType.INTEGER, player.getFreezeTicks());
        pdc.set(new NamespacedKey(plugin, PDC_FALL), PersistentDataType.FLOAT, player.getFallDistance());
        pdc.set(new NamespacedKey(plugin, PDC_AIR), PersistentDataType.INTEGER, player.getRemainingAir());
        pdc.set(new NamespacedKey(plugin, PDC_ARROWS), PersistentDataType.INTEGER, player.getArrowsInBody());
    }

    /**
     * Read transient entity state from the PDC (written by the source server),
     * apply it to the player entity, and remove the keys so they don't persist
     * beyond this arrival. This overwrites whatever stale values Paper loaded
     * from the vanilla {@code playerdata/<uuid>.dat} file with the actual values
     * from the source server at transfer time.
     */
    private void applyTransientStateFromPdc(Player player) {
        PersistentDataContainer pdc = player.getPersistentDataContainer();
        NamespacedKey fireKey = new NamespacedKey(plugin, PDC_FIRE);
        NamespacedKey freezeKey = new NamespacedKey(plugin, PDC_FREEZE);
        NamespacedKey fallKey = new NamespacedKey(plugin, PDC_FALL);
        NamespacedKey airKey = new NamespacedKey(plugin, PDC_AIR);
        NamespacedKey arrowsKey = new NamespacedKey(plugin, PDC_ARROWS);

        Integer fire = pdc.get(fireKey, PersistentDataType.INTEGER);
        Integer freeze = pdc.get(freezeKey, PersistentDataType.INTEGER);
        Float fall = pdc.get(fallKey, PersistentDataType.FLOAT);
        Integer air = pdc.get(airKey, PersistentDataType.INTEGER);
        Integer arrows = pdc.get(arrowsKey, PersistentDataType.INTEGER);

        if (fire == null && freeze == null && fall == null) {
            // No transfer keys — first join or pre-existing player without this
            // code on the source. Fall back to safe defaults.
            player.setFireTicks(0);
            player.setVisualFire(false);
            player.setFreezeTicks(0);
            player.setFallDistance(0f);
            player.setRemainingAir(player.getMaximumAir());
            player.setArrowsInBody(0);
            plugin.getLogger().info("[WorldIsolator] No transfer PDC keys for "
                    + player.getName() + " — reset transient state to defaults");
        } else {
            player.setFireTicks(fire != null ? fire : 0);
            player.setVisualFire(fire != null && fire > 0);
            player.setFreezeTicks(freeze != null ? freeze : 0);
            player.setFallDistance(fall != null ? fall : 0f);
            player.setRemainingAir(air != null ? air : player.getMaximumAir());
            player.setArrowsInBody(arrows != null ? arrows : 0);
            plugin.getLogger().info("[WorldIsolator] Applied transfer entity state for "
                    + player.getName() + " (fire=" + fire + " freeze=" + freeze
                    + " fall=" + fall + ")");
        }

        // Clean up — these are one-shot transfer keys
        pdc.remove(fireKey);
        pdc.remove(freezeKey);
        pdc.remove(fallKey);
        pdc.remove(airKey);
        pdc.remove(arrowsKey);
    }

    /**
     * Re-apply the cluster snapshot captured on {@link BukkitPreSyncEvent} to
     * the player's live Bukkit state. This is the hammer we swing 10 ticks
     * after a cross-server arrival to undo anything Multiverse-Inventories did
     * on {@code PlayerJoinEvent} — MVI restores its stored per-world-group
     * profile on join, which for synced worlds contains stale state relative
     * to HuskSync's cluster snapshot and clobbers it.
     *
     * <p>We iterate the unpacked {@link DataSnapshot}'s Data map and call
     * {@link Data#apply(net.william278.husksync.data.UserDataHolder,
     * net.william278.husksync.HuskSync)} on each piece directly against the
     * adapted {@link BukkitUser}. This path does NOT fire {@code PreSyncEvent}
     * or hit Redis — purely in-process, synchronous, and deterministic.
     *
     * <p>Location data is deliberately skipped: HuskSync has {@code location}
     * disabled in our config, but as a defensive measure we never want to
     * teleport the player during a reapply (that'd undo our own arrival
     * teleport).
     *
     * <p>After HuskSync data is applied, transient entity state (fire ticks,
     * freeze ticks, fall distance, remaining air) is reset. These properties
     * are not managed by HuskSync and would otherwise persist from the vanilla
     * playerdata file on disk, causing stale effects like being on fire from
     * a prior death in lava.
     *
     * <p>The captured snapshot is consumed (removed from the map) on reapply
     * to prevent accidental reuse later in the session.
     */
    public void reapplyClusterSnapshot(Player player) {
        UUID uuid = player.getUniqueId();
        Map<Identifier, Data> dataMap = crossServerArrivalSnapshots.remove(uuid);
        if (dataMap == null) {
            plugin.getLogger().info("[WorldIsolator] reapply: no captured arrival snapshot for "
                    + player.getName() + " — skipping");
            return;
        }
        try {
            BukkitUser user = BukkitUser.adapt(player, api().getPlugin());
            int applied = 0;
            for (Map.Entry<Identifier, Data> entry : dataMap.entrySet()) {
                Identifier id = entry.getKey();
                Data data = entry.getValue();
                if (data instanceof Data.Location) continue; // never teleport on reapply
                try {
                    data.apply(user, api().getPlugin());
                    applied++;
                } catch (Throwable inner) {
                    plugin.getLogger().warning("[WorldIsolator] failed to apply "
                            + id + " for " + player.getName() + ": "
                            + inner.getClass().getSimpleName() + ": " + inner.getMessage());
                }
            }
            applyTransientStateFromPdc(player);
            // Re-apply just clobbered the live inventory with the stashed
            // (stripped) cluster snapshot, so any datapack enchants we
            // previously hydrated in onSyncComplete need to be reapplied.
            hydrateLiveInventory(player);
            // Same story for advancement shadow: reapply ran the snapshot's
            // BukkitData.Advancements.apply, which revokes any datapack
            // advancement not present in the (main-stripped) cluster snapshot.
            // Defer to +20 ticks for the same async-queue reason documented in
            // onSyncComplete.
            Bukkit.getScheduler().runTaskLater(plugin, () -> {
                Player p = Bukkit.getPlayer(uuid);
                if (p == null || !p.isOnline()) return;
                try {
                    advancementShadow.hydrate(p);
                } catch (Throwable inner) {
                    plugin.getLogger().warning("[WorldIsolator] advancement hydrate (reapply) failed for "
                            + p.getName() + ": " + inner.getMessage());
                }
            }, 20L);
            plugin.getLogger().info("[WorldIsolator] Re-applied cluster snapshot to "
                    + player.getName() + " (" + applied + " data entries)"
                    + " — MVI clobber undone, enchant shadow rehydrated");
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.WARNING,
                    "[WorldIsolator] reapplyClusterSnapshot failed for " + player.getName()
                            + ": " + t.getClass().getName() + ": " + t.getMessage(), t);
        }
    }

    // ---- Boundary: synced <-> non-synced ---------------------------------

    /**
     * Captures the synced-world state BEFORE any other plugin (notably
     * Multiverse-Inventories) gets a chance to swap inventories. Uses
     * {@link EventPriority#LOWEST} so we see the player's original state.
     * The actual restore on the return trip is scheduled for the next tick
     * so it runs after the teleport completes.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        World from = event.getFrom().getWorld();
        World to = event.getTo() != null ? event.getTo().getWorld() : null;
        if (from == null || to == null || from.equals(to)) return;

        boolean fromSynced = isSynced(from);
        boolean toSynced = isSynced(to);
        if (fromSynced == toSynced) return;

        Player player = event.getPlayer();
        if (fromSynced) {
            enterNonSynced(player, to);
        } else {
            exitNonSynced(player, from);
        }
    }

    private void enterNonSynced(Player player, World target) {
        UUID uuid = player.getUniqueId();
        boolean mvi = isMviManaged(target);
        try {
            stashedSnapshots.put(uuid, captureSnapshot(player));
            // Only stash raw Bukkit state when we'll need to restore it ourselves.
            // For MVI-managed worlds, MVI handles the swap both ways.
            if (!mvi) {
                stashedBukkit.put(uuid, StashedState.capture(player));
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("Failed to stash state for " + player.getName()
                    + ": " + t.getMessage());
            return;
        }
        plugin.getLogger().info("[WorldIsolator] Stashed synced state for "
                + player.getName() + " entering " + target.getName()
                + (mvi ? " (MVI-managed)" : ""));

        if (mvi) {
            plugin.getLogger().info("[WorldIsolator]   → " + target.getName()
                    + " is MVI-managed; deferring inventory swap to MVI");
            return;
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !player.getWorld().equals(target)) return;
            File file = localFile(target, uuid);
            if (file.exists()) {
                try {
                    StashedState.load(file).apply(player);
                    plugin.getLogger().info("[WorldIsolator]   → applied local data for "
                            + player.getName() + " in " + target.getName());
                } catch (Throwable t) {
                    plugin.getLogger().warning("[WorldIsolator] failed to load local data: "
                            + t.getMessage());
                }
            } else {
                StashedState.empty(GameMode.SURVIVAL).apply(player);
                plugin.getLogger().info("[WorldIsolator]   → first entry, cleared "
                        + player.getName() + " state in " + target.getName());
            }
        });
    }

    private void exitNonSynced(Player player, World from) {
        UUID uuid = player.getUniqueId();
        boolean mvi = isMviManaged(from);

        // Flush current non-synced state to disk before restoring synced state.
        if (!mvi) {
            try {
                StashedState.capture(player).save(localFile(from, uuid));
            } catch (IOException e) {
                plugin.getLogger().warning("[WorldIsolator] failed to save local data: "
                        + e.getMessage());
            }
        }

        stashedSnapshots.remove(uuid);
        StashedState stash = stashedBukkit.remove(uuid);

        if (mvi) {
            // MVI handles the swap back to the synced-world profile.
            plugin.getLogger().info("[WorldIsolator] Cleared stash for " + player.getName()
                    + " leaving " + from.getName() + " (MVI-managed; MVI will restore)");
            return;
        }

        if (stash == null) {
            plugin.getLogger().warning("[WorldIsolator] no stash for " + player.getName()
                    + " exiting " + from.getName() + " — synced state may be incorrect");
            return;
        }

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                stash.apply(player);
                plugin.getLogger().info("[WorldIsolator] Restored synced state for "
                        + player.getName() + " leaving " + from.getName());
            }
        });
    }

    // ---- HuskSync save override ------------------------------------------

    /**
     * Whenever HuskSync is about to push this player's snapshot to the
     * cluster, if they're in a non-synced world we overwrite the snapshot
     * contents with the stashed synced-world state. Net effect: the cluster
     * only ever receives data from synced worlds, regardless of where the
     * save is triggered from.
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onDataSave(BukkitDataSaveEvent event) {
        UUID uuid = event.getUser().getUuid();
        String username = event.getUser().getUsername();
        DataSnapshot.Packed stashed = stashedSnapshots.get(uuid);
        boolean hasStash = stashed != null;

        // Diagnostic: on a read-only-consumer backend (empty synced-worlds
        // list), a stashless save means the override path is broken. We still
        // fall through to run the enchant strip pass below — sanitizing the
        // outbound snapshot is independent of the stash-swap.
        if (!hasStash && plugin.getHuskSyncSyncedWorlds().isEmpty()) {
            plugin.getLogger().warning("[WorldIsolator] save event for "
                    + username + " (cause: " + event.getSaveCause()
                    + ") had no stash on read-only backend — cluster will receive local state");
        }

        DataSnapshot.Unpacked stashedUnpacked = null;
        if (hasStash) {
            try {
                stashedUnpacked = stashed.unpack(event.getPlugin());
            } catch (Throwable t) {
                plugin.getLogger().warning("[WorldIsolator] failed to unpack stash for "
                        + username + ": " + t.getMessage());
            }
        }

        // Single editData call: swap in stashed data (if any), then strip
        // non-vanilla enchants from the snapshot's inventory + ender chest so
        // the cluster never carries datapack-defined enchant IDs that a
        // destination backend may not recognize. The strip runs unconditionally
        // — even on synced-world saves — because the cluster is the
        // authoritative store and must be portable across all backends.
        final DataSnapshot.Unpacked finalStashed = stashedUnpacked;
        try {
            event.editData(unpacked -> {
                if (finalStashed != null) {
                    for (Map.Entry<Identifier, Data> e : finalStashed.getData().entrySet()) {
                        unpacked.setData(e.getKey(), e.getValue());
                    }
                }
                stripSnapshotItems(unpacked);
            });
            if (hasStash) {
                plugin.getLogger().info("[WorldIsolator] Swapped HuskSync save for "
                        + username + " (cause: " + event.getSaveCause() + ")");
            }
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.WARNING,
                    "[WorldIsolator] failed to edit save data for " + username
                            + ": " + t.getClass().getName() + ": " + t.getMessage(), t);
        }

        // Always opportunistically snapshot the live player's non-vanilla
        // advancement progress to the local shadow file. Runs independently of
        // the stash path because datapack advancements need to survive
        // round-trips through backends that don't have the datapack — and
        // captureAndSave is a no-op (no file write) on backends with zero
        // non-vanilla advancements, so it's safe to invoke unconditionally.
        Player player = Bukkit.getPlayer(uuid);
        if (player != null) {
            try {
                advancementShadow.captureAndSave(player);
            } catch (Throwable t) {
                plugin.getLogger().warning("[WorldIsolator] advancement shadow capture failed for "
                        + username + ": " + t.getMessage());
            }
        }

        if (!hasStash) return;

        // Also flush current non-synced state to disk while we're here.
        if (player != null) {
            World world = player.getWorld();
            if (!isSynced(world) && !isMviManaged(world)) {
                try {
                    StashedState.capture(player).save(localFile(world, uuid));
                } catch (IOException e) {
                    plugin.getLogger().warning("[WorldIsolator] failed to flush local data: "
                            + e.getMessage());
                }
            }
        }
    }

    /**
     * Walk the snapshot's {@link Identifier#INVENTORY} and
     * {@link Identifier#ENDER_CHEST} {@link BukkitData.Items} entries and
     * replace each item with its {@link EnchantmentShadow#stripToShadow}
     * transform. Mutates the unpacked snapshot in place via
     * {@link BukkitData.Items#setContents(ItemStack[])}.
     *
     * <p>{@code Data.Items.Stack} is the public read-only API; the concrete
     * {@code BukkitData.Items} subclass is what {@code setContents(ItemStack[])}
     * lives on, so the cast is required and safe on the Bukkit platform.
     */
    private void stripSnapshotItems(DataSnapshot.Unpacked unpacked) {
        Identifier[] ids = { Identifier.INVENTORY, Identifier.ENDER_CHEST };
        for (Identifier id : ids) {
            Data data = unpacked.getData().get(id);
            if (!(data instanceof BukkitData.Items items)) continue;
            ItemStack[] contents = items.getContents();
            for (int i = 0; i < contents.length; i++) {
                contents[i] = enchantmentShadow.stripToShadow(contents[i]);
            }
            items.setContents(contents);
        }
    }

    /**
     * Walk the player's live inventory and ender chest and rehydrate any
     * shadow enchantments whose {@link NamespacedKey} resolves in the local
     * server's enchantment registry (i.e. is provided by a datapack loaded
     * on this backend). Idempotent — already-active enchants stay active.
     *
     * <p>Called from both {@link #onSyncComplete} (covers same-server rejoins
     * and the immediate post-arrival apply) and {@link #reapplyClusterSnapshot}
     * (covers the +10 tick MVI-clobber-undo on cross-server arrivals, which
     * re-applies the stashed snapshot and would otherwise re-strip the items).
     */
    private void hydrateLiveInventory(Player player) {
        PlayerInventory inv = player.getInventory();
        ItemStack[] invContents = inv.getContents();
        for (int i = 0; i < invContents.length; i++) {
            invContents[i] = enchantmentShadow.hydrateFromShadow(invContents[i]);
        }
        inv.setContents(invContents);

        Inventory ender = player.getEnderChest();
        ItemStack[] echContents = ender.getContents();
        for (int i = 0; i < echContents.length; i++) {
            echContents[i] = enchantmentShadow.hydrateFromShadow(echContents[i]);
        }
        ender.setContents(echContents);
    }

    // ---- Join handling ---------------------------------------------------

    /**
     * Fires BEFORE HuskSync applies cluster data to the player on login. We
     * use this instead of {@code BukkitSyncCompleteEvent} because at the
     * complete stage the player's Bukkit state may already have been rewritten
     * by other plugins (notably Multiverse-Inventories swapping to the
     * per-world profile), and capturing from the player would stash the
     * wrong state as "synced".
     *
     * <p>At PreSync the {@code DataSnapshot.Packed} returned by
     * {@link BukkitPreSyncEvent#getData()} is the authoritative cluster state
     * — exactly what would otherwise be applied — independent of any other
     * plugin's handlers.
     *
     * <p>If the player is joining into a non-synced world:
     * <ul>
     *   <li>Stash the cluster snapshot so subsequent saves get overridden
     *       (so the cluster never receives non-synced data even on disconnect).</li>
     *   <li>For non-MVI worlds, schedule a next-tick apply of local-file
     *       state so their saved non-synced inventory comes back.</li>
     *   <li>For MVI-managed worlds, defer entirely to MVI — we only need the
     *       snapshot stash for save-event overrides.</li>
     * </ul>
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPreSync(BukkitPreSyncEvent event) {
        UUID uuid = event.getUser().getUuid();

        // Always capture the incoming cluster snapshot for potential reapply
        // after a cross-server arrival. This lets {@link #reapplyClusterSnapshot}
        // undo any inventory clobber by other plugins (notably MVI's join-time
        // world-group profile restore) even for players joining into synced
        // worlds — which is the case stashedSnapshots below doesn't cover.
        //
        // Unpack IMMEDIATELY and stash a defensive copy of the Data map.
        // event.getData() returns a direct reference to a mutable Packed whose
        // {@code data} map can be replaced later in the sync flow by any
        // downstream {@code Packed.edit(...)} call. Holding the Packed and
        // unpacking at reapply time gave 0 entries on the second arrival of
        // the session because the underlying map had been swapped out.
        try {
            DataSnapshot.Unpacked unpacked = event.getData().unpack(api().getPlugin());
            Map<Identifier, Data> dataCopy = new HashMap<>(unpacked.getData());
            crossServerArrivalSnapshots.put(uuid, dataCopy);
            plugin.getLogger().info("[WorldIsolator] Captured arrival snapshot for "
                    + event.getUser().getUsername() + " (" + dataCopy.size() + " data entries)");
        } catch (Throwable t) {
            plugin.getLogger().warning("[WorldIsolator] failed to capture arrival snapshot: "
                    + t.getMessage());
        }

        Player player = Bukkit.getPlayer(uuid);
        if (player == null) return;
        World world = player.getWorld();
        if (isSynced(world)) {
            // Clear any stale stash left over from a previous session's
            // cross-server transfer (pushStashToClusterSync sets stashedSnapshots
            // but onQuit deliberately does not remove it). Without this, the
            // onDataSave handler would keep swapping every save with the old
            // snapshot — silently reverting the player's cluster inventory to
            // whatever it was at their last transfer.
            stashedSnapshots.remove(uuid);
            stashedBukkit.remove(uuid);
            return;
        }

        // Always refresh the stash with the incoming cluster snapshot. A stale
        // stash from a prior session must not clobber authoritative fresh data.
        try {
            stashedSnapshots.put(uuid, event.getData());
        } catch (Throwable t) {
            plugin.getLogger().warning("[WorldIsolator] failed to stash snapshot on join: "
                    + t.getMessage());
            return;
        }

        boolean mvi = isMviManaged(world);
        plugin.getLogger().info("[WorldIsolator] Join into non-synced world "
                + world.getName() + " for " + player.getName()
                + "; stashed cluster snapshot" + (mvi ? " (MVI-managed)" : ""));

        if (mvi) return; // MVI owns Bukkit inventory for this world

        // Schedule the local-file apply for next tick so HuskSync has finished
        // writing cluster data into the player by then. Also capture the player
        // state post-HuskSync for the return-trip stash.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !player.getWorld().equals(world)) return;
            try {
                stashedBukkit.put(uuid, StashedState.capture(player));
            } catch (Throwable t) {
                plugin.getLogger().warning("[WorldIsolator] failed to capture bukkit stash on join: "
                        + t.getMessage());
            }
            File file = localFile(world, uuid);
            if (file.exists()) {
                try {
                    StashedState.load(file).apply(player);
                    plugin.getLogger().info("[WorldIsolator]   → applied local data on join");
                } catch (Throwable t) {
                    plugin.getLogger().warning("[WorldIsolator] failed to load local on join: "
                            + t.getMessage());
                }
            } else {
                StashedState.empty(GameMode.SURVIVAL).apply(player);
                plugin.getLogger().info("[WorldIsolator]   → first entry, cleared on join");
            }
        });
    }

    /**
     * Fires after HuskSync finishes applying the cluster snapshot to the
     * player's live Bukkit state. We use this to rehydrate the enchant shadow
     * — items in the cluster carry datapack enchants in PDC only (not active),
     * and on a backend that recognizes those enchants we want them active.
     *
     * <p>Runs on every login, both same-server rejoin and cross-server
     * arrival. For cross-server arrivals, the +10 tick reapply will run
     * later and re-clobber the inventory with the stashed snapshot, so
     * {@link #reapplyClusterSnapshot} also calls hydrate after its apply
     * loop. The hydrate operation is idempotent so the double-call is fine.
     *
     * <p>Scheduled for next tick because BukkitSyncCompleteEvent fires from
     * within HuskSync's data-apply path; deferring lets that finish cleanly
     * before we mutate the inventory.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onSyncComplete(BukkitSyncCompleteEvent event) {
        UUID uuid = event.getUser().getUuid();
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) return;
            try {
                hydrateLiveInventory(player);
                plugin.getLogger().info("[WorldIsolator] Hydrated enchant shadow for "
                        + player.getName() + " on sync complete");
            } catch (Throwable t) {
                plugin.getLogger().log(java.util.logging.Level.WARNING,
                        "[WorldIsolator] hydrate failed for " + player.getName()
                                + ": " + t.getClass().getName() + ": " + t.getMessage(), t);
            }
        });

        // Advancement hydrate runs at +20 ticks because HuskSync's
        // BukkitData.Advancements.apply dispatches an async iterator that
        // queues one runSync per advancement; we have to outlast the longest
        // such queue or our re-awarded criteria get clobbered by the async
        // revoke path. 1s is comfortably more than the apply takes even on
        // players with hundreds of advancements.
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) return;
            try {
                advancementShadow.hydrate(player);
            } catch (Throwable t) {
                plugin.getLogger().log(java.util.logging.Level.WARNING,
                        "[WorldIsolator] advancement hydrate failed for " + player.getName()
                                + ": " + t.getClass().getName() + ": " + t.getMessage(), t);
            }
        }, 20L);
    }

    // ---- Cleanup ---------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        // Do NOT remove stashedSnapshots here. HuskSync's DISCONNECT save
        // path dispatches the actual save to an async Craft Scheduler thread,
        // so the corresponding BukkitDataSaveEvent fires *after* this handler
        // returns. Clearing the stash now races the async save and causes
        // onDataSave to see a null stash. The stale entry is cleaned up on
        // the next login in onPreSync (synced-world branch removes it).
        UUID uuid = event.getPlayer().getUniqueId();
        stashedBukkit.remove(uuid);
        crossServerArrivalSnapshots.remove(uuid);
    }
}
