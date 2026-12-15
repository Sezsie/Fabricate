package com.sabbs.fabricate.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.event.RegisterClientTooltipComponentFactoriesEvent;

import java.util.List;

/**
 * A tooltip line of item icons with their counts, like the ingredient rows in EMI's tooltips.
 *
 * <p>Plain Minecraft/Forge tooltip machinery: {@link ItemRowTooltip} is the data half, which any
 * tooltip that accepts a {@link TooltipComponent} can carry (JEI's tooltip builder does).
 * {@link Renderer} is the drawing half, which Forge finds through the factory registered in
 * {@link #registerFactory}. Wraps after {@link #PER_ROW} icons.
 */
public record ItemRowTooltip(List<ItemStack> stacks) implements TooltipComponent {

    /** Icons per row before wrapping. */
    public static final int PER_ROW = 9;
    private static final int CELL = 18;

    public ItemRowTooltip {
        stacks = List.copyOf(stacks);
    }

    /** Mod-bus listener; client only. Tells Forge how to draw an {@link ItemRowTooltip}. */
    public static void registerFactory(RegisterClientTooltipComponentFactoriesEvent event) {
        event.register(ItemRowTooltip.class, Renderer::new);
    }

    /** Draws the icons in rows of {@link #PER_ROW}, each with its count in the corner. */
    public static final class Renderer implements ClientTooltipComponent {
        private final List<ItemStack> stacks;

        Renderer(ItemRowTooltip data) {
            this.stacks = data.stacks();
        }

        private int rows() {
            return (stacks.size() + PER_ROW - 1) / PER_ROW;
        }

        @Override
        public int getHeight() {
            return rows() * CELL + 2;
        }

        @Override
        public int getWidth(Font font) {
            return Math.min(stacks.size(), PER_ROW) * CELL;
        }

        @Override
        public void renderImage(Font font, int x, int y, GuiGraphics graphics) {
            for (int i = 0; i < stacks.size(); i++) {
                int sx = x + (i % PER_ROW) * CELL + 1;
                int sy = y + (i / PER_ROW) * CELL + 1;
                ItemStack stack = stacks.get(i);
                graphics.renderItem(stack, sx, sy);
                graphics.renderItemDecorations(font, stack, sx, sy);
            }
        }
    }
}
