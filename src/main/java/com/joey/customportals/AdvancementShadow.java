package com.joey.customportals;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.advancement.Advancement;
import org.bukkit.advancement.AdvancementProgress;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Per-backend local stash for non-vanilla (datapack-defined) advancement progress.
 *
 * <p><b>Why this exists:</b> HuskSync's {@code BukkitData.Advancements.apply}
 * iterates the destination server's advancement registry; for any advancement
 * present in the registry but absent from the incoming snapshot's record list,
 * it revokes all criteria. When a player goes newgameplus → main → newgameplus,
 * main's {@code adapt()} on save emits only vanilla advancements (its registry
 * lacks the datapack ones), so the cluster snapshot loses every datapack
 * advancement entry. On return, newgameplus's apply sees missing records for
 * its datapack advancements and revokes them — destroying the player's progress.
 *
 * <p><b>The fix:</b> on every save, capture each non-{@code minecraft:}
 * advancement's awarded criteria to a local YAML keyed by player UUID under
 * {@code plugins/CustomPortals/advancement-shadow/}. On every sync-complete,
 * rehydrate from that file by re-awarding any missing criteria on the live
 * player. This stash never leaves the local backend — each server that has
 * datapack-defined advancements maintains its own.
 *
 * <p><b>Why not strip the outgoing snapshot:</b> main's adapt() doesn't emit
 * datapack entries on save anyway (its iterator only sees what it has
 * registered), so the cluster self-cleanses on the first hop through main. No
 * active strip is necessary on departure.
 */
public final class AdvancementShadow {

    private final Plugin plugin;
    private final File shadowDir;

    public AdvancementShadow(Plugin plugin) {
        this.plugin = plugin;
        this.shadowDir = new File(plugin.getDataFolder(), "advancement-shadow");
        if (!shadowDir.exists() && !shadowDir.mkdirs()) {
            plugin.getLogger().warning("[AdvancementShadow] failed to create " + shadowDir.getAbsolutePath());
        }
    }

    /**
     * Walk this server's advancement registry, capture awarded criteria for
     * every advancement whose namespace is not {@code minecraft:}, and write
     * the result to {@code <shadow-dir>/<uuid>.yml}. If the player has no
     * non-vanilla progress, the file is left untouched (so a save on a backend
     * without the datapack doesn't clobber the stash written by the backend
     * that does).
     */
    public void captureAndSave(Player player) {
        Map<String, List<String>> nonVanilla = new HashMap<>();
        Iterator<Advancement> it = Bukkit.getServer().advancementIterator();
        while (it.hasNext()) {
            Advancement adv = it.next();
            NamespacedKey key = adv.getKey();
            if (NamespacedKey.MINECRAFT.equals(key.getNamespace())) continue;
            AdvancementProgress progress = player.getAdvancementProgress(adv);
            Collection<String> awarded = progress.getAwardedCriteria();
            if (awarded.isEmpty()) continue;
            nonVanilla.put(key.toString(), new ArrayList<>(awarded));
        }
        if (nonVanilla.isEmpty()) return;

        // Store as a single top-level map keyed by full "namespace:path" strings.
        // The custom path-separator prevents YamlConfiguration from interpreting
        // '.' or '/' (both legal in advancement keys) as nested-path delimiters.
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().pathSeparator(';'); // ';' is illegal in advancement keys ([a-z0-9_/.-])
        for (Map.Entry<String, List<String>> e : nonVanilla.entrySet()) {
            yaml.set(e.getKey(), e.getValue());
        }
        try {
            yaml.save(fileFor(player.getUniqueId()));
        } catch (IOException ex) {
            plugin.getLogger().warning("[AdvancementShadow] save failed for "
                    + player.getName() + ": " + ex.getMessage());
        }
    }

    /**
     * Read the player's shadow file and re-award any criteria listed there
     * whose advancement resolves on this server. Idempotent — criteria already
     * awarded are left alone. Advancements not registered on this server
     * (datapack absent) are skipped so the stash survives intact for the
     * backend that does have the datapack.
     */
    public void hydrate(Player player) {
        File file = fileFor(player.getUniqueId());
        if (!file.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        yaml.options().pathSeparator(';'); // ';' is illegal in advancement keys ([a-z0-9_/.-])
        int restored = 0;
        for (String fullKey : yaml.getKeys(false)) {
            Object raw = yaml.get(fullKey);
            if (!(raw instanceof List<?> rawList)) continue;
            NamespacedKey key = NamespacedKey.fromString(fullKey);
            if (key == null) continue;
            Advancement adv = Bukkit.getAdvancement(key);
            if (adv == null) continue;
            AdvancementProgress progress = player.getAdvancementProgress(adv);
            for (Object criterionObj : rawList) {
                if (!(criterionObj instanceof String criterion)) continue;
                if (progress.getAwardedCriteria().contains(criterion)) continue;
                // awardCriteria returns false if the criterion doesn't exist
                // on this advancement (e.g. the datapack changed schema between
                // stash and hydrate), so we don't need a separate existence
                // check — bogus entries are silently skipped.
                if (progress.awardCriteria(criterion)) {
                    restored++;
                }
            }
        }
        if (restored > 0) {
            plugin.getLogger().info("[AdvancementShadow] Restored " + restored
                    + " awarded criteria for " + player.getName());
        }
    }

    private File fileFor(UUID uuid) {
        return new File(shadowDir, uuid.toString() + ".yml");
    }
}
