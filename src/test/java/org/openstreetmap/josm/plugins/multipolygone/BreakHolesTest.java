package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.geom.Line2D;
import java.awt.geom.Path2D;
import java.util.ArrayList;
import java.util.List;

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

/**
 * Breaking a forest with clearings must not put forest on a clearing, nor map any of it twice
 * (issue #42). The forest is a square of 10 by 10 units, one unit being about 111 m.
 */
class BreakHolesTest {

    private static final double UNIT = 0.001;

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    private final Way outline = box(0, 0, 10, 10);
    private final Relation forest = new Relation(nextId++, 1);
    private final List<List<Node>> clearings = new ArrayList<>();
    private final List<Way> roads = new ArrayList<>();

    @BeforeEach
    void setUp() {
        UndoRedoHandler.getInstance().clean();
        forest.put("type", "multipolygon");
        forest.put("landuse", "forest");
        forest.addMember(new RelationMember("outer", outline));
        forest.setReferrersDownloaded(true);
        ds.addPrimitive(forest);
    }

    private Node node(double lat, double lon) {
        Node n = new Node(nextId++, 1);
        n.setCoor(new LatLon(lat * UNIT, lon * UNIT));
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

    private Way box(double lat1, double lon1, double lat2, double lon2) {
        Node start = node(lat1, lon1);
        return way(start, node(lat1, lon2), node(lat2, lon2), node(lat2, lon1), start);
    }

    private Way clearing(double lat1, double lon1, double lat2, double lon2) {
        Way hole = box(lat1, lon1, lat2, lon2);
        forest.addMember(new RelationMember("inner", hole));
        clearings.add(hole.getNodes());
        return hole;
    }

    private Way road(Node... nodes) {
        Way road = way(nodes);
        road.put("highway", "residential");
        roads.add(road);
        return road;
    }

    private void breakForest() {
        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan, "there should be a plan");
        PolygonBreakFixer.execute(plan);
        assertTrue(forest.isDeleted());
        assertForestIsRight();
    }

    /** Looks at points all over the area, except those next to a road. */
    private void assertForestIsRight() {
        for (double lat = -0.37; lat < 11; lat += 0.25) {
            for (double lon = -0.37; lon < 11; lon += 0.25) {
                if (isNearRoad(lat, lon)) continue;
                boolean isForest = contains(square(), lat, lon);
                for (List<Node> clearing : clearings) {
                    isForest &= !contains(coordinates(clearing), lat, lon);
                }
                assertEquals(isForest ? 1 : 0, timesMapped(lat, lon), "times mapped as forest at " + lat + ", " + lon);
            }
        }
    }

    private static List<double[]> square() {
        return List.of(new double[] {0, 0}, new double[] {0, 10}, new double[] {10, 10}, new double[] {10, 0});
    }

    private int timesMapped(double lat, double lon) {
        int count = 0;
        for (Way w : ds.getWays()) {
            if (!w.isDeleted() && w.hasTag("landuse", "forest") && contains(coordinates(w.getNodes()), lat, lon)) {
                count++;
            }
        }
        for (Relation r : ds.getRelations()) {
            if (r.isDeleted() || !r.hasTag("landuse", "forest")) continue;
            boolean inside = false;
            for (WayChainBuilder.Ring ring : WayChainBuilder.buildRings(r.getMemberPrimitives(Way.class).stream().toList())
                    .orElseThrow()) {
                inside ^= contains(coordinates(ring.getNodes()), lat, lon);
            }
            if (inside) count++;
        }
        return count;
    }

    private static List<double[]> coordinates(List<Node> nodes) {
        return nodes.stream().map(n -> new double[] {n.lat() / UNIT, n.lon() / UNIT}).toList();
    }

    private static boolean contains(List<double[]> ring, double lat, double lon) {
        Path2D path = new Path2D.Double();
        for (double[] p : ring) {
            if (path.getCurrentPoint() == null) path.moveTo(p[1], p[0]);
            else path.lineTo(p[1], p[0]);
        }
        path.closePath();
        return path.contains(lon, lat);
    }

    private boolean isNearRoad(double lat, double lon) {
        for (Way road : roads) {
            List<double[]> points = coordinates(road.getNodes());
            for (int i = 1; i < points.size(); i++) {
                double[] a = points.get(i - 1);
                double[] b = points.get(i);
                if (Line2D.ptSegDist(a[1], a[0], b[1], b[0], lon, lat) < 0.05) return true;
            }
        }
        return false;
    }

    private List<OsmPrimitive> forests() {
        return ds.allPrimitives().stream()
            .filter(p -> !p.isDeleted() && p.hasTag("landuse", "forest")).toList();
    }

    @Test
    void roadThroughTheMiddleOfAClearing() {
        Way hole = clearing(2, 4, 4, 6);
        road(node(-2, 5), node(12, 5));
        List<Node> corners = hole.getNodes();

        breakForest();

        assertEquals(2, forests().size());
        assertTrue(forests().stream().allMatch(Way.class::isInstance), "no multipolygons needed");
        assertTrue(hole.isDeleted(), "nothing uses the clearing's way any more");
        for (Node corner : corners) {
            assertFalse(corner.isDeleted(), "the pieces follow the edge of the clearing");
            assertEquals(1, corner.getParentWays().size());
        }

        UndoRedoHandler.getInstance().undo();
        assertFalse(forest.isDeleted());
        assertFalse(hole.isDeleted());
        assertEquals(1, forests().size());
        assertEquals(corners, hole.getNodes());
    }

    @Test
    void roadThroughOneSideOfAClearing() {
        Way hole = clearing(2, 2, 4, 6);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertEquals(2, forests().size());
        assertTrue(hole.isDeleted());
    }

    @Test
    void roadAlongTheEdgeOfAClearing() {
        clearing(2, 5, 4, 8);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertEquals(2, forests().size());
    }

    @Test
    void nodesThatNothingUsesAnyMoreGoWithTheClearing() {
        Node start = node(2, 4);
        Node onRoad = node(2, 5.001);
        Node tagged = node(4, 5.001);
        tagged.put("barrier", "gate");
        Way hole = way(start, onRoad, node(2, 6), node(4, 6), tagged, node(4, 4), start);
        forest.addMember(new RelationMember("inner", hole));
        clearings.add(hole.getNodes());
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertTrue(hole.isDeleted());
        assertTrue(onRoad.isDeleted(), "left over without a use");
        assertFalse(tagged.isDeleted(), "has a meaning of its own");
    }

    @Test
    void clearingWithTagsStays() {
        Way hole = clearing(2, 4, 4, 6);
        hole.put("landuse", "meadow");
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertFalse(hole.isDeleted());
        assertEquals("meadow", hole.get("landuse"));
        for (Node corner : hole.getNodes()) {
            assertEquals(2, corner.getParentWays().size(), "the forest shares the meadow's corners");
        }
    }

    @Test
    void clearingThatAnotherRelationNeedsStays() {
        Way hole = clearing(2, 4, 4, 6);
        Relation meadow = new Relation(nextId++, 1);
        meadow.put("type", "multipolygon");
        meadow.put("landuse", "meadow");
        meadow.addMember(new RelationMember("outer", hole));
        ds.addPrimitive(meadow);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertFalse(hole.isDeleted());
        assertEquals(List.of(hole), List.copyOf(meadow.getMemberPrimitivesList()));
    }

    @Test
    void clearingThatSomethingUnknownMayNeedStays() {
        Way hole = clearing(2, 4, 4, 6);
        hole.setReferrersDownloaded(false);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertFalse(hole.isDeleted());
    }

    @Test
    void clearingBesideTheRoadIsKeptAsAHole() {
        Way crossed = clearing(2, 4, 4, 6);
        Way beside = clearing(6, 1, 8, 3);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertTrue(crossed.isDeleted());
        assertEquals(2, forests().size());
        Relation withHole = (Relation) forests().stream().filter(Relation.class::isInstance).findFirst().orElseThrow();
        assertTrue(withHole.getMemberPrimitivesList().contains(beside), "the same way as before");
    }

    @Test
    void clearingNextToOneThatTheRoadCrosses() {
        Way crossed = clearing(2, 4, 4, 6);
        List<Node> corners = crossed.getNodes();
        Way neighbour = way(corners.get(1), node(2, 8), node(4, 8), corners.get(2), corners.get(1));
        neighbour.put("natural", "water");
        forest.addMember(new RelationMember("inner", neighbour));
        clearings.add(neighbour.getNodes());
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertTrue(forests().stream().allMatch(Way.class::isInstance), "a hole must not lie along the outline");
        assertFalse(neighbour.isDeleted());
    }

    /** Two ways that only form a clearing together. */
    private List<Way> clearingOfTwoWays(double lat1, double lon1, double lat2, double lon2) {
        Node a = node(lat1, lon1);
        Node b = node(lat1, lon2);
        Node c = node(lat2, lon2);
        Node d = node(lat2, lon1);
        List<Way> ways = List.of(way(a, b, c), way(c, d, a));
        ways.forEach(w -> forest.addMember(new RelationMember("inner", w)));
        clearings.add(List.of(a, b, c, d));
        return ways;
    }

    @Test
    void clearingOfTwoWaysBesideTheRoad() {
        List<Way> hole = clearingOfTwoWays(2, 1, 4, 3);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertEquals(2, forests().size());
        Relation withHole = (Relation) forests().stream().filter(Relation.class::isInstance).findFirst().orElseThrow();
        assertTrue(withHole.getMemberPrimitivesList().containsAll(hole));
    }

    @Test
    void clearingOfTwoWaysCrossedByTheRoad() {
        List<Way> hole = clearingOfTwoWays(2, 4, 4, 6);
        road(node(-2, 5), node(12, 5));

        breakForest();

        assertEquals(2, forests().size());
        assertTrue(hole.stream().allMatch(Way::isDeleted));
    }

    @Test
    void clearingThatIsNotClosedIsLeftAlone() {
        clearingOfTwoWays(2, 1, 4, 3);
        forest.removeMember(forest.getMembersCount() - 1);
        road(node(-2, 5), node(12, 5));

        assertNull(PolygonBreaker.analyze(forest, ds), "it is not known where the forest is");
    }

    @Test
    void roadsThatEndInTheClearing() {
        clearing(4, 4, 6, 6);
        road(node(5, -2), node(5, 4.5));
        road(node(5, 5.5), node(5, 12));

        breakForest();

        assertEquals(2, forests().size());
    }

    @Test
    void roadThatEndsInTheClearingBreaksNothing() {
        clearing(4, 4, 6, 6);
        road(node(5, -2), node(5, 5));

        assertNull(PolygonBreaker.analyze(forest, ds));
    }

    @Test
    void roadsWithinTheClearingBreakNothing() {
        clearing(2, 2, 8, 8);
        Node start = node(4, 4);
        road(start, node(4, 6), node(6, 6), node(6, 4), start);

        assertNull(PolygonBreaker.analyze(forest, ds));
    }

    @Test
    void roadThatLeavesTheClearingAndComesBack() {
        Way hole = clearing(4, 4, 6, 6);
        road(node(5, 5), node(5, 8), node(8, 8), node(8, 5), node(5, 5.2));

        breakForest();

        assertEquals(2, forests().size(), "the forest within the loop, and the rest around it");
        assertTrue(hole.isDeleted(), "the hole is bigger now");
    }

    @Test
    void roadThatRunsAroundTheClearing() {
        Way hole = clearing(4, 4, 6, 6);
        Node start = node(2, 2);
        road(start, node(2, 8), node(8, 8), node(8, 2), start);

        breakForest();

        assertEquals(2, forests().size());
        assertFalse(hole.isDeleted());
    }
}
