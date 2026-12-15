package com.sabbs.fabricate.planner;

import com.sabbs.fabricate.planner.CraftGraph.IngredientSlot;
import com.sabbs.fabricate.planner.CraftGraph.RecipeEdge;
import com.sabbs.fabricate.testsupport.HeadlessMinecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;

/**
 * Planner behaviour on small hand-built recipe graphs over real vanilla items.
 * No game is started; the registries are only bootstrapped.
 */
class CraftPlannerTest {

    @BeforeAll
    static void boot() {
        HeadlessMinecraft.ensureBootstrapped();
    }

    // ---- fixtures ------------------------------------------------------

    private static RecipeEdge recipe(String id, Item out, int count, boolean needsTable, Set<Item>... slots) {
        List<IngredientSlot> inputs = new ArrayList<>();
        for (Set<Item> s : slots) inputs.add(new IngredientSlot(s));
        return new RecipeEdge(new ResourceLocation("test", id), inputs, out, count, needsTable, null);
    }

    private static Set<Item> one(Item i) { return Set.of(i); }

    /** log -> 4 planks (shapeless, 2x2) */
    private static RecipeEdge planks() {
        return recipe("oak_planks", Items.OAK_PLANKS, 4, false, one(Items.OAK_LOG));
    }

    /** 2 planks -> 4 sticks (shaped, 2x2) */
    private static RecipeEdge sticks() {
        return recipe("stick", Items.STICK, 4, false, one(Items.OAK_PLANKS), one(Items.OAK_PLANKS));
    }

    /** plank over stick over stick -> wooden shovel (shaped, 3 rows, needs table) */
    private static RecipeEdge shovel() {
        return recipe("wooden_shovel", Items.WOODEN_SHOVEL, 1, true,
            one(Items.OAK_PLANKS), one(Items.STICK), one(Items.STICK));
    }

    private static CraftGraph vanillaishGraph() {
        return CraftGraph.fromEdges(List.of(planks(), sticks(), shovel()));
    }

    private static Map<Item, Integer> inv(Object... pairs) {
        Map<Item, Integer> m = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) m.put((Item) pairs[i], (Integer) pairs[i + 1]);
        return m;
    }

    private static CraftPlan planOk(Optional<CraftPlan> p) {
        assertTrue(p.isPresent(), "expected a plan");
        return p.get();
    }

    // ---- tests ---------------------------------------------------------

    @Test
    void singleRecipeFromInventoryIngredient() {
        CraftPlan plan = planOk(new CraftPlanner(vanillaishGraph()).plan(Items.OAK_PLANKS, 4, inv(Items.OAK_LOG, 1)));
        assertEquals(1, plan.steps().size());
        assertEquals(Map.of(Items.OAK_LOG, 1), plan.baseCost());
        assertEquals(4, plan.steps().get(0).producedCount());
    }

    @Test
    void noPlanWhenInventoryCannotCoverQuantity() {
        // 1 log = 4 planks; asking for 8 with one log cannot be met.
        Optional<CraftPlan> p = new CraftPlanner(vanillaishGraph()).plan(Items.OAK_PLANKS, 8, inv(Items.OAK_LOG, 1));
        assertFalse(p.isPresent());
    }

    @Test
    void twoLogsCoverEightPlanks() {
        CraftPlan plan = planOk(new CraftPlanner(vanillaishGraph()).plan(Items.OAK_PLANKS, 8, inv(Items.OAK_LOG, 2)));
        assertEquals(Map.of(Items.OAK_LOG, 2), plan.baseCost());
        int produced = plan.steps().stream().mapToInt(CraftPlan.Step::producedCount).sum();
        assertTrue(produced >= 8, "plan must produce at least the requested quantity, got " + produced);
    }

    @Test
    void intermediateChainFromOneLogAtCraftingTable() {
        // shovel = 1 plank + 2 sticks; 2 sticks = 2 planks; total 3 planks = one log batch of 4.
        CraftPlan plan = planOk(new CraftPlanner(vanillaishGraph()).plan(Items.WOODEN_SHOVEL, 1, inv(Items.OAK_LOG, 1)));
        assertEquals(Map.of(Items.OAK_LOG, 1), plan.baseCost());
        assertEquals(3, plan.steps().size(), "planks, sticks, shovel");
        assertEquals(Items.WOODEN_SHOVEL, plan.steps().get(plan.steps().size() - 1).producedItem());
    }

    @Test
    void tableRecipeRejectedInTwoByTwoGrid() {
        Optional<CraftPlan> p = new CraftPlanner(vanillaishGraph())
            .plan(Items.WOODEN_SHOVEL, 1, inv(Items.OAK_LOG, 1), false);
        assertFalse(p.isPresent(), "shovel needs a 3x3 grid");
    }

    @Test
    void twoByTwoGridStillAllowsSmallRecipes() {
        CraftPlan plan = planOk(new CraftPlanner(vanillaishGraph())
            .plan(Items.STICK, 4, inv(Items.OAK_PLANKS, 2), false));
        assertEquals(Map.of(Items.OAK_PLANKS, 2), plan.baseCost());
    }

    @Test
    void inventoryIntermediatesAreUsedBeforeCrafting() {
        CraftPlan plan = planOk(new CraftPlanner(vanillaishGraph())
            .plan(Items.WOODEN_SHOVEL, 1, inv(Items.OAK_PLANKS, 1, Items.STICK, 2)));
        assertEquals(1, plan.steps().size(), "only the shovel itself should be crafted");
        assertEquals(Map.of(Items.OAK_PLANKS, 1, Items.STICK, 2), plan.baseCost());
    }

    @Test
    void targetAlreadyInInventoryIsStillCraftedFresh() {
        // Click-to-craft semantics: "craft one more", never "hand me the one I have".
        CraftPlan plan = planOk(new CraftPlanner(vanillaishGraph())
            .plan(Items.WOODEN_SHOVEL, 1, inv(Items.WOODEN_SHOVEL, 1, Items.OAK_PLANKS, 1, Items.STICK, 2)));
        assertFalse(plan.baseCost().containsKey(Items.WOODEN_SHOVEL));
        assertEquals(1, plan.steps().size());
    }

    @Test
    void unknownTargetHasNoPlan() {
        Optional<CraftPlan> p = new CraftPlanner(vanillaishGraph()).plan(Items.COBBLESTONE, 1, inv(Items.OAK_LOG, 64));
        assertFalse(p.isPresent());
    }

    @Test
    void cyclicRecipesTerminateWithoutPlan() {
        // A from B and B from A, with no raw material anywhere: must not loop forever.
        RecipeEdge aFromB = recipe("a", Items.IRON_INGOT, 1, false, one(Items.GOLD_INGOT));
        RecipeEdge bFromA = recipe("b", Items.GOLD_INGOT, 1, false, one(Items.IRON_INGOT));
        CraftPlanner planner = new CraftPlanner(CraftGraph.fromEdges(List.of(aFromB, bFromA)));
        assertTimeoutPreemptively(Duration.ofSeconds(10),
            () -> assertFalse(planner.plan(Items.IRON_INGOT, 1, Map.of()).isPresent()));
    }

    @Test
    void resolveBudgetStopsPlanningAndReturnsEmpty() {
        // With one resolve call allowed, the two-level shovel chain cannot be planned.
        CraftPlanner starved = new CraftPlanner(vanillaishGraph(), 16, 1, 1_500, 35L);
        assertFalse(starved.plan(Items.WOODEN_SHOVEL, 1, inv(Items.OAK_LOG, 1)).isPresent());
    }

    @Test
    void reachabilityFollowsRecipesFromInventory() {
        Set<Item> reachable = Reachability.compute(inv(Items.OAK_LOG, 1), vanillaishGraph());
        assertTrue(reachable.contains(Items.OAK_PLANKS));
        assertTrue(reachable.contains(Items.STICK));
        assertTrue(reachable.contains(Items.WOODEN_SHOVEL));
        assertFalse(reachable.contains(Items.COBBLESTONE));
    }
}
