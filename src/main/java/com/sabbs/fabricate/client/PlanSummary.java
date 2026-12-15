package com.sabbs.fabricate.client;

import com.sabbs.fabricate.planner.CraftPlan;
import com.sabbs.fabricate.planner.IngredientHeuristics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A plan as a recipe view shows it, shared by the EMI and JEI integrations.
 *
 * <ul>
 *   <li>{@link #inputs}: what the whole craft takes from the inventory, tools included,
 *       sorted by item id. These are raw materials for the whole chain, not a recipe shape.</li>
 *   <li>{@link #tools}: reusable tools the craft borrows and gives back (worn, not used up).
 *       The planner books these as both cost and byproduct, so without this split a saw would
 *       show up as an input and again as a leftover.</li>
 *   <li>{@link #leftovers}: what the craft gives back beyond the target, tools excluded.</li>
 * </ul>
 * Counts are for the whole craft (one of the target), not per batch.
 */
public record PlanSummary(List<ItemStack> inputs, List<ItemStack> tools, List<ItemStack> leftovers) {

    /** Grid cells a crafting view has for inputs. */
    public static final int GRID_CELLS = 9;

    private static final Comparator<Item> BY_ID = Comparator.comparing(i -> String.valueOf(id(i)));

    public static PlanSummary of(CraftPlan plan) {
        Map<Item, Integer> leftovers = new HashMap<>(plan.byproducts());
        Map<Item, Integer> tools = new HashMap<>();
        for (var e : plan.baseCost().entrySet()) {
            Item item = e.getKey();
            if (!IngredientHeuristics.isReusableItem(item)) continue;
            int returned = Math.min(e.getValue(), leftovers.getOrDefault(item, 0));
            if (returned <= 0) continue;
            tools.put(item, returned);
            int rest = leftovers.get(item) - returned;
            if (rest > 0) leftovers.put(item, rest); else leftovers.remove(item);
        }
        return new PlanSummary(stacks(plan.baseCost()), stacks(tools), stacks(leftovers));
    }

    /** {@link #inputs} without the tools that come back: what the craft actually uses up. */
    public List<ItemStack> consumed() {
        List<ItemStack> out = new ArrayList<>();
        for (ItemStack in : inputs) {
            int returned = 0;
            for (ItemStack t : tools) {
                if (t.getItem() == in.getItem()) returned += t.getCount();
            }
            int left = in.getCount() - returned;
            if (left > 0) out.add(in.copyWithCount(left));
        }
        return List.copyOf(out);
    }

    /**
     * The inputs laid out over the grid's cells: one stack per cell while they fit. When there
     * are more than {@link #GRID_CELLS} kinds, the last cell holds all the rest, so a view can
     * cycle through them instead of silently dropping any.
     */
    public List<List<ItemStack>> gridCells() {
        List<List<ItemStack>> cells = new ArrayList<>();
        for (int i = 0; i < inputs.size(); i++) {
            if (cells.size() == GRID_CELLS - 1 && inputs.size() > GRID_CELLS) {
                cells.add(List.copyOf(inputs.subList(i, inputs.size())));
                break;
            }
            cells.add(List.of(inputs.get(i)));
        }
        return cells;
    }

    /** Header line for plan tooltips. */
    public static Component title() {
        return Component.literal("Fabricate plan: taken from your inventory");
    }

    /** "2x Oak Log, 1x Iron Ingot" for a list of stacks. */
    public static String describe(List<ItemStack> stacks) {
        List<String> parts = new ArrayList<>();
        for (ItemStack s : stacks) {
            parts.add(s.getCount() + "x " + s.getHoverName().getString());
        }
        return String.join(", ", parts);
    }

    private static List<ItemStack> stacks(Map<Item, Integer> counts) {
        List<ItemStack> out = new ArrayList<>();
        counts.entrySet().stream()
            .filter(e -> e.getValue() > 0)
            .sorted(Map.Entry.comparingByKey(BY_ID))
            .forEach(e -> out.add(new ItemStack(e.getKey(), e.getValue())));
        return List.copyOf(out);
    }

    private static ResourceLocation id(Item item) {
        return ForgeRegistries.ITEMS.getKey(item);
    }
}
