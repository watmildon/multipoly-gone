package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openstreetmap.josm.command.ChangeNodesCommand;
import org.openstreetmap.josm.command.ChangePropertyCommand;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.command.DeleteCommand;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** A fix must never damage data it was not meant to change (issue #23). */
class FixVerifierTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
    }

    // ---- Building data ----

    private Node node(double lat, double lon) {
        Node n = new Node(nextId++, 1);
        n.setCoor(new LatLon(lat * 0.001, lon * 0.001));
        n.setReferrersDownloaded(true);
        ds.addPrimitive(n);
        return n;
    }

    private Way way(Node... nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(List.of(nodes));
        w.setReferrersDownloaded(true);
        ds.addPrimitive(w);
        return w;
    }

    private Relation relation(String type, String key, String value, Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", type);
        r.put(key, value);
        List<RelationMember> members = new ArrayList<>();
        for (int i = 0; i < roleThenWay.length; i += 2) {
            members.add(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        r.setMembers(members);
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    private void fixAll() {
        MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds));
    }

    private List<Way> closedWaysWith(String key, String value) {
        return ds.getWays().stream()
            .filter(w -> !w.isDeleted() && w.isClosed() && value.equals(w.get(key)))
            .collect(Collectors.toList());
    }

    /** New ways without tags that belong to nothing. */
    private static Set<Way> strayWays(DataSet data) {
        return data.getWays().stream()
            .filter(w -> !w.isDeleted() && w.isNew() && !w.hasKeys() && w.getReferrers().isEmpty())
            .collect(Collectors.toSet());
    }

    // ---- What the verifier reports ----

    private List<String> problemsAfter(Relation r, Command... commands) {
        List<Command> list = List.of(commands);
        FixVerifier verifier = new FixVerifier(ds, List.of(new FixPlan(r, List.of(), "test")), list);
        FixVerifier.execute(list);
        List<String> problems = verifier.findProblems();
        FixVerifier.undo(list);
        return problems;
    }

    private void assertOneProblem(String expected, List<String> problems) {
        assertEquals(1, problems.size(), problems::toString);
        assertTrue(problems.get(0).contains(expected), problems::toString);
    }

    /** The state reported in issue #23: a relation left with a deleted way as a member. */
    @Test
    void reports_deletedMember() {
        Way outer = way(square(0, 0, 4));
        Relation r = relation("multipolygon", "natural", "wood", "outer", outer);
        assertOneProblem("would contain deleted way", problemsAfter(r, new DeleteCommand(outer)));
        assertFalse(outer.isDeleted());
    }

    @Test
    void reports_lostTags() {
        Way outer = way(square(0, 0, 4));
        outer.put("highway", "service");
        Relation r = relation("multipolygon", "natural", "wood", "outer", outer);
        assertOneProblem("lose its own tags", problemsAfter(r,
            new ChangePropertyCommand(outer, "highway", "track")));
    }

    @Test
    void reports_changedArea_butAcceptsNoChange() {
        Node[] sq = square(0, 0, 4);
        Way outer = way(sq);
        Relation r = relation("multipolygon", "natural", "wood", "outer", outer);
        assertEquals(List.of(), problemsAfter(r, new ChangePropertyCommand(outer, "source", "x")));
        assertOneProblem("area covered by", problemsAfter(r,
            new ChangeNodesCommand(outer, List.of(sq[0], sq[1], sq[2], sq[0]))));
        assertOneProblem("area covered by", problemsAfter(r, new DeleteCommand(r)));
        assertFalse(r.isDeleted(), "The check must be undoable");
    }

    @Test
    void reports_deletedNodeWithTags() {
        Node[] sq = square(0, 0, 4);
        Relation r = relation("multipolygon", "natural", "wood", "outer", way(sq));
        Node tree = node(1, 1);
        tree.put("natural", "tree");
        assertOneProblem("lose its own tags", problemsAfter(r, new DeleteCommand(tree)));
    }

    /** The ground stays the same, but now both the relation and one of its ways are the wood. */
    @Test
    void reports_areaMappedTwice() {
        Way outer = way(square(0, 0, 4));
        Relation r = relation("multipolygon", "natural", "wood", "outer", outer);
        assertOneProblem("mapped twice", problemsAfter(r, new ChangePropertyCommand(outer, "natural", "wood")));
    }

    /** An outline that no longer closes has no area to compare, which is damage in itself. */
    @Test
    void reports_outlineThatFallsApart() {
        Node[] sq = square(0, 0, 4);
        Way outer = way(sq);
        Relation r = relation("multipolygon", "natural", "wood", "outer", outer);
        assertOneProblem("no longer have a proper outline", problemsAfter(r,
            new ChangeNodesCommand(outer, List.of(sq[0], sq[1], sq[2], sq[3]))));
    }

    private Node[] square(double lat, double lon, double size) {
        Node a = node(lat, lon);
        return new Node[] {a, node(lat, lon + size), node(lat + size, lon + size), node(lat + size, lon), a};
    }

    // ---- Damage found by random testing, one case per cause ----

    /** Dissolving a pedestrian relation adds area=yes, which must not look like the other one growing. */
    @Test
    void addedAreaYes_isNotDamage() {
        relation("multipolygon", "highway", "pedestrian", "outer", way(square(0, 0, 4)));
        Relation withArea = relation("multipolygon", "highway", "pedestrian", "outer", way(square(0, 10, 4)));
        withArea.put("area", "yes");
        fixAll();
        assertEquals(2, closedWaysWith("area", "yes").size());
    }

    /** Relation tags that JOSM or the plugin drops on purpose are not lost ground. */
    @Test
    void droppedTags_areNotDamage() {
        Relation r = relation("multipolygon", "natural", "wood", "outer", way(square(0, 0, 4)));
        r.put("source", "survey");
        r.put("created_by", "JOSM");
        r.put("tiger:county", "x");
        fixAll();
        assertEquals(1, closedWaysWith("natural", "wood").size());
    }

    /** Two relations share the same untagged closed outer: each feature needs its own way. */
    @Test
    void sharedOuter_eachRelationKeepsItsTags() {
        Way outer = way(square(0, 0, 4));
        relation("multipolygon", "natural", "wood", "outer", outer);
        relation("multipolygon", "natural", "water", "outer", outer);
        fixAll();
        assertEquals(1, closedWaysWith("natural", "wood").size());
        assertEquals(1, closedWaysWith("natural", "water").size());
    }

    /** An outer that leaves one part of a split relation must not stay a member as well. */
    @Test
    void outerExtractedFromPartOfASplit_leavesTheRelation() {
        Node[] a = square(0, 0, 4);
        Node corner = a[2];
        Node b1 = node(4, 8);
        Node b2 = node(8, 8);
        Node b3 = node(8, 4);
        Node[] c = square(0, 20, 4);
        Way hole = way(square(1, 1, 1));
        Relation wood = relation("multipolygon", "natural", "wood",
            "outer", way(a[0], a[1], corner), "outer", way(corner, a[3], a[0]), "inner", hole,
            "outer", way(corner, b1, b2), "outer", way(b2, b3, corner),
            "outer", way(c[0], c[1], c[2]), "outer", way(c[2], c[3], c[0]));

        fixAll();

        assertEquals(2, wood.getMembersCount());
        assertEquals(Set.of(a[0], a[1], a[2], a[3]), Set.copyOf(wood.getMember(0).getWay().getNodes()));
        assertEquals(hole, wood.getMember(1).getMember());
        assertEquals(Set.of(Set.of(corner, b1, b2, b3), Set.of(c[0], c[1], c[2], c[3])),
            closedWaysWith("natural", "wood").stream()
                .map(w -> Set.copyOf(w.getNodes())).collect(Collectors.toSet()));
    }

    /** Both roles mean outer, so the ways still become a single member. */
    @Test
    void outerWithAndWithoutRole_isOneMember() {
        Node[] sq = square(0, 0, 4);
        Way hole = way(square(1, 1, 1));
        Relation wood = relation("multipolygon", "natural", "wood",
            "", way(sq[0], sq[1], sq[2]), "outer", way(sq[2], sq[3], sq[0]), "inner", hole);
        fixAll();
        assertEquals(2, wood.getMembersCount());
        assertEquals(hole, wood.getMember(1).getMember());
    }

    /** One hole made of two ways, next to one that is a closed way: neither may swallow the other. */
    @Test
    void chainedHoleNextToClosedHole_bothStay() {
        Way outer = way(square(0, 0, 10));
        Node a = node(2, 4);
        Node b = node(4, 4);
        Way west = way(a, node(2, 2), node(4, 2), b);
        Way east = way(a, b, node(4, 6), node(2, 6), a);
        Relation wood = relation("multipolygon", "natural", "wood",
            "outer", outer, "inner", west, "inner", way(a, b), "inner", east);
        fixAll();
        assertEquals(2, wood.getMembersCount(), "The holes share an edge, so they become one");
        assertEquals(6, Set.copyOf(wood.getMember(1).getWay().getNodes()).size());
    }

    /** Holes that fill an outer completely leave nothing of it, before and after. */
    @Test
    void holesThatFillTheirOuter_stay() {
        Node[] sq = square(0, 0, 4);
        Node south = node(0, 2);
        Node north = node(4, 2);
        Node[] c = square(0, 20, 4);
        relation("multipolygon", "natural", "wood",
            "outer", way(sq[0], south, sq[1], sq[2]), "outer", way(sq[2], north, sq[3], sq[0]),
            "inner", way(sq[0], south, north, sq[3], sq[0]),
            "inner", way(south, sq[1], sq[2], north, south),
            "outer", way(c[0], c[1], c[2]), "outer", way(c[2], c[3], c[0]));
        way(sq[0], south, sq[1], sq[2], north, sq[3], sq[0]).put("natural", "water");

        fixAll(); // throws if the hole is lost

        assertEquals(1, closedWaysWith("natural", "wood").size());
    }

    /** Two holes that share an edge become one, so the node in the middle of the edge is left over. */
    private void mergeHolesLeavingOver(Node leftOver) {
        Node a = node(2, 4);
        Node b = node(4, 4);
        relation("multipolygon", "natural", "wood", "outer", way(square(0, 0, 10)),
            "inner", way(a, node(2, 2), node(4, 2), b, leftOver, a),
            "inner", way(a, leftOver, b, node(4, 6), node(2, 6), a));
        fixAll();
        assertEquals(1, ds.getWays().stream().filter(w -> !w.isDeleted() && w.containsNode(a)).count());
        assertTrue(ds.getWays().stream().noneMatch(w -> !w.isDeleted() && w.containsNode(leftOver)));
    }

    @Test
    void leftOverNode_isDeletedIfNothingNeedsIt() {
        Node plain = node(3, 4);
        plain.put("created_by", "JOSM");
        mergeHolesLeavingOver(plain);
        assertTrue(plain.isDeleted());
    }

    @Test
    void leftOverNodeWithTags_stays() {
        Node gate = node(3, 4);
        gate.put("barrier", "gate");
        mergeHolesLeavingOver(gate);
        assertFalse(gate.isDeleted());
        assertEquals("gate", gate.get("barrier"));
    }

    @Test
    void leftOverNodeInAnotherRelation_stays() {
        Node stop = node(3, 4);
        Relation route = new Relation(nextId++, 1);
        route.put("type", "route");
        route.addMember(new RelationMember("stop", stop));
        ds.addPrimitive(route);
        mergeHolesLeavingOver(stop);
        assertFalse(stop.isDeleted());
        assertEquals(stop, route.getMember(0).getMember());
    }

    /** The other way to be left over: on an edge where a hole touches its outer. */
    @Test
    void leftOverNodeWithTagsOnTheOuter_stays() {
        Node gate = node(3, 0);
        gate.put("barrier", "gate");
        Node sw = node(0, 0);
        Node p = node(2, 0);
        Node q = node(4, 0);
        relation("multipolygon", "natural", "wood",
            "outer", way(sw, node(0, 6), node(6, 6), node(6, 0), q, gate, p, sw),
            "inner", way(p, gate, q, node(4, 2), node(2, 2), p));
        fixAll();
        assertEquals(1, closedWaysWith("natural", "wood").size());
        assertFalse(closedWaysWith("natural", "wood").get(0).containsNode(gate));
        assertFalse(gate.isDeleted());
    }

    /** The chained outer matches an existing way that is already a different feature. */
    @Test
    void existingWayWithSameShape_keepsItsTags() {
        Node[] sq = square(0, 0, 4);
        Way existing = way(sq);
        existing.put("natural", "water");
        relation("multipolygon", "natural", "wood",
            "outer", way(sq[0], sq[1], sq[2]), "outer", way(sq[2], sq[3], sq[0]));
        fixAll();
        assertEquals("water", existing.get("natural"));
        assertEquals(1, closedWaysWith("natural", "wood").size());
    }

    /** Merging an inner away drops a node that the new way of a neighbour still needs. */
    @Test
    void nodeNeededByAnotherFix_isNotDeleted() {
        Node shared = node(3, 0);
        // A triangle to the west that touches the wood at the shared node only
        Node t1 = node(2, -3);
        Node t2 = node(4, -3);
        relation("multipolygon", "natural", "water",
            "outer", way(shared, t1, t2), "outer", way(t2, shared));
        // The wood's inner lies along its west edge, on both sides of the shared node
        Node sw = node(0, 0);
        Node p = node(2, 0);
        Node q = node(4, 0);
        Way outer = way(sw, node(0, 6), node(6, 6), node(6, 0), q, shared, p, sw);
        Way inner = way(p, shared, q, node(4, 2), node(2, 2), p);
        relation("multipolygon", "natural", "wood", "outer", outer, "inner", inner);

        fixAll();

        assertFalse(shared.isDeleted());
        assertEquals(1, closedWaysWith("natural", "wood").size());
        assertFalse(closedWaysWith("natural", "wood").get(0).containsNode(shared),
            "Test setup: the merge should drop the shared node");
        assertTrue(closedWaysWith("natural", "water").get(0).containsNode(shared));
    }

    /** The outer is chained and then merged with its inner: the chained way is not needed. */
    /** One fix uses an existing way as its outline while another wants to reshape that same way. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void wayStandingInForAnotherRing_isNotReshaped(boolean meadowFirst) {
        Node a = node(2, 2);
        Node b = node(2, 4);
        Node c = node(4, 4);
        Node d = node(4, 2);
        Way hole = way(a, b, c, d, a);
        Way garden = way(b, node(2, 6), node(4, 6), c, b);
        garden.put("leisure", "garden");
        Way outer = way(square(0, 0, 8));
        Relation wood = relation("multipolygon", "natural", "wood",
            "outer", outer, "inner", hole, "inner", garden);
        Relation meadow = relation("multipolygon", "landuse", "meadow",
            "outer", way(a, b, c), "outer", way(c, d, a));

        List<FixPlan> plans = new ArrayList<>(MultipolygonAnalyzer.findFixableRelations(ds));
        assertEquals(2, plans.size());
        plans.sort(Comparator.comparing(plan -> (plan.getRelation() == meadow) != meadowFirst));
        MultipolygonFixer.fixRelations(plans);

        List<Way> meadows = closedWaysWith("landuse", "meadow");
        assertEquals(1, meadows.size());
        assertEquals(Set.of(a, b, c, d), Set.copyOf(meadows.get(0).getNodes()));
        assertEquals(2, wood.getMembersCount());
    }

    @Test
    void chainedOuterWithTouchingInner_leavesNoStrayWay() {
        Node sw = node(0, 0);
        Node ne = node(6, 6);
        Node p = node(2, 0);
        Node q = node(4, 0);
        relation("multipolygon", "natural", "wood", "outer", way(sw, node(0, 6), ne),
            "outer", way(ne, node(6, 0), q, p, sw), "inner", way(p, q, node(4, 2), node(2, 2), p));
        fixAll();
        assertEquals(1, closedWaysWith("natural", "wood").size());
        assertEquals(Set.of(), strayWays(ds));
    }

    /** One loop of the ring lies inside the other and touches it: a hole, not a second outer. */
    @Test
    void ringWithInteriorLoop_isNotSplitIntoOuters() {
        Node a = node(0, 0);
        Node[] ring = {a, node(0, 10), node(10, 10), node(10, 0), a, node(6, 3), node(6, 6), node(3, 6), a};
        assertNull(SelfIntersectionDecomposer.decomposeIfSelfIntersecting(
            new WayChainBuilder.Ring(List.of(ring), List.of())));
    }

    /** Loops side by side, touching at one node, are still split. */
    @Test
    void ringWithSeparateLoops_isSplitIntoOuters() {
        Node a = node(0, 0);
        Node[] ring = {a, node(0, 5), node(5, 5), node(5, 0), a, node(0, -5), node(-5, -5), node(-5, 0), a};
        assertEquals(2, SelfIntersectionDecomposer.decomposeIfSelfIntersecting(
            new WayChainBuilder.Ring(List.of(ring), List.of())).getSubRings().size());
    }

    /** Two loops touch at a node that both ways pass through, and one loop has a hole. */
    @Test
    void touchingLoopsWithHole_areFixed() {
        Node touch = node(0, 0);
        Node west = node(4, -4);
        Node east = node(6, 9);
        Way first = way(west, touch, node(-6, 9), east);
        Way second = way(east, touch, node(-4, -4), west);
        Relation r = relation("multipolygon", "natural", "wood", "outer", first, "outer", second,
            "inner", way(square(-1, 5, 2)));

        fixAll();
        assertEquals(3, r.getMembersCount(), "First pass: each loop is its own outer");
        assertEquals(0, closedWaysWith("natural", "wood").size());

        fixAll();
        assertFalse(r.isDeleted());
        assertEquals(2, r.getMembersCount(), "Second pass: only the loop with the hole stays");
        assertEquals(1, closedWaysWith("natural", "wood").size());
    }

    /**
     * A ring that is chained from ways whose other users are unknown must leave them alone.
     * With partly downloaded data, ways that belonged to relations outside the downloaded area
     * used to be deleted.
     */
    @Test
    void unknownReferrers_sourceWaysAreKept() {
        Node[] sq = square(0, 0, 4);
        Way south = way(sq[0], sq[1], sq[2]);
        Way north = way(sq[2], sq[3], sq[0]);
        relation("multipolygon", "natural", "wood", "outer", south, "outer", north);
        south.setReferrersDownloaded(false);
        assertFalse(south.isReferrersDownloaded(), "Test setup: needs a positive ID");
        fixAll();
        assertFalse(south.isDeleted());
        assertEquals(List.of(sq[0], sq[1], sq[2]), south.getNodes());
        assertTrue(north.isClosed(), "Control: known to be unused, so it becomes the whole outline");
    }

    // ---- Every test file ----

    /** Fixing everything at once must be accepted too: the checks compare relations with each other. */
    @ParameterizedTest
    @ValueSource(strings = {"testdata.osm", "testdata-proposed.osm", "testdata-geometry.osm",
        "testdata-boundary.osm", "testdata-realworld.osm", "testdata-finalboss.osm",
        "regression/real-data-big-meadow.osm", "regression/real-data-WA-farmland.osm"})
    void fixingWholeFile_isNotRefused(String file) {
        DataSet data = JosmTestSetup.loadDataSet(file);
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(data);
        assertFalse(plans.isEmpty());
        MultipolygonFixer.fixRelations(plans);
        UndoRedoHandler.getInstance().undo();
        MultipolygonFixer.fixRelationsUntilConvergence(plans);
    }

    // ---- Random maps ----

    /**
     * Fixes random maps whose relations share edges, touch themselves and nest. Every fix is
     * verified, so any damage throws. The seed in the message reproduces a failure.
     */
    @Test
    void randomMaps_areNeverDamaged() {
        int fixes = 0;
        for (long seed = 0; seed < 1500; seed++) {
            DataSet map = RandomMap.create(seed);
            Map<Boolean, List<FixPlan>> plans = MultipolygonAnalyzer.findFixableRelations(map).stream()
                .collect(Collectors.partitioningBy(p -> p.getRelation().getUniqueId() % 2 == 0));
            try {
                // One group at a time first, then everything: both ways of working in the panel
                if (!plans.get(true).isEmpty()) {
                    MultipolygonFixer.fixRelations(plans.get(true));
                    fixes++;
                }
                List<FixPlan> rest = MultipolygonAnalyzer.findFixableRelations(map);
                if (!rest.isEmpty()) {
                    MultipolygonFixer.fixRelationsUntilConvergence(rest);
                    fixes++;
                }
            } catch (RuntimeException e) {
                throw new AssertionError("Seed " + seed + ": " + e.getMessage(), e);
            }
            assertEquals(Set.of(), strayWays(map), "Seed " + seed);
            UndoRedoHandler.getInstance().clean();
        }
        assertTrue(fixes > 1000, "Maps should give the fixer plenty to do, got " + fixes);
    }
}
