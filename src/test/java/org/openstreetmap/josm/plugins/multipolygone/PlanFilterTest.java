package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** Filtering the Simplify list by operation (issue #31). */
class PlanFilterTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final PlanFilter CHAINED_AND_DISSOLVED =
        new PlanFilter(EnumSet.of(FixOpType.CONSOLIDATE_RINGS, FixOpType.DISSOLVE), true);

    private final DataSet ds = JosmTestSetup.loadDataSet("testdata-proposed.osm");

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
    }

    private static Set<FixOpType> operations(FixPlan plan) {
        return plan.getOperations().stream().map(FixOp::getType).collect(Collectors.toSet());
    }

    private static List<FixPlan> matching(List<FixPlan> plans, PlanFilter filter) {
        return plans.stream().filter(filter).collect(Collectors.toList());
    }

    /** Members of every relation, to see which ones a fix touched. */
    private Map<Relation, List<RelationMember>> members() {
        Map<Relation, List<RelationMember>> result = new HashMap<>();
        ds.getRelations().stream().filter(r -> !r.isDeleted()).forEach(r -> result.put(r, r.getMembers()));
        return result;
    }

    @Test
    void exactFilter_matchesOnlyThatCombination() {
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds);
        List<FixPlan> found = matching(plans, CHAINED_AND_DISSOLVED);
        assertFalse(found.isEmpty());
        found.forEach(p -> assertEquals(CHAINED_AND_DISSOLVED.operations(), operations(p)));
    }

    @Test
    void simpleFilter_leavesOutEverythingElse() {
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds);
        Set<Set<FixOpType>> kinds = new HashSet<>();
        matching(plans, PlanFilter.SIMPLE).forEach(p -> kinds.add(operations(p)));
        assertTrue(kinds.containsAll(List.of(Set.of(FixOpType.DISSOLVE), CHAINED_AND_DISSOLVED.operations())));
        assertTrue(kinds.stream().allMatch(PlanFilter.SIMPLE.operations()::containsAll), kinds::toString);
        assertEquals(plans, matching(plans, PlanFilter.ALL));
    }

    @Test
    void choices_coverEveryPlanOnce_andKeepTheCurrentOne() {
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds);
        List<PlanFilter> choices = PlanFilter.choicesFor(plans, PlanFilter.ALL);
        assertEquals(List.of(PlanFilter.ALL, PlanFilter.SIMPLE), choices.subList(0, 2));
        assertEquals(plans.size(), choices.stream().filter(PlanFilter::exact)
            .mapToInt(f -> matching(plans, f).size()).sum());
        assertEquals(choices.size(), choices.stream().map(PlanFilter::getLabel).distinct().count());

        // Once everything it matched is fixed, the filter must not silently turn into "All"
        assertEquals(List.of(PlanFilter.ALL, PlanFilter.SIMPLE, CHAINED_AND_DISSOLVED),
            PlanFilter.choicesFor(List.of(), CHAINED_AND_DISSOLVED));
    }

    /** "All Gone" repeats until nothing changes. No pass may do more than the filter allows. */
    @Test
    void allGoneWithFilter_leavesOtherRelationsAlone() {
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds);
        List<FixPlan> shown = matching(plans, CHAINED_AND_DISSOLVED);
        Set<Relation> shownRelations = shown.stream().map(FixPlan::getRelation).collect(Collectors.toSet());
        Map<Relation, List<RelationMember>> before = members();
        assertTrue(plans.size() > shown.size());

        MultipolygonFixer.fixRelationsUntilConvergence(shown, CHAINED_AND_DISSOLVED);

        shownRelations.forEach(r -> assertTrue(r.isDeleted(), r::toString));
        before.keySet().removeAll(shownRelations);
        assertEquals(before, members());
    }

    /** The plan can change between listing and fixing, for example after a download. */
    @Test
    void planThatTurnedIntoSomethingElse_isNotCarriedOut() {
        FixPlan shown = MultipolygonAnalyzer.findFixableRelations(ds).stream()
            .filter(p -> Set.of(FixOpType.DISSOLVE).equals(operations(p))).findFirst().orElseThrow();
        Relation relation = shown.getRelation();
        Way outer = relation.getMember(0).getWay();
        relation.addMember(new RelationMember("inner", outer));
        List<RelationMember> members = relation.getMembers();

        MultipolygonFixer.fixRelations(List.of(shown), new PlanFilter(EnumSet.of(FixOpType.DISSOLVE), true));

        assertFalse(relation.isDeleted());
        assertEquals(members, relation.getMembers());
    }
}
