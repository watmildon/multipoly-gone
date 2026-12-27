package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

/** Break deletes the area, so the area must not belong to another relation. A road crosses it in all tests. */
class BreakParentTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    private final Node corner = node(0, 0);
    private final Way outline = way(corner, node(0, 10), node(10, 10), node(10, 0), corner);

    @BeforeEach
    void setUp() {
        UndoRedoHandler.getInstance().clean();
        way(node(-2, 5), node(12, 5)).put("highway", "residential");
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

    private Relation relation(String type, String role, OsmPrimitive member) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", type);
        r.addMember(new RelationMember(role, member));
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    private Relation forest() {
        Relation forest = relation("multipolygon", "outer", outline);
        forest.put("landuse", "forest");
        return forest;
    }

    private long pieces() {
        return ds.getWays().stream().filter(w -> !w.isDeleted() && "forest".equals(w.get("landuse"))).count();
    }

    @Test
    void wayInAnotherRelation_isRefused() {
        outline.put("landuse", "forest");
        Relation site = relation("site", "", outline);
        assertNull(PolygonBreaker.analyze(outline, ds));
        assertEquals(site, PolygonBreaker.findParent(outline));
    }

    @Test
    void relationInAnotherRelation_isRefused() {
        Relation forest = forest();
        Relation site = relation("site", "", forest);
        assertNull(PolygonBreaker.analyze(forest, ds));
        assertEquals(site, PolygonBreaker.findParent(forest));
    }

    /** The area is the multipolygon, so that is what has to be selected. */
    @Test
    void outlineOfAMultipolygon_isRefused() {
        Relation forest = forest();
        assertNull(PolygonBreaker.analyze(outline, ds));
        assertEquals(forest, PolygonBreaker.findParent(outline));
        assertNotNull(PolygonBreaker.analyze(forest, ds));
    }

    @Test
    void deletedRelation_doesNotCount() {
        outline.put("landuse", "forest");
        relation("site", "", outline).setDeleted(true);
        assertNull(PolygonBreaker.findParent(outline));
        PolygonBreakFixer.execute(PolygonBreaker.analyze(outline, ds));
        assertTrue(outline.isDeleted());
        assertEquals(2, pieces());
    }

    @Test
    void outlineThatAnotherRelationNeeds_stays() {
        Relation forest = forest();
        Relation park = relation("boundary", "outer", outline);
        PolygonBreakFixer.execute(PolygonBreaker.analyze(forest, ds));
        assertTrue(forest.isDeleted());
        assertEquals(2, pieces());
        assertFalse(outline.isDeleted());
        assertEquals(outline, park.getMember(0).getMember());

        UndoRedoHandler.getInstance().undo();
        assertFalse(forest.isDeleted());
        assertEquals(0, pieces());
    }

    @Test
    void outlineThatNothingElseNeeds_isDeleted() {
        PolygonBreakFixer.execute(PolygonBreaker.analyze(forest(), ds));
        assertTrue(outline.isDeleted());
        assertEquals(2, pieces());
    }

    @Test
    void outlineWithUnknownParents_stays() {
        Relation forest = forest();
        outline.setReferrersDownloaded(false);
        PolygonBreakFixer.execute(PolygonBreaker.analyze(forest, ds));
        assertTrue(forest.isDeleted());
        assertFalse(outline.isDeleted());
    }

    /** There is a plan, so that the panel can ask for the download, but it is not carried out. */
    @Test
    void areaWithUnknownParents_isNotBroken() {
        Relation forest = forest();
        forest.setReferrersDownloaded(false);
        PolygonBreakFixer.execute(PolygonBreaker.analyze(forest, ds));
        assertFalse(forest.isDeleted());
        assertFalse(UndoRedoHandler.getInstance().hasUndoCommands());
    }
}
