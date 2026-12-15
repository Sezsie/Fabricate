package com.sabbs.fabricate.integration.jei;

import com.sabbs.fabricate.Fabricate;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.RecipeTypes;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandler;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandlerHelper;
import mezz.jei.api.registration.IAdvancedRegistration;
import mezz.jei.api.registration.IRecipeTransferRegistration;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.crafting.CraftingRecipe;

import java.util.ArrayList;
import java.util.List;

/**
 * JEI plugin. Mirrors the EMI integration's recipe-view features:
 * <ul>
 *   <li>{@link JeiPlanDecorator}: crafting recipes alternate between JEI's normal view and
 *       Fabricate's plan for that recipe.</li>
 *   <li>{@link JeiPlanTransferHandler}: the "+" button crafts through the planner, with the plan
 *       in its tooltip, in the crafting table and the inventory grid.</li>
 * </ul>
 * Ingredient-list clicks are handled by {@link JeiSidebarHandler}. The plugin also sweeps up
 * legacy Fabricate / TruePolymorph synthetic recipes that may linger in a save from a pre-rewrite
 * version of the mod.
 *
 * <p>Suppresses itself entirely when EMI is present: EMI can load JEI plugins, and EMI's own
 * integration already covers all of this.
 */
@JeiPlugin
public class FabricateJeiPlugin implements IModPlugin {

    private static volatile IJeiRuntime runtime;

    public static IJeiRuntime getRuntime() {
        return runtime;
    }

    private static boolean suppressed() {
        return net.minecraftforge.fml.ModList.get().isLoaded("emi");
    }

    @Override
    public ResourceLocation getPluginUid() {
        return new ResourceLocation(Fabricate.MOD_ID, "jei_plugin");
    }

    @Override
    public void registerRecipeTransferHandlers(IRecipeTransferRegistration registration) {
        if (suppressed()) return;
        IRecipeTransferHandlerHelper helper = registration.getTransferHelper();

        // Crafting table. The fallback is the same handler JEI registers for it.
        IRecipeTransferHandler<CraftingMenu, CraftingRecipe> table = helper.createUnregisteredRecipeTransferHandler(
            helper.createBasicRecipeTransferInfo(CraftingMenu.class, MenuType.CRAFTING, RecipeTypes.CRAFTING, 1, 9, 10, 36));
        registration.addRecipeTransferHandler(
            new JeiPlanTransferHandler<>(CraftingMenu.class, MenuType.CRAFTING, table, helper), RecipeTypes.CRAFTING);

        // Inventory 2x2 grid. Registered after JEI's vanilla plugin, so this replaces its handler.
        registration.addRecipeTransferHandler(
            new JeiPlanTransferHandler<>(InventoryMenu.class, null, inventoryFallback(helper), helper),
            RecipeTypes.CRAFTING);
    }

    @Override
    public void registerAdvanced(IAdvancedRegistration registration) {
        if (suppressed()) return;
        registration.addRecipeCategoryDecorator(RecipeTypes.CRAFTING, new JeiPlanDecorator());
    }

    /**
     * JEI's own inventory-grid handler, which knows a 3x3 recipe can't go in the 2x2 grid. It's
     * an internal class, so it's looked up by name; if that ever fails, a basic handler for the
     * four grid slots stands in.
     */
    @SuppressWarnings("unchecked")
    private static IRecipeTransferHandler<InventoryMenu, CraftingRecipe> inventoryFallback(IRecipeTransferHandlerHelper helper) {
        try {
            Object handler = Class.forName("mezz.jei.library.transfer.PlayerRecipeTransferHandler")
                .getConstructor(IRecipeTransferHandlerHelper.class)
                .newInstance(helper);
            return (IRecipeTransferHandler<InventoryMenu, CraftingRecipe>) handler;
        } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
            Fabricate.LOGGER.warn("[FAB-JEI] JEI's inventory transfer handler not found ({}); using a basic one", e.toString());
            return helper.createUnregisteredRecipeTransferHandler(
                helper.createBasicRecipeTransferInfo(InventoryMenu.class, null, RecipeTypes.CRAFTING, 1, 4, 9, 36));
        }
    }

    @Override
    public void onRuntimeAvailable(IJeiRuntime jeiRuntime) {
        if (suppressed()) return;
        runtime = jeiRuntime;
        applyRuntimeFilters(jeiRuntime);
    }

    @Override
    public void onRuntimeUnavailable() {
        if (suppressed()) return;
        runtime = null;
    }

    private static void applyRuntimeFilters(IJeiRuntime jeiRuntime) {
        var mc = Minecraft.getInstance();
        if (mc.getConnection() == null) return;
        var rm = mc.getConnection().getRecipeManager();

        List<CraftingRecipe> toHide = new ArrayList<>();
        for (CraftingRecipe r : rm.getAllRecipesFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING)) {
            ResourceLocation id = r.getId();
            if (id == null) continue;
            String ns = id.getNamespace();
            if (com.sabbs.fabricate.ClientEvents.LEGACY_NAMESPACE.equals(ns)
                || Fabricate.MOD_ID.equals(ns)) {
                toHide.add(r);
            }
        }
        if (toHide.isEmpty()) return;
        try {
            jeiRuntime.getRecipeManager().hideRecipes(RecipeTypes.CRAFTING, toHide);
            Fabricate.LOGGER.info("[FAB-JEI] hid {} legacy synthetic recipes", toHide.size());
        } catch (Throwable t) {
            Fabricate.LOGGER.warn("[FAB-JEI] hideRecipes failed: {}", t.toString());
        }
    }
}
