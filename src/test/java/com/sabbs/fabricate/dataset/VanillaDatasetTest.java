package com.sabbs.fabricate.dataset;

import com.sabbs.fabricate.testsupport.ComparisonReport;
import com.sabbs.fabricate.testsupport.RecipeDataset;
import com.sabbs.fabricate.testsupport.Scenario;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.sabbs.fabricate.testsupport.HeadlessMinecraft;

/**
 * Runs the shared scenarios against the vanilla 1.20.1 recipes shipped in the
 * Minecraft server jar. Skipped if the jar cannot be found; set
 * {@code -PvanillaServerJar=...} to point at it explicitly.
 */
class VanillaDatasetTest {

    private static RecipeDataset dataset;

    @BeforeAll
    static void load() throws IOException {
        HeadlessMinecraft.ensureBootstrapped();
        String jar = System.getProperty("fabricate.vanillaServerJar", "");
        assumeTrue(!jar.isBlank() && Files.isRegularFile(Path.of(jar)),
            "vanilla server.jar not found; pass -PvanillaServerJar=<path>");
        dataset = RecipeDataset.load(Path.of(jar), "vanilla-1.20.1");
    }

    @Test
    void vanillaRecipesLoadWithoutSkippingTheCommonOnes() {
        RecipeDataset.Stats s = dataset.stats();
        System.out.println("[vanilla] " + s);
        assertTrue(s.loaded() > 300, "expected hundreds of vanilla crafting recipes, got " + s.loaded());
        assertTrue(dataset.knows("minecraft:wooden_shovel"));
        assertTrue(dataset.graph().getRecipesProducing(dataset.item("minecraft:stick")).size() >= 1);
    }

    @Test
    void sharedScenariosPassOnVanilla() throws IOException {
        List<Scenario> scenarios = Scenario.loadAll(scenarioFile());
        List<Scenario.Result> results = scenarios.stream().map(s -> s.run(dataset)).toList();
        for (Scenario.Result r : results) {
            System.out.println("[vanilla] " + (r.passed() ? "PASS " : "FAIL ") + r.name() + " - " + r.detail());
        }
        assertAll(results.stream()
            .map(r -> () -> assertTrue(r.passed(), r.name() + ": " + r.detail())));
    }

    @Test
    void sweepWritesReportAndKnownChainsArePlannable() throws IOException {
        long start = System.nanoTime();
        Map<String, ComparisonReport.SweepEntry> sweep = ComparisonReport.sweep(dataset);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(sweep.get("minecraft:wooden_shovel").planned());
        assertTrue(sweep.get("minecraft:stick").planned());
        assertTrue(sweep.get("minecraft:oak_planks").planned());

        List<Scenario.Result> results = Scenario.loadAll(scenarioFile()).stream()
            .map(s -> s.run(dataset)).toList();
        Path reports = Path.of(System.getProperty("fabricate.reportDir", "build/fabricate-reports"));
        Path written = ComparisonReport.write(reports, dataset, results, sweep, elapsedMs);
        assertTrue(Files.exists(written));
        System.out.println("[vanilla] report: " + written.toAbsolutePath());
    }

    static Path scenarioFile() {
        return Path.of(System.getProperty("fabricate.projectDir", "."),
            "src", "test", "resources", "scenarios", "vanilla.json");
    }
}
