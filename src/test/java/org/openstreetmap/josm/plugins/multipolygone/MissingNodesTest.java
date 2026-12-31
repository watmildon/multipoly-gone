package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Issue #33: Overpass queries can load a way without all of its nodes. Such a way
 * is not {@code isIncomplete()}, but its missing nodes have no coordinates. None of
 * the analyzers may crash on it, or act on a shape they can only partly see.
 */
class MissingNodesTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private DataSet ds;
    private long nextMissingId;

    @BeforeEach
    void setUp() {
        ds = new DataSet();
        nextMissingId = 1000;
    }

    private Node node(double lat, double lon) {
        Node n = new Node(new LatLon(lat, lon));
        ds.addPrimitive(n);
        return n;
    }

    /** A node known only by ID, as left behind when a way is loaded without its nodes. */
    private Node missingNode() {
        Node n = new Node(nextMissingId++);
        ds.addPrimitive(n);
        assertTrue(n.isIncomplete());
        return n;
    }

    private Way way(String key, String value, Node... nodes) {
        Way w = new Way();
        w.setNodes(Arrays.asList(nodes));
        if (key != null) w.put(key, value);
        ds.addPrimitive(w);
        return w;
    }

    private Relation multipolygon(Way outer, Way... inners) {
        Relation r = new Relation();
        r.put("type", "multipolygon");
        r.put("landuse", "grass");
        r.addMember(new RelationMember("outer", outer));
        for (Way inner : inners) r.addMember(new RelationMember("inner", inner));
        ds.addPrimitive(r);
        return r;
    }

    // --- Another way nearby is missing nodes (the reported case) ---

    @Test
    void break_crossingRoadMissingNodes_offersNoPlan() {
        Node sw = node(0, 0), se = node(0, 0.01), ne = node(0.01, 0.01), nw = node(0.01, 0);
        Way area = way("landuse", "farmland", sw, se, ne, nw, sw);
        Way road = way("highway", "residential", node(0.005, -0.005), node(0.005, 0.015), missingNode());
        assertFalse(road.isIncomplete(), "Precondition: the way itself counts as complete");
        assertTrue(road.hasIncompleteNodes());

        assertNull(PolygonBreaker.analyze(area, ds));
    }

    @Test
    void break_partlyLoadedRoadThatDoesNotTouch_isIgnored() {
        Node sw = node(0, 0), se = node(0, 0.01), ne = node(0.01, 0.01), nw = node(0.01, 0);
        Way area = way("landuse", "farmland", sw, se, ne, nw, sw);
        way("highway", "residential", node(0.005, -0.005), node(0.005, 0.015));
        // Bounding box overlaps the area, the loaded part of the line does not
        way("highway", "residential", node(-0.02, 0.005), node(0.005, 0.03), missingNode());

        BreakPlan plan = PolygonBreaker.analyze(area, ds);
        assertNotNull(plan, "The complete road should still split the area");
        assertEquals(1, plan.getCorridors().size());
        assertEquals(2, plan.getResultPolygons().size());
    }

    @Test
    void unglue_gluedRoadMissingNodes_offersNoPlan() {
        Node sw = node(0, 0), se = node(0, 0.01), ne = node(0.01, 0.01), nw = node(0.01, 0);
        Way area = way("landuse", "farmland", sw, se, ne, nw, sw);
        way("highway", "residential", sw, se, missingNode());

        assertNull(PolygonUngluer.analyze(area, ds));
    }

    // --- The area itself is missing nodes ---

    @Test
    void breakAndUnglue_areaMissingNodes_offerNoPlan() {
        Node sw = node(0, 0), se = node(0, 0.01), ne = node(0.01, 0.01), gone = missingNode();
        Way area = way("landuse", "farmland", sw, se, ne, gone, sw);
        way("highway", "residential", sw, se, node(0, 0.02));
        way("highway", "residential", node(0.005, -0.005), node(0.005, 0.015));
        Relation mp = multipolygon(area);

        assertNull(PolygonBreaker.analyze(area, ds));
        assertNull(PolygonBreaker.analyze(mp, ds));
        assertNull(PolygonUngluer.analyze(area, ds));
        assertNull(PolygonUngluer.analyze(mp, ds));
    }

    @Test
    void break_innerMissingNodes_offersNoPlan() {
        Node sw = node(0, 0), se = node(0, 0.01), ne = node(0.01, 0.01), nw = node(0.01, 0);
        Way outer = way(null, null, sw, se, ne, nw, sw);
        Node a = node(0.001, 0.001);
        Way inner = way(null, null, a, node(0.001, 0.002), node(0.002, 0.002), missingNode(), a);
        way("highway", "residential", node(0.005, -0.005), node(0.005, 0.015));

        assertNull(PolygonBreaker.analyze(multipolygon(outer, inner), ds),
            "Cannot tell which piece the inner belongs to");
    }

    @Test
    void simplify_memberMissingNodes_isSkippedAsIncomplete() {
        Node sw = node(0, 0), se = node(0, 0.01), ne = node(0.01, 0.01), gone = missingNode();
        Way outer = way(null, null, sw, se, ne, gone, sw);
        Node a = node(0.002, 0.004);
        Way inner = way(null, null, a, node(0.002, 0.005), node(0.003, 0.005), a);
        Relation mp = multipolygon(outer, inner);
        assertFalse(mp.hasIncompleteMembers(), "Precondition: JOSM reports no incomplete members");

        AnalysisResult result = MultipolygonAnalyzer.analyzeAll(ds, null);

        assertTrue(result.getFixPlans().isEmpty());
        assertEquals(1, result.getSkipResults().size());
        assertEquals(SkipReason.DELETED_OR_INCOMPLETE_WAY, result.getSkipResults().get(0).getReason());
    }

    // --- Members of the relation itself are not downloaded (issue #45) ---

    /** A way known only by ID, as left behind when a relation is loaded without its members. */
    private Way missingWay() {
        Way w = new Way(nextMissingId++);
        ds.addPrimitive(w);
        assertTrue(w.isIncomplete());
        return w;
    }

    private Way square() {
        Node sw = node(0, 0);
        return way(null, null, sw, node(0, 0.01), node(0.01, 0.01), node(0.01, 0), sw);
    }

    private void assertAsksForDownload(Relation mp) {
        assertNull(PolygonBreaker.analyze(mp, ds));
        assertNull(PolygonUngluer.analyze(mp, ds));
        String reason = MultipolyGoneDialog.whyNoBreakPlan(mp, ds);
        assertTrue(reason.contains("download"), reason);
    }

    @Test
    void breakReason_innersNotDownloaded_asksForDownload() {
        assertAsksForDownload(multipolygon(square(), missingWay(), missingWay()));
    }

    @Test
    void breakReason_outerNotDownloaded_asksForDownload() {
        Node a = node(0.002, 0.004);
        Way inner = way(null, null, a, node(0.002, 0.005), node(0.003, 0.005), a);
        assertAsksForDownload(multipolygon(missingWay(), inner));
    }

    @Test
    void breakReason_nothingDownloaded_asksForDownload() {
        assertAsksForDownload(multipolygon(missingWay(), missingWay()));
    }

    @Test
    void breakReason_innerMissingAllNodes_asksForDownload() {
        Node a = missingNode();
        Way inner = way(null, null, a, missingNode(), missingNode(), a);
        assertAsksForDownload(multipolygon(square(), inner));
    }

    @Test
    void breakReason_innerWithoutNodes_isNotAClosedRing() {
        Relation mp = multipolygon(square(), way(null, null));

        assertNull(PolygonBreaker.analyze(mp, ds));
        String reason = MultipolyGoneDialog.whyNoBreakPlan(mp, ds);
        assertTrue(reason.contains("closed rings"), reason);
    }
}
