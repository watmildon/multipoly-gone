package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Picks plans by the operations they consist of (issue #31).
 *
 * @param operations the operations to look for
 * @param exact true if a plan must use all of them, false if it may use any of them and nothing else
 */
record PlanFilter(Set<FixOpType> operations, boolean exact) implements Predicate<FixPlan> {

    static final PlanFilter ALL = new PlanFilter(EnumSet.allOf(FixOpType.class), false);

    /** Plans that only turn the existing outlines into closed ways. */
    static final PlanFilter SIMPLE = new PlanFilter(
        EnumSet.of(FixOpType.CONSOLIDATE_RINGS, FixOpType.DISSOLVE, FixOpType.DEDUPLICATE_WAYS), false);

    @Override
    public boolean test(FixPlan plan) {
        Set<FixOpType> used = operationsOf(plan);
        return exact ? used.equals(operations) : operations.containsAll(used);
    }

    /**
     * The filters worth offering: the two general ones, then one for each combination of
     * operations that occurs, most frequent first. The current filter is always included, so
     * that it stays in force when the last plan it matches has been fixed.
     */
    static List<PlanFilter> choicesFor(List<FixPlan> plans, PlanFilter current) {
        Set<PlanFilter> choices = new LinkedHashSet<>(List.of(ALL, SIMPLE));
        plans.stream()
            .collect(Collectors.groupingBy(plan -> new PlanFilter(operationsOf(plan), true), Collectors.counting()))
            .entrySet().stream()
            .sorted(Comparator.comparing((Map.Entry<PlanFilter, Long> e) -> -e.getValue())
                .thenComparing(e -> e.getKey().getLabel()))
            .forEach(e -> choices.add(e.getKey()));
        choices.add(current);
        return new ArrayList<>(choices);
    }

    String getLabel() {
        if (equals(ALL)) {
            return tr("All");
        }
        if (equals(SIMPLE)) {
            return tr("Only joined or dissolved");
        }
        return operations.stream().map(PlanFilter::nameOf).collect(Collectors.joining(" + "));
    }

    private static Set<FixOpType> operationsOf(FixPlan plan) {
        return plan.getOperations().stream().map(FixOp::getType)
            .collect(Collectors.toCollection(() -> EnumSet.noneOf(FixOpType.class)));
    }

    private static String nameOf(FixOpType type) {
        return switch (type) {
            case CONSOLIDATE_RINGS -> tr("rings joined");
            case CONSOLIDATE_INNERS -> tr("inners merged");
            case DECOMPOSE_SELF_INTERSECTIONS -> tr("self-crossing outlines split");
            case EXTRACT_INNERS -> tr("inners extracted");
            case EXTRACT_OUTERS -> tr("outers extracted");
            case DISSOLVE -> tr("dissolved");
            case TOUCHING_INNER_MERGE -> tr("touching inner merged");
            case SPLIT_RELATION -> tr("relation split");
            case DEDUPLICATE_WAYS -> tr("duplicate ways replaced");
        };
    }
}
