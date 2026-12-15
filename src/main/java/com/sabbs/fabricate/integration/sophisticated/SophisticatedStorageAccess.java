package com.sabbs.fabricate.integration.sophisticated;

import com.sabbs.fabricate.Fabricate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.items.IItemHandler;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Soft, import-free bridge to Sophisticated Backpacks. When a player has a
 * backpack within reach - in any main-inventory slot (open or closed) or worn
 * in a Curios slot such as the "back" slot - and the server is configured to
 * include backpack inventory, the backpack's contents are exposed to the
 * planner as available crafting materials and may be consumed.
 *
 * <p><b>Why read the ItemStack capability rather than the open menu.</b> A
 * backpack's contents live on the backpack {@link ItemStack} itself (NBT-backed),
 * surfaced through Sophisticated's
 * {@code CapabilityBackpackWrapper.BACKPACK_WRAPPER_CAPABILITY}. Reading that
 * capability works identically whether the backpack is merely carried or
 * currently open with a crafting upgrade, because the stack is in the player's
 * inventory either way. This replaces an earlier approach that scanned the open
 * container menu's slots, which only worked while a backpack was open and missed
 * carried backpacks entirely.
 *
 * <p><b>Why this doesn't break the "zero compile-time dependency" rule.</b> The
 * only Sophisticated types touched are reached reflectively, and only through
 * <em>public methods on public classes</em>:
 * <ul>
 *   <li>{@code CapabilityBackpackWrapper.getCapabilityInstance()} &rarr; the
 *       {@link Capability} token (a Forge type) for the backpack wrapper;</li>
 *   <li>{@code IStorageWrapper.getInventoryHandler()} &rarr; the backpack's
 *       inventory, whose concrete type extends Forge's
 *       {@code net.minecraftforge.items.ItemStackHandler}, so it is returned to
 *       us as a plain Forge {@link IItemHandler}.</li>
 * </ul>
 * No {@code Field.setAccessible(true)} is used, so there is no
 * {@code InaccessibleObjectException} across Forge's module layer (which is what
 * broke the previous reflection-based attempt). Both Sophisticated jars are
 * automatic modules, so their packages are open and public-member reflection
 * succeeds. Once we hold an {@link IItemHandler}, every read/extract uses only
 * Forge API.
 *
 * <p>If Sophisticated Backpacks is not installed, the reflective lookup fails
 * once, is remembered as unavailable, and every method becomes a cheap no-op.
 */
public final class SophisticatedStorageAccess {

    private SophisticatedStorageAccess() {}

    private static final String CAP_CLASS =
        "net.p3pp3rf1y.sophisticatedbackpacks.api.CapabilityBackpackWrapper";
    private static final String WRAPPER_INTERFACE =
        "net.p3pp3rf1y.sophisticatedcore.api.IStorageWrapper";

    /**
     * Tri-state init: null = not yet attempted, TRUE = wired up, FALSE =
     * Sophisticated Backpacks absent or incompatible (permanent no-op).
     */
    private static Boolean available;
    private static Capability<?> backpackCap;
    private static Method getInventoryHandler;
    private static Method getUpgradeHandler;

    /**
     * Resolve the backpack wrapper capability token and the
     * {@code getInventoryHandler} accessor once. Returns false (and stays
     * false) if Sophisticated Backpacks isn't present.
     */
    private static synchronized boolean ensureInit() {
        if (available != null) {
            return available;
        }
        try {
            Class<?> capClass = Class.forName(CAP_CLASS);
            Object cap = capClass.getMethod("getCapabilityInstance").invoke(null);
            Class<?> wrapperInterface = Class.forName(WRAPPER_INTERFACE);
            Method handlerAccessor = wrapperInterface.getMethod("getInventoryHandler");
            Method upgradeAccessor = wrapperInterface.getMethod("getUpgradeHandler");

            backpackCap = (Capability<?>) cap;
            getInventoryHandler = handlerAccessor;
            getUpgradeHandler = upgradeAccessor;
            available = Boolean.TRUE;
            Fabricate.LOGGER.info("[FAB-sophisticated] backpack capability bridge initialized");
        } catch (ClassNotFoundException notInstalled) {
            available = Boolean.FALSE;
            Fabricate.LOGGER.debug("[FAB-sophisticated] Sophisticated Backpacks not installed; backpack sourcing disabled");
        } catch (Throwable t) {
            available = Boolean.FALSE;
            Fabricate.LOGGER.warn("[FAB-sophisticated] failed to initialize backpack capability bridge; "
                + "backpack sourcing disabled", t);
        }
        return available;
    }

    /**
     * Every item stack that could be a backpack: the player's main inventory
     * (hotbar + offhand included) plus anything worn in a Curios slot (e.g. a
     * backpack on the "back" slot). All are live references, so mutating a
     * stack's NBT persists.
     */
    private static List<ItemStack> candidateStacks(ServerPlayer player) {
        List<ItemStack> stacks = new ArrayList<>();
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty()) {
                stacks.add(stack);
            }
        }
        stacks.addAll(com.sabbs.fabricate.integration.curios.CuriosAccess.wornItems(player));
        return stacks;
    }

    /**
     * The inventory handlers of every backpack the player can reach: ones
     * carried in the main inventory and ones worn in a Curios slot. Empty when
     * Sophisticated Backpacks is absent or the player has no backpacks.
     */
    private static List<IItemHandler> backpackHandlers(ServerPlayer player) {
        if (!ensureInit()) {
            return List.of();
        }

        List<IItemHandler> handlers = new ArrayList<>();
        for (ItemStack stack : candidateStacks(player)) {
            IItemHandler handler = handlerFor(stack);
            if (handler != null) {
                handlers.add(handler);
            }
        }

        if (Fabricate.LOGGER.isDebugEnabled() && !handlers.isEmpty()) {
            Fabricate.LOGGER.debug("[FAB-sophisticated] player {} can reach {} backpack(s)",
                player.getGameProfile().getName(), handlers.size());
        }
        return handlers;
    }

    /** True if {@code stack} is a Sophisticated backpack (false when the mod is absent). */
    public static boolean isBackpack(ItemStack stack) {
        return stack != null && !stack.isEmpty() && ensureInit() && wrapperFor(stack) != null;
    }

    /**
     * The Sophisticated storage wrapper backing {@code stack} (as an opaque
     * {@code Object}, since we never import its type), or null if the stack is
     * not a backpack.
     */
    private static Object wrapperFor(ItemStack stack) {
        try {
            @SuppressWarnings("unchecked")
            Capability<Object> cap = (Capability<Object>) backpackCap;
            return stack.getCapability(cap).resolve().orElse(null);
        } catch (Throwable t) {
            Fabricate.LOGGER.debug("[FAB-sophisticated] could not read backpack wrapper from stack {}",
                stack, t);
            return null;
        }
    }

    /**
     * The backpack inventory handler backing {@code stack}, or null if the
     * stack is not a backpack (or the wrapper can't be resolved).
     */
    private static IItemHandler handlerFor(ItemStack stack) {
        Object wrapper = wrapperFor(stack);
        if (wrapper == null) {
            return null;
        }
        try {
            Object handler = getInventoryHandler.invoke(wrapper);
            if (handler instanceof IItemHandler ih) {
                return ih;
            }
        } catch (Throwable t) {
            Fabricate.LOGGER.debug("[FAB-sophisticated] could not read inventory handler from stack {}",
                stack, t);
        }
        return null;
    }

    /**
     * True if the player has at least one backpack (carried or worn in a Curios
     * slot) with a Crafting Upgrade installed. Used to grant 3x3 crafting
     * access: the upgrade gives the backpack a real crafting table, so treating
     * the reachable backpack as an inventory extension that unlocks 3x3 recipes
     * matches in-game behavior.
     */
    public static boolean hasCraftingUpgrade(ServerPlayer player) {
        if (!ensureInit()) {
            return false;
        }
        for (ItemStack stack : candidateStacks(player)) {
            if (backpackHasCraftingUpgrade(stack)) {
                if (Fabricate.LOGGER.isDebugEnabled()) {
                    Fabricate.LOGGER.debug("[FAB-sophisticated] crafting upgrade found in carried/worn backpack; granting 3x3");
                }
                return true;
            }
        }
        return false;
    }

    /** Scan {@code stack}'s upgrade slots for a {@code crafting_upgrade} item. */
    private static boolean backpackHasCraftingUpgrade(ItemStack stack) {
        Object wrapper = wrapperFor(stack);
        if (wrapper == null) {
            return false;
        }
        try {
            Object upgrades = getUpgradeHandler.invoke(wrapper);
            if (!(upgrades instanceof IItemHandler ih)) {
                return false;
            }
            for (int slot = 0; slot < ih.getSlots(); slot++) {
                ItemStack upgrade = ih.getStackInSlot(slot);
                if (upgrade.isEmpty()) {
                    continue;
                }
                var id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(upgrade.getItem());
                if (id.getPath().contains("crafting_upgrade")) {
                    return true;
                }
            }
        } catch (Throwable t) {
            Fabricate.LOGGER.debug("[FAB-sophisticated] could not read upgrade handler from stack {}",
                stack, t);
        }
        return false;
    }

    /**
     * Item counts across all carried backpacks, to be merged into the planner's
     * material pool. Empty when no backpacks are carried or the mod is absent.
     */
    public static Map<Item, Integer> readStorage(ServerPlayer player) {
        Map<Item, Integer> counts = new HashMap<>();
        for (IItemHandler handler : backpackHandlers(player)) {
            for (int slot = 0; slot < handler.getSlots(); slot++) {
                ItemStack stack = handler.getStackInSlot(slot);
                if (stack.isEmpty() || com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                    continue;
                }
                counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
            }
        }
        return counts;
    }

    /**
     * Consume up to {@code amount} of {@code item} from carried backpacks,
     * draining slot by slot across every backpack until satisfied.
     *
     * <p>Every extraction is recorded in {@code undo} (when non-null) so the
     * caller can put the items back if the craft has to be abandoned.
     *
     * @return the number actually removed (0..amount).
     */
    public static int consume(ServerPlayer player, Item item, int amount, List<Runnable> undo) {
        int remaining = amount;
        for (IItemHandler handler : backpackHandlers(player)) {
            for (int slot = 0; slot < handler.getSlots() && remaining > 0; slot++) {
                ItemStack stack = handler.getStackInSlot(slot);
                if (stack.isEmpty() || stack.getItem() != item
                    || com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                    continue;
                }
                ItemStack extracted = handler.extractItem(slot, remaining, false);
                if (extracted.isEmpty()) {
                    continue;
                }
                remaining -= extracted.getCount();
                if (undo != null) {
                    final int s = slot;
                    final ItemStack taken = extracted.copy();
                    undo.add(() -> putBack(player, handler, s, taken));
                }
            }
            if (remaining <= 0) {
                break;
            }
        }
        return amount - remaining;
    }

    /**
     * Wear {@code item} tools stored in reachable backpacks in place, one
     * stack per loan, splitting {@code totalDamage} as evenly as possible
     * across {@code loans} tools. A tool whose new damage reaches its max
     * durability breaks (is not put back), matching vanilla tool wear.
     *
     * <p>Without this, a tool borrowed from a backpack fell through to the
     * consume-and-refund path and came back as a brand-new, fully repaired
     * copy. Each change is recorded in {@code undo} (when non-null).
     *
     * @return how many loans were satisfied from backpack tools (0..loans).
     */
    public static int wearTools(ServerPlayer player, Item item, int loans, int totalDamage, List<Runnable> undo) {
        if (loans <= 0) {
            return 0;
        }
        int basePerTool = totalDamage / loans;
        int extra = totalDamage % loans;
        int satisfied = 0;

        for (IItemHandler handler : backpackHandlers(player)) {
            for (int slot = 0; slot < handler.getSlots() && satisfied < loans; slot++) {
                ItemStack stack = handler.getStackInSlot(slot);
                if (stack.isEmpty() || stack.getItem() != item || !stack.isDamageableItem()
                    || com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                    continue;
                }

                // Take exactly one tool out, wear it, and put it back. Working on
                // an extracted copy (rather than mutating getStackInSlot's result)
                // keeps handlers that cache or serialize per slot consistent.
                ItemStack tool = handler.extractItem(slot, 1, false);
                if (tool.isEmpty()) {
                    continue;
                }
                final ItemStack original = tool.copy();
                final int s = slot;

                int dmg = basePerTool + (extra > 0 ? 1 : 0);
                if (extra > 0) extra--;
                int newDmg = tool.getDamageValue() + dmg;

                if (newDmg >= tool.getMaxDamage()) {
                    Fabricate.LOGGER.debug("[FAB-sophisticated] backpack tool broke during craft: player={}, tool={}, slot={}",
                        player.getGameProfile().getName(), original, s);
                } else {
                    tool.setDamageValue(newDmg);
                    ItemStack leftover = handler.insertItem(s, tool, false);
                    if (!leftover.isEmpty()) {
                        // The slot refused it back (filter changed mid-call?): keep the
                        // tool with the player rather than losing it.
                        giveToPlayer(player, leftover);
                    }
                }

                if (undo != null) {
                    undo.add(() -> {
                        // Remove whatever we left in the slot (the worn tool, if it
                        // went back in) and restore the original.
                        ItemStack inSlot = handler.getStackInSlot(s);
                        if (!inSlot.isEmpty() && inSlot.getItem() == original.getItem()) {
                            handler.extractItem(s, 1, false);
                        }
                        putBack(player, handler, s, original);
                    });
                }
                satisfied++;
            }
            if (satisfied >= loans) {
                break;
            }
        }
        return satisfied;
    }

    /** One slot of a reachable backpack, for crafts that need the real stack rather than a count. */
    public record BackpackSlot(IItemHandler handler, int slot) {
        public ItemStack peek() {
            return handler.getStackInSlot(slot);
        }
    }

    /** Every non-empty slot across reachable backpacks, protected stacks included. */
    public static List<BackpackSlot> slots(ServerPlayer player) {
        List<BackpackSlot> out = new ArrayList<>();
        for (IItemHandler handler : backpackHandlers(player)) {
            for (int slot = 0; slot < handler.getSlots(); slot++) {
                if (!handler.getStackInSlot(slot).isEmpty()) {
                    out.add(new BackpackSlot(handler, slot));
                }
            }
        }
        return out;
    }

    /** Extract {@code count} from one backpack slot, recording an undo step. Returns what came out. */
    public static ItemStack take(ServerPlayer player, BackpackSlot at, int count, List<Runnable> undo) {
        ItemStack extracted = at.handler().extractItem(at.slot(), count, false);
        if (!extracted.isEmpty() && undo != null) {
            final ItemStack taken = extracted.copy();
            undo.add(() -> putBack(player, at.handler(), at.slot(), taken));
        }
        return extracted;
    }

    /**
     * Stacks in reachable backpacks that {@link com.sabbs.fabricate.ItemProtection}
     * keeps off-limits. Used for player-facing "won't use your X" notes.
     */
    public static List<ItemStack> protectedStacks(ServerPlayer player) {
        List<ItemStack> out = new ArrayList<>();
        for (IItemHandler handler : backpackHandlers(player)) {
            for (int slot = 0; slot < handler.getSlots(); slot++) {
                ItemStack stack = handler.getStackInSlot(slot);
                if (!stack.isEmpty() && com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                    out.add(stack);
                }
            }
        }
        return out;
    }

    /** Re-insert {@code stack} into its original slot; anything that won't fit goes to the player. */
    private static void putBack(ServerPlayer player, IItemHandler handler, int slot, ItemStack stack) {
        ItemStack leftover = handler.insertItem(slot, stack.copy(), false);
        if (!leftover.isEmpty()) {
            for (int i = 0; i < handler.getSlots() && !leftover.isEmpty(); i++) {
                leftover = handler.insertItem(i, leftover, false);
            }
        }
        if (!leftover.isEmpty()) {
            giveToPlayer(player, leftover);
        }
    }

    private static void giveToPlayer(ServerPlayer player, ItemStack stack) {
        if (!player.getInventory().add(stack) && !stack.isEmpty()) {
            player.drop(stack, false);
        }
    }
}
