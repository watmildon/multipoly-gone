package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.tools.Geometry;
import org.openstreetmap.josm.tools.Pair;

/**
 * One small map for each problem that {@link BreakFuzzTest} has found. Points are written as "lat,lon",
 * in units of about 111 m. The forest is mostly a square of 8 by 8.
 */
class BreakFindingsTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final String SQUARE = "0,0 0,8 8,8 8,0 0,0";
    private static final double METRE = 1 / 111.31949;

    private final DataSet ds = new DataSet();
    private final Map<String, Node> nodes = new HashMap<>();
    private long nextId = 1;

    @BeforeEach
    void setUp() {
        UndoRedoHandler.getInstance().clean();
    }

    private Node node(String point) {
        return nodes.computeIfAbsent(point, p -> {
            String[] latLon = p.split(",");
            Node n = new Node(nextId++, 1);
            n.setCoor(new LatLon(Double.parseDouble(latLon[0]) * 0.001, Double.parseDouble(latLon[1]) * 0.001));
            return add(n);
        });
    }

    private <T extends OsmPrimitive> T add(T p) {
        p.setReferrersDownloaded(true);
        ds.addPrimitive(p);
        return p;
    }

    private Way way(String points) {
        Way w = new Way(nextId++, 1);
        List<Node> wayNodes = new ArrayList<>();
        for (String point : points.split(" ")) {
            wayNodes.add(node(point));
        }
        w.setNodes(wayNodes);
        return add(w);
    }

    private Way forest(String points) {
        Way w = way(points);
        w.put("landuse", "forest");
        return w;
    }

    private Relation forestWithClearing(Way... clearing) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", "multipolygon");
        r.put("landuse", "forest");
        r.addMember(new RelationMember("outer", way(SQUARE)));
        for (Way w : clearing) {
            r.addMember(new RelationMember("inner", w));
        }
        return add(r);
    }

    private void road(int width, String points) {
        Way w = way(points);
        w.put("highway", "service");
        w.put("width", String.valueOf(width));
    }

    /** Breaks up the forest, and returns the new forests. */
    private List<OsmPrimitive> breakUp(OsmPrimitive forest) {
        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan, "there should be a plan");
        PolygonBreakFixer.execute(plan);
        return ds.allNonDeletedPrimitives().stream().filter(p -> p.isNew() && p.hasTag("landuse", "forest")).toList();
    }

    /** Neither of the roads touches the clearing in more than a point, but nothing connects the two halves. */
    @Test
    void roadToTwoCornersOfAClearing_dividesTheForest() {
        Way clearing = way("3,4 4,5 5,4 4,3 3,4");
        Relation forest = forestWithClearing(clearing);
        road(6, "-1,4 3,4");
        road(6, "5,4 9,4");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertTrue(pieces.stream().allMatch(p -> p instanceof Way w && w.containsNode(node("3,4"))), "both go along the clearing");
        assertTrue(clearing.isDeleted());
    }

    @Test
    void clearingAcrossTheEdge_isCutOut() {
        Way clearing = way("3,-2 3,3 5,3 5,-2 3,-2");
        Relation forest = forestWithClearing(clearing);
        road(6, "-1,6 9,6");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertTrue(pieces.stream().allMatch(Way.class::isInstance), "no clearing sticks out of a piece");
        assertEquals(1, pieces.stream().filter(p -> ((Way) p).containsNode(node("3,3"))).count());
        assertTrue(clearing.isDeleted());
    }

    @Test
    void clearingOutsideTheForest_doesNotStayBehind() {
        Way clearing = way("3,10 4,11 5,10 3,10");
        Relation forest = forestWithClearing(clearing);
        road(6, "-1,4 9,4");

        assertEquals(2, breakUp(forest).size());
        assertTrue(clearing.isDeleted());
        assertTrue(node("3,10").isDeleted());
    }

    /** The straight way also lies along the closed one, but still belongs to the other clearing. */
    @Test
    void clearingOfTwoWaysNextToAnother_isAClearing() {
        Relation forest = forestWithClearing(way("2,2 2,4 4,4 4,2 2,2"), way("4,2 4,4"), way("4,4 5,3 4,2"));
        road(6, "-1,6 9,6");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertEquals(1, pieces.stream().filter(p -> p instanceof Relation r && r.getMembersCount() == 4).count());
    }

    @Test
    void clearingWithASpike_isCutOutOnce() {
        Relation forest = forestWithClearing(way("3,3 3,5 5,5 6,6 5,5 5,3 3,3"));
        road(6, "-1,4 9,4");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertTrue(pieces.stream().allMatch(p -> p instanceof Way w && w.getNodesCount() > 5), "both go around the clearing");
    }

    @Test
    void clearingThatEnclosesNothing_doesNotMatter() {
        Relation forest = forestWithClearing(way("3,3 4,5 5,6 4,5 3,3"));
        road(6, "-1,4 9,4");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertTrue(pieces.stream().allMatch(Way.class::isInstance));
    }

    @Test
    void clearingThatCrossesItself_isNamedAsTheReason() {
        Relation forest = forestWithClearing(way("3,3 5,5 5,3 3,5 3,3"));
        road(6, "-1,6 9,6");
        assertNull(PolygonBreaker.analyze(forest, ds));
        assertEquals("Can't break, one of its inner ways crosses itself", MultipolyGoneDialog.whyNoBreakPlan(forest, ds));
    }

    /** A road that is an area, or a platform, does not divide anything. */
    @Test
    void squareAndPlatformInTheArea_areNotRoads() {
        Way forest = forest(SQUARE);
        Way square = way("3,3 3,5 5,5 5,3 3,3");
        square.put("highway", "service");
        square.put("area", "yes");
        way("-1,6 9,6 9,7 -1,7 -1,6").put("railway", "platform");
        road(6, "-1,1 9,1");
        assertEquals(2, breakUp(forest).size());
    }

    /** A road that ends where it starts is still a road. */
    @Test
    void roadAroundABlock_dividesTheForest() {
        Way forest = forest(SQUARE);
        road(6, "3,3 3,5 5,5 5,3 3,3");
        assertEquals(2, breakUp(forest).size());
    }

    /** The three roads all end at 4,4, each of them square. */
    @ParameterizedTest
    @ValueSource(strings = {"6 9,5", "6 9,4.1", "6 9,8", "3 9,5"})
    void junction_leavesNoThorn(String third) {
        Way forest = forest(SQUARE);
        road(6, "-1,4 4,4");
        road(Integer.parseInt(third.split(" ")[0]), "4,4 " + third.split(" ")[1]);
        road(6, "4,4 4,9");
        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(3, pieces.size());
        assertNothingWithin(Integer.parseInt(third.split(" ")[0]) / 2.0, "4,4", pieces);
    }

    /** The second road goes on from 20 cm outside of the forest, and does not touch it. */
    @Test
    void roadThatGoesOnOutside_leavesNoThorn() {
        Way forest = forest(SQUARE);
        String end = (-0.2 * METRE) + ",4";
        road(6, "9,6 " + end);
        road(6, end + " -1,5");
        assertNothingWithin(3, end, breakUp(forest));
    }

    /** Asserts that the edges of the pieces are at least this many meters away from a point. */
    private void assertNothingWithin(double meters, String point, List<OsmPrimitive> pieces) {
        EastNorth middle = node(point).getEastNorth();
        double metre = 1 / 111319.49; // in degrees
        for (OsmPrimitive p : pieces) {
            for (Way w : p instanceof Relation r ? r.getMemberPrimitives(Way.class) : List.of((Way) p)) {
                for (Pair<Node, Node> edge : w.getNodePairs(false)) {
                    EastNorth closest = Geometry.closestPointToSegment(edge.a.getEastNorth(), edge.b.getEastNorth(), middle);
                    assertTrue(closest.distance(middle) > (meters - 0.03) * metre, "a piece comes too close to the junction");
                }
            }
        }
    }

    /** The road cuts a triangle of about 5 square meters off the corner. */
    @Test
    void tinyPieces_areLeftOut() {
        Way forest = forest(SQUARE);
        double end = (3.2 + 3 * Math.sqrt(2)) * METRE;
        road(6, end + ",0 0," + end);
        road(6, "-1,4 9,4");
        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertFalse(pieces.stream().anyMatch(p -> ((Way) p).containsNode(node("0,0"))));
    }

    @Test
    void roadThatOnlyCutsOffATinyPiece_isNoReasonToBreak() {
        Way forest = forest(SQUARE);
        double end = (3.2 + 3 * Math.sqrt(2)) * METRE;
        road(6, end + ",0 0," + end);
        assertNoPlan("Can't break, that would only cut off pieces smaller than 10 m\u00b2", forest);
    }

    /** It is a little more than 10 square meters. */
    @Test
    void smallPiece_isKept() {
        Way forest = forest(SQUARE);
        double end = (4.6 + 3 * Math.sqrt(2)) * METRE;
        road(6, end + ",0 0," + end);
        assertEquals(2, breakUp(forest).size());
    }

    /** The forest in the loop is too small to be a piece, so it remains part of the forest around it. */
    @Test
    void tinyPieceInALoop_isNotCutOut() {
        Way forest = forest(SQUARE);
        road(2, "4,4 4,4.04 4.04,4.04 4.04,4 4,4");
        assertNoPlan("Can't break, that would only cut off pieces smaller than 10 m\u00b2", forest);
        road(6, "-1,6 9,6");
        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertTrue(pieces.stream().allMatch(Way.class::isInstance));
    }

    /** OSM does not accept ways with more than 2000 nodes. */
    @Test
    void pieceWithTooManyNodes_isRefused() {
        Way forest = forest(SQUARE);
        StringBuilder winding = new StringBuilder("-1,4");
        for (int i = 0; i <= 2100; i++) {
            winding.append(String.format(Locale.ROOT, " %.5f,%.5f", i * 8 / 2100.0, 4 + (i % 2) * 0.05));
        }
        road(2, winding + " 9,4");
        assertNoPlan("Can't break, a piece would have too many nodes", forest);
    }

    private void assertNoPlan(String reason, OsmPrimitive forest) {
        assertNull(PolygonBreaker.analyze(forest, ds));
        assertEquals(reason, MultipolyGoneDialog.whyNoBreakPlan(forest, ds));
    }

    /** JTS leaves out parts of this road. */
    @Test
    void roadThatCrossesItself_isComplete() {
        Way forest = forest(SQUARE);
        road(6, "-1,7 7,6 6,2 5,6 1,7 9,5");
        assertTrue(breakUp(forest).size() > 2);
    }

    /** The last segment is much shorter than the road is wide, and JTS leaves it out. */
    @Test
    void wideRoadWithAShortEnd_isComplete() {
        Way forest = forest(SQUARE);
        road(31, "-1,2 1,2 1,8 5,4 5.0,4.02");
        road(6, "7,-1 7,9");
        assertTrue(breakUp(forest).size() > 1);
    }

    /** The outline goes from its first corner around a clearing, which has no way of its own. */
    @Test
    void clearingWithinTheOutline_staysAClearing() {
        Way forest = forest("0,0 0,8 8,8 8,0 0,0 4,2 2,4 0,0");
        road(6, "-1,6 9,6");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        Relation withClearing = pieces.stream().filter(Relation.class::isInstance).map(Relation.class::cast)
            .findFirst().orElseThrow();
        Way clearing = withClearing.getMember(1).getWay();
        assertEquals("inner", withClearing.getMember(1).getRole());
        assertEquals(Set.of(node("0,0"), node("4,2"), node("2,4")), Set.copyOf(clearing.getNodes()));
    }

    @Test
    void outlineWithASpike_isBrokenUpWithoutIt() {
        Way forest = forest("0,0 0,8 8,8 10,10 8,8 8,0 0,0");
        road(6, "-1,4 9,4");
        assertFalse(PolygonBreaker.isOutlineOdd(forest));

        assertEquals(2, breakUp(forest).size());
        assertTrue(node("10,10").isDeleted());
    }

    /** The edge of the road is 3 mm from a corner of the forest. */
    @Test
    void cornerNextToTheRoad_isUsed() {
        String corner = "0," + (4 + 3.003 * METRE);
        Way forest = forest("0,0 " + corner + " 1,8 8,8 8,0 0,0");
        road(6, "-1,4 9,4");

        List<OsmPrimitive> pieces = breakUp(forest);
        assertEquals(2, pieces.size());
        assertFalse(node(corner).isDeleted());
        assertEquals(1, pieces.stream().filter(p -> ((Way) p).containsNode(node(corner))).count());
        assertEquals(1, ds.getNodes().stream()
            .filter(n -> !n.isDeleted() && n.getCoor().greatCircleDistance(node(corner).getCoor()) < 0.1).count());
    }
}
