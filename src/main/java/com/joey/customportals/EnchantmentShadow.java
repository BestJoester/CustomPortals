package com.joey.customportals;

import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.block.ShulkerBox;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.EnchantmentStorageMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Stash for non-vanilla enchantments on items so they survive cross-server
 * transfer when the destination doesn't have the datapack that defines them.
 *
 * <p><b>The model:</b> every item carries a "shadow" of all non-{@code minecraft:}
 * enchantments it has ever held, stored in its PDC under a single
 * {@code customportals:shadow_enchants} key (a nested {@link PersistentDataContainer}
 * mapping enchantment {@link NamespacedKey} → integer level).
 *
 * <ul>
 *   <li>{@link #stripToShadow} (departure) — moves non-vanilla active enchants
 *       into the shadow. Existing shadow entries are preserved; per-key level
 *       becomes {@code max(existing, active)}. Active enchants are left with
 *       {@code minecraft:} entries only, so HuskSync's NBT serialization passes
 *       destination-side validation.</li>
 *   <li>{@link #hydrateFromShadow} (arrival) — copies shadow entries whose
 *       {@link NamespacedKey} resolves in the local server's enchantment registry
 *       back into active. Unknown shadow entries stay dormant. The shadow itself
 *       is not modified — items remember their datapack enchants forever, even
 *       on servers that don't recognize them.</li>
 * </ul>
 *
 * <p>Vanilla enchants are not shadowed: the {@code minecraft:} namespace exists
 * on every server, so they always deserialize cleanly. Recursion handles shulker
 * boxes (via {@link BlockStateMeta} + {@link ShulkerBox}) and bundles (via
 * {@link BundleMeta}). Enchanted books store enchants in
 * {@code minecraft:stored_enchantments} (via {@link EnchantmentStorageMeta})
 * instead of the regular enchantments component, and are handled separately.
 *
 * <p>Both methods return a new {@link ItemStack} — the input is never mutated.
 */
public final class EnchantmentShadow {

    private static final String SHADOW_KEY_NAME = "shadow_enchants";

    private final NamespacedKey shadowKey;
    @SuppressWarnings("deprecation") // Registry.ENCHANTMENT and Bukkit.getRegistry are
    // both deprecated in current Paper; the typed RegistryAccess replacement is in flux.
    private final Registry<Enchantment> enchantmentRegistry = Registry.ENCHANTMENT;

    public EnchantmentShadow(Plugin plugin) {
        this.shadowKey = new NamespacedKey(plugin, SHADOW_KEY_NAME);
    }

    /**
     * Returns a copy of {@code input} with non-{@code minecraft:} enchants moved
     * from active to the shadow PDC. Recurses into shulker box and bundle contents.
     */
    public ItemStack stripToShadow(ItemStack input) {
        if (input == null || input.getType().isAir()) return input;
        ItemStack out = input.clone();
        ItemMeta meta = out.getItemMeta();
        if (meta == null) return out;

        Map<NamespacedKey, Integer> shadow = readShadow(meta);

        if (meta instanceof EnchantmentStorageMeta book) {
            for (Map.Entry<Enchantment, Integer> e : new HashMap<>(book.getStoredEnchants()).entrySet()) {
                if (!isVanilla(e.getKey())) {
                    shadow.merge(e.getKey().getKey(), e.getValue(), Integer::max);
                    book.removeStoredEnchant(e.getKey());
                }
            }
        } else {
            for (Map.Entry<Enchantment, Integer> e : new HashMap<>(meta.getEnchants()).entrySet()) {
                if (!isVanilla(e.getKey())) {
                    shadow.merge(e.getKey().getKey(), e.getValue(), Integer::max);
                    meta.removeEnchant(e.getKey());
                }
            }
        }

        if (meta instanceof BlockStateMeta bsm && bsm.getBlockState() instanceof ShulkerBox shulker) {
            Inventory inv = shulker.getInventory();
            ItemStack[] contents = inv.getContents();
            for (int i = 0; i < contents.length; i++) {
                contents[i] = stripToShadow(contents[i]);
            }
            inv.setContents(contents);
            bsm.setBlockState(shulker);
        }

        if (meta instanceof BundleMeta bundle) {
            // Defensive copy: BundleMeta.getItems() may return an unmodifiable
            // list depending on Paper version, which makes List.set throw UOE.
            List<ItemStack> items = new ArrayList<>(bundle.getItems());
            for (int i = 0; i < items.size(); i++) {
                items.set(i, stripToShadow(items.get(i)));
            }
            bundle.setItems(items);
        }

        if (!shadow.isEmpty()) {
            writeShadow(meta, shadow);
        }

        out.setItemMeta(meta);
        return out;
    }

    /**
     * Returns a copy of {@code input} with shadow enchants whose
     * {@link NamespacedKey} resolves in this server's {@link Enchantment}
     * registry applied to the active enchant set. The shadow PDC is left
     * intact. Recurses into shulker box and bundle contents.
     */
    public ItemStack hydrateFromShadow(ItemStack input) {
        if (input == null || input.getType().isAir()) return input;
        ItemStack out = input.clone();
        ItemMeta meta = out.getItemMeta();
        if (meta == null) return out;

        Map<NamespacedKey, Integer> shadow = readShadow(meta);
        if (!shadow.isEmpty() && enchantmentRegistry != null) {
            if (meta instanceof EnchantmentStorageMeta book) {
                for (Map.Entry<NamespacedKey, Integer> e : shadow.entrySet()) {
                    Enchantment ench = enchantmentRegistry.get(e.getKey());
                    if (ench != null) {
                        book.addStoredEnchant(ench, e.getValue(), true);
                    }
                }
            } else {
                for (Map.Entry<NamespacedKey, Integer> e : shadow.entrySet()) {
                    Enchantment ench = enchantmentRegistry.get(e.getKey());
                    if (ench != null) {
                        meta.addEnchant(ench, e.getValue(), true);
                    }
                }
            }
        }

        if (meta instanceof BlockStateMeta bsm && bsm.getBlockState() instanceof ShulkerBox shulker) {
            Inventory inv = shulker.getInventory();
            ItemStack[] contents = inv.getContents();
            for (int i = 0; i < contents.length; i++) {
                contents[i] = hydrateFromShadow(contents[i]);
            }
            inv.setContents(contents);
            bsm.setBlockState(shulker);
        }

        if (meta instanceof BundleMeta bundle) {
            // Defensive copy — see stripToShadow for context.
            List<ItemStack> items = new ArrayList<>(bundle.getItems());
            for (int i = 0; i < items.size(); i++) {
                items.set(i, hydrateFromShadow(items.get(i)));
            }
            bundle.setItems(items);
        }

        out.setItemMeta(meta);
        return out;
    }

    private static boolean isVanilla(Enchantment ench) {
        return NamespacedKey.MINECRAFT.equals(ench.getKey().getNamespace());
    }

    private Map<NamespacedKey, Integer> readShadow(ItemMeta meta) {
        Map<NamespacedKey, Integer> result = new LinkedHashMap<>();
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        PersistentDataContainer inner = pdc.get(shadowKey, PersistentDataType.TAG_CONTAINER);
        if (inner == null) return result;
        for (NamespacedKey key : inner.getKeys()) {
            Integer level = inner.get(key, PersistentDataType.INTEGER);
            if (level != null) result.put(key, level);
        }
        return result;
    }

    private void writeShadow(ItemMeta meta, Map<NamespacedKey, Integer> shadow) {
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        PersistentDataContainer inner = pdc.getAdapterContext().newPersistentDataContainer();
        for (Map.Entry<NamespacedKey, Integer> e : shadow.entrySet()) {
            inner.set(e.getKey(), PersistentDataType.INTEGER, e.getValue());
        }
        pdc.set(shadowKey, PersistentDataType.TAG_CONTAINER, inner);
    }
}
