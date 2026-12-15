package com.sabbs.fabricate.testsupport;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Config-gated and tag-gated recipe conditions, checked against small fixture config files. */
class ConditionsTest {

    @TempDir
    Path dir;

    private void write(String rel, String text) throws IOException {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text, StandardCharsets.UTF_8);
    }

    /** Fabric conditions carry a "condition" key and sit under fabric:load_conditions; Forge ones use "type". */
    private Boolean eval(Set<String> mods, Set<String> populatedTags, String conditionJson) {
        Conditions c = new Conditions(mods, populatedTags::contains, new ModConfig(dir, mods));
        JsonObject cond = JsonParser.parseString(conditionJson).getAsJsonObject();
        JsonObject recipe = new JsonObject();
        recipe.add(cond.has("condition") ? "fabric:load_conditions" : "conditions", new JsonArray());
        recipe.getAsJsonArray(cond.has("condition") ? "fabric:load_conditions" : "conditions").add(cond);
        return c.allSatisfied(recipe);
    }

    @Test
    void supplementariesFlagReadsTheNamedKeyAnywhereInCommonConfig() throws IOException {
        write("supplementaries-common.json", "{\"tools\": {\"altimeter\": true}, \"blocks\": {\"statue\": false}}");
        assertEquals(true, eval(null, Set.of(), "{\"type\": \"supplementaries:flag\", \"flag\": \"altimeter\"}"));
        assertEquals(false, eval(null, Set.of(), "{\"type\": \"supplementaries:flag\", \"flag\": \"statue\"}"));
        assertNull(eval(null, Set.of(), "{\"type\": \"supplementaries:flag\", \"flag\": \"not_a_flag\"}"));
    }

    @Test
    void mcdaItemsFollowThePackSetFlagThenTheModDefault() throws IOException {
        // Pack turns BATTLE off and FOX on; ARCHER is absent, so the mod default (enabled) applies.
        write("mcda/mcda_enable_armors.json5",
            "{\n  // armor sets\n  \"ARMORS_SETS_ENABLED\": { \"FOX\": true, \"BATTLE\": false }\n}");
        assertEquals(true, eval(null, Set.of(),
            "{\"condition\": \"mcda:item_enabled\", \"values\": [\"mcda:fox_armor_boots\"]}"));
        // "battle_robe" is the BATTLE set's item stem, so the pack flag applies.
        assertEquals(false, eval(null, Set.of(),
            "{\"condition\": \"mcda:item_enabled\", \"values\": [\"mcda:battle_robe_chestplate\"]}"));
        assertEquals(true, eval(null, Set.of(),
            "{\"condition\": \"mcda:item_enabled\", \"values\": [\"mcda:archer_boots\"]}"));
        // An item no set in the mod owns is never registered.
        assertEquals(false, eval(null, Set.of(),
            "{\"condition\": \"mcda:item_enabled\", \"values\": [\"mcda:not_a_real_piece\"]}"));
    }

    @Test
    void mcdwWeaponsFollowTheStatsFileThenTheModDefault() throws IOException {
        write("mcdw/mcdw_stats_config.json5",
            "{ \"axeStats\": { \"AXE_ANCHOR\": { \"isEnabled\": true }, \"AXE_AXE\": { \"isEnabled\": false } } }");
        assertEquals(true, eval(null, Set.of(),
            "{\"condition\": \"mcdw:item_enabled\", \"values\": [\"mcdw:axe_anchor\"]}"));
        assertEquals(false, eval(null, Set.of(),
            "{\"condition\": \"mcdw:item_enabled\", \"values\": [\"mcdw:axe_axe\"]}"));
        // Not set in the pack: the mod's default (enabled) applies.
        assertEquals(true, eval(null, Set.of(),
            "{\"condition\": \"mcdw:item_enabled\", \"values\": [\"mcdw:bow_longbow\"]}"));
        // A pack-file item (ITEMS_ENABLED) can turn an ItemsID item off.
        write("mcdw/mcdw_items_registry.json5", "{\"ITEMS_ENABLED\": {\"ITEM_BEE_STINGER\": false}}");
        assertEquals(false, eval(null, Set.of(),
            "{\"condition\": \"mcdw:item_enabled\", \"values\": [\"mcdw:bee_stinger\"]}"));
        // Not an item of this mod (the crossbow the pack's recipe names does not exist): never registered.
        assertEquals(false, eval(null, Set.of(),
            "{\"condition\": \"mcdw:item_enabled\", \"values\": [\"mcdw:crossbow_firebolt_crossbow\"]}"));
    }

    @Test
    void zenithModuleReadsTheForgeConfigLine() throws IOException {
        write("zenith/zenith.cfg", "general {\n    B:\"Enable Adventure Module\"=false\n    B:\"Enable Enchantment Module\"=true\n}\n");
        assertEquals(false, eval(null, Set.of(), "{\"condition\": \"zenith:module\", \"module\": \"adventure\"}"));
        assertEquals(true, eval(null, Set.of(), "{\"condition\": \"zenith:module\", \"module\": \"enchantment\"}"));
    }

    @Test
    void aeIntegrationNeedsAe2LoadedAndTheConfigKey() throws IOException {
        write("modern_industrialization.toml", "enableAe2Integration = true\n");
        String mi = "{\"condition\": \"modern_industrialization:ae_compat_loaded\"}";
        assertEquals(true, eval(Set.of("ae2"), Set.of(), mi));
        assertEquals(false, eval(Set.of("create"), Set.of(), mi));
    }

    @Test
    void tagPopulatedAndTagEmptyUseTheLoadedTags() {
        assertEquals(true, eval(null, Set.of("c:aluminum_nuggets"),
            "{\"condition\": \"fabric:tags_populated\", \"values\": [\"c:aluminum_nuggets\"]}"));
        assertEquals(false, eval(null, Set.of(),
            "{\"condition\": \"fabric:tags_populated\", \"values\": [\"c:aluminum_nuggets\"]}"));
        // c:not(tag_empty(diamond)): true only when the diamond tag has items.
        assertEquals(true, eval(null, Set.of("c:gems/diamond"),
            "{\"type\": \"c:not\", \"value\": {\"type\": \"c:tag_empty\", \"tag\": \"c:gems/diamond\"}}"));
        assertEquals(false, eval(null, Set.of(),
            "{\"type\": \"c:not\", \"value\": {\"type\": \"c:tag_empty\", \"tag\": \"c:gems/diamond\"}}"));
    }

    @Test
    void unknownConfigIsNeverTreatedAsEnabled() {
        // No config directory at all: every config gate is unknown.
        Conditions c = new Conditions(null, t -> true, new ModConfig(dir.resolve("missing"), null));
        assertNull(c.allSatisfied(JsonParser.parseString(
            "{\"conditions\": [{\"type\": \"supplementaries:flag\", \"flag\": \"altimeter\"}]}").getAsJsonObject()));
    }
}
