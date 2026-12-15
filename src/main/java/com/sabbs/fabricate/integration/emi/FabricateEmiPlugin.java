package com.sabbs.fabricate.integration.emi;

import com.sabbs.fabricate.Fabricate;
import dev.emi.emi.api.EmiEntrypoint;
import dev.emi.emi.api.EmiPlugin;
import dev.emi.emi.api.EmiRegistry;
import net.minecraft.resources.ResourceLocation;

/**
 * EMI integration. Registered by EMI via {@code @EmiEntrypoint}.
 *
 * <p>Vanilla shaped and shapeless crafting recipes are swapped for
 * {@link PlanRecipe}s, which draw EMI's normal view alternating with
 * Fabricate's plan for that recipe. Sidebar clicks are intercepted by
 * {@link com.sabbs.fabricate.mixin.EmiScreenManagerMixin} and crafting-recipe
 * "+" clicks by {@link com.sabbs.fabricate.mixin.EmiRecipeFillerMixin}, both
 * of which dispatch a {@link com.sabbs.fabricate.network.PlannerCraftPacket}
 * to the server. EMI's recipe tree is left as EMI builds it.
 *
 * <p>The plugin also sweeps up legacy entries that may linger in a save from
 * a pre-rewrite version of the mod.
 */
@EmiEntrypoint
public class FabricateEmiPlugin implements EmiPlugin {

    @Override
    public void register(EmiRegistry registry) {
        // Legacy cleanup: nuke any leftover Fabricate/TruePolymorph synthetic
        // recipes that may have been injected by a pre-rewrite version of the
        // mod. No-op on a fresh world.
        registry.removeRecipes(r -> {
            ResourceLocation id = r.getId();
            if (id == null) return false;
            return Fabricate.MOD_ID.equals(id.getNamespace())
                || com.sabbs.fabricate.ClientEvents.LEGACY_NAMESPACE.equals(id.getNamespace());
        });

        // Replace EMI's vanilla crafting entries with planner entries. Each PlanRecipe shows the
        // recipe's own ingredients (default) alternating with the plan, in the same frame.
        registry.removeRecipes(r -> !(r instanceof PlanRecipe)
            && r.getCategory() == dev.emi.emi.api.recipe.VanillaEmiRecipeCategories.CRAFTING
            && r.getBackingRecipe() != null
            && PlanRecipe.replaces(r.getBackingRecipe()));

        registry.addDeferredRecipes(consumer -> {
            net.minecraft.client.multiplayer.ClientLevel level = net.minecraft.client.Minecraft.getInstance().level;
            if (level == null) return;
            for (net.minecraft.world.item.crafting.Recipe<?> recipe : level.getRecipeManager()
                    .getAllRecipesFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING)) {
                if (!PlanRecipe.replaces(recipe)) continue;
                net.minecraft.world.item.ItemStack result = recipe.getResultItem(level.registryAccess());
                if (result.isEmpty()) continue;
                consumer.accept(new PlanRecipe(recipe, result.getItem()));
            }
        });
    }
}
