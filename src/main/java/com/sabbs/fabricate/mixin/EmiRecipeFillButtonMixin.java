package com.sabbs.fabricate.mixin;

import java.util.List;
import java.util.Optional;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.sabbs.fabricate.ModConfig;
import com.sabbs.fabricate.integration.emi.EmiPlanFill;
import com.sabbs.fabricate.planner.CraftPlan;

import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.widget.RecipeFillButtonWidget;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;

/**
 * EMI's "+" button on a crafting recipe, matching the JEI integration's "+" (see
 * {@link EmiPlanFill}).
 *
 * <p>EMI sets the button's {@code canFill} flag and tooltip in its constructor, from its own
 * handlers. This mixin runs after that:
 * <ul>
 *   <li>No Fabricate plan, or a plan that is just this recipe from items already carried while
 *       EMI can fill it: left exactly as EMI made it.</li>
 *   <li>Otherwise: enabled, with the plan (what is used, tools that come back, leftovers) as icon
 *       rows under "Fill Recipe".</li>
 * </ul>
 * The click goes through {@link EmiRecipeFillerMixin}, which makes the same decision. The server
 * gives the final answer.
 */
@Mixin(value = RecipeFillButtonWidget.class, remap = false)
public abstract class EmiRecipeFillButtonMixin {

    @Shadow private boolean canFill;
    /** EMI's handler tooltip, shown under "Fill Recipe". When EMI can't craft, it's "Not enough ingredients". */
    @Shadow private List<ClientTooltipComponent> tooltip;

    @Inject(method = "<init>(IILdev/emi/emi/api/recipe/EmiRecipe;)V", at = @At("TAIL"), remap = false)
    private void fabricate$showPlan(int x, int y, EmiRecipe recipe, CallbackInfo ci) {
        if (!ModConfig.CLIENT_ENABLED.get()) return;
        if (!EmiPlanFill.applies(recipe)) return;

        Optional<CraftPlan> plan = EmiPlanFill.planFor(recipe);
        // canFill is EMI's own answer: its handler can fill this recipe now.
        if (!EmiPlanFill.usesFabricate(recipe, plan, canFill)) return;

        canFill = true;
        tooltip = EmiPlanFill.tooltip(plan.get());
    }
}
