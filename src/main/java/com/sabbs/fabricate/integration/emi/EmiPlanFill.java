package com.sabbs.fabricate.integration.emi;

import com.sabbs.fabricate.client.ClientPlanPreview;
import com.sabbs.fabricate.client.PlanSummary;
import com.sabbs.fabricate.planner.CraftPlan;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.VanillaEmiRecipeCategories;
import dev.emi.emi.api.recipe.handler.EmiCraftContext;
import dev.emi.emi.api.recipe.handler.EmiRecipeHandler;
import dev.emi.emi.api.render.EmiTooltipComponents;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.registry.EmiRecipeFiller;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Decides what EMI's "+" button does on a crafting recipe, the same way the JEI integration's
 * {@code JeiPlanTransferHandler} does:
 * <ul>
 *   <li><b>EMI's own fill</b> when Fabricate has no plan, or when the plan is just this recipe
 *       from items already carried (no intermediate crafts) and EMI can fill it itself. The
 *       button looks and works exactly as it does without Fabricate.</li>
 *   <li><b>Fabricate</b> otherwise: the button is enabled, its tooltip shows the plan (what is
 *       used, tools that come back, leftovers), and a click crafts through the planner.</li>
 * </ul>
 * Used by {@code EmiRecipeFillButtonMixin} (look) and {@code EmiRecipeFillerMixin} (click), so the
 * two always agree.
 */
public final class EmiPlanFill {

    private EmiPlanFill() {}

    /** Only crafting recipes: Fabricate doesn't make furnace, smithing or machine recipes. */
    public static boolean applies(EmiRecipe recipe) {
        return recipe != null && recipe.getCategory() == VanillaEmiRecipeCategories.CRAFTING
            && !recipe.getOutputs().isEmpty();
    }

    /**
     * The plan Fabricate would follow for this recipe's "+": with this recipe as the last step
     * when EMI knows the vanilla recipe behind it, else for its output item with any recipe.
     */
    public static Optional<CraftPlan> planFor(EmiRecipe recipe) {
        Recipe<?> backing = recipe.getBackingRecipe();
        if (backing != null) return ClientPlanPreview.planFor(backing);
        ItemStack output = recipe.getOutputs().get(0).getItemStack();
        return output == null || output.isEmpty() ? Optional.empty() : ClientPlanPreview.planFor(output.getItem());
    }

    /** True when {@code plan} needs Fabricate: it exists, and isn't a plain fill EMI can do itself. */
    public static boolean usesFabricate(EmiRecipe recipe, Optional<CraftPlan> plan, boolean emiCanFill) {
        if (plan.isEmpty()) return false;
        Recipe<?> backing = recipe.getBackingRecipe();
        boolean plain = backing != null && ClientPlanPreview.isJustRecipe(plan.get(), backing);
        return !(plain && emiCanFill);
    }

    /** True when EMI's own handler can fill {@code recipe} on {@code screen} right now. Moves nothing. */
    public static <T extends AbstractContainerMenu> boolean emiCanFill(EmiRecipe recipe, AbstractContainerScreen<T> screen,
                                                                      EmiCraftContext.Type type,
                                                                      EmiCraftContext.Destination dest, int amount) {
        if (screen == null) return false;
        try {
            EmiRecipeHandler<T> handler = EmiRecipeFiller.getFirstValidHandler(recipe, screen);
            if (handler == null || !handler.supportsRecipe(recipe)) return false;
            return handler.canCraft(recipe, new EmiCraftContext<>(screen, handler.getInventory(screen), type, dest, amount));
        } catch (Throwable t) {
            return false;
        }
    }

    /** The plan as button tooltip lines: rows of item icons with counts, like JEI's "+" tooltip. */
    public static List<ClientTooltipComponent> tooltip(CraftPlan plan) {
        PlanSummary summary = PlanSummary.of(plan);
        List<ClientTooltipComponent> lines = new ArrayList<>();
        lines.add(EmiTooltipComponents.of(PlanSummary.title().copy().withStyle(ChatFormatting.GREEN)));
        addRow(lines, "Uses:", summary.consumed());
        addRow(lines, "Tools (given back worn):", summary.tools());
        addRow(lines, "Leftovers:", summary.leftovers());
        return lines;
    }

    private static void addRow(List<ClientTooltipComponent> lines, String label, List<ItemStack> stacks) {
        if (stacks.isEmpty()) return;
        lines.add(EmiTooltipComponents.of(Component.literal(label).withStyle(ChatFormatting.GRAY)));
        lines.add(EmiTooltipComponents.getIngredientTooltipComponent(stacks.stream().map(EmiStack::of).toList()));
    }
}
