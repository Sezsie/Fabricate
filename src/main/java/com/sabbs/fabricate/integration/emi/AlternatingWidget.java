package com.sabbs.fabricate.integration.emi;

import dev.emi.emi.api.widget.Bounds;
import dev.emi.emi.api.widget.Widget;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;

import java.util.Collections;
import java.util.List;

/**
 * Shows one of two recipe layouts at a time, switching every {@link #PERIOD_MS} milliseconds.
 *
 * <p>Both layouts are EMI widgets built in the same frame, so their positions are relative to the
 * same origin. Only the active layout is drawn, and only the active layout receives clicks,
 * key presses and tooltips. If one layout is empty, the other stays on screen and nothing switches.
 *
 * <p>While the mouse is over the recipe the layout on screen stays put, so a tooltip being read
 * doesn't change or vanish under the cursor. Switching resumes when the mouse leaves.
 */
public final class AlternatingWidget extends Widget {

    /** How long each layout stays on screen before the other takes its place. */
    public static final long PERIOD_MS = 2500L;

    private final List<Widget> first;
    private final List<Widget> second;
    private final Bounds bounds;

    /** The layout held while hovered, or null when the timer decides. */
    private List<Widget> held;

    public AlternatingWidget(List<Widget> first, List<Widget> second, int width, int height) {
        this.first = List.copyOf(first);
        this.second = List.copyOf(second);
        this.bounds = new Bounds(0, 0, width, height);
    }

    /** The layout that is on screen now. */
    List<Widget> active() {
        if (first.isEmpty()) return second;
        if (second.isEmpty()) return first;
        if (held != null) return held;
        long phase = (System.currentTimeMillis() / PERIOD_MS) % 2;
        return phase == 0 ? first : second;
    }

    @Override
    public Bounds getBounds() {
        return bounds;
    }

    @Override
    public void render(GuiGraphics graphics, int mouseX, int mouseY, float delta) {
        if (bounds.contains(mouseX, mouseY)) {
            if (held == null) held = active();
        } else {
            held = null;
        }
        for (Widget w : active()) {
            w.render(graphics, mouseX, mouseY, delta);
        }
    }

    @Override
    public List<ClientTooltipComponent> getTooltip(int mouseX, int mouseY) {
        for (Widget w : active()) {
            if (w.getBounds().contains(mouseX, mouseY)) {
                List<ClientTooltipComponent> tip = w.getTooltip(mouseX, mouseY);
                if (tip != null && !tip.isEmpty()) return tip;
            }
        }
        return Collections.emptyList();
    }

    @Override
    public boolean mouseClicked(int mouseX, int mouseY, int button) {
        for (Widget w : active()) {
            if (w.getBounds().contains(mouseX, mouseY) && w.mouseClicked(mouseX, mouseY, button)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        for (Widget w : active()) {
            if (w.keyPressed(keyCode, scanCode, modifiers)) return true;
        }
        return false;
    }
}
