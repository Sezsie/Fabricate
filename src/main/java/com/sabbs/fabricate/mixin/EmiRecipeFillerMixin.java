package com.sabbs.fabricate.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.sabbs.fabricate.Fabricate;
import com.sabbs.fabricate.integration.emi.EmiCraftThrottle;
import com.sabbs.fabricate.integration.emi.EmiPlanFill;
import com.sabbs.fabricate.network.NetworkHandler;
import com.sabbs.fabricate.network.PlannerCraftPacket;

import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.handler.EmiCraftContext;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.registry.EmiRecipeFiller;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

/**
 * Intercepts EMI's recipe-fill path, the "+" button on a recipe view, and
 * routes it through the planner when Fabricate's plan needs it (see
 * {@link EmiPlanFill}): a plain fill EMI can do itself stays EMI's.
 *
 * <p>The recipe's output item and recipe id are dispatched as a
 * {@link PlannerCraftPacket}; the server makes the output with that recipe as
 * the last step, picking the intermediate steps from the player's inventory.
 * Only crafting recipes are taken over: every other category keeps EMI's own
 * fill behavior.
 *
 * <p>Client-side throttling is shared with {@link EmiScreenManagerMixin} so
 * EMI's two packet-send paths cannot bypass each other.
 */
@Mixin(value = EmiRecipeFiller.class, remap = false)
public abstract class EmiRecipeFillerMixin {

    @Inject(method = "performFill", at = @At("HEAD"), cancellable = true, remap = false)
    private static <T extends AbstractContainerMenu> void fabricate$intercept(
            EmiRecipe recipe,
            AbstractContainerScreen<T> screen,
            EmiCraftContext.Type type,
            EmiCraftContext.Destination dest,
            int amount,
            CallbackInfoReturnable<Boolean> cir) {

        if (!com.sabbs.fabricate.ModConfig.CLIENT_ENABLED.get()) return;
        // Only crafting recipes. A furnace, smithing or modded machine recipe's "+" fills that
        // screen as EMI normally would; Fabricate doesn't make those.
        if (!EmiPlanFill.applies(recipe)) return;

        // Same rule as the button (and JEI's "+"): when EMI can fill the recipe and Fabricate's
        // plan would only do the same (or there is no plan), EMI's own fill runs. With no plan and
        // no EMI fill, the request still goes to the server, which can see backpack contents and
        // explains what's missing otherwise.
        java.util.Optional<com.sabbs.fabricate.planner.CraftPlan> plan = EmiPlanFill.planFor(recipe);
        boolean emiCan = EmiPlanFill.emiCanFill(recipe, screen, type, dest, amount);
        if (emiCan && !EmiPlanFill.usesFabricate(recipe, plan, true)) return;

        EmiStack outStack = recipe.getOutputs().get(0);
        ItemStack itemStack = outStack.getItemStack();
        if (itemStack == null || itemStack.isEmpty()) return;

        if (EmiCraftThrottle.isOnCooldown()) {
            Fabricate.LOGGER.debug("[FAB-EMI] throttled performFill on {} ({}ms remaining)",
                itemStack.getItem(),
                EmiCraftThrottle.remainingMs());

            cir.setReturnValue(true);
            return;
        }

        int qty = Math.max(1, amount);
        boolean toCursor = dest == EmiCraftContext.Destination.CURSOR
            && qty == 1
            && screen != null;

        boolean upToMode =
            com.sabbs.fabricate.ModConfig.CRAFT_MODE.get() == com.sabbs.fabricate.ModConfig.CraftMode.UP_TO;

        // Craft with the recipe that was clicked, so the result matches the plan its view showed.
        net.minecraft.resources.ResourceLocation recipeId =
            recipe.getBackingRecipe() != null ? recipe.getBackingRecipe().getId() : null;

        Fabricate.LOGGER.debug("[FAB-EMI] performFill -> PlannerCraftPacket({}x {}, toCursor={}, upToMode={}, recipe={})",
            qty, itemStack.getItem(), toCursor, upToMode, recipeId);

        NetworkHandler.sendToServer(new PlannerCraftPacket(itemStack.getItem(), qty, toCursor, upToMode, recipeId));
        EmiCraftThrottle.markAccepted();

        cir.setReturnValue(true);
    }
}