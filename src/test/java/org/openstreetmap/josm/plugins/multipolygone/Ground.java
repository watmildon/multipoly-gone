package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.operation.buffer.BufferOp;
import org.locationtech.jts.operation.buffer.BufferParameters;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;

/**
 * What ways cover on the ground, for {@link BreakJudge} and {@link UnglueJudge}. Shares no code with
 * the plugin on purpose, or both would make the same mistake.
 */
final class Ground {

    static final GeometryFactory GF = new GeometryFactory();

    /** How much shorter a unit to the east is than one to the north, if the map is in degrees. */
    private static double east = 1;

    private Ground() { }

    /**
     * How long a metre is near a way: longer on a Mercator map, the further away from the equator the more.
     * Call this before anything else here, as it also sets the scale to the east.
     */
    static double metre(Way near) {
        boolean degrees = ProjectionRegistry.getProjection().getMetersPerUnit() > 1000;
        double cosine = Math.cos(Math.toRadians(near.getBBox().getCenter().lat()));
        east = degrees ? cosine : 1;
        return degrees ? 1 / 111319.49 : 1 / cosine;
    }

    /** One area for each segment of a road, all points up to a distance, but not beyond the ends. */
    static List<Geometry> segmentAreas(Way road, double distance) {
        List<Geometry> areas = new ArrayList<>();
        for (int i = 1; i < road.getNodesCount(); i++) {
            areas.add(BufferOp.bufferOp(line(road.getNode(i - 1), road.getNode(i)), distance, 8, BufferParameters.CAP_FLAT));
        }
        return areas;
    }

    /** One area for each segment of a road, all points up to a distance. */
    static List<Geometry> roundSegmentAreas(Way road, double distance) {
        List<Geometry> areas = new ArrayList<>();
        for (int i = 1; i < road.getNodesCount(); i++) {
            areas.add(line(road.getNode(i - 1), road.getNode(i)).buffer(distance, 16));
        }
        return areas;
    }

    static LineString line(Node from, Node to) {
        return GF.createLineString(new Coordinate[] {coordinate(from), coordinate(to)});
    }

    /** The area inside each ring that the ways form, or null if they leave something over. */
    static List<Geometry> polygonize(Collection<Way> ways) {
        List<Geometry> areas = new ArrayList<>();
        List<Geometry> lines = new ArrayList<>();
        for (Way w : ways) {
            if (w.isClosed()) {
                areas.add(ringArea(w));
            } else {
                lines.add(GF.createLineString(w.getNodes().stream().map(Ground::coordinate).toArray(Coordinate[]::new)));
            }
        }
        // Lines on top of each other must become one first
        Polygonizer polygonizer = new Polygonizer();
        if (!lines.isEmpty()) polygonizer.add(OverlayNGRobust.union(lines));
        if (!polygonizer.getDangles().isEmpty() || !polygonizer.getCutEdges().isEmpty()) return null;
        for (Object area : polygonizer.getPolygons()) {
            areas.add((Geometry) area);
        }
        return areas;
    }

    static Geometry ringArea(Way w) {
        return ringArea(w.getNodes());
    }

    static Polygon ringArea(List<Node> nodes) {
        return GF.createPolygon(nodes.stream().map(Ground::coordinate).toArray(Coordinate[]::new));
    }

    static Coordinate coordinate(Node n) {
        return coordinate(n.getEastNorth());
    }

    static Coordinate coordinate(EastNorth en) {
        return new Coordinate(en.east() * east, en.north());
    }

    static Geometry minus(Geometry a, Geometry b) {
        Geometry rest = OverlayNGRobust.overlay(a, b, OverlayNG.DIFFERENCE);
        // Where edges meet there can be lines as well
        List<Polygon> areas = new ArrayList<>();
        for (int i = 0; i < rest.getNumGeometries(); i++) {
            if (rest.getGeometryN(i) instanceof Polygon area) areas.add(area);
        }
        return GF.createMultiPolygon(areas.toArray(Polygon[]::new));
    }

    static Geometry and(Geometry a, Geometry b) {
        return OverlayNGRobust.overlay(a, b, OverlayNG.INTERSECTION);
    }

    static boolean isClockwise(List<Node> ring) {
        double sum = 0;
        for (int i = 1; i < ring.size(); i++) {
            // Relative to the first node, or rounding would matter
            Coordinate start = coordinate(ring.get(0));
            Coordinate a = coordinate(ring.get(i - 1));
            Coordinate b = coordinate(ring.get(i));
            sum += (a.x - start.x) * (b.y - start.y) - (b.x - start.x) * (a.y - start.y);
        }
        return sum < 0;
    }

    static Geometry union(Collection<Geometry> parts) {
        return parts.isEmpty() ? GF.createPolygon() : OverlayNGRobust.union(parts);
    }
}
