package com.sabbs.fabricate.integration.emi;

import com.sabbs.fabricate.client.ClientPlanPreview;
import com.sabbs.fabricate.client.PlanSummary;
import com.sabbs.fabricate.planner.CraftPlan;
import dev.emi.emi.api.recipe.EmiCraftingRecipe;
import dev.emi.emi.api.recipe.EmiRecipe;
import dev.emi.emi.api.recipe.EmiRecipeCategory;
import dev.emi.emi.api.render.EmiTooltipComponents;
import dev.emi.emi.api.stack.EmiIngredient;
import dev.emi.emi.api.stack.EmiStack;
import dev.emi.emi.api.widget.Bounds;
import dev.emi.emi.api.widget.SlotWidget;
import dev.emi.emi.api.widget.Widget;
import dev.emi.emi.api.widget.WidgetHolder;
import dev.emi.emi.recipe.EmiShapedRecipe;
import dev.emi.emi.recipe.EmiShapelessRecipe;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Replaces one vanilla shaped or shapeless crafting recipe in EMI's view.
 *
 * <p>Both halves are drawn by EMI's own crafting code, so they look like EMI's default view:
 * <ul>
 *   <li><b>Default</b>: EMI's {@link EmiShapedRecipe} / {@link EmiShapelessRecipe} for the vanilla
 *       recipe, drawn exactly as EMI draws it.</li>
 *   <li><b>Plan</b>: EMI's {@link EmiCraftingRecipe} with what Fabricate would take from the
 *       player's inventory to make one result <em>with this recipe as the last step</em>. Those
 *       are raw materials for the whole chain, not a shape, so the grid is shapeless and framed in
 *       green. With more than nine kinds, the last cell cycles through the rest.</li>
 * </ul>
 * With no plan, the default is drawn directly. With a plan, the two halves alternate every
 * {@link AlternatingWidget#PERIOD_MS} milliseconds, pausing while the mouse is over the recipe.
 * The plan's output tooltip lists what is used, the tools that come back, and the leftovers.
 *
 * <p>{@link #getInputs}, {@link #getOutputs} and the dimensions come from the vanilla recipe and
 * never change, since EMI indexes them once when recipes load. The id lives in the
 * {@code fabricate_plan} namespace, not {@code fabricate}, because the plugin deletes everything
 * in the {@code fabricate} namespace on reload. Its path starts with "/", which marks it as
 * synthetic for EMI.
 */
public final class PlanRecipe implements EmiRecipe {

    /** EMI's crafting grid: 3x3 slots of 18px at the frame's origin. */
    static final int GRID_SIZE = 54;
    /** Frame color marking the plan half. */
    private static final int PLAN_FRAME_COLOR = 0xFF3FAF4F;

    private final Recipe<?> backing;
    private final Item target;
    private final EmiRecipe defaultRecipe;
    private final ResourceLocation id;

    public PlanRecipe(Recipe<?> backing, Item target) {
        this.backing = backing;
        this.target = target;
        this.defaultRecipe = backing instanceof ShapedRecipe s
            ? new EmiShapedRecipe(s)
            : new EmiShapelessRecipe((ShapelessRecipe) backing);
        ResourceLocation rid = backing.getId();
        this.id = new ResourceLocation("fabricate_plan", "/" + rid.getNamespace() + "/" + rid.getPath());
    }

    /** True for the recipes this class replaces: shaped and shapeless crafting recipes. */
    public static boolean replaces(Recipe<?> recipe) {
        return recipe instanceof ShapedRecipe || recipe instanceof ShapelessRecipe;
    }

    public Item target() {
        return target;
    }

    @Override
    public EmiRecipeCategory getCategory() {
        return defaultRecipe.getCategory();
    }

    @Override
    public ResourceLocation getId() {
        return id;
    }

    @Override
    public Recipe<?> getBackingRecipe() {
        return backing;
    }

    @Override
    public List<EmiIngredient> getInputs() {
        return defaultRecipe.getInputs();
    }

    /** The vanilla recipe's outputs. Fixed: EMI indexes outputs once, when recipes load. */
    @Override
    public List<EmiStack> getOutputs() {
        return defaultRecipe.getOutputs();
    }

    @Override
    public int getDisplayWidth() {
        return defaultRecipe.getDisplayWidth();
    }

    @Override
    public int getDisplayHeight() {
        return defaultRecipe.getDisplayHeight();
    }

    @Override
    public boolean supportsRecipeTree() {
        return defaultRecipe.supportsRecipeTree();
    }

    @Override
    public void addWidgets(WidgetHolder widgets) {
        int width = getDisplayWidth();
        int height = getDisplayHeight();

        Collector defaults = new Collector(width, height);
        defaultRecipe.addWidgets(defaults);
        claimSlots(defaults.children);

        Optional<CraftPlan> plan = ClientPlanPreview.planFor(backing);
        if (plan.isEmpty() || plan.get().baseCost().isEmpty()) {
            // No plan: EMI's own default, with nothing extra.
            for (Widget w : defaults.children) widgets.add(w);
            return;
        }

        PlanSummary summary = PlanSummary.of(plan.get());
        Collector planned = new Collector(width, height);
        EmiStack output = EmiStack.of(target);
        new EmiCraftingRecipe(gridIngredients(summary), output, id, true).addWidgets(planned);
        claimSlots(planned.children);
        for (Widget w : planned.children) {
            if (w instanceof SlotWidget slot && slot.getStack() == output) {
                describePlan(slot, summary);
            }
        }
        planned.add(new FrameWidget(GRID_SIZE, GRID_SIZE, PLAN_FRAME_COLOR));

        widgets.add(new AlternatingWidget(defaults.children, planned.children, width, height));
    }

    /**
     * Point every slot's recipe context at this recipe. EMI's inner recipes set themselves, but
     * they aren't registered (this recipe replaced them), so favoriting or picking a default
     * recipe from a slot would otherwise refer to a recipe EMI can't find.
     */
    private void claimSlots(List<Widget> children) {
        for (Widget w : children) {
            if (w instanceof SlotWidget slot && slot.getRecipe() != null) {
                slot.recipeContext(this);
            }
        }
    }

    /** The plan's output tooltip: what is used, tools that come back, leftovers. */
    private static void describePlan(SlotWidget slot, PlanSummary summary) {
        slot.appendTooltip(PlanSummary.title().copy().withStyle(ChatFormatting.GREEN));
        appendRow(slot, "Uses:", summary.consumed());
        appendRow(slot, "Tools (given back worn):", summary.tools());
        appendRow(slot, "Leftovers:", summary.leftovers());
    }

    /** A gray label, then the stacks as a row of icons with counts. Nothing when empty. */
    private static void appendRow(SlotWidget slot, String label, List<ItemStack> stacks) {
        if (stacks.isEmpty()) return;
        slot.appendTooltip(Component.literal(label).withStyle(ChatFormatting.GRAY));
        List<EmiStack> icons = stacks.stream().map(EmiStack::of).toList();
        slot.appendTooltip(() -> EmiTooltipComponents.getIngredientTooltipComponent(icons));
    }

    /** One ingredient per grid cell; a cell holding several stacks cycles through them. */
    private static List<EmiIngredient> gridIngredients(PlanSummary summary) {
        List<EmiIngredient> out = new ArrayList<>();
        for (List<ItemStack> cell : summary.gridCells()) {
            if (cell.size() == 1) {
                out.add(EmiStack.of(cell.get(0)));
            } else {
                out.add(EmiIngredient.of(cell.stream().map(EmiStack::of).toList()));
            }
        }
        return out;
    }

    /** Collects the widgets EMI adds to a holder, so the two halves can be toggled. */
    static final class Collector implements WidgetHolder {
        final List<Widget> children = new ArrayList<>();
        private final int width;
        private final int height;

        Collector(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public int getWidth() {
            return width;
        }

        @Override
        public int getHeight() {
            return height;
        }

        @Override
        public <T extends Widget> T add(T widget) {
            children.add(widget);
            return widget;
        }
    }

    /** A 1px outline around the grid, marking the plan half. Draws nothing else. */
    static final class FrameWidget extends Widget {
        private final Bounds bounds;
        private final int color;

        FrameWidget(int width, int height, int color) {
            this.bounds = new Bounds(0, 0, width, height);
            this.color = color;
        }

        @Override
        public Bounds getBounds() {
            return bounds;
        }

        @Override
        public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
            graphics.renderOutline(0, 0, bounds.width(), bounds.height(), color);
        }
    }
}
