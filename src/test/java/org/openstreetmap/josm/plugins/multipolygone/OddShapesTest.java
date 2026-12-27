package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** Broken shapes must not make refreshing the panel fail, which would show a crash dialog. */
class OddShapesTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private long nextId = 1;

    private final Node a = node(0, 0);
    private final Node b = node(0, 4);
    private final Node c = node(0, 6);
    private final Way outer = way(a, b, c, node(0, 10), node(10, 10), node(10, 0), a);
    private final Relation forest = relation();

    @BeforeEach
    void setUp() {
        UndoRedoHandler.getInstance().clean();
        forest.addMember(new RelationMember("outer", outer));
    }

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

    private Relation relation() {
        Relation r = new Relation(nextId++, 1);
        r.put("type", "multipolygon");
        r.put("landuse", "forest");
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    private void refreshAndFixAll() {
        List<FixPlan> plans = assertDoesNotThrow(() -> MultipolygonAnalyzer.analyzeAll(ds, null)).getFixPlans();
        if (!plans.isEmpty()) {
            assertDoesNotThrow(() -> MultipolygonFixer.fixRelationsUntilConvergence(plans));
        }
    }

    @Test
    void innerThatGoesThereAndBack() {
        Way line = way(b, c, b);
        line.put("natural", "water");
        forest.addMember(new RelationMember("inner", line));
        refreshAndFixAll();
        assertFalse(line.isDeleted());
        assertEquals("water", line.get("natural"));
    }

    @Test
    void outerThatGoesThereAndBack() {
        Node end = node(20, 20);
        Way line = way(end, node(20, 21), end);
        forest.addMember(new RelationMember("outer", line));
        refreshAndFixAll();
        assertFalse(line.isDeleted());
        assertFalse(line.hasKey("landuse"), "a line is no forest");
    }

    /** It leaves the outer, runs along it on the outside, and comes back in. */
    @Test
    void innerThatIsPartlyOutside() {
        Way pond = way(b, c, node(-1, 6), node(-1, 8), node(2, 8), node(2, 9), node(-2, 9), node(-2, 4), b);
        pond.put("natural", "water");
        forest.addMember(new RelationMember("inner", pond));
        refreshAndFixAll();
        assertTrue(forest.getMemberPrimitivesList().contains(pond), "not clear what is meant");
    }

    /** The same nodes, but one way passes the middle one twice. */
    @Test
    void waysWithTheSameNodesThatAreNotTheSame() {
        Node middle = node(3, 3);
        Node e = node(2, 2);
        Node f = node(2, 4);
        Node g = node(4, 4);
        Node h = node(4, 2);
        forest.addMember(new RelationMember("inner", way(e, f, middle, g, h, middle, e)));
        relation().addMember(new RelationMember("outer", way(middle, e, f, g, h, middle)));
        refreshAndFixAll();
        assertFalse(MultipolygonFixer.ringsMatch(List.of(e, f, middle, g, h, middle, e), List.of(e, f, middle, g, h, e)));
        assertFalse(MultipolygonFixer.ringsMatch(List.of(e, f, middle, e), List.of(e, f, middle, g, h, e)));
    }
}
