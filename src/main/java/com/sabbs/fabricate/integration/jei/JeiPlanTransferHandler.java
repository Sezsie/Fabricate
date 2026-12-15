package com.sabbs.fabricate.integration.jei;

import com.sabbs.fabricate.Fabricate;
import com.sabbs.fabricate.ModConfig;
import com.mojang.datafixers.util.Either;
import com.sabbs.fabricate.client.ClientPlanPreview;
import com.sabbs.fabricate.client.ItemRowTooltip;
import com.sabbs.fabricate.client.PlanSummary;
import com.sabbs.fabricate.network.NetworkHandler;
import com.sabbs.fabricate.network.PlannerCraftPacket;
import com.sabbs.fabricate.planner.CraftPlan;
import mezz.jei.api.constants.RecipeTypes;
import mezz.jei.api.gui.ingredient.IRecipeSlotsView;
import mezz.jei.api.recipe.RecipeType;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandler;
import mezz.jei.api.recipe.transfer.IRecipeTransferHandlerHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingRecipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * JEI's "+" button on a crafting recipe, routed through Fabricate's planner. The JEI counterpart
 * of EMI's {@code EmiRecipeFillButtonMixin} + {@code EmiRecipeFillerMixin}.
 *
 * <p>When {@link ClientPlanPreview} finds a plan whose last step is the shown recipe, the button is
 * enabled with a green highlight, and its tooltip says what the craft takes from the inventory, the
 * tools that come back and the leftovers. Clicking sends a {@link PlannerCraftPacket} for one
 * result (shift: a stack) with the recipe's id, so the server crafts with that recipe.
 *
 * <p>With no plan, with a plan that is only this recipe crafted from items already carried (no
 * intermediate crafts) and that JEI can fill itself, or with click-to-craft switched off, JEI's own
 * handler for the menu takes over, so the button moves items into the grid exactly as it does
 * without Fabricate. The server may still find a plan the client can't see (it also counts
 * backpack contents); the ingredient list's craft click reaches that one.
 *
 * <p>Registered for the vanilla crafting table and the inventory's 2x2 grid, replacing JEI's
 * handlers there. JEI looks transfer handlers up by the open menu's exact class, so modded
 * crafting screens keep their own handlers.
 */
public final class JeiPlanTransferHandler<C extends AbstractContainerMenu>
    implements IRecipeTransferHandler<C, CraftingRecipe> {

    /** Button tint while Fabricate can craft the shown recipe (translucent green). */
    private static final int PLAN_HIGHLIGHT = 0x8040C040;

    private final Class<? extends C> containerClass;
    private final MenuType<C> menuType;
    private final IRecipeTransferHandler<C, CraftingRecipe> fallback;
    private final IRecipeTransferHandlerHelper helper;

    /**
     * @param menuType null for menus without a registered type (the player inventory)
     * @param fallback JEI's own handler for this menu, used when Fabricate has no plan
     */
    public JeiPlanTransferHandler(Class<? extends C> containerClass, MenuType<C> menuType,
                                  IRecipeTransferHandler<C, CraftingRecipe> fallback,
                                  IRecipeTransferHandlerHelper helper) {
        this.containerClass = containerClass;
        this.menuType = menuType;
        this.fallback = fallback;
        this.helper = helper;
    }

    @Override
    public Class<? extends C> getContainerClass() {
        return containerClass;
    }

    @Override
    public Optional<MenuType<C>> getMenuType() {
        return Optional.ofNullable(menuType);
    }

    @Override
    public RecipeType<CraftingRecipe> getRecipeType() {
        return RecipeTypes.CRAFTING;
    }

    @Override
    public IRecipeTransferError transferRecipe(C container, CraftingRecipe recipe, IRecipeSlotsView slots,
                                               Player player, boolean maxTransfer, boolean doTransfer) {
        if (!ModConfig.CLIENT_ENABLED.get()) {
            return useFallback(container, recipe, slots, player, maxTransfer, doTransfer);
        }

        Optional<CraftPlan> plan = ClientPlanPreview.planFor(recipe);
        Item target = ClientPlanPreview.resultOf(recipe);
        if (plan.isEmpty() || target == null) {
            return useFallback(container, recipe, slots, player, maxTransfer, doTransfer);
        }

        // The plan is just this recipe from items already carried: JEI's own button (look and
        // fill) does exactly that, so leave it to JEI. Only when JEI can actually fill it, though:
        // Fabricate also counts the offhand, which JEI's grid fill can't reach.
        if (ClientPlanPreview.isJustRecipe(plan.get(), recipe)
            && fallbackCanFill(container, recipe, slots, player, maxTransfer)) {
            return useFallback(container, recipe, slots, player, maxTransfer, doTransfer);
        }

        if (!doTransfer) {
            return new PlanReady(tooltip(PlanSummary.of(plan.get())));
        }

        if (JeiSidebarHandler.isClientClickOnCooldown()) {
            // Not COSMETIC, so JEI treats the click as not done and keeps the recipe screen open.
            return helper.createUserErrorWithTooltip(Component.literal("Crafting too fast, try again."));
        }

        int qty = maxTransfer ? Math.max(1, target.getDefaultInstance().getMaxStackSize()) : 1;
        boolean upToMode = ModConfig.CRAFT_MODE.get() == ModConfig.CraftMode.UP_TO;
        Fabricate.LOGGER.debug("[FAB-JEI] transfer -> PlannerCraftPacket({}x {}, upToMode={}, recipe={})",
            qty, target, upToMode, recipe.getId());
        NetworkHandler.sendToServer(new PlannerCraftPacket(target, qty, false, upToMode, recipe.getId()));
        JeiSidebarHandler.markClientClickAccepted();
        return null;
    }

    /** True when JEI's own handler could fill this recipe now. Asks without moving anything. */
    private boolean fallbackCanFill(C container, CraftingRecipe recipe, IRecipeSlotsView slots,
                                    Player player, boolean maxTransfer) {
        if (fallback == null) return false;
        IRecipeTransferError error = fallback.transferRecipe(container, recipe, slots, player, maxTransfer, false);
        return error == null || error.getType() == IRecipeTransferError.Type.COSMETIC;
    }

    private IRecipeTransferError useFallback(C container, CraftingRecipe recipe, IRecipeSlotsView slots,
                                             Player player, boolean maxTransfer, boolean doTransfer) {
        if (fallback != null) {
            return fallback.transferRecipe(container, recipe, slots, player, maxTransfer, doTransfer);
        }
        return helper.createUserErrorWithTooltip(Component.literal("Not enough ingredients"));
    }

    /**
     * The plan as tooltip lines: a label, then a row of item icons with counts, for what is used
     * up, the tools that come back, and the leftovers. Each element is text or an
     * {@link ItemRowTooltip}.
     */
    private static List<Either<Component, TooltipComponent>> tooltip(PlanSummary summary) {
        List<Either<Component, TooltipComponent>> lines = new ArrayList<>();
        lines.add(Either.left(PlanSummary.title().copy().withStyle(ChatFormatting.GREEN)));
        addRow(lines, "Uses:", summary.consumed());
        addRow(lines, "Tools (given back worn):", summary.tools());
        addRow(lines, "Leftovers:", summary.leftovers());
        lines.add(Either.left(Component.literal("Shift-click to craft a stack.").withStyle(ChatFormatting.DARK_GRAY)));
        return lines;
    }

    private static void addRow(List<Either<Component, TooltipComponent>> lines, String label, List<ItemStack> stacks) {
        if (stacks.isEmpty()) return;
        lines.add(Either.left(Component.literal(label).withStyle(ChatFormatting.GRAY)));
        lines.add(Either.right(new ItemRowTooltip(stacks)));
    }

    /** "Transfer allowed": keeps the button enabled, tinted green, with the plan as its tooltip. */
    private record PlanReady(List<Either<Component, TooltipComponent>> lines) implements IRecipeTransferError {
        @Override
        public Type getType() {
            return Type.COSMETIC;
        }

        @Override
        public int getButtonHighlightColor() {
            return PLAN_HIGHLIGHT;
        }

        @Override
        public void getTooltip(mezz.jei.api.gui.builder.ITooltipBuilder tooltip) {
            for (Either<Component, TooltipComponent> line : lines) {
                line.ifLeft(tooltip::add).ifRight(tooltip::add);
            }
        }
    }
}
