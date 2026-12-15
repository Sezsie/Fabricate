package com.sabbs.fabricate.planner;

import com.sabbs.fabricate.Fabricate;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The single entry point for planner-driven crafting. Wraps {@link CraftGraph},
 * {@link CraftPlanner}, and {@link Reachability} so callers (debug commands,
 * EMI/JEI integrations, network handlers) all go through the same code path.
 *
 * <p>State: one cached {@link CraftGraph} per {@link MinecraftServer}. The
 * graph is rebuilt automatically when the server identity changes. Datapack
 * reloads keep the same server instance, so reload handling should call
 * {@link #invalidate()}.
 */
public final class PlannerService {

    private static volatile CraftGraph cachedGraph;
    private static volatile MinecraftServer cachedGraphServer;

    private PlannerService() {}

    public record ExecuteResult(boolean ok, String reason, CraftPlan plan) {
        public static ExecuteResult fail(String reason) {
            return new ExecuteResult(false, reason, null);
        }

        public static ExecuteResult ok(CraftPlan p) {
            return new ExecuteResult(true, null, p);
        }
    }

    public record FailureFeedback(Component title, Component detail) {}

    /** Build-or-reuse the graph for {@code server}. */
    public static synchronized CraftGraph getGraph(MinecraftServer server) {
        if (cachedGraph != null && cachedGraphServer == server) {
            return cachedGraph;
        }

        long t0 = System.nanoTime();
        CraftGraph g = CraftGraph.build(server.getRecipeManager(), server.registryAccess());
        long ms = (System.nanoTime() - t0) / 1_000_000;

        Fabricate.LOGGER.info(
            "[FAB-planner] built CraftGraph: {} edges, {} output items, {} input items ({}ms)",
            g.edgeCount(),
            g.outputItemCount(),
            g.inputItemCount(),
            ms
        );

        cachedGraph = g;
        cachedGraphServer = server;
        return g;
    }

    /** Force the next {@link #getGraph} call to rebuild. Call on datapack reload. */
    public static synchronized void invalidate() {
        cachedGraph = null;
        cachedGraphServer = null;
    }

    /** Compute a {@link CraftPlan} for {@code target} from the player's inventory. */
    public static Optional<CraftPlan> plan(ServerPlayer player, Item target, int qty) {
        return plan(player, target, qty, null);
    }

    /**
     * Like {@link #plan(ServerPlayer, Item, int)}, but when {@code recipeId} is not null only that
     * recipe may make the target itself (the player picked it in the recipe viewer).
     * Intermediates may still use any recipe.
     */
    public static Optional<CraftPlan> plan(ServerPlayer player, Item target, int qty, ResourceLocation recipeId) {
        Map<Item, Integer> inv = buildMaterialMap(player);
        Map<Item, Integer> protectedTools = buildProtectedReusableTools(player);
        boolean has3x3 = CraftingGridRegistry.has3x3Access(player);

        // Per-call detail (full inventory dump) at debug so the live log isn't
        // flooded; outcome lines (no-plan / success / failure) stay at info.
        Fabricate.LOGGER.debug(
            "[FAB-planner] planning request: player={}, target={}, qty={}, has3x3={}, inventory={}, protectedTools={}",
            player.getGameProfile().getName(),
            ForgeRegistries.ITEMS.getKey(target),
            qty,
            has3x3,
            formatItemMap(inv),
            formatItemMap(protectedTools)
        );

        return new CraftPlanner(getGraph(player.server), maxCraftDepth())
            .plan(target, qty, inv, has3x3, protectedTools, onlyRecipe(recipeId));
    }

    /** Planner filter accepting only the recipe {@code recipeId}, or null (any recipe) when it's null. */
    public static java.util.function.Predicate<CraftGraph.RecipeEdge> onlyRecipe(ResourceLocation recipeId) {
        return recipeId == null ? null : edge -> recipeId.equals(edge.id());
    }

    /** Items currently craftable from the player's inventory. This is optimistic and quantity-light. */
    public static Set<Item> reachable(ServerPlayer player) {
        return Reachability.compute(buildMaterialMap(player), getGraph(player.server));
    }

    /** Where the target output goes after a successful execute. */
    public enum DeliveryMode {
        /** Target output goes to inventory. Drops at feet if full. */
        INVENTORY,

        /** Target output goes to the player's cursor. Overflow falls back to inventory, then the ground. */
        CURSOR_FIRST
    }

    /**
     * Plan + execute in one call, target routed to inventory.
     */
    public static ExecuteResult planAndExecute(ServerPlayer player, Item target, int qty) {
        return planAndExecute(player, target, qty, DeliveryMode.INVENTORY);
    }

    /** Plan + execute in one call with explicit delivery mode. */
    public static ExecuteResult planAndExecute(ServerPlayer player, Item target, int qty, DeliveryMode mode) {
        return planAndExecute(player, target, qty, mode, null);
    }

    /**
     * Plan + execute, using only {@code recipeId} for the target itself when it is not null
     * (the recipe the player clicked in the recipe viewer).
     */
    public static ExecuteResult planAndExecute(ServerPlayer player, Item target, int qty, DeliveryMode mode,
                                               ResourceLocation recipeId) {
        Optional<CraftPlan> p = plan(player, target, qty, recipeId);

        if (p.isEmpty() && ExactCraft.hasRecipes(player, target)) {
            // Recipes that carry item data (backpack upgrades, NBT results)
            // can't be planned in item counts; craft them like a crafting
            // table would, with real stacks, as the final step.
            return ExactCraft.craft(player, target, qty, mode, recipeId);
        }

        if (p.isEmpty()) {
            Fabricate.LOGGER.info(
                "[FAB-planner] no plan: player={}, target={}, qty={}, mode={}",
                player.getGameProfile().getName(),
                ForgeRegistries.ITEMS.getKey(target),
                qty,
                mode
            );

            return ExecuteResult.fail("no plan");
        }

        return execute(player, p.get(), mode);
    }

    /** Max iterations of the "craft an intermediate, retry the target" loop. */
    private static final int UP_TO_MAX_ITERATIONS = 8;

    /**
     * Best-effort variant of {@link #planAndExecute}.
     *
     * <p>If the full plan succeeds, identical to the normal call. If the
     * full plan fails, instead of giving up the planner tries to craft any
     * intermediates the player's current inventory CAN support (e.g.
     * crafting redstone torches from blocks + sticks, even though the
     * top-level recipe also needs iron plates the player doesn't have).
     *
     * <p>Each round:
     * <ol>
     *   <li>Try the full target plan. If it succeeds, execute and return.</li>
     *   <li>For each producer recipe of the target whose workstation gate
     *       the player passes, look at every non-tool input slot. Compute
     *       how short the player is on each, then ask the planner to make
     *       just that shortfall.</li>
     *   <li>If at least one intermediate got crafted, restart the loop -
     *       maybe enough has changed for the top-level to now plan.</li>
     *   <li>If nothing progressed, stop. The remaining shortfall is
     *       reported via {@link #explainPartial}.</li>
     * </ol>
     *
     * <p>The result code distinguishes three cases for the packet handler:
     * <ul>
     *   <li>{@code ok=true}: the target was eventually crafted.</li>
     *   <li>{@code ok=false, reason="partial"}: some intermediates were
     *       crafted but the target wasn't. The packet handler turns this
     *       into a "Crafted X. Still missing Y" message via
     *       {@link #explainPartial}.</li>
     *   <li>{@code ok=false, reason="no plan"}: nothing could be made.
     *       Same UX as a normal failure.</li>
     * </ul>
     */
    public static ExecuteResult planAndExecuteUpTo(
        ServerPlayer player,
        Item target,
        int qty,
        DeliveryMode mode
    ) {
        return planAndExecuteUpTo(player, target, qty, mode, null);
    }

    /** {@link #planAndExecuteUpTo(ServerPlayer, Item, int, DeliveryMode)}, limited to {@code recipeId} when set. */
    public static ExecuteResult planAndExecuteUpTo(
        ServerPlayer player,
        Item target,
        int qty,
        DeliveryMode mode,
        ResourceLocation recipeId
    ) {
        // Fast path: the full plan works first try.
        Optional<CraftPlan> direct = plan(player, target, qty, recipeId);
        if (direct.isPresent()) {
            return execute(player, direct.get(), mode);
        }
        if (ExactCraft.hasRecipes(player, target)) {
            ExecuteResult exact = ExactCraft.craft(player, target, qty, mode, recipeId);
            if (exact.ok()) {
                return exact;
            }
        }

        boolean has3x3 = CraftingGridRegistry.has3x3Access(player);
        CraftGraph graph = getGraph(player.server);
        List<CraftGraph.RecipeEdge> producers = graph.getRecipesProducing(target);
        if (recipeId != null) {
            producers = producers.stream().filter(e -> recipeId.equals(e.id())).toList();
        }

        if (producers.isEmpty()) {
            Fabricate.LOGGER.info(
                "[FAB-planner] up-to: no producer recipes for {} (player={})",
                ForgeRegistries.ITEMS.getKey(target),
                player.getGameProfile().getName()
            );
            return ExecuteResult.fail("no plan");
        }

        List<CraftedIntermediate> crafted = new ArrayList<>();
        boolean progress = true;
        int iter = 0;

        while (progress && iter++ < UP_TO_MAX_ITERATIONS) {
            progress = false;

            for (CraftGraph.RecipeEdge recipe : producers) {
                if (!has3x3 && recipe.requiresCraftingTable()) continue;

                int outputPerBatch = Math.max(1, recipe.outputCount());
                int batches = ceilDiv(qty, outputPerBatch);

                // For each non-tool input slot, how short is the player?
                // We only try to plan ONE item per slot per pass - the
                // planner itself recurses through that item's sub-tree.
                for (CraftGraph.IngredientSlot slot : recipe.inputs()) {
                    if (IngredientHeuristics.isReusableSlot(slot.acceptedItems())) continue;

                    Map<Item, Integer> inv = buildMaterialMap(player);
                    int availableAcrossSet = 0;
                    for (Item accepted : slot.acceptedItems()) {
                        availableAcrossSet += inv.getOrDefault(accepted, 0);
                    }
                    int needed = batches;
                    int shortfall = needed - availableAcrossSet;
                    if (shortfall <= 0) continue;

                    Item chosen = pickIntermediateCandidate(slot.acceptedItems(), inv);
                    if (chosen == null) continue;

                    // Don't try to "craft" the top-level target as one of
                    // its own ingredients - that would loop.
                    if (chosen == target) continue;

                    Optional<CraftPlan> subPlan = plan(player, chosen, shortfall);
                    if (subPlan.isEmpty()) continue;

                    ExecuteResult subRes = execute(player, subPlan.get(), DeliveryMode.INVENTORY);
                    if (subRes.ok()) {
                        crafted.add(new CraftedIntermediate(chosen, shortfall));
                        progress = true;

                        Fabricate.LOGGER.debug(
                            "[FAB-planner] up-to: crafted intermediate {}x {} for {}",
                            shortfall,
                            ForgeRegistries.ITEMS.getKey(chosen),
                            ForgeRegistries.ITEMS.getKey(target)
                        );
                    }
                }
            }

            // After each pass that made progress, re-try the top-level.
            if (progress) {
                Optional<CraftPlan> retry = plan(player, target, qty, recipeId);
                if (retry.isPresent()) {
                    ExecuteResult finalRes = execute(player, retry.get(), mode);
                    if (finalRes.ok()) {
                        Fabricate.LOGGER.info(
                            "[FAB-planner] up-to: completed {} via {} intermediate craft(s)",
                            ForgeRegistries.ITEMS.getKey(target),
                            crafted.size()
                        );
                        return finalRes;
                    }
                }
            }
        }

        // We made some progress but couldn't finish. Stash the crafted list
        // on the player for explainPartial to pick up.
        LAST_PARTIAL.put(player.getUUID(), crafted);

        Fabricate.LOGGER.info(
            "[FAB-planner] up-to: partial - crafted {} intermediates, target {} still unreachable",
            crafted.size(),
            ForgeRegistries.ITEMS.getKey(target)
        );

        return crafted.isEmpty()
            ? ExecuteResult.fail("no plan")
            : ExecuteResult.fail("partial");
    }

    /**
     * What was actually crafted on the way to the target, for
     * {@link #explainPartial}'s message.
     */
    private record CraftedIntermediate(Item item, int qty) {}

    private static final java.util.concurrent.ConcurrentHashMap<java.util.UUID, List<CraftedIntermediate>> LAST_PARTIAL =
        new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Pick which item out of an accepted-set the planner should try to
     * craft as an intermediate. Prefers anything already partially in
     * inventory (best chance of full satisfaction); otherwise the
     * alphabetically-first item, for determinism.
     */
    private static Item pickIntermediateCandidate(Set<Item> acceptedItems, Map<Item, Integer> inv) {
        Item bestInv = null;
        int bestInvCount = 0;
        for (Item item : acceptedItems) {
            int c = inv.getOrDefault(item, 0);
            if (c > bestInvCount) {
                bestInvCount = c;
                bestInv = item;
            }
        }
        if (bestInv != null) return bestInv;

        return acceptedItems.stream()
            .min(Comparator.comparing(PlannerService::displayItem, String.CASE_INSENSITIVE_ORDER))
            .orElse(null);
    }

    /**
     * Build a "partial craft" feedback message after a UP_TO-mode call
     * that crafted some intermediates but couldn't finish the target.
     * Combines a list of what got crafted with the standard "still
     * missing" walk against the player's now-updated inventory.
     */
    public static FailureFeedback explainPartial(ServerPlayer player, Item target, int qty, String reason) {
        List<CraftedIntermediate> crafted = LAST_PARTIAL.remove(player.getUUID());
        FailureFeedback standard = explainFailure(player, target, qty);

        if (crafted == null || crafted.isEmpty()) {
            return standard;
        }

        String craftedSummary = crafted.stream()
            .map(c -> c.qty() + "x " + displayItem(c.item()))
            .collect(Collectors.joining(", "));

        Component title = Component.literal("Partial craft: " + displayItem(target));
        Component detail = Component.literal(
            "Crafted " + craftedSummary + ". "
                + standard.detail().getString()
        );
        return new FailureFeedback(title, detail);
    }

    /** Convenience overload. Target output goes to inventory. */
    public static ExecuteResult execute(ServerPlayer player, CraftPlan plan) {
        return execute(player, plan, DeliveryMode.INVENTORY);
    }

    /**
     * Execute a pre-built plan against the player's current inventory.
     * Re-checks affordability defensively in case the inventory changed between
     * planning and execution.
     *
     * <p>{@code mode} controls where the target output goes. Byproducts always
     * go to inventory.
     */
    public static ExecuteResult execute(ServerPlayer player, CraftPlan plan, DeliveryMode mode) {
        Inventory pInv = player.getInventory();
        Map<Item, Integer> current = buildMaterialMap(player);

        Fabricate.LOGGER.debug(
            "[FAB-exec] executing plan: player={}, target={}, targetCount={}, mode={}, baseCost={}, byproducts={}, toolDamage={}, protectedToolDamage={}, currentInventory={}",
            player.getGameProfile().getName(),
            ForgeRegistries.ITEMS.getKey(plan.target()),
            plan.targetCount(),
            mode,
            formatItemMap(plan.baseCost()),
            formatItemMap(plan.byproducts()),
            formatItemMap(plan.toolDamage()),
            formatItemMap(plan.protectedToolDamage()),
            formatItemMap(current)
        );

        for (var entry : plan.baseCost().entrySet()) {
            Item item = entry.getKey();
            int needed = entry.getValue();
            int available = current.getOrDefault(item, 0);

            if (available < needed) {
                Fabricate.LOGGER.info(
                    "[FAB-exec] inventory changed mid-craft: player={}, item={}, needed={}, available={}",
                    player.getGameProfile().getName(),
                    ForgeRegistries.ITEMS.getKey(item),
                    needed,
                    available
                );

                return ExecuteResult.fail("inventory changed between plan and execute");
            }
        }

        // Everything below mutates the player's inventory and backpacks. The
        // journal lets us put every item back exactly where it was if any step
        // comes up short, so a craft is all-or-nothing: it never hands out an
        // output it didn't fully pay for, and never eats materials for an
        // output it didn't deliver.
        ExecutionJournal journal = new ExecutionJournal(pInv);

        // Working copies of baseCost / byproducts so the tool-damage pre-pass
        // can debit them without mutating the plan record.
        Map<Item, Integer> baseCost = new HashMap<>(plan.baseCost());
        Map<Item, Integer> byproducts = new HashMap<>(plan.byproducts());

        // Pre-pass: apply durability damage to reusable tools in-place. For
        // each (item, totalDamage) pair, the planner has also added one or
        // more matching entries to baseCost AND byproducts (the loan-and-
        // return accounting). Damaging the original stack and debiting both
        // sides by the loan count keeps the player's stack identity intact:
        // no shrink, no fresh clone, just the tool a little closer to
        // breaking. If the planned damage would actually break the tool, we
        // shrink the stack but still debit byproducts so we don't refund a
        // pristine replacement.
        applyToolDamage(player, plan.toolDamage(), baseCost, byproducts, journal);

        // Pre-pass for protected (enchanted) tools loaned to a reusable slot as
        // a last resort. These are absent from baseCost/byproducts on purpose,
        // so they bypass the consume-and-refund flow entirely: we only wear them
        // in place, with a hard floor so a protected tool never breaks.
        applyProtectedToolDamage(player, plan.protectedToolDamage());

        // Consume remaining base cost slot-by-slot. Player inventory first,
        // then any reachable Sophisticated backpacks (carried or worn in a
        // Curios slot) for the remainder - matching the order materials were
        // offered to the planner.
        for (var entry : baseCost.entrySet()) {
            Item item = entry.getKey();
            int toConsume = entry.getValue();

            for (int i : materialSlots(pInv)) {
                if (toConsume <= 0) break;
                ItemStack stack = pInv.getItem(i);

                // Skip protected stacks so we consume exactly what the planner
                // saw as available - buildMaterialMap excluded these, so
                // consuming one here would take an item the plan never counted.
                if (stack.getItem() == item && !com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                    int take = Math.min(stack.getCount(), toConsume);
                    stack.shrink(take);
                    toConsume -= take;
                }
            }

            if (toConsume > 0 && com.sabbs.fabricate.ModConfig.INCLUDE_BACKPACK_INVENTORY.get()) {
                int fromStorage = com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess
                    .consume(player, item, toConsume, journal.backpackUndo());
                toConsume -= fromStorage;
            }

            if (toConsume > 0) {
                // The pre-check passed but the items weren't actually there to
                // take (a backpack slot refused extraction, or something moved).
                // Undo everything rather than deliver a partly-paid craft.
                Fabricate.LOGGER.info(
                    "[FAB-exec] could not collect materials, rolling back: player={}, item={}, short={}",
                    player.getGameProfile().getName(),
                    ForgeRegistries.ITEMS.getKey(item),
                    toConsume
                );
                journal.rollback(player);
                return ExecuteResult.fail("inventory changed between plan and execute");
            }
        }

        // Materials are spent: tell the rest of the game about each craft, the
        // way taking results from a crafting table would (stats, advancements,
        // recipe book, ItemCraftedEvent listeners). The top-level step is the
        // planner's last; keep its post-hook stack so any data an item's craft
        // hook adds survives delivery.
        ItemStack finalCrafted = ItemStack.EMPTY;
        List<CraftPlan.Step> steps = plan.steps();
        for (int i = 0; i < steps.size(); i++) {
            ItemStack last = CraftEvents.fireStep(player, steps.get(i));
            if (i == steps.size() - 1 && last.getItem() == plan.target()) {
                finalCrafted = last;
            }
        }
        ItemStack template = finalCrafted.isEmpty() ? new ItemStack(plan.target()) : finalCrafted;

        // Give the target output.
        if (mode == DeliveryMode.CURSOR_FIRST) {
            deliverToCursor(player, template, plan.targetCount());
        } else {
            giveOrDrop(player, template, plan.targetCount());
        }

        // Byproducts always go to inventory regardless of delivery mode.
        for (var entry : byproducts.entrySet()) {
            giveOrDrop(player, entry.getKey(), entry.getValue());
        }

        Fabricate.LOGGER.debug(
            "[FAB-exec] executed successfully: player={}, target={}, targetCount={}, finalInventory={}",
            player.getGameProfile().getName(),
            ForgeRegistries.ITEMS.getKey(plan.target()),
            plan.targetCount(),
            formatItemMap(inventoryToMap(player.getInventory()))
        );

        return ExecuteResult.ok(plan);
    }

    /**
     * Undo log for one {@link #execute} call. The player's own inventory is
     * snapshotted up front (cheap: 41 stack copies) and restored wholesale;
     * backpack changes are recorded as individual undo actions because
     * Sophisticated's handlers have to be written through their own API.
     */
    static final class ExecutionJournal {
        private final Inventory inventory;
        private final ItemStack[] snapshot;
        private final List<Runnable> backpackUndo = new ArrayList<>();
        private final Set<Integer> touchedSlots = new HashSet<>();

        ExecutionJournal(Inventory inventory) {
            this.inventory = inventory;
            this.snapshot = new ItemStack[inventory.getContainerSize()];
            for (int i = 0; i < snapshot.length; i++) {
                snapshot[i] = inventory.getItem(i).copy();
            }
        }

        List<Runnable> backpackUndo() {
            return backpackUndo;
        }

        /** Mark an inventory slot whose stack itself was used up, so rollback always restores it. */
        void touch(int slot) {
            touchedSlots.add(slot);
        }

        void rollback(ServerPlayer player) {
            for (int i = 0; i < snapshot.length; i++) {
                // Backpack stacks are normally never edited directly (they're
                // protected as materials); their contents are rolled back
                // through the undo log below. Restoring the stack too could
                // double up the contents on versions that keep them in the
                // stack's NBT. The exception is a backpack that was itself used
                // as a recipe input (an upgrade), which must come back.
                if (!touchedSlots.contains(i)
                    && com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess.isBackpack(snapshot[i])) {
                    continue;
                }
                inventory.setItem(i, snapshot[i].copy());
            }
            // Newest first, so overlapping slot edits unwind in order.
            for (int i = backpackUndo.size() - 1; i >= 0; i--) {
                try {
                    backpackUndo.get(i).run();
                } catch (Throwable t) {
                    Fabricate.LOGGER.error("[FAB-exec] backpack rollback step failed for {}",
                        player.getGameProfile().getName(), t);
                }
            }
            inventory.setChanged();
        }
    }

    /**
     * Places {@code qty} of {@code target} on the player's cursor, merging with
     * any matching carried stack and filling it up to the stack limit. Whatever
     * doesn't fit on the cursor (the player is holding a different item, or the
     * stack is full) goes to the inventory, then drops at the player's feet
     * only if the inventory is full as well.
     */
    static void deliverToCursor(ServerPlayer player, ItemStack template, int qty) {
        Item target = template.getItem();
        ItemStack output = template.copyWithCount(qty);
        ItemStack carried = player.containerMenu.getCarried();
        int limit = output.getMaxStackSize();

        Fabricate.LOGGER.debug(
            "[FAB-cursor] before delivery: player={}, target={}, qty={}, carried={}",
            player.getGameProfile().getName(),
            ForgeRegistries.ITEMS.getKey(target),
            qty,
            describeStack(carried)
        );

        if (!carried.isEmpty() && ItemStack.isSameItemSameTags(carried, output)) {
            int room = Math.max(0, Math.min(carried.getMaxStackSize(), limit) - carried.getCount());
            int add = Math.min(room, output.getCount());

            if (add > 0) {
                carried.grow(add);
                output.shrink(add);
            }
        } else if (carried.isEmpty()) {
            int take = Math.min(limit, output.getCount());

            ItemStack onCursor = output.copy();
            onCursor.setCount(take);

            player.containerMenu.setCarried(onCursor);
            output.shrink(take);
        }

        if (!output.isEmpty()) {
            Fabricate.LOGGER.debug(
                "[FAB-cursor] cursor can't take it all, sending remainder to inventory: player={}, remainder={}",
                player.getGameProfile().getName(),
                describeStack(output)
            );

            // Holding a different item, or a full stack of this one: the rest
            // goes to the inventory like any other craft, and only drops at the
            // player's feet if the inventory is full too.
            giveOrDrop(player, output, output.getCount());
        }

        int stateId = player.containerMenu.incrementStateId();
        player.connection.send(new net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket(
            -1,
            stateId,
            -1,
            player.containerMenu.getCarried()
        ));

        Fabricate.LOGGER.debug(
            "[FAB-cursor] after delivery: player={}, carried={}",
            player.getGameProfile().getName(),
            describeStack(player.containerMenu.getCarried())
        );
    }

    /**
     * Apply planned durability damage to reusable tools currently in the
     * player's inventory, in-place, before the normal baseCost/byproducts
     * flow runs.
     *
     * <p>For each {@code (tool, totalDamage)} entry we:
     * <ol>
     *   <li>Compute how many tool instances this entry covers as
     *       {@code loans = min(baseCost[tool], byproducts[tool])} - the
     *       planner adds reusable tools to BOTH maps with the same count,
     *       so the matched pair size is the number of "loans" we need to
     *       reconcile.</li>
     *   <li>Distribute {@code totalDamage} across that many real stacks,
     *       splitting as evenly as possible (any leftover damage points
     *       go to the first few stacks).</li>
     *   <li>If the damage would equal or exceed {@code maxDamage}, the
     *       stack is shrunk by 1 (the tool breaks) and is NOT returned.
     *       Otherwise the stack's damage value is bumped and the stack
     *       stays in place.</li>
     *   <li>Either way, debit one count from both baseCost and byproducts
     *       so the caller's shrink-and-refund flow doesn't double-handle
     *       the same tool.</li>
     * </ol>
     *
     * <p>Stacks with more than one item (rare for damageable items, but
     * possible for some modded tools) are treated as a single stack -
     * vanilla {@code ItemStack#setDamageValue} applies to the whole stack
     * representation and we don't try to split it.
     *
     * <p>If the planner planned more loans than there are actual tool
     * stacks in inventory (edge case: planner crafted a fresh tool that
     * isn't here yet) the leftover damage is silently dropped. The total
     * damage applied is at most {@code totalDamage} and the count debited
     * is at most {@code loans}, so the normal flow correctly delivers the
     * unrefunded fresh tool.
     */
    private static void applyToolDamage(
        ServerPlayer player,
        Map<Item, Integer> toolDamage,
        Map<Item, Integer> baseCost,
        Map<Item, Integer> byproducts,
        ExecutionJournal journal
    ) {
        if (toolDamage == null || toolDamage.isEmpty()) {
            return;
        }

        Inventory pInv = player.getInventory();

        for (var entry : toolDamage.entrySet()) {
            Item tool = entry.getKey();
            int totalDamage = entry.getValue();
            int loans = Math.min(
                baseCost.getOrDefault(tool, 0),
                byproducts.getOrDefault(tool, 0)
            );

            if (loans <= 0 || totalDamage <= 0) {
                continue;
            }

            // Distribute damage as evenly as possible across the loaned tools.
            int basePerTool = totalDamage / loans;
            int extra = totalDamage % loans;
            int remainingLoans = loans;

            for (int i : materialSlots(pInv)) {
                if (remainingLoans <= 0) break;
                ItemStack stack = pInv.getItem(i);
                if (stack.isEmpty() || stack.getItem() != tool) continue;
                if (!stack.isDamageableItem()) continue;
                // Never wear down a protected tool. The planner excluded it
                // from the material pool, so any loan being reconciled here
                // belongs to an unprotected stack (or a freshly crafted one).
                if (com.sabbs.fabricate.ItemProtection.isProtected(stack)) continue;

                int dmg = basePerTool + (extra > 0 ? 1 : 0);
                if (extra > 0) extra--;

                int newDmg = stack.getDamageValue() + dmg;

                if (newDmg >= stack.getMaxDamage()) {
                    Fabricate.LOGGER.debug(
                        "[FAB-exec] tool broke during craft: player={}, tool={}, slot={}, oldDamage={}, applied={}, max={}",
                        player.getGameProfile().getName(),
                        ForgeRegistries.ITEMS.getKey(tool),
                        i,
                        stack.getDamageValue(),
                        dmg,
                        stack.getMaxDamage()
                    );
                    stack.shrink(1);
                } else {
                    Fabricate.LOGGER.debug(
                        "[FAB-exec] tool damaged in place: player={}, tool={}, slot={}, oldDamage={}, applied={}, newDamage={}",
                        player.getGameProfile().getName(),
                        ForgeRegistries.ITEMS.getKey(tool),
                        i,
                        stack.getDamageValue(),
                        dmg,
                        newDmg
                    );
                    stack.setDamageValue(newDmg);
                }

                dec(baseCost, tool, 1);
                dec(byproducts, tool, 1);
                remainingLoans--;
            }

            // Tools borrowed from a backpack are worn in place there too.
            // Without this they fell through to consume-and-refund and came
            // back fully repaired. Leftover damage is the damage share the
            // main-inventory tools didn't take.
            if (remainingLoans > 0 && com.sabbs.fabricate.ModConfig.INCLUDE_BACKPACK_INVENTORY.get()) {
                int handledLoans = loans - remainingLoans;
                int leftoverDamage = Math.max(0, totalDamage - (basePerTool * handledLoans
                    + Math.min(handledLoans, totalDamage % loans)));
                int fromBackpacks = com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess
                    .wearTools(player, tool, remainingLoans, leftoverDamage, journal.backpackUndo());
                for (int k = 0; k < fromBackpacks; k++) {
                    dec(baseCost, tool, 1);
                    dec(byproducts, tool, 1);
                }
                remainingLoans -= fromBackpacks;
            }
        }
    }

    /**
     * Wear protected (enchanted) tools that were loaned to a reusable slot as a
     * last resort. Unlike {@link #applyToolDamage}, these never appear in
     * {@code baseCost} or {@code byproducts}, so there is no loan pair to
     * reconcile: we simply apply the damage in place to the real protected
     * stack.
     *
     * <p><b>Never breaks.</b> The promise is that Fabricate does not destroy
     * enchanted gear, and a tool that hits zero durability is destroyed. So the
     * applied damage is clamped to leave at least one point of durability. If a
     * protected tool is already at that floor, the leftover wear is silently
     * dropped rather than breaking it. This is mildly non-vanilla (a tool that
     * would have shattered instead survives at 1), and it only happens on a
     * last-resort loan the player could avoid by carrying a plain tool or the
     * mats to craft one.
     *
     * <p>Only {@link com.sabbs.fabricate.ItemProtection#isProtected protected}
     * stacks are touched, matching what {@link #buildProtectedReusableTools}
     * offered the planner.
     */
    private static void applyProtectedToolDamage(ServerPlayer player, Map<Item, Integer> protectedToolDamage) {
        if (protectedToolDamage == null || protectedToolDamage.isEmpty()) {
            return;
        }

        Inventory pInv = player.getInventory();

        for (var entry : protectedToolDamage.entrySet()) {
            Item tool = entry.getKey();
            int remainingDamage = entry.getValue();
            if (remainingDamage <= 0) continue;

            for (int i : materialSlots(pInv)) {
                if (remainingDamage <= 0) break;
                ItemStack stack = pInv.getItem(i);
                if (stack.isEmpty() || stack.getItem() != tool) continue;
                if (!stack.isDamageableItem()) continue;
                if (!com.sabbs.fabricate.ItemProtection.isProtected(stack)) continue;

                // Leave at least 1 point of durability so the tool never breaks.
                int headroom = (stack.getMaxDamage() - 1) - stack.getDamageValue();
                if (headroom <= 0) continue;

                int applied = Math.min(headroom, remainingDamage);
                Fabricate.LOGGER.debug(
                    "[FAB-exec] protected tool worn in place: player={}, tool={}, slot={}, oldDamage={}, applied={}, max={}",
                    player.getGameProfile().getName(),
                    ForgeRegistries.ITEMS.getKey(tool),
                    i,
                    stack.getDamageValue(),
                    applied,
                    stack.getMaxDamage()
                );
                stack.setDamageValue(stack.getDamageValue() + applied);
                remainingDamage -= applied;
            }
        }
    }

    private static void giveOrDrop(ServerPlayer player, Item item, int total) {
        giveOrDrop(player, new ItemStack(item), total);
    }

    /** Give {@code total} copies of {@code template} (count ignored), stack by stack; drop what won't fit. */
    static void giveOrDrop(ServerPlayer player, ItemStack template, int total) {
        int remaining = total;
        int max = template.getMaxStackSize();

        while (remaining > 0) {
            int give = Math.min(remaining, max);
            ItemStack stack = template.copyWithCount(give);

            player.getInventory().add(stack);

            if (!stack.isEmpty()) {
                Fabricate.LOGGER.debug(
                    "[FAB-give] inventory full, dropping leftover: player={}, stack={}",
                    player.getGameProfile().getName(),
                    describeStack(stack)
                );

                player.drop(stack, false);
            }

            remaining -= give;
        }
    }

    /**
     * Wall-clock budget for one {@link #explainFailure} call. Failure messages
     * run on the server thread right after a real craft attempt also failed,
     * so we cap how much extra time we spend producing the explanation.
     */
    private static final long FAILURE_BUDGET_MS = 30L;

    /**
     * Build a short player-facing failure explanation for a failed craft request.
     *
     * <p>The explanation walks the recipe tree recursively, consuming what the
     * player actually has at each level, and reports only the leaves it cannot
     * satisfy. For a 3-redstone-torch + 3-stone comparator recipe where the
     * player has 8 sticks + 2 redstone + 0 stone, the older single-level
     * explanation said "Missing: 3x Redstone Torch, 3x Stone." The recursive
     * walk instead reports "Missing: 1x Redstone, 3x Stone" - the actual base
     * materials the player still needs to gather, with the partial inventory
     * already factored in.
     *
     * <p>The walk has three terminal conditions:
     * <ul>
     *   <li>An item has no crafting producers (true base material like stone
     *       or redstone) - it is reported as itself.</li>
     *   <li>A cycle is detected (item A's recipe needs item B whose recipe
     *       needs item A) - the item is reported as itself.</li>
     *   <li>The depth or time budget is exhausted - the item is reported
     *       as itself.</li>
     * </ul>
     *
     * <p>At each recursion step the resolver considers both "break this down
     * via a recipe" and "give up and report the item as the shortfall," and
     * picks whichever produces the smallest total raw-material count - except
     * at the top level, where we always recurse (the target is the thing the
     * player is asking to craft, so reporting "Missing: 1x Comparator" would
     * be useless).
     *
     * <p>Reusable tool slots are reported by tag label rather than recursed
     * into. If the player is missing a hammer, "Missing: 1x #gtceu:tools/hammer"
     * is more useful than walking down into one specific hammer's recipe.
     */
    public static FailureFeedback explainFailure(ServerPlayer player, Item target, int qty) {
        boolean has3x3 = CraftingGridRegistry.has3x3Access(player);
        Map<Item, Integer> inventory = buildMaterialMap(player);
        CraftGraph graph = getGraph(player.server);

        ResourceLocation targetId = ForgeRegistries.ITEMS.getKey(target);
        String targetName = displayItem(target);

        List<CraftGraph.RecipeEdge> producers = graph.getRecipesProducing(target);

        Component title = Component.literal("Cannot craft " + targetName);

        // A final-step (real-stack) attempt that just failed knows exactly why:
        // which item was missing, or that two backpacks made the choice unclear.
        String exactFailure = ExactCraft.takeFailure(player);
        if (producers.isEmpty() && exactFailure != null) {
            return new FailureFeedback(title, Component.literal(exactFailure));
        }

        if (producers.isEmpty()) {
            // The graph can be empty for an item that does have crafting
            // recipes: they may be blacklisted by the pack, or left out because
            // crafting them by hand carries item data over. Tell the player to
            // craft it themselves rather than claim no recipe exists.
            if (hasAnyCraftingRecipe(player.server, target)) {
                return new FailureFeedback(
                    title,
                    Component.literal(targetName + " can't be crafted automatically. Craft it by hand instead.")
                );
            }
            return new FailureFeedback(
                title,
                Component.literal("No crafting recipe produces " + idOrName(targetId, targetName) + ".")
            );
        }

        // Workstation gate: at the 2x2 inventory grid the planner refuses 3x3
        // recipes, so the failure-explainer must mirror that filter before
        // walking the recipe tree. Otherwise the walker happily traverses a
        // 3x3 recipe, sees that all the materials are present, and concludes
        // "nothing missing" - while the real planner has already given up on
        // the recipe entirely.
        List<CraftGraph.RecipeEdge> usableProducers = new ArrayList<>(producers.size());
        for (CraftGraph.RecipeEdge edge : producers) {
            if (has3x3 || !edge.requiresCraftingTable()) {
                usableProducers.add(edge);
            }
        }

        if (usableProducers.isEmpty()) {
            return new FailureFeedback(
                title,
                Component.literal("Open a crafting table to craft " + targetName + ".")
            );
        }

        long deadlineNanos = System.nanoTime() + FAILURE_BUDGET_MS * 1_000_000L;
        // Reusable slots the planner could satisfy from a protected (enchanted)
        // tool aren't really "missing", so feed the walker the same last-resort
        // pool the planner had.
        Set<Item> protectedTools = buildProtectedReusableTools(player).keySet();
        Map<MissingIngredient, Integer> shortfall = resolveShortfallForRecipes(
            usableProducers,
            target,
            Math.max(1, qty),
            new HashMap<>(inventory),
            graph,
            protectedTools,
            deadlineNanos
        );

        if (shortfall == null || shortfall.isEmpty()) {
            // Walker found nothing missing, but the real planner still refused
            // the craft. Most likely a recipe-coverage gap or budget hit, not
            // a workstation issue (we already filtered for that above).
            return new FailureFeedback(
                title,
                Component.literal("All ingredients present, but no usable recipe path was found.")
            );
        }

        return new FailureFeedback(
            title,
            Component.literal("Missing: " + formatMissingItems(shortfall)
                + protectedNote(player, usableProducers, shortfall))
        );
    }

    /** True if any loaded crafting recipe (filtered out of the graph or not) outputs {@code item}. */
    private static boolean hasAnyCraftingRecipe(MinecraftServer server, Item item) {
        var registryAccess = server.registryAccess();
        for (var recipe : server.getRecipeManager().getAllRecipesFor(net.minecraft.world.item.crafting.RecipeType.CRAFTING)) {
            try {
                if (recipe.getResultItem(registryAccess).getItem() == item) return true;
            } catch (Throwable ignored) {
                // A broken modded recipe shouldn't break the failure message.
            }
        }
        return false;
    }

    /**
     * When the player is "missing" something they're actually holding, it's
     * almost always because the stack is protected (enchanted, renamed, has
     * special data). Say so, or the message reads like Fabricate can't see
     * their items. Empty string when nothing relevant is protected.
     */
    private static String protectedNote(
        ServerPlayer player,
        List<CraftGraph.RecipeEdge> producers,
        Map<MissingIngredient, Integer> shortfall
    ) {
        Set<Item> relevant = new HashSet<>();
        for (CraftGraph.RecipeEdge edge : producers) {
            for (CraftGraph.IngredientSlot slot : edge.inputs()) {
                relevant.addAll(slot.acceptedItems());
            }
        }
        Set<String> missingLabels = new HashSet<>();
        for (MissingIngredient m : shortfall.keySet()) {
            missingLabels.add(m.label());
        }

        List<ItemStack> held = new ArrayList<>();
        Inventory inv = player.getInventory();
        for (int i : materialSlots(inv)) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                held.add(stack);
            }
        }
        if (com.sabbs.fabricate.ModConfig.INCLUDE_BACKPACK_INVENTORY.get()) {
            held.addAll(com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess.protectedStacks(player));
        }

        java.util.LinkedHashSet<String> notes = new java.util.LinkedHashSet<>();
        for (ItemStack stack : held) {
            Item item = stack.getItem();
            if (!relevant.contains(item) && !missingLabels.contains(displayItem(item))) continue;
            var reason = com.sabbs.fabricate.ItemProtection.reason(stack);
            if (reason == null) continue;
            notes.add(stack.getHoverName().getString() + " (" + reason.label() + ")");
            if (notes.size() >= 3) break;
        }

        if (notes.isEmpty()) return "";
        return ". Kept safe, not used: " + String.join(", ", notes);
    }

    /**
     * Top-level entry point for the shortfall walk that uses a pre-filtered
     * list of producer recipes instead of {@code graph.getRecipesProducing}.
     * Used by {@link #explainFailure} to respect workstation gating before
     * the recursive walk runs.
     *
     * <p>Click-to-craft semantics ("always craft one more, even if you
     * already have some") mean the planner deliberately removes the target
     * from its inventory copy before resolving. This walker mirrors that:
     * if the player has 2 comparators in their inventory and asks for one
     * more, we still walk the comparator recipe and report the materials
     * they need to gather - we do NOT silently say "no shortfall, you have
     * comparators already."
     */
    private static Map<MissingIngredient, Integer> resolveShortfallForRecipes(
        List<CraftGraph.RecipeEdge> producers,
        Item target,
        int qty,
        Map<Item, Integer> inventory,
        CraftGraph graph,
        Set<Item> protectedTools,
        long deadlineNanos
    ) {
        // Mirror CraftPlanner.plan: exclude any of the target item already in
        // inventory so we plan a fresh craft, not a "you already have one"
        // no-op.
        inventory.remove(target);

        int need = Math.max(1, qty);

        Set<Item> visited = new HashSet<>();
        visited.add(target);

        Map<MissingIngredient, Integer> bestShortfall = null;
        int bestTotal = Integer.MAX_VALUE;

        try {
            for (CraftGraph.RecipeEdge recipe : producers) {
                if (System.nanoTime() > deadlineNanos) break;

                int outputPerBatch = Math.max(1, recipe.outputCount());
                int batches = ceilDiv(need, outputPerBatch);

                Map<Item, Integer> invCopy = new HashMap<>(inventory);
                Map<MissingIngredient, Integer> shortfall =
                    evaluateRecipeShortfall(recipe, batches, invCopy, graph, visited, protectedTools, 0, deadlineNanos);

                int total = totalCount(shortfall);
                if (total < bestTotal) {
                    bestTotal = total;
                    bestShortfall = shortfall;
                }
            }
        } finally {
            visited.remove(target);
        }

        return bestShortfall == null ? new HashMap<>() : bestShortfall;
    }

    /**
     * A player-facing missing ingredient entry.
     *
     * @param label item display name or tag label, e.g. "Iron Ingot" or
     *              "#gtceu:tools/buzz_saws"
     * @param reusable true when this represents a returned tool-style ingredient
     */
    private record MissingIngredient(String label, boolean reusable) {}

    /**
     * Recursively figure out the smallest set of raw items the player would
     * have to acquire to satisfy a need of {@code qty} of {@code item}, given
     * a working copy of their {@code inventory}.
     *
     * <p>The {@code inventory} map IS mutated: when this method returns, items
     * it consumed (either directly or transitively through a recipe) have
     * been decremented. The caller passes a copy if it wants to preserve
     * the original.
     *
     * <p>{@code isTopLevel} controls whether the "this item is the shortfall"
     * fallback is considered against recipe candidates. At the top level the
     * fallback is rejected, because the user is explicitly asking how to
     * craft the target - they already know they need the target itself.
     * At sub-levels the fallback wins ties (a base material reported as
     * itself beats a longer chain through inter-craftable items).
     *
     * @return a shortfall map keyed by missing ingredient with positive counts,
     *         or an empty map when the need is fully satisfiable.
     */
    private static Map<MissingIngredient, Integer> resolveShortfall(
        Item item,
        int qty,
        Map<Item, Integer> inventory,
        CraftGraph graph,
        Set<Item> visited,
        Set<Item> protectedTools,
        int depth,
        long deadlineNanos,
        boolean isTopLevel
    ) {
        if (qty <= 0) return new HashMap<>();

        // Phase 1: take from inventory.
        int have = inventory.getOrDefault(item, 0);
        int take = Math.min(have, qty);
        if (take > 0) dec(inventory, item, take);
        int need = qty - take;
        if (need == 0) return new HashMap<>();

        // Phase 2: terminal conditions - report the item itself.
        boolean budgetExceeded = System.nanoTime() > deadlineNanos;
        boolean depthExceeded = depth >= maxCraftDepth();
        boolean cycle = visited.contains(item);
        List<CraftGraph.RecipeEdge> producers = graph.getRecipesProducing(item);

        if (budgetExceeded || depthExceeded || cycle || producers.isEmpty()) {
            return singleton(describeConcrete(item), need);
        }

        // Phase 3: try producer recipes, pick the one yielding the lowest
        // raw-material total. Sub-levels also keep "report self" as a
        // candidate; the top level rejects it.
        //
        // UX rule: at sub-levels a recipe candidate is only preferred over
        // "report self" if the walk under that recipe actually USED some
        // inventory. A recipe whose ingredients are entirely missing and
        // whose sub-recurses just push the shortfall deeper is a worse
        // explanation than just naming the missing intermediate. So if the
        // player has 1 stick and the torch slot needs 3, telling them
        // "missing 2 sticks" is more useful than "missing 1 acacia log" -
        // the stick-from-planks chain doesn't help when they have no planks
        // OR logs to begin with.
        Map<MissingIngredient, Integer> bestShortfall;
        Map<Item, Integer> bestInventory;
        int bestTotal;

        if (isTopLevel) {
            bestShortfall = null;
            bestInventory = null;
            bestTotal = Integer.MAX_VALUE;
        } else {
            bestShortfall = singleton(describeConcrete(item), need);
            bestInventory = new HashMap<>(inventory);
            bestTotal = need;
        }

        visited.add(item);
        try {
            for (CraftGraph.RecipeEdge recipe : producers) {
                if (System.nanoTime() > deadlineNanos) break;

                int outputPerBatch = Math.max(1, recipe.outputCount());
                int batches = ceilDiv(need, outputPerBatch);

                Map<Item, Integer> invCopy = new HashMap<>(inventory);
                Map<Item, Integer> invBefore = new HashMap<>(invCopy);
                Map<MissingIngredient, Integer> shortfall =
                    evaluateRecipeShortfall(recipe, batches, invCopy, graph, visited, protectedTools, depth, deadlineNanos);

                int total = totalCount(shortfall);
                boolean consumedInventory = !invCopy.equals(invBefore);

                // Top level: always pick the best recipe; we're committed to
                // crafting the target. Sub level: a recipe only beats the
                // "report self" fallback when it actually uses inventory.
                boolean recipePrefers = isTopLevel
                    ? total < bestTotal
                    : consumedInventory && total < bestTotal;

                if (recipePrefers) {
                    bestTotal = total;
                    bestShortfall = shortfall;
                    bestInventory = invCopy;
                }
            }
        } finally {
            visited.remove(item);
        }

        if (bestShortfall == null) {
            // Top-level with no usable recipe (shouldn't happen since we
            // verified producers exist, but be safe).
            return singleton(describeConcrete(item), need);
        }

        // Commit the best path's inventory consumption back to the caller.
        inventory.clear();
        inventory.putAll(bestInventory);
        return bestShortfall;
    }

    /**
     * Compute the shortfall for one recipe attempt: aggregate the ingredient
     * slots, take what's available from the working inventory copy, and
     * recurse on whatever's still missing.
     */
    private static Map<MissingIngredient, Integer> evaluateRecipeShortfall(
        CraftGraph.RecipeEdge recipe,
        int batches,
        Map<Item, Integer> invCopy,
        CraftGraph graph,
        Set<Item> visited,
        Set<Item> protectedTools,
        int depth,
        long deadlineNanos
    ) {
        Map<MissingIngredient, Integer> shortfall = new HashMap<>();

        // Aggregate identical-accepted-set slots so e.g. four "any plank"
        // slots become one entry of qty=4 (or qty=1 for reusable-tool slots,
        // which are shared across all batches of one recipe attempt).
        Map<Set<Item>, Integer> aggregated = new LinkedHashMap<>();
        for (CraftGraph.IngredientSlot slot : recipe.inputs()) {
            int perSlot = IngredientHeuristics.isReusableSlot(slot.acceptedItems()) ? 1 : batches;
            aggregated.merge(slot.acceptedItems(), perSlot, Integer::sum);
        }

        for (var entry : aggregated.entrySet()) {
            if (System.nanoTime() > deadlineNanos) break;

            Set<Item> acceptedSet = entry.getKey();
            int slotNeed = entry.getValue();
            boolean reusable = IngredientHeuristics.isReusableSlot(acceptedSet);

            // Try to satisfy from inventory across all accepted items.
            // Reusable slots are satisfied by ANY one matching item without
            // decrementing - the tool is returned per the planner's
            // remainder accounting.
            if (reusable) {
                boolean toolPresent = false;
                for (Item candidate : acceptedSet) {
                    // A protected (enchanted) tool counts as present here: the
                    // planner can borrow it for a reusable slot as a last
                    // resort, so it isn't really missing.
                    if (invCopy.getOrDefault(candidate, 0) > 0 || protectedTools.contains(candidate)) {
                        toolPresent = true;
                        break;
                    }
                }
                if (toolPresent) continue;

                // Missing tool: report by tag label (or by representative
                // concrete name if no useful tag is shared).
                MissingIngredient ing = describeMissingIngredient(acceptedSet);
                shortfall.merge(ing, 1, Integer::max);
                continue;
            }

            for (Item candidate : acceptedSet) {
                if (slotNeed == 0) break;
                int avail = invCopy.getOrDefault(candidate, 0);
                if (avail <= 0) continue;
                int useable = Math.min(avail, slotNeed);
                dec(invCopy, candidate, useable);
                slotNeed -= useable;
            }

            if (slotNeed > 0) {
                // Tag-style slot (e.g. #minecraft:planks accepts any plank
                // type): report the shortfall as the tag label itself
                // instead of recursing into one alphabetically-chosen
                // representative. Otherwise a 3-plank shortfall on a
                // tag slot would render as "3x Acacia Planks" - misleading
                // because the player could equally well supply any other
                // plank type.
                if (acceptedSet.size() > 1) {
                    net.minecraft.tags.TagKey<Item> tag =
                        IngredientHeuristics.findBestCommonTag(acceptedSet);
                    if (tag != null
                        && IngredientHeuristics.tagPriority(tag)
                            <= IngredientHeuristics.USEFUL_TAG_PRIORITY_CUTOFF) {
                        shortfall.merge(
                            new MissingIngredient(IngredientHeuristics.labelOf(tag), false),
                            slotNeed,
                            Integer::sum
                        );
                        continue;
                    }
                }

                // Singleton slot, or multi-item slot with no clean shared
                // tag: recurse on the alphabetically-first item so the
                // walker can break it down into base materials.
                Item representative = chooseRepresentativeMissingItem(acceptedSet);
                if (representative == null) continue;

                Map<MissingIngredient, Integer> sub = resolveShortfall(
                    representative,
                    slotNeed,
                    invCopy,
                    graph,
                    visited,
                    protectedTools,
                    depth + 1,
                    deadlineNanos,
                    false
                );
                for (var s : sub.entrySet()) {
                    shortfall.merge(s.getKey(), s.getValue(), Integer::sum);
                }
            }
        }

        return shortfall;
    }

    private static MissingIngredient describeConcrete(Item item) {
        return new MissingIngredient(displayItem(item), false);
    }

    private static Map<MissingIngredient, Integer> singleton(MissingIngredient key, int value) {
        Map<MissingIngredient, Integer> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    private static int totalCount(Map<MissingIngredient, Integer> m) {
        int sum = 0;
        for (int v : m.values()) sum += v;
        return sum;
    }

    /**
     * Describe an ingredient slot using the most useful player-facing label.
     *
     * <p>Tag labels are preferred whenever the shared tag scores well in
     * {@link IngredientHeuristics#tagPriority}:
     * <ul>
     *   <li><b>Reusable tool slots</b> always prefer the tag (e.g.
     *       "Missing: 1x #gtceu:tools/buzz_saws" instead of one specific
     *       buzzsaw tier the player may not even own).</li>
     *   <li><b>Non-reusable material slots</b> prefer a clean material tag
     *       when one is available (e.g. "Missing: 3x #minecraft:planks"
     *       instead of "3x Acacia Planks" - so a player holding birch
     *       planks isn't told they need acacia specifically).</li>
     * </ul>
     *
     * <p>If the best shared tag is junk-looking (vanilla internal markers
     * like "#minecraft:completes_find_tree_tutorial") it scores past the
     * cutoff and we fall back to the representative concrete item name.
     */
    private static MissingIngredient describeMissingIngredient(Set<Item> acceptedItems) {
        boolean reusable = IngredientHeuristics.isReusableSlot(acceptedItems);

        net.minecraft.tags.TagKey<Item> tag = IngredientHeuristics.findBestCommonTag(acceptedItems);
        if (tag != null) {
            int priority = IngredientHeuristics.tagPriority(tag);
            boolean tagIsUseful = reusable
                || priority <= IngredientHeuristics.USEFUL_TAG_PRIORITY_CUTOFF;
            if (tagIsUseful) {
                return new MissingIngredient(IngredientHeuristics.labelOf(tag), reusable);
            }
        }

        Item representative = chooseRepresentativeMissingItem(acceptedItems);
        String label = representative == null ? "unknown ingredient" : displayItem(representative);

        return new MissingIngredient(label, reusable);
    }

    /**
     * Pick the most readable representative item for a missing ingredient slot.
     */
    private static Item chooseRepresentativeMissingItem(Set<Item> acceptedItems) {
        if (acceptedItems == null || acceptedItems.isEmpty()) {
            return null;
        }

        return acceptedItems.stream()
            .min(Comparator.comparing(PlannerService::displayItem, String.CASE_INSENSITIVE_ORDER))
            .orElse(null);
    }

    private static String formatMissingItems(Map<MissingIngredient, Integer> missing) {
        return missing.entrySet().stream()
            .sorted(Map.Entry.<MissingIngredient, Integer>comparingByValue(Comparator.reverseOrder())
                .thenComparing(e -> e.getKey().label(), String.CASE_INSENSITIVE_ORDER))
            .map(e -> e.getValue() + "x " + e.getKey().label())
            .collect(Collectors.joining(", "));
    }

    private static Map<Item, Integer> inventoryToMap(Inventory inv) {
        Map<Item, Integer> counts = new HashMap<>();

        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);

            if (!stack.isEmpty()) {
                counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
            }
        }

        return counts;
    }

    /**
     * The planner's material pool for a player inventory: like {@link #inventoryToMap}, but only
     * the {@link #materialSlots} and without stacks that
     * {@link com.sabbs.fabricate.ItemProtection#isProtected} refuses to let Fabricate consume
     * (enchanted gear, etc.). This feeds the planner via {@link #buildMaterialMap}, so a protected
     * stack is invisible to planning; the matching skip in {@link #execute} and
     * {@link #applyToolDamage} keeps the two views in agreement.
     *
     * <p>Public so the client-side plan preview (EMI and JEI) counts items exactly as the server does.
     */
    public static Map<Item, Integer> materialInventoryToMap(Inventory inv) {
        Map<Item, Integer> counts = new HashMap<>();

        for (int i : materialSlots(inv)) {
            ItemStack stack = inv.getItem(i);

            if (stack.isEmpty() || com.sabbs.fabricate.ItemProtection.isProtected(stack)) {
                continue;
            }

            counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }

        return counts;
    }

    /**
     * Protected (enchanted) reusable tools the player is carrying, by item
     * count. These are hidden from the normal material pool
     * ({@link #materialInventoryToMap}) so they can never be consumed, but the
     * planner may still borrow one for a reusable slot as a last resort - worn
     * in place, never destroyed - rather than fail a craft when the enchanted
     * tool is the only copy the player owns.
     *
     * <p>Main-inventory only: unprotected tools in a backpack are worn in place
     * through {@code SophisticatedStorageAccess.wearTools}, but borrowing a
     * protected tool from a backpack would need the same never-break floor
     * there, so protected backpack tools stay hidden for now.
     */
    static Map<Item, Integer> buildProtectedReusableTools(ServerPlayer player) {
        return protectedReusableToolsOf(player.getInventory());
    }

    /** Protected reusable tools in an inventory, by count. Public for the client-side plan preview (EMI and JEI). */
    public static Map<Item, Integer> protectedReusableToolsOf(Inventory inv) {
        Map<Item, Integer> counts = new HashMap<>();

        for (int i : materialSlots(inv)) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            if (!com.sabbs.fabricate.ItemProtection.isProtected(stack)) continue;
            if (!IngredientHeuristics.isReusableItem(stack.getItem())) continue;
            counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
        }

        return counts;
    }

    /**
     * The full pool of materials available to {@code player}: their own
     * inventory, plus the contents of any Sophisticated backpack they can reach
     * - carried (open or closed) or worn in a Curios slot - when
     * {@link com.sabbs.fabricate.ModConfig#INCLUDE_BACKPACK_INVENTORY}
     * is enabled. This is the single source of truth for planning, the
     * pre-execute availability check, and failure explanations, so they all
     * agree on what the player can reach.
     */
    static Map<Item, Integer> buildMaterialMap(ServerPlayer player) {
        Map<Item, Integer> counts = materialInventoryToMap(player.getInventory());

        if (com.sabbs.fabricate.ModConfig.INCLUDE_BACKPACK_INVENTORY.get()) {
            Map<Item, Integer> storage =
                com.sabbs.fabricate.integration.sophisticated.SophisticatedStorageAccess.readStorage(player);
            for (var e : storage.entrySet()) {
                counts.merge(e.getKey(), e.getValue(), Integer::sum);
            }
        }

        return counts;
    }

    /**
     * Inventory slots Fabricate may take materials from: the 36 main slots and
     * the offhand. Worn armor is left alone; nobody expects a craft to strip
     * the boots off their feet.
     */
    static int[] materialSlots(Inventory inv) {
        int main = Math.min(Inventory.INVENTORY_SIZE, inv.getContainerSize());
        boolean hasOffhand = Inventory.SLOT_OFFHAND < inv.getContainerSize();
        int[] slots = new int[main + (hasOffhand ? 1 : 0)];
        for (int i = 0; i < main; i++) slots[i] = i;
        if (hasOffhand) slots[main] = Inventory.SLOT_OFFHAND;
        return slots;
    }

    /** {@link com.sabbs.fabricate.ModConfig#MAX_CRAFT_DEPTH}, or the default if the server config isn't loaded. */
    public static int maxCraftDepth() {
        try {
            return com.sabbs.fabricate.ModConfig.MAX_CRAFT_DEPTH.get();
        } catch (IllegalStateException notLoaded) {
            return 16;
        }
    }

    private static void dec(Map<Item, Integer> map, Item item, int amount) {
        int v = map.getOrDefault(item, 0) - amount;

        if (v <= 0) {
            map.remove(item);
        } else {
            map.put(item, v);
        }
    }

    private static String formatItemMap(Map<Item, Integer> map) {
        if (map == null || map.isEmpty()) {
            return "{}";
        }

        StringBuilder sb = new StringBuilder("{");
        boolean first = true;

        for (var entry : map.entrySet()) {
            if (!first) {
                sb.append(", ");
            }

            first = false;

            ResourceLocation id = ForgeRegistries.ITEMS.getKey(entry.getKey());

            sb.append(id == null ? String.valueOf(entry.getKey()) : id.toString())
                .append("=")
                .append(entry.getValue());
        }

        sb.append("}");
        return sb.toString();
    }

    private static String describeStack(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return "empty";
        }

        ResourceLocation id = ForgeRegistries.ITEMS.getKey(stack.getItem());

        return (id == null ? String.valueOf(stack.getItem()) : id.toString())
            + " x"
            + stack.getCount();
    }

    static String displayItem(Item item) {
        return item.getDefaultInstance().getHoverName().getString();
    }

    private static String idOrName(ResourceLocation id, String fallback) {
        return id == null ? fallback : id.toString();
    }

    private static int ceilDiv(int a, int b) {
        return (a + b - 1) / b;
    }
}