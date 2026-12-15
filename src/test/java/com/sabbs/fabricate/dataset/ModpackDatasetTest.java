package com.sabbs.fabricate.dataset;

import com.sabbs.fabricate.testsupport.ComparisonReport;
import com.sabbs.fabricate.testsupport.HeadlessMinecraft;
import com.sabbs.fabricate.testsupport.RecipeDataset;
import com.sabbs.fabricate.testsupport.Scenario;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the planner against a modpack's recipes.
 *
 * <p>Input: {@code gradlew test -PrecipeData=<dir>} where {@code <dir>} is the
 * output of {@code scripts/modpack/fetch_modpack.py} (recipe and tag JSON only).
 * Optional: {@code -Pscenarios=<file.json>} for pack-specific expectations
 * (defaults to the vanilla scenarios, which every pack should satisfy), and
 * {@code -PcompareWith=<previous report.json>} to diff sweep results.
 *
 * <p>Reports land in {@code build/fabricate-reports/}. This class is skipped
 * when no dataset is given.
 */
class ModpackDatasetTest {

    private static RecipeDataset dataset;

    @BeforeAll
    static void load() throws IOException {
        HeadlessMinecraft.ensureBootstrapped();
        String dir = System.getProperty("fabricate.recipeData", "");
        assumeTrue(!dir.isBlank(), "no modpack dataset; pass -PrecipeData=<extracted dir>");
        Path path = Path.of(dir);
        assumeTrue(Files.isDirectory(path), "recipeData is not a directory: " + path);
        // Layer the pack over vanilla recipes, as the game does with datapacks. Vanilla
        // recipes are not in a pack's files, so without this the vanilla scenarios can't pass.
        List<Path> sources = new java.util.ArrayList<>();
        String jar = System.getProperty("fabricate.vanillaServerJar", "");
        if (!jar.isBlank() && Files.isRegularFile(Path.of(jar))) sources.add(Path.of(jar));
        sources.add(path);
        dataset = RecipeDataset.load(sources, RecipeDataset.nameOf(path));
    }

    @Test
    void datasetHasRecipes() {
        RecipeDataset.Stats s = dataset.stats();
        System.out.println("[" + dataset.name() + "] " + s);
        assertTrue(s.loaded() > 0, "no crafting recipes were loaded from " + dataset.name()
            + " - did fetch_modpack.py extract data/*/recipes?");
    }

    @Test
    void scenariosPassAndReportIsWritten() throws IOException {
        Path scenarioFile = scenarioFile();
        List<Scenario> scenarios = Scenario.loadAll(scenarioFile);
        List<Scenario.Result> results = scenarios.stream().map(sc -> sc.run(dataset)).toList();
        for (Scenario.Result r : results) {
            System.out.println("[" + dataset.name() + "] " + (r.passed() ? "PASS " : "FAIL ") + r.name() + " - " + r.detail());
        }

        long start = System.nanoTime();
        Map<String, ComparisonReport.SweepEntry> sweep = ComparisonReport.sweep(dataset);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        Path reportDir = Path.of(System.getProperty("fabricate.reportDir", "build/fabricate-reports"));
        Path report = ComparisonReport.write(reportDir, dataset, results, sweep, elapsedMs);
        long planned = sweep.values().stream().filter(ComparisonReport.SweepEntry::planned).count();
        System.out.println("[" + dataset.name() + "] sweep: " + planned + "/" + sweep.size()
            + " outputs plannable from raw materials in " + elapsedMs + " ms");
        System.out.println("[" + dataset.name() + "] report: " + report.toAbsolutePath());

        String compareWith = System.getProperty("fabricate.compareWith", "");
        if (!compareWith.isBlank()) {
            List<String> diff = ComparisonReport.compareWith(Path.of(compareWith), dataset.name(), sweep);
            Path diffFile = reportDir.resolve(ComparisonReport.safeName(dataset.name()) + ".diff.txt");
            Files.writeString(diffFile, String.join(System.lineSeparator(), diff) + System.lineSeparator(),
                StandardCharsets.UTF_8);
            System.out.println("[" + dataset.name() + "] compared with " + compareWith + ": "
                + diff.size() + " difference(s), see " + diffFile.toAbsolutePath());
            diff.forEach(line -> System.out.println("    " + line));
        }

        assertAll(results.stream()
            .map(r -> () -> assertTrue(r.passed(), r.name() + ": " + r.detail())));
    }

    private static Path scenarioFile() {
        String custom = System.getProperty("fabricate.scenarios", "");
        if (!custom.isBlank()) return Path.of(custom);
        return Path.of(System.getProperty("fabricate.projectDir", "."),
            "src", "test", "resources", "scenarios", "vanilla.json");
    }
}
