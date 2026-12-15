package com.sabbs.fabricate.integration.jei;

import com.sabbs.fabricate.ModConfig;
import com.sabbs.fabricate.client.ClientPlanPreview;
import com.sabbs.fabricate.client.PlanSummary;
import com.sabbs.fabricate.planner.CraftPlan;
import mezz.jei.api.gui.ingredient.IRecipeSlotsView;
import mezz.jei.api.recipe.category.IRecipeCategory;
import mezz.jei.api.recipe.category.extensions.IRecipeCategoryDecorator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;

import java.util.List;
import java.util.Optional;

/**
 * Fabricate's plan view in JEI's crafting category. The JEI counterpart of EMI's
 * {@code PlanRecipe}.
 *
 * <p>When the planner can make the recipe's result with this recipe as the last step, the grid
 * alternates every {@link #PERIOD_MS} milliseconds between JEI's normal view and the plan: what
 * the craft takes from the inventory, one stack per cell, framed in green. Those are raw materials
 * for the whole chain, not a shape. With more than nine kinds, the last cell cycles through the
 * rest. The "+" button's tooltip spells the plan out (see {@link JeiPlanTransferHandler}).
 *
 * <p>JEI's slots, and their tooltips, always belong to the recipe's own ingredients. So while
 * the mouse is over the recipe the normal view stays on screen, and hovering a slot never shows
 * one item's tooltip over another item's picture.
 */
public final class JeiPlanDecorator implements IRecipeCategoryDecorator<CraftingRecipe> {

    /** How long each view stays on screen. Same as EMI's. */
    static final long PERIOD_MS = 2500L;
    /** How long each item in an overflow cell shows. */
    private static final long CYCLE_MS = 1000L;

    /** JEI's crafting layout: 3x3 slots of 18px at the origin, the item 1px inside each slot. */
    private static final int SLOT = 18;
    private static final int GRID = SLOT * 3;
    private static final int RECIPE_WIDTH = 116;
    private static final int RECIPE_HEIGHT = 54;

    /** Vanilla slot background, used to clear a cell before drawing the plan's item. */
    private static final int SLOT_COLOR = 0xFF8B8B8B;
    private static final int PLAN_FRAME_COLOR = 0xFF3FAF4F;

    @Override
    public void draw(CraftingRecipe recipe, IRecipeCategory<CraftingRecipe> category, IRecipeSlotsView slots,
                     GuiGraphics graphics, double mouseX, double mouseY) {
        if (!ModConfig.CLIENT_ENABLED.get()) return;
        boolean hovered = mouseX >= 0 && mouseY >= 0 && mouseX < RECIPE_WIDTH && mouseY < RECIPE_HEIGHT;
        if (hovered) return;
        long now = System.currentTimeMillis();
        if ((now / PERIOD_MS) % 2 == 0) return;

        Optional<CraftPlan> plan = ClientPlanPreview.planFor(recipe);
        if (plan.isEmpty() || plan.get().baseCost().isEmpty()) return;
        List<List<ItemStack>> cells = PlanSummary.of(plan.get()).gridCells();

        Font font = Minecraft.getInstance().font;
        graphics.pose().pushPose();
        // Above the items JEI already drew in these slots.
        graphics.pose().translate(0, 0, 300);
        for (int i = 0; i < 9; i++) {
            int x = (i % 3) * SLOT + 1;
            int y = (i / 3) * SLOT + 1;
            graphics.fill(x, y, x + 16, y + 16, SLOT_COLOR);
            if (i >= cells.size()) continue;
            List<ItemStack> cell = cells.get(i);
            ItemStack stack = cell.get((int) ((now / CYCLE_MS) % cell.size()));
            graphics.renderItem(stack, x, y);
            graphics.renderItemDecorations(font, stack, x, y);
        }
        graphics.renderOutline(0, 0, GRID, GRID, PLAN_FRAME_COLOR);
        graphics.pose().popPose();
    }
}
