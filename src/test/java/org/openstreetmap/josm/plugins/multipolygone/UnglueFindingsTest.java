package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.Projection;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.data.projection.Projections;

/**
 * One small map for each problem that {@link UnglueFuzzTest} has found. Points are written as "lat,lon",
 * in units of about 111 m. The forest is mostly a square of 8 by 8.
 */
class UnglueFindingsTest {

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

    private final Projection projection = ProjectionRegistry.getProjection();

    @AfterEach
    void restoreProjection() {
        ProjectionRegistry.setProjection(projection);
    }

    /** Pulls the edge of the forest off the roads. */
    private void unglue(OsmPrimitive forest) {
        UngluePlan plan = PolygonUngluer.analyze(forest, ds);
        assertNotNull(plan, "there should be a plan");
        PolygonUnglueFixer.execute(plan);
    }

    private void assertNoPlan(String reason, OsmPrimitive forest) {
        assertNull(PolygonUngluer.analyze(forest, ds));
        assertEquals(reason, PolygonUngluer.whyNoPlan(forest));
    }

    /** Asserts how many units north of the equator the southern edge of the forest is. */
    private static void assertSouthernEdge(double expected, Way forest) {
        assertEquals(expected, forest.getNodes().stream().mapToDouble(Node::lat).min().getAsDouble() * 1000, 0.001);
    }

    @Test
    void outlineKeepsItsDirectionAndItsStart() {
        Way forest = forest("8,8 0,8 0,0 8,0 8,8");
        Way other = forest("20,20 20,28 28,28 28,20 20,20");
        road(10, "0,0 0,8");
        road(10, "20,20 20,28");
        unglue(forest);
        unglue(other);
        assertEquals(nodes.get("8,8"), forest.firstNode());
        assertEquals(nodes.get("8,0"), forest.getNode(3));
        assertEquals(nodes.get("28,28"), other.firstNode());
        assertEquals(nodes.get("28,20"), other.getNode(1));
    }

    @Test
    void nodesThatNothingNeeds_areDeleted() {
        Way forest = forest("0,0 0,8 0.01,8 8,8 8,0 0.01,0 0,0");
        node("0.01,0").put("natural", "tree");
        road(10, "0,-4 0,0 0,8 0,12");
        way("8,8 9,9");
        unglue(forest);
        assertTrue(node("0.01,8").isDeleted());
        assertFalse(node("0.01,0").isDeleted(), "is a tree");
        assertFalse(node("0,8").isDeleted(), "the road uses it");
        assertTrue(ds.getNodes().stream().noneMatch(n -> !n.isDeleted() && !n.hasKeys() && n.getReferrers().isEmpty()));
    }

    /** The road leaves the edge and goes on through the forest, which is not a reason to divide that. */
    @Test
    void roadThatGoesOnThroughTheForest_isOnlyCutOutAtTheEdge() {
        Way forest = forest(SQUARE);
        road(10, "0,-4 0,0 0,8 4,4 9,4");
        unglue(forest);
        assertSouthernEdge(5 * METRE, forest);
        assertTrue(forest.containsNode(node("8,0")) && forest.containsNode(node("8,8")));
        assertTrue(area(forest) > 63.5, "lost a part: " + area(forest));
    }

    /** It swings into the forest by a meter, but is still the road that the forest is glued to. */
    @Test
    void roadWithMoreNodesThanTheEdge_isCutOutAsAWhole() {
        Way forest = forest(SQUARE);
        road(10, "0,0 " + METRE + ",4 0,8");
        unglue(forest);
        assertFalse(forest.containsNode(node("0,0")) || forest.containsNode(node("0,8")));
        assertTrue(area(forest) > 63.5 && area(forest) < 63.65, "area " + area(forest));
        assertNull(PolygonUngluer.analyze(forest, ds), "nothing is left to do");
    }

    /** Only the ends of the edge are on the road, which goes around the forest between them. */
    @Test
    void roadThatTakesADetour_isNotGlued() {
        Way forest = forest(SQUARE);
        road(10, "0,0 -2,4 0,8");
        assertNoPlan(null, forest);
    }

    private static final String L_SHAPE = "0,0 0,8.1 8.3,8.1 8.3,4.1 4.2,3.9 4.3,0 0,0";

    /** Asserts that the forest keeps half the width of the road, 5 m, away from the corner that the road goes around. */
    private void assertAwayFromCorner(Way forest) {
        double distance = GeometryUtils.wayToJtsPolygon(forest).distance(new GeometryFactory().createPoint(new Coordinate(0.0039, 0.0042)));
        assertEquals(5, distance * 1000 / METRE, 0.05);
        assertNull(PolygonUngluer.analyze(forest, ds), "nothing is left to do");
    }

    /**
     * The road also runs through the forest, so only a part of it is cut out. That part goes on around the corner,
     * even if nodes of the road that the forest does not have are not exactly on its edge.
     */
    @Test
    void roadAroundACorner_leavesNoThorn() {
        Way forest = forest(L_SHAPE);
        road(10, "8.3,4.1 6.2,4.03 4.2,3.9 4.22,2 4.3,0 1.7,2.3 2.9,7.1");
        unglue(forest);
        assertAwayFromCorner(forest);
    }

    /** The same corner, but another way goes on there. */
    @Test
    void waysThatMeetAtACorner_leaveNoThorn() {
        Way forest = forest(L_SHAPE);
        road(10, "8.3,4.1 4.2,3.9");
        road(10, "4.2,3.9 4.3,0");
        unglue(forest);
        assertAwayFromCorner(forest);
    }

    /** Both roads end at the corner of the forest, so nothing is cut out beyond it. */
    @Test
    void roadsAlongTheSameEdge_endSquare() {
        Way forest = forest("0,0 0,4 -4,4 -4,8 8,8 8,0 0,0");
        road(10, "0,0 0,4");
        road(10, "0,4 0.001,2 0,0");
        unglue(forest);
        assertTrue(GeometryUtils.wayToJtsPolygon(forest).distance(new GeometryFactory().createPoint(new Coordinate(0.004, 0))) < 1e-9);
    }

    /** The outline goes on to 0,8 and straight back. Without that it runs along the southern road as well. */
    @Test
    void roadBesideASpike_isPulledOffAtOnce() {
        Way forest = forest("0,0 0,8 0,4 8,4 8,0 0,0");
        road(10, "0,0 8,0");
        road(10, "0,0 0,4");
        unglue(forest);
        assertSouthernEdge(5 * METRE, forest);
        assertEquals((8 - 5 * METRE) * (4 - 5 * METRE), area(forest), 0.001);
        assertNull(PolygonUngluer.analyze(forest, ds), "nothing is left to do");
    }

    /** The same, but it is the only road at the edge. */
    @Test
    void onlyRoadIsBesideASpike_isPulledOff() {
        Way forest = forest("0,0 0,8 0,4 8,4 8,0 0,0");
        road(10, "0,0 0,4");
        unglue(forest);
        assertEquals(8 * 4 - 5 * METRE * 4, area(forest), 0.001);
        assertNull(PolygonUngluer.analyze(forest, ds), "nothing is left to do");
    }

    private static double area(Way way) {
        return GeometryUtils.wayToJtsPolygon(way).getArea() * 1e6;
    }

    /** The road is as wide as the neck between the two halves of the forest. */
    @Test
    void forestThatWouldFallApart_isLeftAlone() {
        Way forest = forest("0,0 0,3 3.95,3 3.95,5 0,5 0,8 8,8 8,5 4,5 4,3 8,3 8,0 0,0");
        road(12, "3.95,3 3.95,5");
        assertNoPlan("Can't unglue, that would divide it", forest);
    }

    @Test
    void clearingBesideTheRoad_staysInside() {
        Relation forest = forestWithClearing(way("0.02,3 0.02,5 2,4 0.02,3"));
        road(10, "0,0 0,8");
        assertNoPlan("Can't unglue, one of its inner ways is too close to the road", forest);
    }

    @Test
    void clearingFurtherAway_isNoProblem() {
        Relation forest = forestWithClearing(way("1,3 1,5 2,4 1,3"));
        road(10, "0,0 0,8");
        unglue(forest);
        assertSouthernEdge(5 * METRE, (Way) forest.getMember(0).getMember());
    }

    @Test
    void treeWhereTheNewEdgeRuns_isNotPartOfIt() {
        Way forest = forest(SQUARE);
        road(10, "0,0 0,8");
        Node tree = node((5.1 * METRE) + ",0");
        tree.put("natural", "tree");
        Node loose = node((5.1 * METRE) + ",8");
        unglue(forest);
        assertFalse(forest.containsNode(tree));
        assertFalse(forest.containsNode(loose));
    }

    @Test
    void houseAndPathWhereTheNewEdgeRuns_areNotGluedToIt() {
        Way forest = forest(SQUARE);
        road(10, "0,0 0,8");
        Way house = way((5.1 * METRE) + ",0 0.02,-1 0.03,-1 " + (5.1 * METRE) + ",0");
        house.put("building", "yes");
        Way path = way((5.1 * METRE) + ",8 1,9");
        path.put("highway", "path");
        unglue(forest);
        assertFalse(forest.containsNode(house.firstNode()));
        assertFalse(forest.containsNode(path.firstNode()));
    }

    /** The new edge goes round the bend, with several points near the same node of the field. */
    @Test
    void nodeOfTheNeighbour_isUsedOnce() {
        Way forest = forest("0,0 1,4 0,8 8,8 8,0 0,0");
        road(3, "0,0 1,4 0,8");
        Way field = forest((1 + 1.55 * METRE) + ",4 2,3 2,5 " + (1 + 1.55 * METRE) + ",4");
        unglue(forest);
        assertTrue(forest.containsNode(field.firstNode()), "neighbours stay connected");
        assertEquals(forest.getNodesCount() - 1, new HashSet<>(forest.getNodes()).size());
    }

    /** A fence that ends where it starts is still a line. */
    @Test
    void closedFenceWhereTheNewEdgeRuns_isNotGluedToIt() {
        Way forest = forest(SQUARE);
        road(10, "0,0 0,8");
        Way fence = way((5.1 * METRE) + ",0 0.02,-1 0.03,-1 " + (5.1 * METRE) + ",0");
        fence.put("barrier", "fence");
        unglue(forest);
        assertFalse(forest.containsNode(fence.firstNode()));
    }

    /** These are areas, though JOSM does not say so for the campsite. */
    @Test
    void fencedFieldAndCampsite_stayConnected() {
        Way forest = forest(SQUARE);
        road(10, "0,0 0,8");
        Way field = way((5.1 * METRE) + ",0 0.02,-1 0.03,-1 " + (5.1 * METRE) + ",0");
        field.put("landuse", "meadow");
        field.put("barrier", "fence");
        Way campsite = way((5.1 * METRE) + ",8 0.02,9 0.03,9 " + (5.1 * METRE) + ",8");
        campsite.put("tourism", "camp_site");
        unglue(forest);
        assertTrue(forest.containsNode(field.firstNode()));
        assertTrue(forest.containsNode(campsite.firstNode()));
    }

    /** The outline of the neighbour has no tags of its own, but is an area because of its relation. */
    @Test
    void neighbourThatIsAMultipolygon_staysConnected() {
        Way forest = forest(SQUARE);
        road(10, "0,0 0,8");
        Way outline = way((5.1 * METRE) + ",0 0.02,-1 0.03,-1 " + (5.1 * METRE) + ",0");
        Relation meadow = new Relation(nextId++, 1);
        meadow.put("type", "multipolygon");
        meadow.put("landuse", "meadow");
        meadow.addMember(new RelationMember("outer", outline));
        add(meadow);
        unglue(forest);
        assertTrue(forest.containsNode(outline.firstNode()));
    }

    /** These are areas themselves, and areas may share their edges. */
    @ParameterizedTest
    @ValueSource(strings = {"highway=pedestrian area=yes", "highway=service area=yes", "highway=pedestrian place=square",
        "railway=platform", "highway=platform", "waterway=dam", "waterway=riverbank", "railway=signal_box building=yes",
        "highway=services", "highway=bus_stop public_transport=platform"})
    void squareOrPlatformBesideTheArea_isNotARoad(String tags) {
        Way forest = forest(SQUARE);
        tag(way("0,0 0,8 -1,8 -1,0 0,0"), tags);
        road(10, "0,0 8,0");
        unglue(forest);
        assertSouthernEdge(0, forest); // only the edge at the road moves
        assertFalse(forest.containsNode(node("0,0")));
        assertTrue(forest.containsNode(node("0,8")));
    }

    /** Only together the ways are an outline. */
    @Test
    void outlineOfASquareInPieces_isNotARoad() {
        Way forest = forest(SQUARE);
        Relation square = new Relation(nextId++, 1);
        square.put("type", "multipolygon");
        square.put("highway", "pedestrian");
        for (String points : List.of("0,0 0,8", "0,8 -1,8 -1,0 0,0")) {
            Way part = way(points);
            part.put("highway", "pedestrian");
            square.addMember(new RelationMember("outer", part));
        }
        add(square);
        assertNoPlan(null, forest);
    }

    /** A road remains a road if it ends where it starts, or if it is also the edge of a forest. */
    @ParameterizedTest
    @ValueSource(strings = {"highway=service", "highway=pedestrian", "highway=footway area=no",
        "highway=residential junction=roundabout landuse=grass"})
    void roadThatEndsWhereItStarts_isStillARoad(String tags) {
        Way forest = forest(SQUARE);
        tag(way("0,0 0,8 -1,8 -1,0 0,0"), tags + " width=10");
        unglue(forest);
        assertSouthernEdge(5 * METRE, forest);
    }

    @Test
    void roadThatIsTheEdgeOfAnotherArea_isStillARoad() {
        Way forest = forest(SQUARE);
        Way road = way("0,0 0,8");
        tag(road, "highway=service width=10");
        Relation meadow = new Relation(nextId++, 1);
        meadow.put("type", "multipolygon");
        meadow.put("landuse", "meadow");
        meadow.addMember(new RelationMember("outer", road));
        meadow.addMember(new RelationMember("outer", way("0,8 -1,8 -1,0 0,0")));
        add(meadow);
        unglue(forest);
        assertSouthernEdge(5 * METRE, forest);
    }

    private static void tag(Way way, String tags) {
        for (String tag : tags.split(" ")) {
            way.put(tag.split("=")[0], tag.split("=")[1]);
        }
    }

    /** At 60 degrees north a metre is twice as long on the map as at the equator. */
    @Test
    void offsetFarFromTheEquator_isHalfTheWidthOfTheRoad() {
        ProjectionRegistry.setProjection(Projections.getProjectionByCode("EPSG:3857"));
        Way forest = forest("60000,0 60000,8 60008,8 60008,0 60000,0");
        road(10, "60000,0 60000,8");
        unglue(forest);
        assertSouthernEdge(60000 + 5 * METRE, forest);
    }

    /** Where the road turns sharply onto the edge, its corridor ends square to the edge. */
    @Test
    void roadThatComesFromInside_leavesNoThorn() {
        Way forest = forest("0,0 0,8 8,8 8,0 0,0");
        road(10, "8,1 0,8 0,0");
        unglue(forest);
        assertSouthernEdge(5 * METRE, forest);
        assertEquals(5, forest.getNodesCount());
    }

    @Test
    void outlineThatCrossesItself_isLeftAlone() {
        Way forest = forest("0,0 0,8 8,0 8,8 0,0");
        road(10, "0,0 0,8");
        assertNoPlan("Can't unglue, its outline crosses itself", forest);
    }

    /** Boundaries often follow roads on purpose. */
    @Test
    void outlineOfABoundary_staysOnTheRoad() {
        Way outline = way(SQUARE);
        Relation forest = new Relation(nextId++, 1);
        forest.put("type", "multipolygon");
        forest.put("landuse", "forest");
        forest.addMember(new RelationMember("outer", outline));
        add(forest);
        Relation village = new Relation(nextId++, 1);
        village.put("type", "boundary");
        village.addMember(new RelationMember("outer", outline));
        add(village);
        road(10, "0,0 0,8");
        assertNoPlan("Can't unglue, its outline is part of a boundary", forest);
    }

    /** Something that is not downloaded could need the outline where it is. */
    @Test
    void outlineWithUnknownParents_isNotChanged() {
        Way forest = forest(SQUARE);
        road(10, "0,0 0,8");
        forest.setReferrersDownloaded(false);
        UngluePlan plan = PolygonUngluer.analyze(forest, ds);
        assertNotNull(plan, "so that the panel can offer the download");
        PolygonUnglueFixer.execute(plan);
        assertSouthernEdge(0, forest);
        assertFalse(UndoRedoHandler.getInstance().hasUndoCommands());
    }
}
