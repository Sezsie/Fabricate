package com.sabbs.fabricate.testsupport;

import com.sabbs.fabricate.planner.CraftGraph;
import com.sabbs.fabricate.planner.CraftGraph.RecipeEdge;
import com.sabbs.fabricate.planner.CraftPlanner;
import net.minecraft.world.item.Item;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checks the JSON-to-graph loader on small fixture datasets written into a temp dir. */
class RecipeDatasetTest {

    @TempDir
    Path dir;

    @BeforeAll
    static void boot() {
        HeadlessMinecraft.ensureBootstrapped();
    }

    private void write(String rel, String json) throws IOException {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, json, StandardCharsets.UTF_8);
    }

    private RecipeEdge edgeFor(RecipeDataset ds, String recipeId) {
        return ds.edges().stream()
            .filter(e -> e.id().toString().equals(recipeId))
            .findFirst()
            .orElseThrow(() -> new AssertionError("no recipe " + recipeId + " in " + ds.edges()));
    }

    @Test
    void tagsExpandRecursivelyIntoAcceptedItems() throws IOException {
        write("data/minecraft/tags/items/logs.json",
            "{\"values\": [\"minecraft:oak_log\", \"#minecraft:extra_logs\"]}");
        write("data/minecraft/tags/items/extra_logs.json",
            "{\"values\": [\"minecraft:birch_log\", {\"id\": \"minecraft:spruce_log\", \"required\": false}]}");
        write("data/test/recipes/planks.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"ingredients\": [{\"tag\": \"minecraft:logs\"}],"
                + " \"result\": {\"item\": \"minecraft:oak_planks\", \"count\": 4}}");

        RecipeDataset ds = RecipeDataset.load(dir);
        RecipeEdge planks = edgeFor(ds, "test:planks");

        assertEquals(1, planks.inputs().size());
        assertEquals(java.util.Set.of(ds.item("minecraft:oak_log"), ds.item("minecraft:birch_log"),
                ds.item("minecraft:spruce_log")),
            planks.inputs().get(0).acceptedItems());
        assertEquals(4, planks.outputCount());
    }

    @Test
    void shapedRecipeHasOneSlotPerNonSpaceCharAndTableWhenThreeWide() throws IOException {
        write("data/test/recipes/chest_like.json",
            "{\"type\": \"minecraft:crafting_shaped\", \"pattern\": [\"###\", \"# #\"],"
                + " \"key\": {\"#\": {\"item\": \"minecraft:oak_planks\"}},"
                + " \"result\": {\"item\": \"minecraft:oak_planks\", \"count\": 1}}");
        write("data/test/recipes/stick.json",
            "{\"type\": \"minecraft:crafting_shaped\", \"pattern\": [\"#\", \"#\"],"
                + " \"key\": {\"#\": {\"item\": \"minecraft:oak_planks\"}},"
                + " \"result\": {\"item\": \"minecraft:stick\", \"count\": 4}}");

        RecipeDataset ds = RecipeDataset.load(dir);
        assertEquals(5, edgeFor(ds, "test:chest_like").inputs().size());
        assertTrue(edgeFor(ds, "test:chest_like").requiresCraftingTable());
        assertEquals(2, edgeFor(ds, "test:stick").inputs().size());
        assertFalse(edgeFor(ds, "test:stick").requiresCraftingTable());
    }

    @Test
    void shapelessWithMoreThanFourIngredientsNeedsTable() throws IOException {
        // Five ingredients cannot fit a 2x2 grid, so the recipe needs a crafting table.
        write("data/test/recipes/five.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"ingredients\": ["
                + "{\"item\":\"minecraft:stone\"},{\"item\":\"minecraft:stone\"},{\"item\":\"minecraft:stone\"},"
                + "{\"item\":\"minecraft:stone\"},{\"item\":\"minecraft:stone\"}],"
                + " \"result\": {\"item\": \"minecraft:cobblestone\", \"count\": 1}}");
        RecipeDataset ds = RecipeDataset.load(dir);
        assertTrue(edgeFor(ds, "test:five").requiresCraftingTable());
    }

    @Test
    void nonCraftingTypesAreCountedNotLoaded() throws IOException {
        write("data/test/recipes/furnace.json",
            "{\"type\": \"minecraft:smelting\", \"ingredient\": {\"item\": \"minecraft:iron_ore\"},"
                + " \"result\": \"minecraft:iron_ingot\"}");
        write("data/test/recipes/mechanical.json",
            "{\"type\": \"create:mechanical_crafting\", \"ingredients\": [{\"item\": \"minecraft:stone\"}],"
                + " \"result\": {\"item\": \"minecraft:cobblestone\"}}");

        RecipeDataset ds = RecipeDataset.load(dir);
        assertEquals(0, ds.edges().size());
        assertEquals(2, ds.stats().skippedNonCrafting());
    }

    @Test
    void modLoadedConditionFollowsManifest() throws IOException {
        write("data/test/recipes/needs_present.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"conditions\": [{\"type\": \"forge:mod_loaded\", \"modid\": \"present\"}],"
                + " \"ingredients\": [{\"item\": \"minecraft:stone\"}], \"result\": {\"item\": \"minecraft:cobblestone\"}}");
        write("data/test/recipes/needs_absent.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"conditions\": [{\"type\": \"forge:mod_loaded\", \"modid\": \"absent\"}],"
                + " \"ingredients\": [{\"item\": \"minecraft:stone\"}], \"result\": {\"item\": \"minecraft:cobblestone\"}}");
        write("manifest.json", "{\"name\": \"fixture\", \"modIds\": [\"present\"]}");

        RecipeDataset ds = RecipeDataset.load(dir);
        assertEquals(1, ds.edges().size());
        assertEquals("test:needs_present", ds.edges().get(0).id().toString());
        assertEquals(1, ds.stats().skippedConditions());
    }

    @Test
    void fabricLoadConditionsFollowManifest() throws IOException {
        write("data/test/recipes/fabric_present.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"fabric:load_conditions\": [{\"condition\": \"fabric:all_mods_loaded\", \"values\": [\"present\"]}],"
                + " \"ingredients\": [{\"item\": \"minecraft:stone\"}], \"result\": {\"item\": \"minecraft:cobblestone\"}}");
        write("data/test/recipes/fabric_absent.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"fabric:load_conditions\": [{\"condition\": \"fabric:any_mods_loaded\", \"values\": [\"absent\"]}],"
                + " \"ingredients\": [{\"item\": \"minecraft:stone\"}], \"result\": {\"item\": \"minecraft:cobblestone\"}}");
        write("manifest.json", "{\"name\": \"fixture\", \"modIds\": [\"present\"]}");

        RecipeDataset ds = RecipeDataset.load(dir);
        assertEquals(1, ds.edges().size());
        assertEquals("test:fabric_present", ds.edges().get(0).id().toString());
        assertEquals(1, ds.stats().skippedConditions());
    }

    @Test
    void unknownConditionSkipsRecipeInsteadOfGuessing() throws IOException {
        write("data/test/recipes/weird.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"conditions\": [{\"type\": \"fabric:something\"}],"
                + " \"ingredients\": [{\"item\": \"minecraft:stone\"}], \"result\": {\"item\": \"minecraft:cobblestone\"}}");
        RecipeDataset ds = RecipeDataset.load(dir);
        assertEquals(0, ds.edges().size());
        assertEquals(1, ds.stats().skippedConditions());
    }

    @Test
    void modItemsArePlannableThroughStandIns() throws IOException {
        // widget comes from a mod (not vanilla): oak_log -> widget -> gadget, through stand-ins.
        write("data/mymod/recipes/widget.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"ingredients\": [{\"item\": \"minecraft:oak_log\"}],"
                + " \"result\": {\"item\": \"mymod:widget\", \"count\": 2}}");
        write("data/mymod/recipes/gadget.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"ingredients\": [{\"item\": \"mymod:widget\"}, {\"item\": \"mymod:widget\"}],"
                + " \"result\": {\"item\": \"mymod:gadget\"}}");

        RecipeDataset ds = RecipeDataset.load(dir);
        Item gadget = ds.item("mymod:gadget");
        var plan = new CraftPlanner(ds.graph()).plan(gadget, 1, Map.of(ds.item("minecraft:oak_log"), 1));
        assertTrue(plan.isPresent(), "gadget should be plannable from one log through two mod widgets");
        assertEquals(Map.of(ds.item("minecraft:oak_log"), 1), plan.get().baseCost());
        assertEquals(2, plan.get().steps().size());
    }

    @Test
    void plannerRunsOverLoadedDatasetEndToEnd() throws IOException {
        write("data/minecraft/recipes/planks.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"ingredients\": [{\"item\": \"minecraft:oak_log\"}],"
                + " \"result\": {\"item\": \"minecraft:oak_planks\", \"count\": 4}}");
        write("data/minecraft/recipes/stick.json",
            "{\"type\": \"minecraft:crafting_shaped\", \"pattern\": [\"#\", \"#\"],"
                + " \"key\": {\"#\": {\"item\": \"minecraft:oak_planks\"}},"
                + " \"result\": {\"item\": \"minecraft:stick\", \"count\": 4}}");

        RecipeDataset ds = RecipeDataset.load(dir);
        Item stick = ds.item("minecraft:stick");
        var plan = new CraftPlanner(ds.graph()).plan(stick, 4,
            Map.of(ds.item("minecraft:oak_log"), 1));
        assertTrue(plan.isPresent());
        assertEquals(Map.of(ds.item("minecraft:oak_log"), 1), plan.get().baseCost());
    }

    @Test
    void graphIndexingMatchesEdges() throws IOException {
        write("data/test/recipes/planks.json",
            "{\"type\": \"minecraft:crafting_shapeless\", \"ingredients\": [{\"item\": \"minecraft:oak_log\"}],"
                + " \"result\": {\"item\": \"minecraft:oak_planks\", \"count\": 4}}");
        write("data/test/recipes/stick.json",
            "{\"type\": \"minecraft:crafting_shaped\", \"pattern\": [\"#\", \"#\"],"
                + " \"key\": {\"#\": {\"item\": \"minecraft:oak_planks\"}},"
                + " \"result\": {\"item\": \"minecraft:stick\", \"count\": 4}}");
        RecipeDataset ds = RecipeDataset.load(dir);
        CraftGraph g = ds.graph();

        assertEquals(2, g.edgeCount());
        assertEquals(1, g.getRecipesProducing(ds.item("minecraft:oak_planks")).size());
        // Two plank slots in the stick recipe, but it is listed once under planks.
        assertEquals(1, g.getRecipesConsuming(ds.item("minecraft:oak_planks")).size());
    }
}
