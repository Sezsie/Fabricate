package com.sabbs.fabricate.planner;

import com.sabbs.fabricate.Fabricate;
import com.sabbs.fabricate.ModConfig;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.List;
import java.util.Set;

/**
 * Decides which crafting recipes {@link CraftGraph} may turn into normal
 * planner edges, which are final-step only (see {@link ExactCraft}), and which
 * are off-limits entirely.
 *
 * <p>The planner and executor work in plain {@code Item} counts and hand out
 * fresh {@code new ItemStack(item, n)} outputs; they never call
 * {@code Recipe#assemble}. That is only correct for recipes whose result is a
 * fixed, NBT-free item made from NBT-free ingredients. Anything else could
 * lose data the hand-crafted version would keep (a backpack upgrade carrying
 * its contents over, an energy-copying recipe) or accept the wrong stack for
 * an NBT-specific ingredient (a particular potion). So a recipe is rejected
 * when:
 * <ul>
 *   <li>its serializer isn't vanilla shaped/shapeless and isn't listed in
 *       {@link ModConfig#TRUSTED_RECIPE_SERIALIZERS} - custom serializers are
 *       where {@code assemble} overrides live;</li>
 *   <li>its result carries NBT;</li>
 *   <li>any ingredient lists an accepted stack with NBT (Forge's NBT and
 *       partial-NBT ingredients);</li>
 *   <li>its id is in {@link ModConfig#RECIPE_BLACKLIST}, or its result item is
 *       in {@link ModConfig#CRAFT_BLACKLIST}.</li>
 * </ul>
 *
 * <p>Built once per graph build from a config snapshot, so one build sees one
 * consistent configuration. Config changes invalidate the graph (see
 * {@link com.sabbs.fabricate.ServerEvents}).
 */
public final class RecipeFilter {

    /** Why a recipe was left out of the normal graph. Used for the build-time log summary. */
    public enum Rejection {
        UNTRUSTED_SERIALIZER(true),
        RESULT_HAS_DATA(true),
        INGREDIENT_HAS_DATA(true),
        RECIPE_BLACKLISTED(false),
        RESULT_BLACKLISTED(false);

        private final boolean exactOnly;

        Rejection(boolean exactOnly) {
            this.exactOnly = exactOnly;
        }

        /**
         * True when the recipe is still craftable, just not as a planner
         * intermediate: {@link ExactCraft} can run it as the final step with
         * real stacks and the recipe's own {@code assemble}. False for the
         * pack-maker blacklists, which remove a recipe entirely.
         */
        public boolean exactOnly() {
            return exactOnly;
        }
    }

    private static final Set<ResourceLocation> VANILLA_SERIALIZERS = Set.of(
        new ResourceLocation("minecraft", "crafting_shaped"),
        new ResourceLocation("minecraft", "crafting_shapeless")
    );

    private final List<String> trustedSerializers;
    private final List<String> recipeBlacklist;
    private final List<String> craftBlacklist;

    private RecipeFilter(List<String> trustedSerializers, List<String> recipeBlacklist, List<String> craftBlacklist) {
        this.trustedSerializers = trustedSerializers;
        this.recipeBlacklist = recipeBlacklist;
        this.craftBlacklist = craftBlacklist;
    }

    /** Snapshot the current server config. Falls back to defaults if the config isn't loaded. */
    public static RecipeFilter fromConfig() {
        try {
            return new RecipeFilter(
                List.copyOf(ModConfig.TRUSTED_RECIPE_SERIALIZERS.get()),
                List.copyOf(ModConfig.RECIPE_BLACKLIST.get()),
                List.copyOf(ModConfig.CRAFT_BLACKLIST.get())
            );
        } catch (IllegalStateException notLoaded) {
            Fabricate.LOGGER.warn("[FAB-planner] server config not loaded yet; building recipe graph with default filters");
            return new RecipeFilter(List.of(), List.of(), List.of());
        }
    }

    /**
     * True when {@code stack} carries item data beyond what every fresh copy of its item has.
     *
     * <p>A bare {@code hasTag()} is wrong here: in 1.20.1 a new stack of any damageable item
     * (every tool, weapon and armor piece) is created with {@code {Damage:0}}, so a wooden shovel
     * recipe's result "has a tag" though it is an ordinary item. Comparing against the item's
     * default stack keeps those in crafting chains and still catches real data (a potion type, a
     * backpack's contents, a preset enchantment).
     */
    public static boolean hasData(ItemStack stack) {
        if (stack.isEmpty() || !stack.hasTag()) return false;
        ItemStack fresh;
        try {
            fresh = new ItemStack(stack.getItem());
        } catch (RuntimeException e) {
            return true;
        }
        return !java.util.Objects.equals(stack.getTag(), fresh.getTag());
    }

    /**
     * Null if {@code recipe} may be used, otherwise the first reason it can't.
     * {@code result} is the recipe's already-resolved result stack.
     */
    public Rejection check(Recipe<?> recipe, ItemStack result) {
        ResourceLocation recipeId = recipe.getId();
        if (recipeId != null && IdPatterns.matchesAny(recipeBlacklist, recipeId)) {
            return Rejection.RECIPE_BLACKLISTED;
        }

        ResourceLocation resultId = ForgeRegistries.ITEMS.getKey(result.getItem());
        if (resultId != null && IdPatterns.matchesAny(craftBlacklist, resultId)) {
            return Rejection.RESULT_BLACKLISTED;
        }

        ResourceLocation serializerId = serializerId(recipe);
        if (!isTrustedSerializer(serializerId)) {
            return Rejection.UNTRUSTED_SERIALIZER;
        }

        if (hasData(result)) {
            return Rejection.RESULT_HAS_DATA;
        }

        for (Ingredient ing : recipe.getIngredients()) {
            if (ing.isEmpty()) continue;
            // Forge's NBT and partial-NBT ingredients list the stacks they
            // accept with the required tag attached, so this catches them
            // without excluding harmless compound/intersection ingredients.
            for (ItemStack stack : ing.getItems()) {
                if (hasData(stack)) {
                    return Rejection.INGREDIENT_HAS_DATA;
                }
            }
        }

        return null;
    }

    private boolean isTrustedSerializer(ResourceLocation serializerId) {
        if (serializerId == null) {
            // Unregistered serializer: nothing we can vouch for.
            return false;
        }
        return VANILLA_SERIALIZERS.contains(serializerId)
            || IdPatterns.matchesAny(trustedSerializers, serializerId);
    }

    /** Registry id of {@code recipe}'s serializer, or null if it can't be resolved. */
    public static ResourceLocation serializerId(Recipe<?> recipe) {
        try {
            RecipeSerializer<?> serializer = recipe.getSerializer();
            return serializer == null ? null : ForgeRegistries.RECIPE_SERIALIZERS.getKey(serializer);
        } catch (Throwable t) {
            Fabricate.LOGGER.debug("[FAB-planner] could not resolve serializer for recipe {}", recipe.getId(), t);
            return null;
        }
    }
}
