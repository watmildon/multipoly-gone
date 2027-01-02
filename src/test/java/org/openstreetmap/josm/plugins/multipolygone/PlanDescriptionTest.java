package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** What the panel says about a relation. */
class PlanDescriptionTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private final Relation forest = new Relation();

    PlanDescriptionTest() {
        forest.put("type", "multipolygon");
        forest.put("natural", "wood");
        ds.addPrimitive(forest);
    }

    private Node node(double x, double y) {
        Node n = new Node(new LatLon(y * 0.001, x * 0.001));
        ds.addPrimitive(n);
        return n;
    }

    private void addMember(String role, Node... nodes) {
        Way w = new Way();
        ds.addPrimitive(w);
        w.setNodes(List.of(nodes));
        forest.addMember(new RelationMember(role, w));
    }

    private void addSquare(String role, double x, double y, double size) {
        Node start = node(x, y);
        addMember(role, start, node(x + size, y), node(x + size, y + size), node(x, y + size), start);
    }

    private SkipReason getSkipReason() {
        return MultipolygonAnalyzer.analyzeAll(ds, null).getSkipResults().get(0).getReason();
    }

    @Test
    void joinedInners_areCountedWithTheOuters_andTheSplitIsStillMentioned() {
        Node a = node(0, 0);
        Node c = node(4, 0);
        addMember("outer", a, node(4, 4), c);
        addMember("outer", c, node(0, 4), a);
        Node p = node(0.4, 1.7);
        Node r = node(0.4, 2.3);
        addMember("inner", p, node(1, 2), r);
        addMember("inner", r, p);

        String description = MultipolygonAnalyzer.findFixableRelations(ds).get(0).getDescription();
        assertEquals("2 rings joined, self-crossing outline split into 2 rings", description);
    }

    @Test
    void forestWithClearing_isSimpleAlready() {
        addSquare("outer", 0, 0, 10);
        addSquare("inner", 3, 3, 2);
        assertEquals(SkipReason.NO_OPERATIONS_APPLICABLE, getSkipReason());
    }

    @Test
    void forestWithUnfinishedOutline_isNotCalledSimple() {
        forest.put("name", "Big Wood"); // or the unfinished part would be split off
        addSquare("outer", 0, 0, 10);
        addSquare("inner", 3, 3, 2);
        addMember("outer", node(20, 0), node(25, 0), node(25, 5));
        assertEquals(SkipReason.OUTERS_CANT_FORM_RINGS, getSkipReason());
    }
}
