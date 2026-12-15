package com.sabbs.fabricate;

import net.minecraftforge.common.ForgeConfigSpec;

import java.util.List;

/**
 * Mod configuration.
 *
 * <p>Client spec: the master opt-out toggle, failure-overlay placement, craft
 * mode, and click behavior.
 *
 * <p>Server spec: what the planner may source from (backpacks), which stacks
 * are protected from being consumed, and the pack-maker controls (craft and
 * recipe blacklists, trusted recipe serializers, max craft depth). Any server
 * config change invalidates the cached recipe graph so it takes effect without
 * a restart.
 */
public class ModConfig {

    public static final ForgeConfigSpec CLIENT_SPEC;

    public static final ForgeConfigSpec SERVER_SPEC;

    /**
     * Server-side toggle: when true, items inside any Sophisticated Backpack the
     * player can reach (carried anywhere in the inventory, or worn in a Curios
     * slot) count as available crafting materials (and may be consumed) in
     * addition to the player's inventory. The backpack does not need to be open.
     *
     * <p>This is a server config because it changes what the planner is
     * allowed to source from. The recipe-viewer mixins don't need to know
     * about it; the server reads it directly when building the material pool.
     */
    public static final ForgeConfigSpec.BooleanValue INCLUDE_BACKPACK_INVENTORY;

    /**
     * Server-side toggle: when true, enchanted item stacks (including enchanted
     * books) are never consumed by click-to-craft and never broken. Instead of
     * eating your enchanted gear, the planner crafts a fresh item from base
     * materials (or reports what's missing if it can't). As a last resort an
     * enchanted reusable tool may be borrowed for a tool slot and worn, but
     * never below 1 durability.
     *
     * <p>This is a server config because it changes what the planner is
     * allowed to source from, exactly like {@link #INCLUDE_BACKPACK_INVENTORY}.
     * The actual rule lives in {@link ItemProtection}.
     */
    public static final ForgeConfigSpec.BooleanValue PROTECT_ENCHANTED_ITEMS;

    /** Server-side toggle: renamed (anvil-named) stacks are never consumed. See {@link ItemProtection}. */
    public static final ForgeConfigSpec.BooleanValue PROTECT_RENAMED_ITEMS;

    /**
     * Server-side toggle: stacks carrying item data beyond plain durability
     * (potion type, written book text, stored energy, modded state, ...) are
     * never consumed. Fabricate plans in plain items, so it cannot tell two
     * such stacks apart; protecting them is the safe default. See
     * {@link ItemProtection}. Container items (backpacks, filled shulker boxes)
     * are protected regardless of this setting.
     */
    public static final ForgeConfigSpec.BooleanValue PROTECT_ITEMS_WITH_DATA;

    /** Pack-maker control: items Fabricate will never craft, as a target or an intermediate. */
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> CRAFT_BLACKLIST;

    /** Pack-maker control: recipe ids (or whole namespaces) Fabricate will never use. */
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> RECIPE_BLACKLIST;

    /**
     * Pack-maker control: extra recipe serializer ids, beyond vanilla shaped and
     * shapeless, that Fabricate may use. See {@link com.sabbs.fabricate.planner.CraftGraph}.
     */
    public static final ForgeConfigSpec.ConfigValue<List<? extends String>> TRUSTED_RECIPE_SERIALIZERS;

    /** Pack-maker control: how many crafting steps deep a single click may chain. */
    public static final ForgeConfigSpec.IntValue MAX_CRAFT_DEPTH;

    /**
     * Client-side master switch. When false, sidebar clicks are ignored and
     * the opt-out flag is sent to the server so it rejects packets from
     * this player.
     */
    public static final ForgeConfigSpec.BooleanValue CLIENT_ENABLED;

    /**
     * Horizontal position of the failure overlay as a fraction of screen
     * width. 0.0 = left edge, 0.5 = horizontally centered, 1.0 = right
     * edge.
     */
    public static final ForgeConfigSpec.DoubleValue OVERLAY_X_FRACTION;

    /**
     * Vertical position of the failure overlay as a fraction of screen
     * height. 0.0 = top, 1.0 = bottom.
     */
    public static final ForgeConfigSpec.DoubleValue OVERLAY_Y_FRACTION;

    /**
     * Maximum width of the wrapped overlay text as a fraction of screen
     * width. Smaller = more line wrapping, narrower text column.
     */
    public static final ForgeConfigSpec.DoubleValue OVERLAY_MAX_WIDTH_FRACTION;

    /**
     * Font scale multiplier for the failure overlay. 1.0 = vanilla size,
     * 2.0 = double size, 0.5 = half size.
     */
    public static final ForgeConfigSpec.DoubleValue OVERLAY_TEXT_SCALE;

    /**
     * Where craft-failure messages are delivered: as a red overlay above
     * the active container screen, or as a chat message.
     */
    public static final ForgeConfigSpec.EnumValue<FailureDisplay> FAILURE_DISPLAY;

    /**
     * How click-to-craft requests are fulfilled server-side when the player
     * is short on materials.
     */
    public static final ForgeConfigSpec.EnumValue<CraftMode> CRAFT_MODE;

    /**
     * How a sidebar click turns into a craft. Governs whether Fabricate claims
     * plain clicks or only ones made while the craft keybind is held.
     */
    public static final ForgeConfigSpec.EnumValue<CraftClickBehavior> CRAFT_CLICK_BEHAVIOR;

    /**
     * Delivery target for craft-failure messages.
     */
    public enum FailureDisplay {
        /** Red text rendered above the active container screen. */
        OVERLAY,
        /** Normal chat message (visible from any screen, persists in chat log). */
        CHAT
    }

    /**
     * Behavior when the player can't fully complete the requested craft.
     */
    public enum CraftMode {
        /**
         * All-or-nothing: only craft when every required material is in
         * inventory. On any shortfall, refuse the craft and surface the
         * missing-ingredients message.
         */
        BATCH,
        /**
         * Best-effort: craft as far down the chain as inventory allows, then
         * report what's still missing for the original target. Useful for
         * modpack chains where some inputs come from non-crafting processes
         * (smelters, machines) - the player gets the intermediates
         * pre-assembled and only has to gather the rest.
         */
        UP_TO
    }

    /**
     * Whether a plain sidebar click crafts, or only a click made while the
     * Fabricate craft keybind is held.
     */
    public enum CraftClickBehavior {
        /**
         * Default. A plain click passes straight through to JEI/EMI and any
         * other mod (recipe view, ghost-drag into a Create item filter, a
         * Create stock request, etc.). Hold the Fabricate craft key and click
         * to craft. Nothing is consumed unless the key is held.
         */
        HOLD_KEY,
        /**
         * Legacy behavior: a plain click crafts and the click is consumed.
         * Simple, but it blocks other mods' own handling of that click.
         */
        INTERCEPT_ALL
    }

    static {
        ForgeConfigSpec.Builder clientBuilder = new ForgeConfigSpec.Builder();
        clientBuilder.comment("Client settings.").push("client");
        CLIENT_ENABLED = clientBuilder
            .comment("Turns click-to-craft on or off for you.")
            .define("enabled", true);
        clientBuilder.pop();

        clientBuilder.comment("The message shown when an item can't be crafted.",
                              "Only used when failureDisplay is OVERLAY.")
            .push("overlay");
        OVERLAY_X_FRACTION = clientBuilder
            .comment("Horizontal position. 0.0 = left edge, 0.5 = center, 1.0 = right edge.")
            .defineInRange("xFraction", 0.5, 0.0, 1.0);
        OVERLAY_Y_FRACTION = clientBuilder
            .comment("Vertical position. 0.0 = top edge, 1.0 = bottom edge.")
            .defineInRange("yFraction", 0.05, 0.0, 1.0);
        OVERLAY_MAX_WIDTH_FRACTION = clientBuilder
            .comment("Maximum text width, as a fraction of the screen width.")
            .defineInRange("maxWidthFraction", 0.20, 0.05, 1.0);
        OVERLAY_TEXT_SCALE = clientBuilder
            .comment("Text size. 1.0 is normal size. You may want to adjust",
                     "maxWidthFraction along with it.")
            .defineInRange("textScale", 1.0, 0.5, 4.0);
        FAILURE_DISPLAY = clientBuilder
            .comment("Where messages about failed crafts appear.",
                     "OVERLAY = on screen, above the menu you have open.",
                     "CHAT    = in chat.")
            .defineEnum("failureDisplay", FailureDisplay.OVERLAY);
        clientBuilder.pop();

        clientBuilder.comment("Crafting behavior.").push("crafting");
        CRAFT_MODE = clientBuilder
            .comment("What happens when you're missing materials.",
                     "BATCH = nothing is crafted unless the whole item can be made.",
                     "UP_TO = crafts every step it can, then tells you what's still",
                     "        missing. Handy when some ingredients come from",
                     "        furnaces or machines.")
            .defineEnum("craftMode", CraftMode.BATCH);
        clientBuilder.pop();

        clientBuilder.comment("Controls.").push("controls");
        CRAFT_CLICK_BEHAVIOR = clientBuilder
            .comment("How a click in the recipe viewer becomes a craft.",
                     "HOLD_KEY      = hold the craft key (Left Alt by default,",
                     "                change it under Controls) and click to craft.",
                     "                Normal clicks work as usual.",
                     "INTERCEPT_ALL = every click crafts. Other mods that use",
                     "                those clicks may stop working.")
            .defineEnum("craftClickBehavior", CraftClickBehavior.HOLD_KEY);
        clientBuilder.pop();

        CLIENT_SPEC = clientBuilder.build();

        ForgeConfigSpec.Builder serverBuilder = new ForgeConfigSpec.Builder();
        serverBuilder.comment("Where materials come from, and what's off-limits.",
                              "Protected items can still go into a recipe made to carry them",
                              "over, like upgrading a backpack, when it's clear which one you",
                              "mean (the one in your hand, or the only one you have).")
            .push("crafting");
        INCLUDE_BACKPACK_INVENTORY = serverBuilder
            .comment("Lets crafts use items from Sophisticated Backpacks you're",
                     "carrying or wearing. The backpack doesn't need to be open.")
            .define("includeBackpackInventory", true);
        PROTECT_ENCHANTED_ITEMS = serverBuilder
            .comment("Never uses up enchanted items or enchanted books. An",
                     "enchanted tool may still be used as a crafting tool if it's",
                     "the only one you have, but it will never break.")
            .define("protectEnchantedItems", true);
        PROTECT_RENAMED_ITEMS = serverBuilder
            .comment("Never uses up items you've renamed.")
            .define("protectRenamedItems", true);
        PROTECT_ITEMS_WITH_DATA = serverBuilder
            .comment("Never uses up items with special properties, such as potions,",
                     "written books, or charged and configured modded items.",
                     "Items that hold other items, like backpacks and filled",
                     "shulker boxes, are always protected.")
            .define("protectItemsWithData", true);
        serverBuilder.pop();

        serverBuilder.comment("Settings for pack makers.").push("packmaker");
        CRAFT_BLACKLIST = serverBuilder
            .comment("Items that can't be crafted with click-to-craft, either directly",
                     "or as a step toward something else. They can still be",
                     "crafted by hand. Use item ids like \"minecraft:diamond_block\",",
                     "or \"modid:*\" for everything from a mod.")
            .defineListAllowEmpty(List.of("craftBlacklist"), List::of, ModConfig::isIdPattern);
        RECIPE_BLACKLIST = serverBuilder
            .comment("Recipes click-to-craft will never use. Use recipe ids like",
                     "\"minecraft:oak_planks\", or \"modid:*\" for every recipe from a mod.")
            .defineListAllowEmpty(List.of("recipeBlacklist"), List::of, ModConfig::isIdPattern);
        TRUSTED_RECIPE_SERIALIZERS = serverBuilder
            .comment("Recipe types that can be used anywhere in a crafting chain,",
                     "beyond standard shaped and shapeless recipes. Other recipe",
                     "types, such as ones that carry data over (like upgrading a",
                     "backpack with its contents), only run as the final craft,",
                     "using your actual items. Only list types that are plain",
                     "recipes. Use serializer ids, \"modid:*\" for all of a mod's",
                     "types, or \"*\" for all types (not recommended). The server",
                     "log lists the types that aren't trusted yet.")
            .defineListAllowEmpty(List.of("trustedRecipeSerializers"), List::of, ModConfig::isIdPattern);
        MAX_CRAFT_DEPTH = serverBuilder
            .comment("The longest crafting chain one click can complete.")
            .defineInRange("maxCraftDepth", 16, 1, 64);
        serverBuilder.pop();

        SERVER_SPEC = serverBuilder.build();
    }

    /**
     * Element validator for the id-list options: "namespace:path",
     * "namespace:*", or "*".
     */
    private static boolean isIdPattern(Object o) {
        if (!(o instanceof String s)) return false;
        String t = s.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.equals("*")) return true;
        if (t.endsWith(":*")) return net.minecraft.resources.ResourceLocation.isValidNamespace(t.substring(0, t.length() - 2));
        return net.minecraft.resources.ResourceLocation.tryParse(t) != null;
    }
}
