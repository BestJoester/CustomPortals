package com.joey.customportals;

import org.bukkit.GameMode;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Frozen snapshot of a player's vanilla Bukkit "inventory-scope" state:
 * inventory, ender chest, XP, health, hunger, potion effects, gamemode.
 *
 * <p>Used by {@link HuskSyncWorldIsolator} to stash synced-world state when
 * a player enters a non-synced world, and to persist non-synced-world state
 * to disk so it survives logouts/restarts. Does not include advancements,
 * statistics, attributes, or persistent data — those remain shared across
 * worlds on this backend.
 */
public final class StashedState {

    public final ItemStack[] inventory;   // 41 slots (36 main + 4 armor + 1 offhand)
    public final ItemStack[] enderChest;  // 27 slots
    public final int level;
    public final float exp;
    public final int totalExperience;
    public final double health;
    public final int foodLevel;
    public final float saturation;
    public final float exhaustion;
    public final List<PotionEffect> potionEffects;
    public final GameMode gameMode;

    private StashedState(ItemStack[] inventory, ItemStack[] enderChest, int level, float exp,
                         int totalExperience, double health, int foodLevel, float saturation,
                         float exhaustion, List<PotionEffect> potionEffects, GameMode gameMode) {
        this.inventory = inventory;
        this.enderChest = enderChest;
        this.level = level;
        this.exp = exp;
        this.totalExperience = totalExperience;
        this.health = health;
        this.foodLevel = foodLevel;
        this.saturation = saturation;
        this.exhaustion = exhaustion;
        this.potionEffects = potionEffects;
        this.gameMode = gameMode;
    }

    public static StashedState capture(Player p) {
        return new StashedState(
                p.getInventory().getContents().clone(),
                p.getEnderChest().getContents().clone(),
                p.getLevel(),
                p.getExp(),
                p.getTotalExperience(),
                p.getHealth(),
                p.getFoodLevel(),
                p.getSaturation(),
                p.getExhaustion(),
                new ArrayList<>(p.getActivePotionEffects()),
                p.getGameMode()
        );
    }

    public void apply(Player p) {
        p.getInventory().setContents(inventory);
        p.getEnderChest().setContents(enderChest);
        p.setLevel(level);
        p.setExp(exp);
        p.setTotalExperience(totalExperience);
        double maxHealth = 20.0;
        try {
            var attr = p.getAttribute(Attribute.MAX_HEALTH);
            if (attr != null) maxHealth = attr.getValue();
        } catch (Throwable ignored) {}
        p.setHealth(Math.max(0.0, Math.min(health, maxHealth)));
        p.setFoodLevel(foodLevel);
        p.setSaturation(saturation);
        p.setExhaustion(exhaustion);
        for (PotionEffect e : p.getActivePotionEffects()) {
            p.removePotionEffect(e.getType());
        }
        for (PotionEffect e : potionEffects) {
            p.addPotionEffect(e);
        }
        p.setGameMode(gameMode);
    }

    public static StashedState empty(GameMode defaultGameMode) {
        return new StashedState(
                new ItemStack[41],
                new ItemStack[27],
                0, 0f, 0,
                20.0, 20, 5f, 0f,
                List.of(),
                defaultGameMode
        );
    }

    public void save(File file) throws IOException {
        file.getParentFile().mkdirs();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("inventory", Base64.getEncoder().encodeToString(
                ItemStack.serializeItemsAsBytes(Arrays.asList(inventory))));
        yaml.set("enderChest", Base64.getEncoder().encodeToString(
                ItemStack.serializeItemsAsBytes(Arrays.asList(enderChest))));
        yaml.set("level", level);
        yaml.set("exp", exp);
        yaml.set("totalExperience", totalExperience);
        yaml.set("health", health);
        yaml.set("foodLevel", foodLevel);
        yaml.set("saturation", saturation);
        yaml.set("exhaustion", exhaustion);
        List<Map<String, Object>> effectsList = new ArrayList<>();
        for (PotionEffect e : potionEffects) effectsList.add(e.serialize());
        yaml.set("potionEffects", effectsList);
        yaml.set("gameMode", gameMode.name());
        yaml.save(file);
    }

    public static StashedState load(File file) {
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ItemStack[] inv = loadItems(yaml.getString("inventory"), 41);
        ItemStack[] end = loadItems(yaml.getString("enderChest"), 27);

        List<PotionEffect> effects = new ArrayList<>();
        List<?> rawEffects = yaml.getList("potionEffects", new ArrayList<>());
        for (Object raw : rawEffects) {
            if (raw instanceof Map<?, ?> map) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) map;
                    effects.add(new PotionEffect(m));
                } catch (Throwable ignored) {}
            }
        }

        GameMode gm;
        try {
            gm = GameMode.valueOf(yaml.getString("gameMode", "SURVIVAL"));
        } catch (IllegalArgumentException e) {
            gm = GameMode.SURVIVAL;
        }

        return new StashedState(
                inv, end,
                yaml.getInt("level"),
                (float) yaml.getDouble("exp"),
                yaml.getInt("totalExperience"),
                yaml.getDouble("health", 20.0),
                yaml.getInt("foodLevel", 20),
                (float) yaml.getDouble("saturation", 5.0),
                (float) yaml.getDouble("exhaustion"),
                effects,
                gm
        );
    }

    private static ItemStack[] loadItems(String base64, int expectedSize) {
        if (base64 == null || base64.isEmpty()) return new ItemStack[expectedSize];
        try {
            ItemStack[] items = ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(base64));
            if (items.length == expectedSize) return items;
            ItemStack[] resized = new ItemStack[expectedSize];
            System.arraycopy(items, 0, resized, 0, Math.min(items.length, expectedSize));
            return resized;
        } catch (Throwable t) {
            return new ItemStack[expectedSize];
        }
    }
}
