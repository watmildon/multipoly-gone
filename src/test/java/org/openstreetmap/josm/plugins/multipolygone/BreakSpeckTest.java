package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.ArrayList;
import java.util.HashSet;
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

/**
 * Where a road meets a corner, rounding can leave a speck that is far smaller than a millimetre, or
 * the same point twice. The coordinates matter, down to the last digit. Found by breaking random maps.
 */
class BreakSpeckTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private long nextId = 1;

    @BeforeEach
    void setUp() {
        UndoRedoHandler.getInstance().clean();
    }

    private Node node(double lat, double lon) {
        Node n = new Node(nextId++, 1);
        n.setCoor(new LatLon(lat, lon));
        n.setReferrersDownloaded(true);
        ds.addPrimitive(n);
        return n;
    }

    private Way way(String key, String value, Node... nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(List.of(nodes));
        w.put(key, value);
        w.setReferrersDownloaded(true);
        ds.addPrimitive(w);
        return w;
    }

    private void road(String width, Node... nodes) {
        way("highway", "service", nodes).put("width", width);
    }

    /** Checks that each new way is a proper ring, and returns how many of them are forest. */
    private long countPieces() {
        long count = 0;
        for (Way w : new ArrayList<>(ds.getWays())) {
            if (w.isDeleted() || !w.isNew()) continue;
            assertEquals(w.getNodesCount() - 1, new HashSet<>(w.getNodes()).size(), "different nodes in " + w.getNodes());
            count++;
        }
        return count;
    }

    @Test
    void roadFromACorner_leavesNoSpecks() {
        Node corner = node(48.0015, 11.00094);
        Node start = node(47.998, 10.999);
        Way forest = way("landuse", "forest", start, node(48, 11.002), corner, start);
        road("7", corner, node(48.0005, 11.0002), node(47.9985, 11.0008), node(48.00268, 11.00104));

        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan);
        PolygonBreakFixer.execute(plan);
        assertEquals(3, countPieces());
    }

    @Test
    void roadThatTouchesACorner_breaksNothing() {
        Node corner = node(48.00299024542242, 10.999972453848084);
        Way forest = way("landuse", "forest", corner, node(48.002, 10.998), node(48, 10.998), corner);
        road("9", node(48.003974398858595, 10.99967672806353), node(48.00139085804408, 11.000573978952309), corner);

        assertNull(PolygonBreaker.analyze(forest, ds));
    }

    @Test
    void roadToTheCornerOfAClearing_givesNoNodeTwice() {
        Node start = node(0, 0);
        Way outline = way("source", "survey", start, node(0, 0.01), node(0.01, 0.01), node(0.01, 0), start);
        Node first = node(0.0037, 0.0022);
        Node corner = node(0.0042, 0.0021);
        Way clearing = way("natural", "water", first, node(0.0036, 0.0031), node(0.0042, 0.0031), corner, first);
        Relation forest = new Relation(nextId++, 1);
        forest.put("type", "multipolygon");
        forest.put("landuse", "forest");
        forest.addMember(new RelationMember("outer", outline));
        forest.addMember(new RelationMember("inner", clearing));
        forest.setReferrersDownloaded(true);
        ds.addPrimitive(forest);
        way("highway", "residential", node(0.004, -0.001), corner, node(0.004, 0.011));

        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan);
        PolygonBreakFixer.execute(plan);
        assertEquals(2, countPieces());
    }
}
