package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.Projection;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.data.projection.Projections;

/**
 * Break and Unglue keep the same distance from a road on the ground, whatever the projection, the
 * latitude and the direction of the road (issue #44).
 */
class MapScaleTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static final double METRE = 1 / 111319.49;
    /** UTM 33N and the Swedish grid have their central meridian here. */
    private static final double LON = 15;
    private static final double SIZE = 800;

    private final Projection projection = ProjectionRegistry.getProjection();
    private final DataSet ds = new DataSet();
    private long nextId = 1;
    private double lat;

    @AfterEach
    void restoreProjection() {
        ProjectionRegistry.setProjection(projection);
    }

    static Stream<Arguments> maps() {
        return Stream.of("EPSG:3857", "EPSG:4326", "EPSG:32633", "EPSG:3006").flatMap(code ->
            Stream.of(0.5, 47.6, 69.0).flatMap(lat -> Stream.of(true, false).map(eastWest -> Arguments.of(code, lat, eastWest))));
    }

    /** A node this many metres north and east of the corner of the forest. */
    private Node node(double north, double east) {
        Node n = new Node(nextId++, 1);
        n.setCoor(new LatLon(lat + north * METRE, LON + east * METRE / Math.cos(Math.toRadians(lat))));
        return add(n);
    }

    private Way way(String key, String value, Node... nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(List.of(nodes));
        w.put(key, value);
        return add(w);
    }

    private <T extends OsmPrimitive> T add(T p) {
        p.setReferrersDownloaded(true);
        ds.addPrimitive(p);
        return p;
    }

    /** How many metres north, or east, of the corner of the forest a point is. */
    private double metres(EastNorth point, boolean north) {
        LatLon at = ProjectionRegistry.getProjection().eastNorth2latlon(point);
        return north ? (at.lat() - lat) / METRE : (at.lon() - LON) / METRE * Math.cos(Math.toRadians(lat));
    }

    private Node[] corners() {
        return new Node[] {node(0, 0), node(0, SIZE), node(SIZE, SIZE), node(SIZE, 0)};
    }

    private Way forest(Node... corners) {
        return way("landuse", "forest", corners[0], corners[1], corners[2], corners[3], corners[0]);
    }

    private void useMap(String code, double latitude) {
        ProjectionRegistry.setProjection(Projections.getProjectionByCode(code));
        lat = latitude;
    }

    @ParameterizedTest
    @MethodSource("maps")
    void unglue_movesTheEdgeByHalfTheWidthOfTheRoad(String code, double latitude, boolean eastWest) {
        useMap(code, latitude);
        Node[] corners = corners();
        Way forest = forest(corners);
        way("highway", "service", corners[0], corners[eastWest ? 1 : 3]).put("width", "10");
        UngluePlan plan = PolygonUngluer.analyze(forest, ds);
        assertNotNull(plan, "there should be a plan");
        List<Double> offsets = plan.getResultGeometry().stream().distinct()
            .map(p -> metres(p, eastWest)).filter(m -> m < SIZE / 2).toList();
        assertEquals(2, offsets.size(), "corners at the road");
        offsets.forEach(offset -> assertEquals(5, offset, 0.05));
    }

    @ParameterizedTest
    @MethodSource("maps")
    void break_leavesAGapAsWideAsTheRoad(String code, double latitude, boolean eastWest) {
        useMap(code, latitude);
        Way forest = forest(corners());
        double middle = SIZE / 2;
        Way road = eastWest ? way("highway", "service", node(middle, -50), node(middle, SIZE + 50))
            : way("highway", "service", node(-50, middle), node(SIZE + 50, middle));
        road.put("width", "10");
        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan, "there should be a plan");
        assertEquals(2, plan.getResultPolygons().size());
        for (BreakPlan.ResultPolygon piece : plan.getResultPolygons()) {
            for (EastNorth point : piece.coordinates) {
                double distance = Math.abs(metres(point, eastWest) - middle);
                if (distance < middle / 2) assertEquals(5, distance, 0.05);
            }
        }
    }
}
