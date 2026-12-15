package com.sabbs.fabricate.dataset;

import com.sabbs.fabricate.testsupport.BranchSweep;
import com.sabbs.fabricate.testsupport.ComparisonReport;
import com.sabbs.fabricate.testsupport.HeadlessMinecraft;
import com.sabbs.fabricate.testsupport.RecipeDataset;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Plans every recipe branch and ingredient choice of every output in a modpack, and checks each
 * plan against rules that don't need expected values (see {@link BranchSweep}).
 *
 * <p>Run with {@code gradlew test -PrecipeData=<dir>}. Optional {@code -PbranchCap=<n>} caps the
 * ingredient combinations per recipe (default 64). Findings go to
 * {@code build/fabricate-reports/<pack>.branches.txt}. Skipped when no dataset is given.
 */
class BranchSweepTest {

    private static RecipeDataset dataset;

    @BeforeAll
    static void load() throws IOException {
        HeadlessMinecraft.ensureBootstrapped();
        String dir = System.getProperty("fabricate.recipeData", "");
        assumeTrue(!dir.isBlank(), "no modpack dataset; pass -PrecipeData=<extracted dir>");
        Path path = Path.of(dir);
        assumeTrue(Files.isDirectory(path), "recipeData is not a directory: " + path);
        List<Path> sources = new ArrayList<>();
        String jar = System.getProperty("fabricate.vanillaServerJar", "");
        if (!jar.isBlank() && Files.isRegularFile(Path.of(jar))) sources.add(Path.of(jar));
        sources.add(path);
        dataset = RecipeDataset.load(sources, RecipeDataset.nameOf(path));
    }

    @Test
    void everyBranchReplaysAndAgreesWithReachability() throws IOException {
        int cap = Integer.getInteger("fabricate.branchCap", 64);
        long start = System.nanoTime();
        BranchSweep.Result r = BranchSweep.run(dataset, cap);
        long ms = (System.nanoTime() - start) / 1_000_000L;

        String summary = "[" + dataset.name() + "] branches: " + r.variants() + " variant(s) over "
            + r.targets() + " output(s), " + r.planned() + " planned, " + r.truncatedTargets()
            + " target(s) capped at " + cap + " combinations, " + ms + " ms\n"
            + "  invalid plans:        " + r.count(BranchSweep.Kind.INVALID_PLAN) + "\n"
            + "  unreachable plans:    " + r.count(BranchSweep.Kind.UNREACHABLE_PLAN) + "\n"
            + "  missed (reachable):   " + r.count(BranchSweep.Kind.MISSED_REACHABLE);
        System.out.println(summary);

        Path reportDir = Path.of(System.getProperty("fabricate.reportDir", "build/fabricate-reports"));
        Files.createDirectories(reportDir);
        List<String> lines = new ArrayList<>();
        lines.add(summary);
        for (BranchSweep.Finding f : r.findings()) {
            lines.add(f.kind() + "\t" + f.target() + "\t" + f.branch() + "\t" + f.detail());
        }
        Path out = reportDir.resolve(ComparisonReport.safeName(dataset.name()) + ".branches.txt");
        Files.write(out, lines, StandardCharsets.UTF_8);
        System.out.println("[" + dataset.name() + "] findings: " + out.toAbsolutePath());

        // Hard failures: a plan that doesn't replay, or a plan the reachability check rejects.
        // Missed plans are reported, not failed, because the planner's budget can cause them.
        assertEquals(0, r.count(BranchSweep.Kind.INVALID_PLAN), "invalid plans, see " + out);
        assertEquals(0, r.count(BranchSweep.Kind.UNREACHABLE_PLAN), "unreachable plans, see " + out);
    }
}
