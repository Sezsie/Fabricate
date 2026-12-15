package com.sabbs.fabricate.testsupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sabbs.fabricate.planner.CraftGraph;
import com.sabbs.fabricate.planner.CraftGraph.IngredientSlot;
import com.sabbs.fabricate.planner.CraftGraph.RecipeEdge;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * A set of crafting recipes read from data files, turned into the same
 * {@link RecipeEdge}s that {@link CraftGraph#build} produces from a live
 * {@code RecipeManager}.
 *
 * <p>Input is either:
 * <ul>
 *   <li>a directory laid out as {@code data/<namespace>/recipes/**.json} and
 *       {@code data/<namespace>/tags/items/**.json} (what the modpack fetcher
 *       writes), optionally with a {@code manifest.json} listing loaded mod ids;</li>
 *   <li>a jar or zip with the same {@code data/} layout (e.g. vanilla server.jar).</li>
 * </ul>
 *
 * <p>Only {@code crafting_shaped} / {@code crafting_shapeless} (and the Forge
 * ore variants of them) are loaded, because that is the only recipe type the
 * planner consumes. Item ids that are not in the vanilla registry (mod items)
 * get a synthetic, unregistered {@link Item} so the planner can still walk them.
 */
public final class RecipeDataset {

    /** Counts of what was loaded and what was skipped, for the report. */
    public record Stats(
        int recipeFilesSeen,
        int loaded,
        int skippedNonCrafting,
        int skippedConditions,
        int skippedUnsupported,
        int replacedDuplicates,
        int unresolvedTagEntries
    ) {}

    private final String name;
    private final CraftGraph graph;
    private final List<RecipeEdge> edges;
    private final Stats stats;
    private final Map<String, Item> itemsById;

    private RecipeDataset(String name, List<RecipeEdge> edges, Stats stats, Map<String, Item> itemsById) {
        this.name = name;
        this.edges = List.copyOf(edges);
        this.stats = stats;
        this.itemsById = itemsById;
        this.graph = CraftGraph.fromEdges(this.edges);
    }

    public String name() { return name; }
    public CraftGraph graph() { return graph; }
    public List<RecipeEdge> edges() { return edges; }
    public Stats stats() { return stats; }

    /**
     * Item for an id: the vanilla registry item when one exists, otherwise the
     * synthetic stand-in used for mod items in this dataset (created on demand).
     */
    public Item item(String id) {
        return itemFor(id, itemsById);
    }

    /** How many modded ids in this JVM have stand-in items. */
    public static int standInCount() {
        return HeadlessMinecraft.standInCount();
    }

    /** True if the id appears in a loaded recipe or is a vanilla registry item. */
    public boolean knows(String id) {
        return itemsById.containsKey(id) || BuiltInRegistries.ITEM.containsKey(new ResourceLocation(id));
    }

    /** Ids that appear in at least one recipe (ingredient or result), plus any resolved on demand. */
    public Map<String, Item> itemsById() { return java.util.Collections.unmodifiableMap(itemsById); }

    /** Reverse of {@link #item}: the id the dataset (or the registry) knows this item by. */
    public String idOf(Item item) {
        for (Map.Entry<String, Item> e : itemsById.entrySet()) {
            if (e.getValue() == item) return e.getKey();
        }
        ResourceLocation rl = BuiltInRegistries.ITEM.getKey(item);
        return rl == null ? "<unknown:" + System.identityHashCode(item) + ">" : rl.toString();
    }

    // ------------------------------------------------------------------
    // Loading
    // ------------------------------------------------------------------

    /**
     * @param source a directory or a .jar/.zip containing {@code data/}
     */
    public static RecipeDataset load(Path source) throws IOException {
        return load(source, nameOf(source));
    }

    /** "<slug>-<version>" from manifest.json when the fetcher wrote one, else the folder name. */
    public static String nameOf(Path source) throws IOException {
        Path manifest = Files.isDirectory(source) ? source.resolve("manifest.json") : null;
        if (manifest != null && Files.isRegularFile(manifest)) {
            JsonObject m = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8)).getAsJsonObject();
            if (m.has("slug") && m.has("versionNumber")) {
                return m.get("slug").getAsString() + "-" + m.get("versionNumber").getAsString();
            }
        }
        Path fileName = source.getFileName();
        return fileName == null ? source.toString() : fileName.toString();
    }

    public static RecipeDataset load(Path source, String name) throws IOException {
        return load(List.of(source), name);
    }

    /**
     * Layers several sources in order, later ones overriding earlier ones on the same path,
     * the way datapacks sit on top of vanilla. Pass vanilla first, then the pack.
     * The mod-id manifest is taken from the last directory source that has one.
     */
    public static RecipeDataset load(List<Path> sources, String name) throws IOException {
        HeadlessMinecraft.ensureBootstrapped();

        // Recipes: a later source replaces an earlier file at the same path (datapack override).
        // Tags: values from every source are merged, unless a file sets "replace": true,
        // matching how the game combines tag files from vanilla and datapacks.
        Map<String, String> files = new TreeMap<>();
        Map<String, List<String>> tagValues = new TreeMap<>();
        Set<String> loadedMods = null;
        for (Path source : sources) {
            for (Map.Entry<String, String> e : readDataFiles(source).entrySet()) {
                String[] parts = e.getKey().split("/");
                if (parts.length >= 5 && "data".equals(parts[0]) && "tags".equals(parts[2]) && "items".equals(parts[3])) {
                    JsonObject root = JsonParser.parseString(stripBom(e.getValue())).getAsJsonObject();
                    boolean replace = root.has("replace") && root.get("replace").getAsBoolean();
                    List<String> values = tagValues.computeIfAbsent("#" + tagIdOf(parts[1], parts), k -> new ArrayList<>());
                    if (replace) values.clear();
                    values.addAll(tagValuesOf(e.getValue()));
                } else {
                    files.put(e.getKey(), e.getValue());
                }
            }
            Set<String> mods = readLoadedMods(source);
            if (mods != null) loadedMods = mods;
        }

        Map<String, String> recipeFiles = new TreeMap<>();
        for (Map.Entry<String, String> e : files.entrySet()) {
            String[] parts = e.getKey().split("/");
            // data/<ns>/recipes/<rest>.json
            if (parts.length >= 4 && "data".equals(parts[0]) && "recipes".equals(parts[2])) {
                recipeFiles.put(recipeIdOf(parts[1], parts), e.getValue());
            }
        }

        Map<String, Set<String>> resolvedTags = new HashMap<>();
        int[] unresolved = {0};
        Map<String, Item> itemsById = new LinkedHashMap<>();
        // The pack's own config (config/ inside the last directory source) decides config gates.
        Path configRoot = null;
        for (Path source : sources) if (Files.isDirectory(source)) configRoot = source;
        Conditions conditions = new Conditions(loadedMods,
            tag -> !resolveTag("#" + tag, tagValues, resolvedTags, new HashSet<>()).isEmpty(),
            new ModConfig(configRoot == null ? null : configRoot.resolve("config"), loadedMods));

        int skippedNonCrafting = 0, skippedConditions = 0, skippedUnsupported = 0, replaced = 0;
        Map<String, JsonObject> recipes = new LinkedHashMap<>();
        // Iterate sorted, last-wins for duplicate ids: a crude stand-in for datapack override order.
        for (Map.Entry<String, String> e : recipeFiles.entrySet()) {
            JsonObject json;
            try {
                json = JsonParser.parseString(stripBom(e.getValue())).getAsJsonObject();
            } catch (RuntimeException badJson) {
                skippedUnsupported++;
                continue;
            }
            if (recipes.put(e.getKey(), json) != null) replaced++;
        }

        List<RecipeEdge> edges = new ArrayList<>();
        int loadedCount = 0;
        for (Map.Entry<String, JsonObject> e : recipes.entrySet()) {
            String id = e.getKey();
            JsonObject json = e.getValue();

            String type = normalizeType(json.has("type") ? json.get("type").getAsString() : "");
            boolean shaped = type.equals("crafting_shaped") || type.equals("ore_shaped");
            boolean shapeless = type.equals("crafting_shapeless") || type.equals("ore_shapeless");
            if (!shaped && !shapeless) {
                skippedNonCrafting++;
                continue;
            }

            Boolean conditionsOk = conditions.allSatisfied(json);
            if (conditionsOk == null) { skippedConditions++; continue; }
            if (!conditionsOk) { skippedConditions++; continue; }

            try {
                RecipeEdge edge = shaped
                    ? parseShaped(id, json, tagValues, resolvedTags, unresolved, itemsById)
                    : parseShapeless(id, json, tagValues, resolvedTags, unresolved, itemsById);
                if (edge == null) { skippedUnsupported++; continue; }
                edges.add(edge);
                loadedCount++;
            } catch (RuntimeException unsupported) {
                skippedUnsupported++;
            }
        }

        Stats stats = new Stats(
            recipeFiles.size(), loadedCount, skippedNonCrafting, skippedConditions,
            skippedUnsupported, replaced, unresolved[0]);
        return new RecipeDataset(name, edges, stats, itemsById);
    }

    // ------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------

    private static RecipeEdge parseShaped(String id, JsonObject json, Map<String, List<String>> tagValues,
                                          Map<String, Set<String>> resolvedTags, int[] unresolved,
                                          Map<String, Item> itemsById) {
        JsonArray pattern = json.getAsJsonArray("pattern");
        JsonObject key = json.getAsJsonObject("key");
        List<IngredientSlot> slots = new ArrayList<>();
        int width = 0;
        for (JsonElement rowEl : pattern) {
            String row = rowEl.getAsString();
            width = Math.max(width, row.length());
            for (char c : row.toCharArray()) {
                if (c == ' ') continue;
                JsonElement ing = key.get(String.valueOf(c));
                if (ing == null) return null;
                slots.add(slotFor(ing, tagValues, resolvedTags, unresolved, itemsById));
            }
        }
        int height = pattern.size();
        Output out = outputOf(json, itemsById);
        if (out == null) return null;
        return new RecipeEdge(new ResourceLocation(id), nonEmpty(slots), out.item, out.count,
            width > 2 || height > 2, null);
    }

    private static RecipeEdge parseShapeless(String id, JsonObject json, Map<String, List<String>> tagValues,
                                             Map<String, Set<String>> resolvedTags, int[] unresolved,
                                             Map<String, Item> itemsById) {
        JsonArray ingredients = json.getAsJsonArray("ingredients");
        List<IngredientSlot> slots = new ArrayList<>();
        for (JsonElement ing : ingredients) {
            slots.add(slotFor(ing, tagValues, resolvedTags, unresolved, itemsById));
        }
        Output out = outputOf(json, itemsById);
        if (out == null) return null;
        // Mirrors Recipe.canCraftInDimensions(2, 2): more than 4 ingredients needs a 3x3 grid.
        return new RecipeEdge(new ResourceLocation(id), nonEmpty(slots), out.item, out.count,
            ingredients.size() > 4, null);
    }

    /** Mirrors CraftGraph.build: empty ingredients are dropped, not kept as slots. */
    private static List<IngredientSlot> nonEmpty(List<IngredientSlot> slots) {
        List<IngredientSlot> out = new ArrayList<>();
        for (IngredientSlot s : slots) if (!s.acceptedItems().isEmpty()) out.add(s);
        return out;
    }

    private static IngredientSlot slotFor(JsonElement ing, Map<String, List<String>> tagValues,
                                          Map<String, Set<String>> resolvedTags, int[] unresolved,
                                          Map<String, Item> itemsById) {
        Set<String> ids = new LinkedHashSet<>();
        collectIngredientIds(ing, tagValues, resolvedTags, unresolved, ids);
        Set<Item> items = new LinkedHashSet<>();
        for (String s : ids) {
            items.add(itemFor(s, itemsById));
        }
        // Every alternative was unmodellable: planning without this slot would be wrong.
        if (items.isEmpty()) throw new IllegalArgumentException("slot has no modellable items: " + ids);
        return new IngredientSlot(items);
    }

    private static void collectIngredientIds(JsonElement ing, Map<String, List<String>> tagValues,
                                             Map<String, Set<String>> resolvedTags, int[] unresolved,
                                             Set<String> out) {
        if (ing.isJsonArray()) {
            for (JsonElement alt : ing.getAsJsonArray()) {
                collectIngredientIds(alt, tagValues, resolvedTags, unresolved, out);
            }
            return;
        }
        JsonObject o = ing.getAsJsonObject();
        if (o.has("item")) {
            out.add(o.get("item").getAsString());
        } else if (o.has("tag")) {
            String tag = "#" + o.get("tag").getAsString();
            Set<String> expanded = resolveTag(tag, tagValues, resolvedTags, new HashSet<>());
            if (expanded.isEmpty()) unresolved[0]++;
            out.addAll(expanded);
        } else {
            throw new IllegalArgumentException("unsupported ingredient: " + o);
        }
    }

    private static Output outputOf(JsonObject json, Map<String, Item> itemsById) {
        JsonElement result = json.get("result");
        if (result == null) return null;
        String id;
        int count = 1;
        if (result.isJsonPrimitive()) {
            id = result.getAsString();
        } else {
            JsonObject r = result.getAsJsonObject();
            if (r.has("item")) id = r.get("item").getAsString();
            else if (r.has("id")) id = r.get("id").getAsString();
            else return null;
            if (r.has("count")) count = r.get("count").getAsInt();
        }
        if (count < 1) count = 1;
        return new Output(itemFor(id, itemsById), count);
    }

    private record Output(Item item, int count) {}

    private static Set<String> resolveTag(String tagRef, Map<String, List<String>> tagValues,
                                          Map<String, Set<String>> cache, Set<String> inProgress) {
        Set<String> cached = cache.get(tagRef);
        if (cached != null) return cached;
        if (!inProgress.add(tagRef)) return Set.of(); // cycle guard
        Set<String> out = new LinkedHashSet<>();
        for (String v : tagValues.getOrDefault(tagRef, List.of())) {
            if (v.startsWith("#")) out.addAll(resolveTag(v, tagValues, cache, inProgress));
            else out.add(v);
        }
        inProgress.remove(tagRef);
        cache.put(tagRef, out);
        return out;
    }

    /** Tag file values: plain strings, "#tag" references, or {"id": ..., "required": ...}. */
    private static List<String> tagValuesOf(String json) {
        List<String> out = new ArrayList<>();
        JsonObject root = JsonParser.parseString(stripBom(json)).getAsJsonObject();
        if (!root.has("values")) return out;
        for (JsonElement v : root.getAsJsonArray("values")) {
            if (v.isJsonPrimitive()) out.add(v.getAsString());
            else if (v.isJsonObject() && v.getAsJsonObject().has("id")) out.add(v.getAsJsonObject().get("id").getAsString());
        }
        return out;
    }

    private static String normalizeType(String raw) {
        String t = raw.startsWith("minecraft:") ? raw.substring("minecraft:".length()) : raw;
        if (t.startsWith("forge:")) t = t.substring("forge:".length());
        return t;
    }

    private static String recipeIdOf(String ns, String[] parts) {
        return ns + ":" + String.join("/", java.util.Arrays.copyOfRange(parts, 3, parts.length))
            .replaceFirst("\\.json$", "");
    }

    private static String tagIdOf(String ns, String[] parts) {
        return ns + ":" + String.join("/", java.util.Arrays.copyOfRange(parts, 4, parts.length))
            .replaceFirst("\\.json$", "");
    }

    /** Some mods (and Mojang itself, for bare ids) omit the namespace; the game means minecraft:. */
    static String normalizeId(String id) {
        return id.contains(":") ? id : "minecraft:" + id;
    }

    private static String stripBom(String text) {
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    /**
     * Item for an id: the vanilla registry item, or a stand-in for a modded id. Every id is
     * modelled, so nothing is dropped for being unknown.
     */
    private static Item itemFor(String rawId, Map<String, Item> itemsById) {
        String id = normalizeId(rawId);
        Item known = itemsById.get(id);
        if (known != null) return known;
        ResourceLocation rl = new ResourceLocation(id);
        Item item = BuiltInRegistries.ITEM.containsKey(rl)
            ? BuiltInRegistries.ITEM.get(rl)
            : HeadlessMinecraft.standInItem(id);
        itemsById.put(id, item);
        return item;
    }

    // ------------------------------------------------------------------
    // Sources
    // ------------------------------------------------------------------

    /** Relative path ("data/ns/recipes/x.json") -> file text, for every JSON under data/. */
    static Map<String, String> readDataFiles(Path source) throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (Files.isDirectory(source)) {
            Path dataRoot = source.resolve("data");
            if (!Files.isDirectory(dataRoot)) return out;
            try (var walk = Files.walk(dataRoot)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    String rel = source.relativize(p).toString().replace('\\', '/');
                    if (rel.endsWith(".json")) {
                        out.put(rel, Files.readString(p, StandardCharsets.UTF_8));
                    }
                }
            }
        } else {
            try (var in = Files.newInputStream(source)) {
                readZip(in, out, 0);
            }
        }
        return out;
    }

    /**
     * Streams a zip, collecting data/ JSON. Mojang's server.jar is a bundler that nests
     * the real game jar under META-INF/versions/, so nested jars there are opened too.
     */
    private static void readZip(java.io.InputStream raw, Map<String, String> out, int depth) throws IOException {
        if (depth > 2) return;
        try (ZipInputStream zin = new ZipInputStream(raw)) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                if (e.isDirectory()) continue;
                if (name.startsWith("data/") && name.endsWith(".json")) {
                    out.put(name, new String(zin.readAllBytes(), StandardCharsets.UTF_8));
                } else if (name.startsWith("META-INF/versions/") && name.endsWith(".jar")) {
                    // Shielded so the nested reader's close() does not close the outer stream.
                    java.io.InputStream nested = new java.io.FilterInputStream(zin) {
                        @Override public void close() { /* owned by the outer reader */ }
                    };
                    readZip(nested, out, depth + 1);
                }
            }
        }
    }

    /** Mod ids from manifest.json in a dataset directory; null means "treat every condition as loaded". */
    private static Set<String> readLoadedMods(Path source) throws IOException {
        if (!Files.isDirectory(source)) return null;
        Path manifest = source.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) return null;
        JsonObject m = JsonParser.parseString(Files.readString(manifest, StandardCharsets.UTF_8)).getAsJsonObject();
        // No ids recorded (or none detected): don't guess, treat every mod condition as satisfied.
        if (!m.has("modIds") || m.getAsJsonArray("modIds").isEmpty()) return null;
        Set<String> mods = new HashSet<>();
        for (JsonElement el : m.getAsJsonArray("modIds")) mods.add(el.getAsString());
        // Vanilla and Forge are always present.
        mods.add("minecraft");
        mods.add("forge");
        return mods;
    }
}
