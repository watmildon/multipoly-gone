package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** Problems that {@link FuzzTest} has found, each on the smallest map that shows it. */
class FuzzFindingsTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private final Map<String, Node> nodes = new HashMap<>();
    /** Positive IDs, because the plugin keeps the history of existing objects only. */
    private long nextId = 1;

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
    }

    /** The same "row,column" is the same node. */
    private Node node(String rowAndColumn) {
        return nodes.computeIfAbsent(rowAndColumn, k -> {
            String[] rc = k.split(",");
            Node n = new Node(nextId++, 1);
            n.setCoor(new LatLon(Double.parseDouble(rc[0]) * 0.001, Double.parseDouble(rc[1]) * 0.001));
            return add(n);
        });
    }

    private Way way(String nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(Stream.of(nodes.split(" ")).map(this::node).collect(Collectors.toList()));
        return add(w);
    }

    private Way way(String nodes, String key, String value) {
        Way w = way(nodes);
        w.put(key, value);
        return w;
    }

    private Relation relation(String type, String key, String value, Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", type);
        r.put(key, value);
        for (int i = 0; i < roleThenWay.length; i += 2) {
            r.addMember(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        return add(r);
    }

    private Relation wood(Object... roleThenWay) {
        return relation("multipolygon", "natural", "wood", roleThenWay);
    }

    private <T extends OsmPrimitive> T add(T primitive) {
        primitive.setReferrersDownloaded(true);
        ds.addPrimitive(primitive);
        return primitive;
    }

    /** All Gone, which must leave nothing damaged and nothing to do. */
    private void allGone() {
        MapSnapshot before = new MapSnapshot(ds);
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
        assertEquals(List.of(), before.findDamage());
        assertEquals(List.of(), MultipolygonAnalyzer.findFixableRelations(ds));
    }

    private List<Way> woods() {
        return ds.getWays().stream().filter(w -> !w.isDeleted() && w.hasTag("natural", "wood")).collect(Collectors.toList());
    }

    private void assertSkipped(Relation relation, SkipReason reason) {
        List<SkipReason> reasons = MultipolygonAnalyzer.analyzeAll(ds, null).getSkipResults().stream()
            .filter(s -> s.getRelation() == relation).map(SkipResult::getReason).collect(Collectors.toList());
        assertEquals(List.of(reason), reasons);
    }

    // ---- Ways that are listed twice ----

    @Test
    void outerListedTwice_becomesOneArea() {
        Way fence = way("0,0 0,1 1,1 1,0 0,0", "barrier", "fence");
        wood("outer", fence, "outer", fence);
        allGone();
        assertEquals(1, woods().size());
    }

    @Test
    void partOfOutlineListedTwice_isDoneInOneGo() {
        Way twice = way("0,2 1,2 1,1");
        Relation r = wood("outer", way("0,0 0,1 0,2"), "outer", twice, "outer", twice, "outer", way("1,1 1,0 0,0"));
        allGone();
        assertTrue(r.isDeleted());
        assertEquals(1, woods().size());
    }

    /** The fix was right, but the check cut the hole out of one of the two outers only. */
    @Test
    void outerListedTwiceWithTouchingHole_isNotRefused() {
        Way outer = way("0,0 0,1 0,2 1,2 2,2 2,0 0,0");
        wood("outer", outer, "outer", outer, "inner", way("0,1 0,2 1,2 1,1 0,1"));
        allGone();
        assertEquals(1, woods().size());
    }

    /** As above, but with two ways. The check took one of them to have no hole. */
    @Test
    void sameOuterTwiceWithHole_isNotRefused() {
        Relation r = relation("boundary", "natural", "wood", "outer", way("0,0 0,4 4,4 4,0 0,0"),
            "outer", way("0,0 0,4 4,4 4,0 0,0"), "inner", way("1,1 1,2 2,2 1,1"));
        allGone();
        assertEquals(2, r.getMembersCount());
    }

    @Test
    void sameOuterTwiceWithHole_keepsTheHole() {
        Relation r = wood("outer", way("0,0 0,4 4,4 4,0 0,0"),
            "outer", way("0,0 0,4 4,4 4,0 0,0"), "inner", way("1,1 1,2 2,2 1,1"));
        allGone();
        assertEquals(2, r.getMembersCount());
        assertEquals(List.of(), woods());
    }

    /** The part with two ways left, but the relation kept one of the two. */
    @Test
    void sameOuterTwiceWithTags_leavesTheRelation() {
        Relation r = wood("outer", way("0,0 0,4 4,4 4,0 0,0"), "inner", way("1,1 1,2 2,2 1,1"),
            "outer", way("0,6 0,8 2,8 2,6 0,6", "barrier", "fence"),
            "outer", way("0,6 0,8 2,8 2,6 0,6", "barrier", "wall"));
        allGone();
        assertEquals(2, r.getMembersCount());
        assertEquals(1, woods().size());
        assertEquals(2, ds.getWays().stream().filter(w -> !w.isDeleted() && w.hasKey("barrier")).count());
    }

    /** The same, but one way has a node twice in a row. */
    @Test
    void sameOuterTwiceWithRepeatedNode_keepsTheHole() {
        Relation r = wood("outer", way("0,0 0,4 4,4 4,0 0,0"),
            "outer", way("0,0 0,0 0,4 4,4 4,0 0,0", "barrier", "fence"), "inner", way("1,1 1,2 2,2 1,1"));
        allGone();
        assertEquals(2, r.getMembersCount());
        assertEquals(List.of(), woods());
    }

    /** Both ways are something else too, so neither can take the place of the other. */
    @Test
    void sameOuterTwiceWithTags_keepsTheHole() {
        Relation r = wood("outer", way("0,0 0,4 4,4 4,0 0,0", "barrier", "fence"),
            "outer", way("0,0 0,4 4,4 4,0 0,0", "barrier", "wall"), "inner", way("1,1 1,2 2,2 1,1"));
        allGone();
        assertFalse(r.isDeleted());
        assertEquals(List.of(), woods());
    }

    /** The pond was cut out of only one of the two. */
    @Test
    void sameOuterTwiceWithPondAtTheEdge_doesNotCoverThePond() {
        wood("outer", way("0,0 0,1 0,2 0,4 4,4 4,0 0,0"), "outer", way("0,0 0,1 0,2 0,4 4,4 4,0 0,0"),
            "inner", way("0,1 0,2 1,2 1,1 0,1", "natural", "water"));
        allGone();
        assertEquals(1, woods().size());
        assertTrue(woods().get(0).containsNode(node("1,1")));
    }

    // ---- Outer and inner at once ----

    @Test
    void wayThatIsOuterAndInner_isLeftAlone() {
        Way both = way("0,0 0,1 1,1 1,0 0,0");
        assertSkipped(wood("outer", both, "inner", both), SkipReason.OUTER_IS_ALSO_INNER);
    }

    @Test
    void sameRingAsOuterAndInner_isLeftAlone() {
        Relation r = wood("outer", way("0,0 0,1 1,1 1,0 0,0"), "inner", way("1,1 0,1 0,0 1,0 1,1"));
        assertEquals(List.of(), MultipolygonAnalyzer.findFixableRelations(ds), "Replacing one by the other makes no sense");
        assertSkipped(r, SkipReason.OUTER_IS_ALSO_INNER);
    }

    // ---- Things left behind ----

    /** A way with only a source counted as a feature of its own, so it was not cleaned up. */
    @Test
    void innerWithOnlyASource_isNotLeftBehind() {
        Way inner = way("0,1 0,2 1,2 1,1 0,1", "source", "survey");
        wood("outer", way("0,0 0,1 0,2 1,2 2,2 2,0 0,0"), "inner", inner);
        allGone();
        assertTrue(inner.isDeleted());
        assertEquals(1, woods().size());
    }

    /** With a tagged way in the outline, an existing way was first made into the ring and then deleted. */
    @Test
    void cornerThatOnlyTheHoleNeeded_isDeleted() {
        wood("outer", way("0,0 0,1 0,2 1,2 2,2"), "outer", way("2,2 2,1 3,1 3,0"), "outer", way("2,0 3,0"),
            "outer", way("1,0 2,0", "barrier", "fence"), "outer", way("0,0 1,0"),
            "inner", way("0,1 0,2 1,2 1,1 0,1"));
        allGone();
        assertTrue(node("0,2").isDeleted());
    }

    // ---- Outlines that cross themselves ----

    /** Splitting the relation used to look at the crossing outline once for each of its loops. */
    @Test
    void crossingOutlineNextToAnother_isUsedOnce() {
        wood("outer", way("0,0 2,6 0,6 2,0 0,0"), "inner", way("0.8,0.4 1.2,0.4 1,1 0.8,0.4"),
            "outer", way("4,0 4,4 8,4 8,0 4,0"), "inner", way("5,1 5,2 6,2 6,1 5,1"));
        allGone();
    }

    /** With several crossings, a loop could still touch itself. */
    @Test
    void outlineWithManyCrossings_becomesSimpleLoops() {
        relation("boundary", "natural", "wood", "outer", way("1,0 0,1 3,4 2,0 0,4 1,3 1,0"));
        allGone();
        for (Way loop : ds.getWays()) {
            if (loop.isDeleted()) continue;
            assertTrue(FixVerifier.isSimple(loop.getNodes()), () -> "Touches itself: " + loop.getNodes());
        }
    }

    /** No loop could have the hole. That one relation used to stop the fix for all others. */
    @Test
    void holeAcrossSeveralLoops_doesNotStopTheRest() {
        Relation crossing = wood("outer", way("0,0 2,6 0,6 2,0 0,0"), "inner", way("0.9,2 1.1,2 1.1,4 0.9,4 0.9,2"));
        Relation other = wood("outer", way("4,0 4,4 8,4"), "outer", way("8,4 8,0 4,0"));
        allGone();
        assertFalse(crossing.isDeleted());
        assertTrue(other.isDeleted());
    }

    // ---- Holes ----

    @Test
    void holeInsideAnotherHole_isNotMergedWithIt() {
        Way large = way("1,1 1,2 1,3 3,3 3,1 1,1");
        Way small = way("1,1 1,2 2,2 2,1 1,1");
        Relation r = wood("outer", way("0,0 0,4 4,4 4,0 0,0"), "inner", large, "inner", small);
        assertEquals(List.of(), MultipolygonAnalyzer.findFixableRelations(ds));
        assertEquals(3, r.getMembersCount());
    }

    /** One hole counts as inside and the other does not. Merged, they changed the area. */
    @Test
    void holeThatSticksOut_isNotMergedWithOneThatDoesNot() {
        Relation r = wood("outer", way("1,3 3,4 4,1 1,3"),
            "inner", way("3,1 3,2 3,3 4,3 4,2 4,1 3,1"), "inner", way("3,3 3,2 3,4 3,3"));
        assertSkipped(r, SkipReason.INNER_NOT_CONTAINED_IN_OUTER);
    }

    /** A wood drawn in two parts. One of them left the relation, and lost its half of the clearing. */
    @Test
    void holeAcrossTwoOuters_keepsBothInTheRelation() {
        Relation r = wood("outer", way("0,0 0,2 4,2 4,0 0,0"), "outer", way("0,2 0,4 4,4 4,2 0,2"),
            "inner", way("1,1 1,3 3,3 3,1 1,1"));
        assertSkipped(r, SkipReason.INNER_ACROSS_OUTERS);
    }

    @Test
    void holeAcrossTwoOuters_doesNotPreventChaining() {
        Relation r = wood("outer", way("0,0 0,2 4,2"), "outer", way("4,2 4,0 0,0"),
            "outer", way("0,2 0,4 4,4 4,2 0,2"), "inner", way("1,1 1,3 3,3"), "inner", way("3,3 3,1 1,1"));
        allGone();
        assertEquals(3, r.getMembersCount());
    }

    @Test
    void holeAcrossTwoOuters_letsAnotherOuterGo() {
        Way apart = way("6,0 6,4 8,4 8,0 6,0");
        Relation r = wood("outer", way("0,0 0,2 4,2 4,0 0,0"), "outer", way("0,2 0,4 4,4 4,2 0,2"),
            "inner", way("1,1 1,3 3,3 3,1 1,1"), "outer", apart);
        allGone();
        assertEquals(List.of(apart), woods());
        assertEquals(3, r.getMembersCount());
    }

    /** The parts are apart, which is normally a reason to split the relation. */
    @Test
    void holeAcrossSeparateOuters_isNotSplitUp() {
        Relation r = wood("outer", way("0,0 0,2 4,2 4,0 0,0"), "outer", way("0,3 0,5 4,5 4,3 0,3"),
            "inner", way("1,1 1,4 3,4 3,1 1,1"));
        assertSkipped(r, SkipReason.INNER_ACROSS_OUTERS);
    }

    /** All of the eastern outer is cleared. It was taken for an island in the clearing. */
    @Test
    void holeAcrossTwoOuters_canCoverOneOfThem() {
        Relation r = wood("outer", way("0,0 0,2 2,2 2,0 0,0"), "outer", way("0,2 0,3 2,3 2,2 0,2"),
            "inner", way("0,1 0,2 0,3 2,3 2,2 2,1 0,1"));
        assertSkipped(r, SkipReason.INNER_ACROSS_OUTERS);
    }

    @Test
    void islandInAHoleThatTouchesTheOutline_canGo() {
        Way island = way("2,1 2,2 3,2 3,1 2,1");
        wood("outer", way("0,0 0,4 4,4 4,0 0,0"), "inner", way("0,0 1,3 3,3 3,1 0,0"), "outer", island);
        allGone();
        assertTrue(woods().contains(island));
    }

    /**
     * The clearing covers the west of both outers. Without the pond, all that was left of the northern
     * outer there was a piece inside the clearing, like an island in it.
     */
    @Test
    void holeAcrossTwoOuters_isNotFilledWhenAnotherLeaves() {
        Relation r = wood("outer", way("3,0 3,1 3,2 3,3 3,4 4,4 4,3 4,2 4,1 4,0 3,0"),
            "outer", way("1,0 1,1 1,2 1,3 2,3 3,3 4,3 4,2 4,1 4,0 3,0 2,0 1,0"),
            "inner", way("1,0 1,1 1,2 2,2 3,2 4,2 4,1 4,0 3,0 2,0 1,0", "highway", "residential"),
            "inner", way("3,2 3,3 4,3 4,2 3,2", "natural", "water"));
        allGone();
        assertFalse(r.isDeleted());
    }

    /** The two loops of the southern outer meet at a new node, which moved its edge off 1,3 by a hair. */
    @Test
    void holeThatTouchesACutEdge_isNotInside() {
        Relation r = wood("outer", way("1,0 1,4 2,3 1,0"), "outer", way("0,4 0,1 4,2 3,1 0,4"),
            "inner", way("1,3 1,4 2,4 3,4 4,4 4,3 3,3 2,3 1,3"));
        r.put("name", "Big Wood");
        assertSkipped(r, SkipReason.INNER_NOT_CONTAINED_IN_OUTER);
    }

    // ---- Outers that meet at two nodes, with a gap in between ----

    /** Each half was joined to the wrong side of the gap, so that both covered it. */
    @Test
    void outersAroundAGap_doNotCoverIt() {
        wood("outer", way("0,2 0,0 4,0 4,2"), "outer", way("4,2 2,3 0,2"),
            "outer", way("0,2 0,4 4,4 4,2"), "outer", way("4,2 2,1 0,2"));
        allGone();
        assertEquals(2, woods().size());
    }

    /** The gap became an outer inside the other outer. */
    @Test
    void boundaryAroundAGap_doesNotGetAnOuterInsideAnother() {
        Relation r = relation("boundary", "natural", "wood",
            "outer", way("0,2 0,0 4,0 4,2"), "outer", way("4,2 4,4 0,4 0,2"),
            "outer", way("0,2 2,1 4,2"), "outer", way("4,2 2,3 0,2"),
            "inner", way("2,0.2 2,0.6 3,0.4 2,0.2"));
        allGone();
        assertEquals(3, r.getMembersCount());
        for (Way outer : List.copyOf(r.getMemberPrimitives(Way.class)).subList(0, 2)) {
            assertEquals(1, Stream.of("0,0", "0,4").filter(corner -> outer.containsNode(node(corner))).count());
        }
    }

    /** A mistake in the roles, which multipolygons were already skipped for. */
    @Test
    void boundaryWithAHoleThatHasNoRole_isLeftAlone() {
        Relation r = relation("boundary", "natural", "wood",
            "outer", way("0,2 0,0 4,0"), "outer", way("4,0 4,4 0,4 0,2"),
            "", way("0,2 2,1 3,2"), "", way("3,2 2,3 0,2"),
            "inner", way("2,0.2 2,0.6 3,0.4 2,0.2"));
        assertSkipped(r, SkipReason.NESTED_OUTER_RINGS);
    }

    /** The same, but one of the ways also belongs to another boundary, so not everything could be chained. */
    @Test
    void holeWithoutRoleNextToSharedBoundary_isLeftAlone() {
        Way shared = way("0,0 0,4");
        relation("boundary", "boundary", "administrative", "outer", shared, "outer", way("0,4 -4,4 -4,0 0,0"));
        Relation r = relation("boundary", "natural", "wood", "outer", shared, "outer", way("0,4 4,4 4,0 0,0"),
            "", way("0,0 1,2"), "", way("1,2 2,1 0,0"));
        assertSkipped(r, SkipReason.NESTED_OUTER_RINGS);
    }

    /** The same with a way that is listed twice, so that not everything could be chained at first. */
    @Test
    void holeWithoutRoleAndWayListedTwice_isLeftAlone() {
        Way twice = way("0,0 0,4");
        Relation r = wood("outer", twice, "outer", twice, "outer", way("0,4 4,4 4,0 0,0"),
            "", way("0,0 1,2"), "", way("1,2 2,1 0,0"));
        assertSkipped(r, SkipReason.NESTED_OUTER_RINGS);
    }

    /** The same with a pond, which is a proper hole. That kept the mistake from being noticed. */
    @Test
    void holeWithoutRoleNextToPond_isLeftAlone() {
        Way shared = way("0,0 0,4");
        relation("boundary", "boundary", "administrative", "outer", shared, "outer", way("0,4 -4,4 -4,0 0,0"));
        Relation r = relation("boundary", "natural", "wood", "outer", shared, "outer", way("0,4 4,4 4,0 0,0"),
            "", way("0,0 1,2"), "", way("1,2 2,1 0,0"), "inner", way("2,2 2,3 3,3 3,2 2,2", "natural", "water"));
        assertSkipped(r, SkipReason.NESTED_OUTER_RINGS);
    }

    /** The outline seemed to have loose ends, and the holes that touch those were taken for parts of it. */
    @Test
    void holesNextToWayListedTwice_stayHoles() {
        Way twice = way("0,0 0,1");
        wood("outer", twice, "outer", twice, "outer", way("0,1 0,2"), "outer", way("0,2 1,2"),
            "outer", way("1,1 1,2"), "outer", way("1,0 1,1"), "outer", way("0,0 1,0"),
            "outer", way("0,4 0,5 1,5 1,4 0,4"),
            "inner", way("0,0 0,1 1,1 1,0 0,0"), "inner", way("0,1 0,2 1,2 1,1 0,1"));
        allGone();
        assertEquals(1, woods().size());
    }

    /** Nothing is left of the area. In the end, one way was its outer and its inner. */
    @Test
    void holeThatIsTheWholeOutline_isLeftAlone() {
        Relation r = wood("outer", way("0,0 0,2 2,2"), "outer", way("2,2 2,0 0,0"), "inner", way("0,0 0,2 2,2 2,0 0,0"));
        assertSkipped(r, SkipReason.OUTER_IS_ALSO_INNER);
    }

    /** The hole moved from the outer that crosses itself to the other one, when the first was cut up. */
    @Test
    void holeInTwoOuters_staysWhereItIs() {
        wood("outer", way("1,4 3,3 0,2 1,1 4,0 1,4"), "inner", way("1,2 3,1 2,2 1,2"),
            "outer", way("4,3 0,2 0,0 4,3", "natural", "scrub"));
        allGone();
    }

    // ---- Mapping that makes no sense ----

    /** An outer that encloses nothing, with a hole of its own. Split off, the hole was gone from the wood. */
    @Test
    void outerThatEnclosesNothing_isLeftAlone() {
        Relation r = wood("outer", way("0,0 0,5 5,5 5,0 0,0"), "outer", way("0,0 1,1 0,0"), "outer", way("2,2 3,2 2,2"),
            "inner", way("2,2 2,3 3,3 3,2 2,2"));
        assertSkipped(r, SkipReason.WAY_RUNS_BACK);
    }

    /** The hole has a spike into the western outer, so it seemed to belong there. */
    @Test
    void holeWithASpikeIntoAnotherOuter_isLeftAlone() {
        Relation r = wood("outer", way("0,3 0,4 4,4 4,3 0,3"), "outer", way("0,1 4,2 0,3 0,1"),
            "inner", way("3,2 1,4 0,3 2,4 2,3 3,2"));
        assertSkipped(r, SkipReason.WAY_RUNS_BACK);
    }

    /** Each click cut it up in another way, or not at all. */
    @Test
    void outlineThatRunsBackAlongItself_isNotCutUp() {
        Relation r = relation("boundary", "natural", "wood", "outer", way("1,0 4,2 0,1 3,0 0,1 1,1 1,0"));
        assertSkipped(r, SkipReason.BOUNDARY_NO_OPS);
    }

    /** Two outers overlap, and the hole covers some of both. One of them left with ground that the hole takes away. */
    @Test
    void holeInOverlappingOuters_isLeftAlone() {
        Relation r = wood("outer", way("1,1 1,2 1,3 1,4 2,4 3,4 3,3 3,2 3,1 2,1 1,1"),
            "outer", way("2,3 2,4 3,4 4,4 4,3 3,3 2,3"),
            "inner", way("2,1 2,2 2,3 2,4 3,4 4,4 4,3 4,2 4,1 3,1 2,1"),
            "outer", way("3,1 3,2 3,3 4,3 4,2 4,1 3,1"));
        assertSkipped(r, SkipReason.OUTERS_OVERLAP);
    }

    /** Two ways that are nothing but the same node were replaced by each other over and over. */
    @Test
    void waysWithoutASegment_areNoDuplicates() {
        wood("outer", way("0,0 0,2 2,2 2,0 0,0"), "inner", way("1,1 1,1 1,1"));
        wood("outer", way("0,4 0,6 2,6 2,4 0,4"), "inner", way("1,1 1,1 1,1"));
        allGone();
    }

    // ---- Others ----

    /** What was wrong already is not the fault of the fix. */
    @Test
    void wayWithOneNode_doesNotStopTheRest() {
        relation("boundary", "natural", "wood", "inner", way("5,5"),
            "outer", way("0,0 0,1 1,1 1,0 0,0"), "outer", way("1,1 1,0 0,0 0,1 1,1"));
        allGone();
        assertEquals(2, ds.getWays().stream().filter(w -> !w.isDeleted()).count());
    }

    /** The way of a hole became the outline of the other area with the same outline. */
    @Test
    void holeKeepsItsHistory() {
        Way east = way("0,2 0,3 1,3");
        Way west = way("1,2 1,1");
        Way first = way("0,0 0,1 0,2");
        Way last = way("1,1 1,0 0,0");
        Way middle = way("1,3 1,2");
        Way hole1 = way("0,1 0,2 1,2 1,1 0,1");
        Way hole2 = way("0,2 0,3 1,3 1,2 0,2");
        relation("boundary", "natural", "wood", "outer", first, "outer", east, "outer", middle, "outer", west,
            "outer", last, "inner", hole1, "inner", hole2);
        wood("outer", first, "outer", east, "outer", middle, "outer", west, "outer", last);
        allGone();
        for (Way hole : List.of(hole1, hole2)) {
            assertFalse(!hole.isDeleted() && hole.containsNode(node("0,0")), "A hole turned into the outline");
        }
    }

    @Test
    void longestUntaggedWayLivesOn() {
        Way tiny = way("0,0 0,1");
        Way longest = way("0,1 0,2 1,2 2,2 2,1");
        wood("outer", tiny, "outer", longest, "outer", way("2,1 2,0 0,0", "barrier", "fence"));
        allGone();
        assertTrue(tiny.isDeleted());
        assertEquals(List.of(longest), woods());
    }

    /** The second pass had the same to do for the second pond as the first pass for the first one. */
    @Test
    void sameKindOfFixAgain_isNotTheEnd() {
        Relation r = wood("outer", way("0,1 0,3 1,3 2,3 3,3 3,2 3,1 0,1"),
            "inner", way("2,2 2,3 2,4 3,4 4,4 4,3 4,2 3,2 2,2", "natural", "water"),
            "inner", way("1,2 1,2", "natural", "water"),
            "inner", way("2,2 2,3 3,3 3,2 2,2", "natural", "water"));
        allGone();
        assertEquals(2, r.getMembersCount());
    }

    /** The first pass took one of the four outers apart, and the next had as many left to do as before. */
    @Test
    void sameKindOfSplitAgain_isNotTheEnd() {
        wood("outer", way("1,0 0,2 2,3 4,0 0,1 1,0", "highway", "residential"), "outer", way("4,1 4,1 0,3 4,1 4,1"),
            "outer", way("1,0 1,2 1,1 1,2 1,0", "natural", "residential"),
            "outer", way("4,2 4,2", "natural", "residential"));
        allGone();
    }

    /** One hole is made larger first and then joined with the other. The nodes in between were left over. */
    @Test
    void holesJoinedInTwoSteps_leaveNoNodeBehind() {
        Relation r = wood("outer", way("0,0 0,9 9,9 9,0 0,0"), "inner", way("1,4 1,5 2,5 3,5 4,5 4,4 3,4 2,4 1,4"),
            "inner", way("1,3 1,4 2,4 3,4 4,4 4,3 1,3"), "inner", way("3,5 3,7 1,5", "natural", "water"));
        allGone();
        assertEquals(2, r.getMembersCount());
        assertTrue(node("2,4").isDeleted());
    }

    // ---- Holes and parts of a relation that is split ----

    /** The hole lies in the western outer. It touches the eastern one, on the edge between the two. */
    @Test
    void holeThatTouchesAnotherOuter_staysInItsOwn() {
        wood("outer", way("0,0 0,2 2,2 2,0 0,0"), "outer", way("1,2 0,3 2,3 1,2"), "inner", way("1,2 1.5,1 0.5,1 1,2"));
        allGone();
        assertEquals(1, woods().size(), "Only the eastern outer has no hole");
    }

    /** The two ways without a role are a hole too. They became an area of their own, along with the hole that touches it. */
    @Test
    void holeWithoutRoleInPieces_isLeftAlone() {
        Relation r = wood("outer", way("0,0 0,4 4,4"), "outer", way("4,4 4,0 0,0"),
            "", way("1,1 1,2 2,2"), "", way("2,2 2,1 1,1"), "inner", way("2,2 2,3 3,3 3,2 2,2"));
        assertSkipped(r, SkipReason.NESTED_OUTER_RINGS);
    }

    /** A line divides the clearing. The smaller half was turned into wood. */
    @Test
    void holeDividedByALine_staysWhole() {
        Way clearing = way("1,1 1,2 1,4 3,4 3,2 3,1 1,1");
        Relation r = wood("outer", way("0,0 0,5 5,5"), "outer", way("5,5 5,0 0,0"),
            "inner", clearing, "inner", way("1,2 2,2.5 3,2"));
        allGone();
        assertEquals(3, r.getMembersCount(), "The outline can be joined up, but the line is none of our business");
        assertEquals(6, clearing.getNodesCount() - 1);
    }

    /** The clearing runs right across the finished outer. It went along with the unfinished one. */
    @Test
    void holeAcrossOuterNextToUnfinishedOne_isNotFilledIn() {
        Way finished = way("0,0 0,4 4,4 4,0 0,0");
        Relation r = wood("outer", finished, "outer", way("0,8 0,9 1,9"), "outer", way("1,9 2,9 2,8"),
            "inner", way("1,-1 1,5 2,5 2,-1 1,-1"));
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
        assertFalse(finished.hasKeys());
        assertTrue(r.getMemberPrimitives().contains(finished));
        assertEquals(1, ds.getRelations().size());
    }

    // ---- Shapes that are hard to measure ----

    /** The hole has a spike (from 4,1 to 2,2 and back). It was taken to have no area, and left without a trace. */
    @Test
    void holeWithASpike_isNotLost() {
        wood("outer", way("1,1 1,2 1,3 1,4 2,4 3,4 4,4 4,3 4,2 4,1 3,1 2,1 1,1"),
            "inner", way("2,2 4,1 2,3 1,2 1,1 4,1 2,2", "natural", "water"), "inner", way("1,4 2,3 1,4"));
        allGone();
    }

    @Test
    void outlineThatCannotBeMeasured_doesNotStopTheRest() {
        wood("outer", way("4,4 0,4 2,1 0,4 2,2 1,0 4,0 4,4"));
        Relation fine = wood("outer", way("10,0 10,1 11,1"), "outer", way("11,1 11,0 10,0"));
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
        assertTrue(fine.isDeleted());
    }
}
