package com.sabbs.fabricate.testsupport;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Evaluates the recipe conditions Forge and Fabric put on a recipe file.
 *
 * <p>Every result is three-valued: {@code TRUE}/{@code FALSE} when the condition can be
 * decided from the dataset and its config, {@code null} when it can't. A null result makes
 * the recipe skip (counted in the load stats), because guessing would plan recipes the game
 * might not offer.
 *
 * <p>What can be decided:
 * <ul>
 *   <li>mods loaded: from the pack's mod ids (manifest), or unknown when no manifest exists;</li>
 *   <li>tags populated / empty: from the tag data layered for this pack;</li>
 *   <li>mod config flags: from the pack's config files, through {@link ConfigFacts}.</li>
 * </ul>
 */
public final class Conditions {

    /** Mod-config facts. Returns null when the config doesn't say. */
    public interface ConfigFacts {
        Boolean evaluate(String conditionType, JsonObject condition);
    }

    private final Set<String> mods;                 // null = unknown
    private final Predicate<String> tagPopulated;   // tag id without '#', true if it has values
    private final ConfigFacts configFacts;          // may be null

    public Conditions(Set<String> mods, Predicate<String> tagPopulated, ConfigFacts configFacts) {
        this.mods = mods;
        this.tagPopulated = tagPopulated;
        this.configFacts = configFacts;
    }

    /** True / false if every condition on the recipe is decided true / false; null otherwise. */
    public Boolean allSatisfied(JsonObject recipe) {
        if (recipe.has("conditions")) {
            for (JsonElement c : recipe.getAsJsonArray("conditions")) {
                Boolean ok = forge(c.getAsJsonObject());
                if (ok == null || !ok) return ok;
            }
        }
        if (recipe.has("fabric:load_conditions")) {
            for (JsonElement c : recipe.getAsJsonArray("fabric:load_conditions")) {
                Boolean ok = fabric(c.getAsJsonObject());
                if (ok == null || !ok) return ok;
            }
        }
        return true;
    }

    private Boolean forge(JsonObject c) {
        String type = c.has("type") ? c.get("type").getAsString() : "";
        switch (type) {
            case "forge:mod_loaded":
                return mods == null || mods.contains(c.get("modid").getAsString());
            case "forge:true":
                return true;
            case "forge:false":
                return false;
            case "forge:not":
            case "c:not":
                return negate(forge(c.getAsJsonObject("value")));
            case "forge:and":
            case "forge:or": {
                boolean and = type.equals("forge:and");
                boolean acc = and;
                for (JsonElement v : c.getAsJsonArray("values")) {
                    Boolean r = forge(v.getAsJsonObject());
                    if (r == null) return null;
                    acc = and ? (acc && r) : (acc || r);
                }
                return acc;
            }
            case "forge:tag_empty":
            case "c:tag_empty":
                return !tagPopulated.test(c.get("tag").getAsString());
            default:
                return configOr(type, c);
        }
    }

    private Boolean fabric(JsonObject c) {
        String type = c.has("condition") ? c.get("condition").getAsString() : "";
        switch (type) {
            case "fabric:all_mods_loaded": {
                if (mods == null) return true;
                for (JsonElement v : c.getAsJsonArray("values")) {
                    if (!mods.contains(v.getAsString())) return false;
                }
                return true;
            }
            case "fabric:any_mods_loaded":
            case "fabric:any_mod_loaded": {
                if (mods == null) return true;
                for (JsonElement v : c.getAsJsonArray("values")) {
                    if (mods.contains(v.getAsString())) return true;
                }
                return false;
            }
            case "fabric:not":
                return negate(fabric(c.getAsJsonObject("value")));
            case "fabric:tags_populated":
            case "fabric:item_tags_populated": {
                for (JsonElement v : c.getAsJsonArray("values")) {
                    if (!tagPopulated.test(v.getAsString())) return false;
                }
                return true;
            }
            default:
                return configOr(type, c);
        }
    }

    private Boolean configOr(String type, JsonObject c) {
        return configFacts == null ? null : configFacts.evaluate(type, c);
    }

    private static Boolean negate(Boolean b) {
        return b == null ? null : !b;
    }
}
