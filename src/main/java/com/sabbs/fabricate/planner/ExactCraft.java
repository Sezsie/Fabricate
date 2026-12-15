package com.sabbs.fabricate.planner;

import com.sabbs.fabricate.Fabricate;
import com.sabbs.fabricate.ItemProtection;
import com.sabbs.fabricate.ModConfig;
import com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess;
import com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess.BackpackSlot;
import net.minecraft.core.NonNullList;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.inventory.TransientCraftingContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraftforge.common.crafting.IShapedRecipe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Crafts a recipe the way a crafting table does: real stacks in a grid, the
 * recipe's own {@code matches}, {@code assemble} and {@code getRemainingItems}.
 *
 * <p>The normal planner works in plain item counts, which is exactly right for
 * ordinary recipes and exactly wrong for recipes that move item data, like a
 * backpack upgrade that keeps the old backpack's contents, or a recipe that
 * needs one specific potion. {@link CraftGraph} keeps those recipes out of
 * crafting chains and indexes them as final-step only; this class runs them.
 *
 * <p>One craft (batch) at a time:
 * <ol>
 *   <li><b>Pick real stacks</b> for each ingredient with {@code Ingredient#test},
 *       from the inventory's material slots and reachable backpacks. Ordinary
 *       stacks are preferred. A protected stack (a backpack, an enchanted or
 *       renamed item) may only fill a slot nothing else fits, and only when the
 *       choice is unambiguous: the one in the player's hand, or the only one
 *       they carry. Guessing which of two full backpacks to upgrade is not
 *       Fabricate's call.</li>
 *   <li><b>Sub-craft plain ingredients</b> that are missing (iron ingots from
 *       an iron block) with the normal planner, after checking every one of
 *       them can be made, then pick again.</li>
 *   <li><b>Lay out the grid</b> (shaped recipes at their real positions), and
 *       stop unless {@code matches} agrees.</li>
 *   <li><b>Assemble</b> with the player set as the crafting player, take the
 *       inputs (all-or-nothing, via {@link PlannerService.ExecutionJournal}),
 *       fire the crafting hooks ({@link CraftEvents}), and deliver the result
 *       and the recipe's remaining items.</li>
 * </ol>
 */
public final class ExactCraft {

    private ExactCraft() {}

    /** Player-facing reason the last exact attempt failed, for {@link PlannerService#explainFailure}. */
    private static final Map<java.util.UUID, String> LAST_FAILURE = new ConcurrentHashMap<>();

    /** Safety cap on batches per click; quantities are already capped at a stack. */
    private static final int MAX_BATCHES = 64;

    /** Where a picked stack lives. Exactly one of {@code invSlot >= 0} / {@code backpack != null}. */
    private record Source(int invSlot, BackpackSlot backpack, ItemStack stack) {}

    /** Outcome of picking stacks for one batch. */
    private record Pick(List<Source> sources, List<Ingredient> plainMissing, String failure) {
        static Pick fail(String reason) {
            return new Pick(null, List.of(), reason);
        }
    }

    /** True if {@code target} has final-step-only recipes Fabricate could try. */
    public static boolean hasRecipes(ServerPlayer player, Item target) {
        return !PlannerService.getGraph(player.server).getExactRecipesProducing(target).isEmpty();
    }

    /** Consume and clear the last failure reason recorded for {@code player}, or null. */
    public static String takeFailure(ServerPlayer player) {
        return LAST_FAILURE.remove(player.getUUID());
    }

    /**
     * Craft {@code qty} of {@code target} (rounded up to whole crafts) using
     * final-step-only recipes. On failure, a player-facing reason is kept for
     * {@link #takeFailure}.
     */
    public static PlannerService.ExecuteResult craft(ServerPlayer player, Item target, int qty,
                                                     PlannerService.DeliveryMode mode) {
        return craft(player, target, qty, mode, null);
    }

    /**
     * Like {@link #craft(ServerPlayer, Item, int, PlannerService.DeliveryMode)}, but when
     * {@code recipeId} is not null only that recipe is used: the player picked it in a recipe
     * viewer, so crafting with a different one would not be what they asked for.
     */
    public static PlannerService.ExecuteResult craft(ServerPlayer player, Item target, int qty,
                                                     PlannerService.DeliveryMode mode,
                                                     net.minecraft.resources.ResourceLocation recipeId) {
        LAST_FAILURE.remove(player.getUUID());
        CraftGraph graph = PlannerService.getGraph(player.server);
        List<CraftGraph.RecipeEdge> recipes = graph.getExactRecipesProducing(target);
        if (recipeId != null) {
            recipes = recipes.stream().filter(e -> recipeId.equals(e.id())).toList();
        }
        if (recipes.isEmpty()) {
            return PlannerService.ExecuteResult.fail("no plan");
        }

        boolean has3x3 = CraftingGridRegistry.has3x3Access(player);
        String firstFailure = null;

        for (CraftGraph.RecipeEdge edge : recipes) {
            if (!(edge.sourceRecipe() instanceof CraftingRecipe recipe)) continue;
            if (edge.requiresCraftingTable() && !has3x3) {
                if (firstFailure == null) {
                    firstFailure = "Open a crafting table to craft " + PlannerService.displayItem(target) + ".";
                }
                continue;
            }

            int made = 0;
            Map<Item, Integer> consumed = new LinkedHashMap<>();
            Map<Item, Integer> returned = new LinkedHashMap<>();
            String failure = null;

            for (int batch = 0; batch < MAX_BATCHES && made < qty; batch++) {
                BatchResult r = craftOnce(player, recipe, edge, has3x3, mode, consumed, returned);
                if (!r.ok()) {
                    failure = r.reason();
                    break;
                }
                made += r.made();
            }

            if (made > 0) {
                CraftPlan summary = new CraftPlan(target, made, List.of(), consumed, returned, Map.of(), Map.of());
                return PlannerService.ExecuteResult.ok(summary);
            }
            if (firstFailure == null) firstFailure = failure;
        }

        LAST_FAILURE.put(player.getUUID(), firstFailure != null
            ? firstFailure
            : PlannerService.displayItem(target) + " can't be crafted automatically. Craft it by hand instead.");
        return PlannerService.ExecuteResult.fail("no plan");
    }

    private record BatchResult(boolean ok, int made, String reason) {
        static BatchResult fail(String reason) {
            return new BatchResult(false, 0, reason);
        }
    }

    private static BatchResult craftOnce(ServerPlayer player, CraftingRecipe recipe, CraftGraph.RecipeEdge edge,
                                         boolean has3x3, PlannerService.DeliveryMode mode,
                                         Map<Item, Integer> consumedTotal, Map<Item, Integer> returnedTotal) {
        int gridSide = has3x3 ? 3 : 2;
        int[] layout = layout(recipe, gridSide);
        if (layout == null) {
            return BatchResult.fail("Open a crafting table to craft " + PlannerService.displayItem(edge.outputItem()) + ".");
        }

        // 1. Pick real stacks; sub-craft plain gaps once, then pick again.
        Pick pick = pick(player, recipe);
        if (pick.failure() != null) return BatchResult.fail(pick.failure());
        if (!pick.plainMissing().isEmpty()) {
            String subFailure = subCraft(player, pick.plainMissing(), has3x3);
            if (subFailure != null) return BatchResult.fail(subFailure);
            pick = pick(player, recipe);
            if (pick.failure() != null) return BatchResult.fail(pick.failure());
            if (!pick.plainMissing().isEmpty()) {
                return BatchResult.fail("Missing: " + formatIngredients(pick.plainMissing()));
            }
        }

        // 2. Lay out the grid with single copies of the picked stacks.
        NonNullList<ItemStack> items = NonNullList.withSize(gridSide * gridSide, ItemStack.EMPTY);
        List<Ingredient> ingredients = recipe.getIngredients();
        int sourceIdx = 0;
        for (int k = 0; k < ingredients.size(); k++) {
            if (ingredients.get(k).isEmpty()) continue;
            items.set(layout[k], pick.sources().get(sourceIdx++).stack().copyWithCount(1));
        }
        CraftingContainer grid = new TransientCraftingContainer(null, gridSide, gridSide, items);

        // 3. Ask the recipe itself. Anything it doesn't recognize is left alone.
        var registryAccess = player.server.registryAccess();
        boolean matches = CraftEvents.asCraftingPlayer(player, () -> {
            try {
                return recipe.matches(grid, player.level());
            } catch (Throwable t) {
                Fabricate.LOGGER.debug("[FAB-exact] matches threw for {}", recipe.getId(), t);
                return false;
            }
        });
        if (!matches) {
            return BatchResult.fail(PlannerService.displayItem(edge.outputItem())
                + " can't be crafted automatically. Craft it by hand instead.");
        }
        ItemStack result;
        NonNullList<ItemStack> remaining;
        try {
            result = CraftEvents.asCraftingPlayer(player, () -> recipe.assemble(grid, registryAccess));
            remaining = CraftEvents.asCraftingPlayer(player, () -> recipe.getRemainingItems(grid));
        } catch (Throwable t) {
            Fabricate.LOGGER.warn("[FAB-exact] recipe {} failed to assemble; leaving it to the crafting table",
                recipe.getId(), t);
            result = null;
            remaining = null;
        }
        if (result == null || result.isEmpty() || remaining == null) {
            return BatchResult.fail(PlannerService.displayItem(edge.outputItem())
                + " can't be crafted automatically. Craft it by hand instead.");
        }

        // 4. Take the inputs, all-or-nothing.
        Inventory inv = player.getInventory();
        PlannerService.ExecutionJournal journal = new PlannerService.ExecutionJournal(inv);
        for (Source src : pick.sources()) {
            boolean took;
            if (src.invSlot() >= 0) {
                ItemStack live = inv.getItem(src.invSlot());
                took = !live.isEmpty() && ItemStack.isSameItemSameTags(live, src.stack());
                if (took) {
                    journal.touch(src.invSlot());
                    live.shrink(1);
                }
            } else {
                took = !SophisticatedStorageAccess.take(player, src.backpack(), 1, journal.backpackUndo()).isEmpty();
            }
            if (!took) {
                journal.rollback(player);
                return BatchResult.fail("Your inventory changed while crafting. Try again.");
            }
        }
        for (Source src : pick.sources()) {
            consumedTotal.merge(src.stack().getItem(), 1, Integer::sum);
        }

        // 5. Tell the game, then deliver exactly what the recipe made.
        ItemStack delivered = CraftEvents.fire(player, recipe, result, 1, grid);
        if (delivered.isEmpty()) delivered = result;
        if (mode == PlannerService.DeliveryMode.CURSOR_FIRST) {
            PlannerService.deliverToCursor(player, delivered, delivered.getCount());
        } else {
            PlannerService.giveOrDrop(player, delivered, delivered.getCount());
        }
        for (ItemStack rem : remaining) {
            if (rem.isEmpty()) continue;
            PlannerService.giveOrDrop(player, rem, rem.getCount());
            returnedTotal.merge(rem.getItem(), rem.getCount(), Integer::sum);
        }

        Fabricate.LOGGER.debug("[FAB-exact] crafted {} via {} for {}",
            CraftEvents.describe(delivered), recipe.getId(), player.getGameProfile().getName());
        return new BatchResult(true, delivered.getCount(), null);
    }

    /**
     * Grid index for each entry of {@code recipe.getIngredients()}, or null if
     * the recipe can't fit a {@code side}x{@code side} grid. Shaped recipes keep
     * their shape (top-left aligned; {@code matches} accepts any offset);
     * everything else is filled in order.
     */
    private static int[] layout(CraftingRecipe recipe, int side) {
        List<Ingredient> ingredients = recipe.getIngredients();
        int[] out = new int[ingredients.size()];
        if (recipe instanceof IShapedRecipe<?> shaped) {
            int w = shaped.getRecipeWidth();
            int h = shaped.getRecipeHeight();
            if (w > side || h > side || w * h != ingredients.size()) return null;
            for (int k = 0; k < out.length; k++) {
                out[k] = (k / w) * side + (k % w);
            }
            return out;
        }
        int filled = 0;
        for (int k = 0; k < out.length; k++) {
            if (!ingredients.get(k).isEmpty()) filled++;
            out[k] = k;
        }
        if (filled > side * side || out.length > side * side) return null;
        return out;
    }

    /**
     * Pick one real stack per non-empty ingredient. Returns the picks in
     * ingredient order, or the plain items still missing, or a failure reason.
     */
    private static Pick pick(ServerPlayer player, CraftingRecipe recipe) {
        Inventory inv = player.getInventory();
        int[] invSlots = PlannerService.materialSlots(inv);
        boolean useBackpacks = ModConfig.INCLUDE_BACKPACK_INVENTORY.get();
        List<BackpackSlot> packSlots = useBackpacks ? SophisticatedStorageAccess.slots(player) : List.of();

        // How many of each source this batch has already claimed.
        Map<Integer, Integer> usedInv = new HashMap<>();
        Map<BackpackSlot, Integer> usedPack = new HashMap<>();

        List<Source> sources = new ArrayList<>();
        List<Ingredient> plainMissing = new ArrayList<>();

        for (Ingredient ing : recipe.getIngredients()) {
            if (ing.isEmpty()) continue;

            Optional<Source> plain = firstMatch(inv, invSlots, packSlots, usedInv, usedPack, ing, false);
            if (plain.isPresent()) {
                claim(plain.get(), sources, usedInv, usedPack);
                continue;
            }

            // Only a protected stack fits. Allowed, since this recipe is built to
            // carry data, but only when the player's choice is unambiguous.
            List<Source> guarded = allMatches(inv, invSlots, packSlots, usedInv, usedPack, ing);
            if (!guarded.isEmpty()) {
                Source chosen = held(inv, guarded);
                if (chosen == null && allIdentical(guarded)) chosen = guarded.get(0);
                if (chosen == null) {
                    String name = guarded.get(0).stack().getHoverName().getString();
                    return Pick.fail("You're carrying more than one " + name
                        + " that fits. Hold the one you want to use in your hand.");
                }
                claim(chosen, sources, usedInv, usedPack);
                continue;
            }

            // Nothing fits. Plain ingredients can be crafted first; ones that
            // need specific item data can't.
            if (requiresData(ing) || ing.getItems().length == 0) {
                return Pick.fail("Missing: 1x " + labelOf(ing));
            }
            plainMissing.add(ing);
        }

        if (!plainMissing.isEmpty()) {
            return new Pick(null, plainMissing, null);
        }
        return new Pick(sources, List.of(), null);
    }

    private static Optional<Source> firstMatch(Inventory inv, int[] invSlots, List<BackpackSlot> packSlots,
                                               Map<Integer, Integer> usedInv, Map<BackpackSlot, Integer> usedPack,
                                               Ingredient ing, boolean allowProtected) {
        for (int slot : invSlots) {
            ItemStack s = inv.getItem(slot);
            if (fits(s, usedInv.getOrDefault(slot, 0), ing, allowProtected)) {
                return Optional.of(new Source(slot, null, s.copy()));
            }
        }
        for (BackpackSlot b : packSlots) {
            ItemStack s = b.peek();
            if (fits(s, usedPack.getOrDefault(b, 0), ing, allowProtected)) {
                return Optional.of(new Source(-1, b, s.copy()));
            }
        }
        return Optional.empty();
    }

    private static List<Source> allMatches(Inventory inv, int[] invSlots, List<BackpackSlot> packSlots,
                                           Map<Integer, Integer> usedInv, Map<BackpackSlot, Integer> usedPack,
                                           Ingredient ing) {
        List<Source> out = new ArrayList<>();
        for (int slot : invSlots) {
            ItemStack s = inv.getItem(slot);
            if (fits(s, usedInv.getOrDefault(slot, 0), ing, true) && ItemProtection.isProtected(s)) {
                out.add(new Source(slot, null, s.copy()));
            }
        }
        for (BackpackSlot b : packSlots) {
            ItemStack s = b.peek();
            if (fits(s, usedPack.getOrDefault(b, 0), ing, true) && ItemProtection.isProtected(s)) {
                out.add(new Source(-1, b, s.copy()));
            }
        }
        return out;
    }

    private static boolean fits(ItemStack s, int alreadyUsed, Ingredient ing, boolean allowProtected) {
        if (s.isEmpty() || s.getCount() - alreadyUsed <= 0) return false;
        if (!allowProtected && ItemProtection.isProtected(s)) return false;
        try {
            return ing.test(s);
        } catch (Throwable t) {
            return false;
        }
    }

    /** True when every candidate is the same item with the same data, so any of them will do. */
    private static boolean allIdentical(List<Source> candidates) {
        ItemStack first = candidates.get(0).stack();
        for (Source c : candidates) {
            if (!ItemStack.isSameItemSameTags(first, c.stack())) return false;
        }
        return true;
    }

    /** The candidate in the main hand, else the offhand, else null. */
    private static Source held(Inventory inv, List<Source> candidates) {
        for (Source c : candidates) {
            if (c.invSlot() == inv.selected) return c;
        }
        for (Source c : candidates) {
            if (c.invSlot() == Inventory.SLOT_OFFHAND) return c;
        }
        return null;
    }

    private static void claim(Source src, List<Source> sources,
                              Map<Integer, Integer> usedInv, Map<BackpackSlot, Integer> usedPack) {
        sources.add(src);
        if (src.invSlot() >= 0) {
            usedInv.merge(src.invSlot(), 1, Integer::sum);
        } else {
            usedPack.merge(src.backpack(), 1, Integer::sum);
        }
    }

    /**
     * Craft the missing plain ingredients with the normal planner. Plans them
     * all against one shared inventory picture first, trying each item an
     * ingredient accepts, and only executes if every one is possible, so a
     * recipe that can't finish doesn't leave a trail of half-made parts.
     * Returns null on success, else a player-facing reason.
     */
    private static String subCraft(ServerPlayer player, List<Ingredient> missing, boolean has3x3) {
        CraftGraph graph = PlannerService.getGraph(player.server);
        Map<Item, Integer> available = PlannerService.buildMaterialMap(player);
        Map<Item, Integer> protectedTools = PlannerService.buildProtectedReusableTools(player);
        int depth = PlannerService.maxCraftDepth();

        // Choose one item per missing ingredient, grouping needs so each item is
        // planned once for its total (four ingots from one block, not four
        // separate block-to-ingot crafts that each want the same block).
        Map<Item, Integer> totals = new LinkedHashMap<>();
        List<Ingredient> unmakeable = new ArrayList<>();
        for (Ingredient ing : missing) {
            Item chosen = null;
            for (ItemStack option : ing.getItems()) {
                if (option.isEmpty()) continue;
                Item item = option.getItem();
                int want = totals.getOrDefault(item, 0) + 1;
                if (new CraftPlanner(graph, depth).plan(item, want, available, has3x3, protectedTools).isPresent()) {
                    chosen = item;
                    break;
                }
            }
            if (chosen == null) {
                unmakeable.add(ing);
            } else {
                totals.merge(chosen, 1, Integer::sum);
            }
        }
        if (!unmakeable.isEmpty()) {
            return "Missing: " + formatIngredients(unmakeable);
        }

        // Plan every total against one shared inventory picture, so two parts
        // can't both count on the same materials. Execute only if all fit.
        Map<Item, Integer> working = new HashMap<>(available);
        List<CraftPlan> plans = new ArrayList<>();
        for (var e : totals.entrySet()) {
            Optional<CraftPlan> plan = new CraftPlanner(graph, depth)
                .plan(e.getKey(), e.getValue(), working, has3x3, protectedTools);
            if (plan.isEmpty()) {
                return "Missing: " + e.getValue() + "x " + PlannerService.displayItem(e.getKey());
            }
            plans.add(plan.get());
            for (var cost : plan.get().baseCost().entrySet()) {
                working.merge(cost.getKey(), -cost.getValue(), Integer::sum);
            }
            for (var extra : plan.get().byproducts().entrySet()) {
                working.merge(extra.getKey(), extra.getValue(), Integer::sum);
            }
            working.values().removeIf(v -> v <= 0);
        }

        for (CraftPlan plan : plans) {
            PlannerService.ExecuteResult r = PlannerService.execute(player, plan, PlannerService.DeliveryMode.INVENTORY);
            if (!r.ok()) {
                return "Your inventory changed while crafting. Try again.";
            }
        }
        return null;
    }

    private static boolean requiresData(Ingredient ing) {
        for (ItemStack s : ing.getItems()) {
            if (RecipeFilter.hasData(s)) return true;
        }
        return false;
    }

    private static String labelOf(Ingredient ing) {
        ItemStack[] options = ing.getItems();
        return options.length == 0 ? "unknown ingredient" : options[0].getHoverName().getString();
    }

    /** "2x Iron Ingot, 1x Leather" from a list of single-item ingredient needs. */
    private static String formatIngredients(List<Ingredient> needs) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Ingredient ing : needs) {
            counts.merge(labelOf(ing), 1, Integer::sum);
        }
        List<String> parts = new ArrayList<>();
        for (var e : counts.entrySet()) {
            parts.add(e.getValue() + "x " + e.getKey());
        }
        return String.join(", ", parts);
    }
}
