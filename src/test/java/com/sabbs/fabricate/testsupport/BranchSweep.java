package com.sabbs.fabricate.testsupport;

import com.sabbs.fabricate.planner.CraftGraph;
import com.sabbs.fabricate.planner.CraftGraph.IngredientSlot;
import com.sabbs.fabricate.planner.CraftGraph.RecipeEdge;
import com.sabbs.fabricate.planner.CraftPlan;
import com.sabbs.fabricate.planner.CraftPlanner;
import com.sabbs.fabricate.planner.Reachability;
import net.minecraft.world.item.Item;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Runs the planner down every recipe branch of every output, with ingredient choices pinned.
 *
 * <p>For each output item T and each recipe R that makes T, the graph is rebuilt so that R is
 * the only recipe producing T. Each multi-item ingredient slot of R is then also tried one item
 * at a time (and the unpinned slot is tried too), with every combination across slots up to a
 * per-target cap. Each variant is planned from the same raw-material stock the sweep uses.
 *
 * <p>Each planned variant is checked against two rules that don't depend on expected values:
 * <ul>
 *   <li>{@link Kind#INVALID_PLAN}: the plan must replay. Every step's recipe must be in the
 *       variant's graph, and every item a step consumes must be one of that recipe's accepted items.</li>
 *   <li>{@link Kind#UNREACHABLE_PLAN}: the planner returned a plan for a target that reachability says
 *       the variant cannot produce. The two disagree, so one of them is wrong.</li>
 * </ul>
 * And one soft check:
 * <ul>
 *   <li>{@link Kind#MISSED_REACHABLE}: no plan, but the target is reachable. This can be a real gap or
 *       the planner's budget running out, so it is reported rather than failed.</li>
 * </ul>
 */
public final class BranchSweep {

    public enum Kind { INVALID_PLAN, UNREACHABLE_PLAN, MISSED_REACHABLE }

    public record Finding(Kind kind, String target, String branch, String detail) {}

    public record Result(int targets, int variants, int planned, int truncatedTargets,
                         List<Finding> findings) {
        public long count(Kind kind) {
            return findings.stream().filter(f -> f.kind() == kind).count();
        }
    }

    /** Same stock the sweep gives every plan: large enough that quantity never limits a plan. */
    private static final int RAW_STOCK = 10_000;

    private BranchSweep() {}

    public static Result run(RecipeDataset dataset, int maxVariantsPerTarget) {
        Map<Item, Integer> stock = new LinkedHashMap<>();
        for (Item in : dataset.graph().getAllInputItems()) stock.put(in, RAW_STOCK);

        List<RecipeEdge> all = dataset.edges();

        int variants = 0, planned = 0, truncated = 0;
        List<Finding> findings = new ArrayList<>();
        List<Item> targets = new ArrayList<>(dataset.graph().getAllOutputItems());

        for (Item target : targets) {
            String targetName = dataset.idOf(target);
            List<RecipeEdge> producing = dataset.graph().getRecipesProducing(target);
            List<RecipeEdge> nonTarget = new ArrayList<>(all.size());
            for (RecipeEdge e : all) if (e.outputItem() != target) nonTarget.add(e);

            boolean[] cut = {false};
            List<RecipeEdge> branches = new ArrayList<>();
            for (RecipeEdge recipe : producing) {
                branches.addAll(pinnedVariants(recipe, maxVariantsPerTarget, cut));
            }
            if (cut[0]) truncated++;

            for (RecipeEdge branch : branches) {
                variants++;
                List<RecipeEdge> edges = new ArrayList<>(nonTarget.size() + 1);
                edges.addAll(nonTarget);
                edges.add(branch);
                CraftGraph variantGraph = CraftGraph.fromEdges(edges);
                String branchName = describe(branch, dataset);

                // Plan on the variant graph: the planner must see only the branch being tested.
                // The target must not be its own raw material: smithing templates are inputs to
                // the recipe that makes them, and would otherwise sit in stock as a free item.
                Map<Item, Integer> targetStock = new LinkedHashMap<>(stock);
                targetStock.remove(target);
                CraftPlanner planner = new CraftPlanner(variantGraph, 16, 2_500, 1_500, 60_000L);
                Optional<CraftPlan> plan = planner.plan(target, 1, targetStock, true);
                Set<Item> reachable = Reachability.compute(targetStock, variantGraph);
                boolean isReachable = reachable.contains(target);

                if (plan.isPresent()) {
                    planned++;
                    String problem = replayProblem(plan.get(), edges, dataset);
                    if (problem != null) {
                        findings.add(new Finding(Kind.INVALID_PLAN, targetName, branchName, problem));
                    }
                    if (!isReachable) {
                        findings.add(new Finding(Kind.UNREACHABLE_PLAN, targetName, branchName,
                            "planner returned " + plan.get().steps().size()
                                + " step(s) but reachability says the target cannot be produced"));
                    }
                } else if (isReachable) {
                    findings.add(new Finding(Kind.MISSED_REACHABLE, targetName, branchName,
                        "reachable from stock but the planner returned no plan"));
                }
            }
        }
        return new Result(targets.size(), variants, planned, truncated, findings);
    }

    /**
     * The recipe as-is, plus one variant per combination of ingredient choices: each multi-item
     * slot is either left unpinned or pinned to one of its accepted items. Capped; {@code cut[0]}
     * is set when the cap cut combinations off.
     */
    static List<RecipeEdge> pinnedVariants(RecipeEdge recipe, int cap, boolean[] cut) {
        List<List<IngredientSlot>> options = new ArrayList<>();
        for (IngredientSlot slot : recipe.inputs()) {
            List<IngredientSlot> opts = new ArrayList<>();
            opts.add(slot); // unpinned: the planner chooses among every accepted item
            if (slot.acceptedItems().size() > 1) {
                for (Item item : slot.acceptedItems()) opts.add(new IngredientSlot(Set.of(item)));
            }
            options.add(opts);
        }
        long total = 1;
        for (List<IngredientSlot> o : options) total *= o.size();
        if (total > cap) cut[0] = true;

        List<RecipeEdge> out = new ArrayList<>();
        long n = Math.min(total, cap);
        for (long combo = 0; combo < n; combo++) {
            List<IngredientSlot> inputs = new ArrayList<>(options.size());
            long rest = combo;
            for (List<IngredientSlot> o : options) {
                inputs.add(o.get((int) (rest % o.size())));
                rest /= o.size();
            }
            out.add(new RecipeEdge(recipe.id(), inputs, recipe.outputItem(), recipe.outputCount(),
                recipe.requiresCraftingTable(), recipe.sourceRecipe()));
        }
        return out;
    }

    /** Null when the plan replays against its graph; otherwise why it doesn't. */
    static String replayProblem(CraftPlan plan, List<RecipeEdge> graphEdges, RecipeDataset dataset) {
        Set<RecipeEdge> allowed = Collections.newSetFromMap(new IdentityHashMap<>());
        allowed.addAll(graphEdges);
        for (CraftPlan.Step step : plan.steps()) {
            if (!allowed.contains(step.edge())) {
                return "step uses recipe " + step.edge().id() + " that is not in the variant graph";
            }
            if (step.batches() < 1) return "step has " + step.batches() + " batches";
            Set<Item> accepted = new java.util.HashSet<>();
            for (IngredientSlot s : step.edge().inputs()) accepted.addAll(s.acceptedItems());
            for (Map.Entry<Item, Integer> c : step.consumed().entrySet()) {
                if (c.getValue() <= 0) return "step consumes non-positive count of " + dataset.idOf(c.getKey());
                if (!accepted.contains(c.getKey())) {
                    return "step consumes " + dataset.idOf(c.getKey()) + " which recipe "
                        + step.edge().id() + " does not accept";
                }
            }
        }
        if (!plan.steps().isEmpty()) {
            CraftPlan.Step last = plan.steps().get(plan.steps().size() - 1);
            if (last.producedItem() != plan.target()) {
                return "last step produces " + dataset.idOf(last.producedItem()) + ", not the target";
            }
            if (last.producedCount() < plan.targetCount()) {
                return "last step produces " + last.producedCount() + " of " + plan.targetCount() + " requested";
            }
        }
        return null;
    }

    /** The recipe id, plus each slot that is a single item (a pinned choice shows up here). */
    private static String describe(RecipeEdge branch, RecipeDataset dataset) {
        StringBuilder sb = new StringBuilder(branch.id().toString());
        for (int i = 0; i < branch.inputs().size(); i++) {
            IngredientSlot s = branch.inputs().get(i);
            if (s.acceptedItems().size() == 1) {
                sb.append(" [slot ").append(i).append('=')
                  .append(dataset.idOf(s.acceptedItems().iterator().next())).append(']');
            }
        }
        return sb.toString();
    }
}
