package com.sabbs.fabricate.planner;

import com.sabbs.fabricate.Fabricate;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.inventory.TransientCraftingContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraftforge.common.ForgeHooks;
import net.minecraftforge.event.ForgeEventFactory;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Makes a Fabricate craft look like a hand craft to the rest of the game.
 *
 * <p>Taking an item out of a vanilla crafting result slot does four things
 * that click-to-craft used to skip, so advancements, statistics, quest books
 * and mods that react to crafting never noticed auto-crafted items:
 * <ol>
 *   <li>{@link ItemStack#onCraftedBy} - the "items crafted" statistic plus the
 *       item's own {@code Item#onCraftedBy} hook;</li>
 *   <li>Forge's {@code PlayerEvent.ItemCraftedEvent}, which most mods listen
 *       to (KubeJS {@code ItemEvents.crafted}, quest mods, ...);</li>
 *   <li>the {@code recipe_crafted} advancement trigger;</li>
 *   <li>unlocking the recipe in the player's recipe book.</li>
 * </ol>
 * Fabricate fires all four for every step of a plan, once per batch for the
 * per-craft parts, the way a player taking results one craft at a time would.
 *
 * <p>Every hook is isolated: a misbehaving listener is logged and skipped, and
 * can never undo or block a craft whose materials were already spent.
 */
public final class CraftEvents {

    private CraftEvents() {}

    /**
     * Fire the crafting hooks for {@code batches} crafts of {@code recipe}.
     *
     * @param resultPerBatch what one craft produces; copied per batch, never mutated
     * @param grid           the crafting grid the craft used (real or representative)
     * @return the stack from the last batch after {@code onCraftedBy} ran, so a
     *         caller delivering the final output can keep any data an item's
     *         craft hook added. Empty if {@code batches <= 0}.
     */
    public static ItemStack fire(ServerPlayer player, Recipe<?> recipe, ItemStack resultPerBatch,
                                 int batches, CraftingContainer grid) {
        ItemStack last = ItemStack.EMPTY;
        if (batches <= 0 || resultPerBatch.isEmpty()) {
            return last;
        }

        for (int b = 0; b < batches; b++) {
            ItemStack crafted = resultPerBatch.copy();
            safely("onCraftedBy", recipe, () -> {
                crafted.onCraftedBy(player.level(), player, crafted.getCount());
                return null;
            });
            safely("ItemCraftedEvent", recipe, () -> {
                ForgeEventFactory.firePlayerCraftingEvent(player, crafted, grid);
                return null;
            });
            last = crafted;
        }

        List<ItemStack> used = new ArrayList<>();
        for (int i = 0; i < grid.getContainerSize(); i++) {
            ItemStack s = grid.getItem(i);
            if (!s.isEmpty()) used.add(s);
        }
        safely("recipe_crafted trigger", recipe, () -> {
            player.triggerRecipeCrafted(recipe, used);
            return null;
        });
        if (!recipe.isSpecial()) {
            safely("recipe unlock", recipe, () -> {
                player.awardRecipes(Collections.singleton(recipe));
                return null;
            });
        }
        return last;
    }

    /**
     * Fire hooks for one planner step. The planner works in item counts, so
     * the grid is representative: one accepted item per ingredient slot,
     * preferring items the step actually consumed.
     */
    public static ItemStack fireStep(ServerPlayer player, CraftPlan.Step step) {
        CraftGraph.RecipeEdge edge = step.edge();
        Recipe<?> recipe = edge.sourceRecipe();
        if (recipe == null) {
            return ItemStack.EMPTY;
        }
        ItemStack perBatch = new ItemStack(edge.outputItem(), Math.max(1, edge.outputCount()));
        return fire(player, recipe, perBatch, step.batches(), representativeGrid(edge, step.consumed()));
    }

    /** Run {@code body} with {@code player} set as Forge's crafting player, as vanilla does. */
    public static <T> T asCraftingPlayer(ServerPlayer player, Supplier<T> body) {
        var previous = ForgeHooks.getCraftingPlayer();
        ForgeHooks.setCraftingPlayer(player);
        try {
            return body.get();
        } finally {
            ForgeHooks.setCraftingPlayer(previous);
        }
    }

    private static CraftingContainer representativeGrid(CraftGraph.RecipeEdge edge, Map<Item, Integer> consumed) {
        NonNullList<ItemStack> items = NonNullList.withSize(9, ItemStack.EMPTY);
        int i = 0;
        for (CraftGraph.IngredientSlot slot : edge.inputs()) {
            if (i >= items.size()) break;
            Item pick = null;
            for (Item accepted : slot.acceptedItems()) {
                if (consumed.containsKey(accepted)) {
                    pick = accepted;
                    break;
                }
            }
            if (pick == null && !slot.acceptedItems().isEmpty()) {
                pick = slot.acceptedItems().iterator().next();
            }
            if (pick != null) {
                items.set(i++, new ItemStack(pick));
            }
        }
        // Menu-less container, same as the planner's remainder pass: the items
        // are pre-filled, so nothing calls back into a menu.
        return new TransientCraftingContainer(null, 3, 3, items);
    }

    private static void safely(String what, Recipe<?> recipe, Supplier<?> body) {
        try {
            body.get();
        } catch (Throwable t) {
            Fabricate.LOGGER.warn("[FAB-events] {} failed for recipe {} (craft still completed)",
                what, recipe.getId(), t);
        }
    }

    /** Debug label for logs. */
    static String describe(ItemStack stack) {
        var id = ForgeRegistries.ITEMS.getKey(stack.getItem());
        return stack.getCount() + "x " + (id == null ? "?" : id);
    }
}
