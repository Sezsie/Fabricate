package com.sabbs.fabricate.testsupport;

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

/**
 * One planning expectation, written as data so the same file runs against
 * vanilla recipes and against any modpack.
 *
 * <pre>
 * {
 *   "name": "shovel from one log",
 *   "target": "minecraft:wooden_shovel",
 *   "qty": 1,
 *   "has3x3": true,
 *   "inventory": { "minecraft:oak_log": 1 },
 *   "expect": "craftable",              // or "unreachable"
 *   "maxBaseCost": 1,                   // optional: totalBaseCost upper bound
 *   "expectBaseCost": { "minecraft:oak_log": 1 }  // optional: exact baseCost map
 * }
 * </pre>
 */
public record Scenario(
    String name,
    String target,
    int qty,
    boolean has3x3,
    Map<String, Integer> inventory,
    String expect,
    Integer maxBaseCost,
    Map<String, Integer> expectBaseCost
) {

    public record Result(String name, boolean passed, String detail,
                         Integer steps, Map<String, Integer> baseCost) {}

    public static List<Scenario> loadAll(Path file) throws IOException {
        JsonArray arr = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonArray();
        List<Scenario> out = new ArrayList<>();
        for (JsonElement el : arr) out.add(parse(el.getAsJsonObject()));
        return out;
    }

    private static Scenario parse(JsonObject o) {
        return new Scenario(
            o.get("name").getAsString(),
            o.get("target").getAsString(),
            o.has("qty") ? o.get("qty").getAsInt() : 1,
            !o.has("has3x3") || o.get("has3x3").getAsBoolean(),
            intMap(o, "inventory"),
            o.has("expect") ? o.get("expect").getAsString() : "craftable",
            o.has("maxBaseCost") ? o.get("maxBaseCost").getAsInt() : null,
            o.has("expectBaseCost") ? intMap(o, "expectBaseCost") : null
        );
    }

    private static Map<String, Integer> intMap(JsonObject o, String key) {
        Map<String, Integer> m = new LinkedHashMap<>();
        if (o.has(key)) {
            for (Map.Entry<String, JsonElement> e : o.getAsJsonObject(key).entrySet()) {
                m.put(e.getKey(), e.getValue().getAsInt());
            }
        }
        return m;
    }

    /** Plans this scenario against {@code dataset} and checks its expectations. */
    public Result run(RecipeDataset dataset) {
        if (!dataset.knows(target)) {
            return new Result(name, false, "unknown target item " + target, null, null);
        }
        Item targetItem = dataset.item(target);
        Map<Item, Integer> inv = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> e : inventory.entrySet()) {
            inv.merge(dataset.item(e.getKey()), e.getValue(), Integer::sum);
        }

        Optional<CraftPlan> plan = new CraftPlanner(dataset.graph()).plan(targetItem, qty, inv, has3x3);
        boolean craftable = plan.isPresent();

        if (!expect.equals("craftable") && !expect.equals("unreachable")) {
            return new Result(name, false, "bad expect value: " + expect, null, null);
        }
        boolean wantCraftable = expect.equals("craftable");
        if (craftable != wantCraftable) {
            return new Result(name, false,
                "expected " + expect + " but planner returned " + (craftable ? "a plan" : "no plan"),
                null, null);
        }
        if (!craftable) return new Result(name, true, "no plan (as expected)", null, null);

        CraftPlan p = plan.get();
        Map<String, Integer> base = toIds(dataset, p.baseCost());
        if (maxBaseCost != null && p.totalBaseCost() > maxBaseCost) {
            return new Result(name, false,
                "base cost " + p.totalBaseCost() + " exceeds max " + maxBaseCost, p.steps().size(), base);
        }
        if (expectBaseCost != null && !expectBaseCost.equals(base)) {
            return new Result(name, false,
                "base cost " + base + " != expected " + expectBaseCost, p.steps().size(), base);
        }
        return new Result(name, true, "plan with " + p.steps().size() + " step(s)", p.steps().size(), base);
    }

    private static Map<String, Integer> toIds(RecipeDataset dataset, Map<Item, Integer> byItem) {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (Map.Entry<Item, Integer> e : byItem.entrySet()) {
            out.put(dataset.idOf(e.getKey()), e.getValue());
        }
        return out;
    }
}
