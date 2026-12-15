package com.sabbs.fabricate.client;

import com.sabbs.fabricate.Fabricate;
import com.sabbs.fabricate.planner.CraftGraph;
import com.sabbs.fabricate.planner.CraftPlan;
import com.sabbs.fabricate.planner.CraftPlanner;
import com.sabbs.fabricate.planner.CraftingGridRegistry;
import com.sabbs.fabricate.planner.PlannerService;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Client-side answer to "can Fabricate craft this right now, and how?", for the recipe
 * viewers' plan view and "+" button. Shared by the EMI and JEI integrations.
 *
 * <p>Runs the same planner the server runs on click, against the client's copy of the recipes
 * and the player's own inventory. It uses the same material pool, the same protected-tool rule,
 * the same 3x3 rule (the open menu) and the same maximum chain depth, so it agrees with the
 * server except where noted on {@link #planFor(Item)}.
 *
 * <p>Only answers on the client thread, since it reads the live inventory. Off-thread callers
 * (a recipe viewer's reload worker, for example) get "no plan".
 */
public final class ClientPlanPreview {

    private static RecipeManager cachedManager;
    private static CraftGraph cachedGraph;

    private ClientPlanPreview() {}

    /** One preview question: a target, optionally limited to one recipe for its last step. */
    private record Key(Item target, ResourceLocation recipeId) {}

    /** Latest plan per question, with the inventory and 3x3 state it was made from. */
    private record Cached(Map<Item, Integer> inventory, boolean has3x3, Optional<CraftPlan> plan) {}

    private static final Map<Key, Cached> PLAN_CACHE = new HashMap<>();

    /** True when the planner finds a plan for one {@code target} with any recipe. */
    public static boolean canPlan(Item target) {
        return planFor(target).isPresent();
    }

    /** True when the planner finds a plan whose last step is {@code recipe}. */
    public static boolean canPlan(Recipe<?> recipe) {
        return planFor(recipe).isPresent();
    }

    /**
     * The plan the server would find for one {@code target}, with any recipe.
     *
     * <p>Limitation: the server also counts Sophisticated backpack contents. The client sees only
     * the player's own inventory, so it can report "no plan" where the server would find one.
     * The server's answer is still the one a click follows.
     */
    public static Optional<CraftPlan> planFor(Item target) {
        return target == null ? Optional.empty() : planFor(new Key(target, null));
    }

    /**
     * The plan the server would find for one of {@code recipe}'s result, using that recipe for
     * the last step. This is what a recipe page shows, and what its "+" button crafts.
     */
    public static Optional<CraftPlan> planFor(Recipe<?> recipe) {
        Item target = resultOf(recipe);
        return target == null ? Optional.empty() : planFor(new Key(target, recipe.getId()));
    }

    /**
     * True when {@code plan} is nothing more than crafting {@code recipe} once from what the
     * player already carries: no intermediate crafts. A recipe viewer's own fill does the same
     * thing, so viewers can keep their default button for these.
     */
    public static boolean isJustRecipe(CraftPlan plan, Recipe<?> recipe) {
        if (plan.steps().size() != 1) return false;
        CraftPlan.Step only = plan.steps().get(0);
        return only.batches() == 1 && recipe.getId().equals(only.edge().id());
    }

    /** The item {@code recipe} makes, or null if there is no level or it makes nothing. */
    public static Item resultOf(Recipe<?> recipe) {
        ClientLevel level = Minecraft.getInstance().level;
        if (recipe == null || level == null) return null;
        try {
            ItemStack result = recipe.getResultItem(level.registryAccess());
            return result.isEmpty() ? null : result.getItem();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static synchronized Optional<CraftPlan> planFor(Key key) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.isSameThread()) return Optional.empty();
        LocalPlayer player = mc.player;
        ClientLevel level = mc.level;
        if (player == null || level == null) return Optional.empty();

        try {
            Map<Item, Integer> inventory = PlannerService.materialInventoryToMap(player.getInventory());
            boolean has3x3 = CraftingGridRegistry.has3x3Menu(player.containerMenu);

            Cached hit = PLAN_CACHE.get(key);
            if (hit != null && hit.has3x3() == has3x3 && hit.inventory().equals(inventory)) {
                return hit.plan();
            }

            CraftGraph graph = graphFor(level);
            // Final-step-only recipes (ones that carry item data) are crafted by the server's
            // exact path, which sub-crafts plain ingredients the same way, so the preview may use
            // them for the last step too.
            Optional<CraftPlan> plan = new CraftPlanner(graph, PlannerService.maxCraftDepth())
                .includeFinalStepOnly(true)
                .plan(
                key.target(), 1, inventory, has3x3,
                PlannerService.protectedReusableToolsOf(player.getInventory()),
                PlannerService.onlyRecipe(key.recipeId()));
            PLAN_CACHE.put(key, new Cached(inventory, has3x3, plan));
            return plan;
        } catch (RuntimeException e) {
            Fabricate.LOGGER.debug("[FAB-preview] client plan preview failed for {}: {}", key, e.toString());
            return Optional.empty();
        }
    }

    /** The client's craft graph, rebuilt when the recipe manager changes (a reload) or on {@link #invalidate}. */
    private static CraftGraph graphFor(ClientLevel level) {
        RecipeManager manager = level.getRecipeManager();
        if (cachedGraph == null || cachedManager != manager) {
            cachedGraph = CraftGraph.build(manager, level.registryAccess());
            cachedManager = manager;
            PLAN_CACHE.clear(); // plans were made against the old recipes
        }
        return cachedGraph;
    }

    /**
     * Drop the cached graph and plans. Called when the server config (blacklists, trusted
     * recipe types, max depth) loads or changes, so the preview follows the server's rules.
     */
    public static synchronized void invalidate() {
        cachedGraph = null;
        cachedManager = null;
        PLAN_CACHE.clear();
    }
}
