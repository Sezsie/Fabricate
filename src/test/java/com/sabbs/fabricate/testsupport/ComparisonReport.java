package com.sabbs.fabricate.testsupport;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sabbs.fabricate.planner.CraftPlan;
import com.sabbs.fabricate.planner.CraftPlanner;
import net.minecraft.world.item.Item;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Sweeps a dataset and writes a JSON report that can be diffed against an
 * earlier report of another dataset or of the same pack after an update.
 *
 * <p>The sweep asks, for every item some recipe produces: can the planner make
 * one of it when every recipe ingredient is in stock, and how deep and costly
 * that plan is. It is a graph-consistency check that needs no game. It does not
 * model mining, trading or mob drops, so it does not show whether a pack is
 * obtainable in survival. Use scenarios for that.
 */
public final class ComparisonReport {

    /** Sweep outcome for one target item. */
    public record SweepEntry(boolean planned, int steps, int baseCost) {
        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("planned", planned);
            o.addProperty("steps", steps);
            o.addProperty("baseCost", baseCost);
            return o;
        }
    }

    /** Raw-material stock given to every sweep plan. Large enough that quantity is never the limit. */
    private static final int RAW_STOCK = 64;

    private ComparisonReport() {}

    public static Map<String, SweepEntry> sweep(RecipeDataset dataset) {
        Set<Item> outputs = dataset.graph().getAllOutputItems();
        // Stock is every item any recipe takes as an ingredient. "Raw" can't be derived
        // from the graph alone: vanilla also has decompression recipes (hay bale -> wheat,
        // coal block -> coal), so wheat and coal are both inputs and outputs. Under this
        // stock, "no plan" means the graph itself cannot produce the item, which is the
        // signal a pack-vs-pack comparison needs (lost or broken recipe paths).
        Map<Item, Integer> stock = new LinkedHashMap<>();
        for (Item in : dataset.graph().getAllInputItems()) {
            stock.put(in, RAW_STOCK);
        }

        // The planner's production wall-clock budget (35 ms) is for a live server tick. A
        // report must not depend on machine speed or JIT warm-up, so only the call and
        // attempt budgets apply here. Those are deterministic.
        CraftPlanner planner = new CraftPlanner(dataset.graph(), 16, 2_500, 1_500, 60_000L);
        Map<String, SweepEntry> out = new TreeMap<>();
        for (Item target : outputs) {
            Optional<CraftPlan> plan = planner.plan(target, 1, stock, true);
            SweepEntry entry = plan
                .map(p -> new SweepEntry(true, p.steps().size(), p.totalBaseCost()))
                .orElse(new SweepEntry(false, 0, 0));
            out.put(dataset.idOf(target), entry);
        }
        return out;
    }

    /** Writes the report and returns its path. Keys are sorted so two reports diff cleanly. */
    public static Path write(Path reportDir, RecipeDataset dataset, List<Scenario.Result> scenarios,
                             Map<String, SweepEntry> sweep, long elapsedMs) throws IOException {
        Files.createDirectories(reportDir);
        JsonObject root = new JsonObject();
        root.addProperty("dataset", dataset.name());

        RecipeDataset.Stats s = dataset.stats();
        JsonObject stats = new JsonObject();
        stats.addProperty("recipeFiles", s.recipeFilesSeen());
        stats.addProperty("loaded", s.loaded());
        stats.addProperty("skippedNonCrafting", s.skippedNonCrafting());
        stats.addProperty("skippedConditions", s.skippedConditions());
        stats.addProperty("skippedUnsupported", s.skippedUnsupported());
        stats.addProperty("replacedDuplicates", s.replacedDuplicates());
        stats.addProperty("unresolvedTagEntries", s.unresolvedTagEntries());
        root.add("stats", stats);

        JsonArray scen = new JsonArray();
        int passed = 0;
        for (Scenario.Result r : scenarios) {
            JsonObject o = new JsonObject();
            o.addProperty("name", r.name());
            o.addProperty("passed", r.passed());
            o.addProperty("detail", r.detail());
            scen.add(o);
            if (r.passed()) passed++;
        }
        root.add("scenarios", scen);

        JsonObject sweepJson = new JsonObject();
        int planned = 0;
        for (Map.Entry<String, SweepEntry> e : sweep.entrySet()) {
            sweepJson.add(e.getKey(), e.getValue().toJson());
            if (e.getValue().planned()) planned++;
        }
        root.add("sweep", sweepJson);

        JsonObject summary = new JsonObject();
        summary.addProperty("scenariosPassed", passed);
        summary.addProperty("scenariosFailed", scenarios.size() - passed);
        summary.addProperty("sweepTargets", sweep.size());
        summary.addProperty("sweepPlanned", planned);
        summary.addProperty("sweepNoPlan", sweep.size() - planned);
        // Timing is kept out of the sweep section so reports compare by content only.
        summary.addProperty("elapsedMs", elapsedMs);
        root.add("summary", summary);

        Path file = reportDir.resolve(safeName(dataset.name()) + ".json");
        Files.writeString(file, new GsonBuilder().setPrettyPrinting().create().toJson(root),
            StandardCharsets.UTF_8);
        return file;
    }

    /**
     * Human-readable differences between the current sweep and a previously written
     * report. Empty list if the previous report has no sweep section or nothing changed.
     */
    public static List<String> compareWith(Path previousReport, String currentName,
                                           Map<String, SweepEntry> current) throws IOException {
        JsonObject prev = JsonParser.parseString(Files.readString(previousReport, StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject prevSweep = prev.has("sweep") ? prev.getAsJsonObject("sweep") : new JsonObject();
        String prevName = prev.has("dataset") ? prev.get("dataset").getAsString() : previousReport.getFileName().toString();

        List<String> lines = new ArrayList<>();
        Set<String> keys = new java.util.TreeSet<>(prevSweep.keySet());
        keys.addAll(current.keySet());
        for (String k : keys) {
            SweepEntry now = current.get(k);
            JsonElement before = prevSweep.get(k);
            if (before == null) {
                lines.add("+ " + k + " (only in " + currentName + ")" + (now != null && now.planned() ? " planned, cost " + now.baseCost() : " no plan"));
                continue;
            }
            if (now == null) {
                lines.add("- " + k + " (only in " + prevName + ")");
                continue;
            }
            boolean wasPlanned = before.getAsJsonObject().get("planned").getAsBoolean();
            int wasCost = before.getAsJsonObject().get("baseCost").getAsInt();
            if (wasPlanned != now.planned()) {
                lines.add((now.planned() ? "+ " : "- ") + k + " plannable: " + wasPlanned + " -> " + now.planned());
            } else if (now.planned() && wasCost != now.baseCost()) {
                lines.add("~ " + k + " base cost " + wasCost + " -> " + now.baseCost());
            }
        }
        return lines;
    }

    /** Name for report files, from the dataset name. */
    public static String safeName(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]+", "_");
    }
}
