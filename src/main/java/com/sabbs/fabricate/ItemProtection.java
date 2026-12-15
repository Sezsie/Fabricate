package com.sabbs.fabricate;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.capabilities.ForgeCapabilities;

import java.util.Set;

/**
 * Central rule for which item stacks Fabricate refuses to auto-consume as
 * crafting materials.
 *
 * <p>The planner reasons about {@link net.minecraft.world.item.Item} counts,
 * so two stacks of the same item look identical to it even when their NBT
 * makes them very different things: an enchanted pickaxe and a plain one, a
 * Potion of Healing and a water bottle, a full backpack and an empty one.
 * Protecting a stack means it is hidden from the material pool <em>and</em>
 * skipped during consumption, so the planner, the pre-execute affordability
 * check, and execution all agree it simply isn't there as a material.
 *
 * <p>Rules, in order:
 * <ol>
 *   <li><b>Containers</b> (always on): a stack that holds other items, either
 *       through an item-handler capability (backpacks, modded bags), as a
 *       Sophisticated backpack, or via {@code BlockEntityTag.Items} (filled
 *       shulker boxes). Consuming one would destroy or orphan everything
 *       inside it.</li>
 *   <li><b>Enchanted</b> ({@link ModConfig#PROTECT_ENCHANTED_ITEMS}): applied
 *       enchantments, and stored enchantments on enchanted books.</li>
 *   <li><b>Renamed</b> ({@link ModConfig#PROTECT_RENAMED_ITEMS}).</li>
 *   <li><b>Item data</b> ({@link ModConfig#PROTECT_ITEMS_WITH_DATA}): any NBT
 *       beyond durability bookkeeping ({@code Damage}, {@code RepairCost}).</li>
 * </ol>
 *
 * <p><b>One deliberate exception:</b> {@link com.sabbs.fabricate.planner.ExactCraft}
 * may put a protected stack into a recipe that is built to carry its data
 * over (a backpack upgrade), and only when the choice is unambiguous. That
 * path uses the real stack and the recipe's own {@code assemble}, so nothing
 * is lost. Generic material pooling never sees protected stacks.
 *
 * <p><b>Damage is deliberately not a protection signal.</b> Fabricate wears
 * tools down in place as part of normal crafting, so a chipped-but-plain saw
 * is still fair game.
 *
 * <p>This is the single hook for "don't eat this" logic; a future favorites /
 * lock system would extend {@link #reason(ItemStack)} rather than scattering
 * checks across the planner and executor.
 */
public final class ItemProtection {

    private ItemProtection() {}

    /** Why a stack is protected, for player-facing messages. */
    public enum Reason {
        CONTAINER("holds items"),
        ENCHANTED("enchanted"),
        RENAMED("renamed"),
        HAS_DATA("has special properties");

        private final String label;

        Reason(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** NBT keys that are pure durability bookkeeping, not item identity. */
    private static final Set<String> DURABILITY_KEYS = Set.of("Damage", "RepairCost");

    /**
     * True when {@code stack} must never be consumed by a click-to-craft.
     *
     * <p>Every site that builds the planner's material pool must exclude these
     * stacks, and every site that consumes materials must skip them, or the
     * two views drift and a plan can reference materials the executor then
     * refuses to touch.
     */
    public static boolean isProtected(ItemStack stack) {
        return reason(stack) != null;
    }

    /** The first rule that protects {@code stack}, or null if it's fair game. */
    public static Reason reason(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }

        CompoundTag tag = stack.getTag();
        if (tag == null || tag.isEmpty()) {
            // No NBT: can't be enchanted, renamed, carrying data, or holding
            // anything in a BlockEntityTag. Capability-backed containers almost
            // always keep an id or contents in NBT; an untagged one is empty.
            return null;
        }

        if (holdsItems(stack, tag)) {
            return Reason.CONTAINER;
        }

        if (ModConfig.PROTECT_ENCHANTED_ITEMS.get()
            && (stack.isEnchanted() || !tag.getList("StoredEnchantments", 10).isEmpty())) {
            return Reason.ENCHANTED;
        }

        if (ModConfig.PROTECT_RENAMED_ITEMS.get() && stack.hasCustomHoverName()) {
            return Reason.RENAMED;
        }

        if (ModConfig.PROTECT_ITEMS_WITH_DATA.get()) {
            for (String key : tag.getAllKeys()) {
                if (!DURABILITY_KEYS.contains(key)) {
                    return Reason.HAS_DATA;
                }
            }
        }

        return null;
    }

    private static boolean holdsItems(ItemStack stack, CompoundTag tag) {
        // Filled shulker boxes, chests picked up with contents, etc. Other block
        // data (banner patterns, bees in a hive) is covered by the data rule.
        if (tag.getCompound("BlockEntityTag").contains("Items")) {
            return true;
        }
        if (com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess.isBackpack(stack)) {
            return true;
        }
        try {
            return stack.getCapability(ForgeCapabilities.ITEM_HANDLER).isPresent();
        } catch (Throwable t) {
            // A misbehaving modded capability provider shouldn't break planning;
            // err on the side of protecting the stack.
            Fabricate.LOGGER.debug("[FAB] item-handler capability lookup failed for {}", stack, t);
            return true;
        }
    }
}
