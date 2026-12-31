package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.Polygon;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Way;

/**
 * A road can enclose part of the area, which must not be lost. For the road here, JTS also filled
 * the loop when it was asked for the area of the road.
 */
class BreakRoadLoopTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final double UNIT = 0.0005;
    private final DataSet ds = new DataSet();

    /** Each point is a row and a column. */
    private Way way(int[]... points) {
        Way w = new Way();
        for (int[] p : points) {
            LatLon position = new LatLon(30 + p[0] * UNIT, p[1] * UNIT);
            Node node = ds.getNodes().stream().filter(n -> n.getCoor().equalsEpsilon(position)).findFirst().orElse(null);
            if (node == null) {
                node = new Node(position);
                ds.addPrimitive(node);
            }
            w.addNode(node);
        }
        ds.addPrimitive(w);
        return w;
    }

    private void assertNothingIsLost(int firstRow, int lastRow, int[]... roadPoints) {
        Way forest = way(new int[] {firstRow, -1}, new int[] {firstRow, 13}, new int[] {lastRow, 13},
            new int[] {lastRow, -1}, new int[] {firstRow, -1});
        forest.put("landuse", "forest");
        Way road = way(roadPoints);
        road.put("highway", "service");
        road.put("width", "6");

        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan);
        // Wherever there is no forest any more, the road must be near: it is 6 m wide
        GeometryFactory factory = new GeometryFactory();
        Geometry lost = toPolygon(forest);
        for (BreakPlan.ResultPolygon piece : plan.getResultPolygons()) {
            Geometry area = factory.createPolygon(toCoordinates(piece.coordinates));
            for (BreakPlan.ResultRing inner : piece.newInnerRings) {
                area = area.difference(factory.createPolygon(toCoordinates(inner.coordinates)));
            }
            lost = lost.difference(area);
        }
        double nearby = 3.1 / 111_320;
        for (int i = 1; i < road.getNodesCount(); i++) {
            lost = lost.difference(factory.createLineString(toCoordinates(List.of(
                road.getNode(i - 1).getEastNorth(), road.getNode(i).getEastNorth()))).buffer(nearby));
        }
        assertEquals(0, lost.getArea() / toPolygon(forest).getArea(), 1e-9);
    }

    private static Polygon toPolygon(Way way) {
        return new GeometryFactory().createPolygon(toCoordinates(way.getNodes().stream().map(Node::getEastNorth).toList()));
    }

    /** A degree to the east is shorter than one to the north. */
    private static Coordinate[] toCoordinates(List<EastNorth> points) {
        double east = Math.cos(Math.toRadians(30.008));
        return points.stream().map(p -> new Coordinate(p.getX() * east, p.getY())).toArray(Coordinate[]::new);
    }

    @Test
    void loopWithItsFirstSegmentTwice() {
        assertNothingIsLost(6, 11, new int[] {8, 4}, new int[] {5, 11}, new int[] {12, 10}, new int[] {8, 4}, new int[] {5, 11});
    }
}
