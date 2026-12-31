package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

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

/** What becomes of the old outline, its tags (issue #41) and its nodes. A road crosses the area in all tests. */
class BreakOutlineTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    private final Node corner = node(0, 0);
    /** So close to the road that no piece reaches it. */
    private final Node besideRoad = node(0, 5.001);
    private final Way outline = way(corner, besideRoad, node(0, 10), node(10, 10), node(10, 0), corner);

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

    private Relation multipolygon(Map<String, String> tags) {
        Relation r = new Relation(nextId++, 1);
        r.setKeys(tags);
        r.put("type", "multipolygon");
        r.addMember(new RelationMember("outer", outline));
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    /** Breaks the area and checks that there are two pieces with the given tags. */
    private void breakArea(OsmPrimitive area, Map<String, String> tags) {
        PolygonBreakFixer.execute(PolygonBreaker.analyze(area, ds));
        assertTrue(area.isDeleted());
        List<Way> pieces = ds.getWays().stream().filter(w -> !w.isDeleted() && w.isNew()).toList();
        assertEquals(2, pieces.size());
        for (Way piece : pieces) {
            assertEquals(tags, Map.copyOf(piece.getKeys()));
        }
    }

    @Test
    void outlineWithAnotherMeaningStays() {
        outline.put("barrier", "fence");
        List<Node> nodes = outline.getNodes();
        Relation forest = multipolygon(Map.of("landuse", "forest"));

        breakArea(forest, Map.of("landuse", "forest"));

        assertFalse(outline.isDeleted());
        assertEquals(Map.of("barrier", "fence"), Map.copyOf(outline.getKeys()));
        assertEquals(nodes, outline.getNodes());
        assertFalse(besideRoad.isDeleted(), "the fence needs it");
    }

    @Test
    void outlineDoesNotKeepWhatIsAboutTheArea() {
        outline.setKeys(Map.of("barrier", "fence", "height", "2", "name", "Big Wood", "source", "survey"));
        Relation forest = multipolygon(Map.of("landuse", "forest", "name", "Big Wood", "source", "survey"));

        breakArea(forest, Map.of("landuse", "forest", "name", "Big Wood"));

        assertEquals(Map.of("barrier", "fence", "height", "2", "source", "survey"), Map.copyOf(outline.getKeys()));

        UndoRedoHandler.getInstance().undo();
        assertFalse(forest.isDeleted());
        assertEquals("Big Wood", outline.get("name"));
    }

    @Test
    void piecesOfASimpleAreaGetNoSource() {
        outline.setKeys(Map.of("landuse", "forest", "name", "Big Wood", "source", "survey"));
        breakArea(outline, Map.of("landuse", "forest", "name", "Big Wood"));
    }

    private void assertUnclear(OsmPrimitive area, Map<String, String> tags) {
        assertNull(PolygonBreaker.analyze(area, ds));
        assertTrue(PolygonBreaker.isOnlyStoppedByTags(area, ds));
        assertEquals(tags, PolygonBreaker.findUnclearOutlineTags(area));
    }

    @Test
    void outlineThatIsTwoThingsIsUnclear() {
        outline.setKeys(Map.of("barrier", "fence", "landuse", "forest", "access", "private"));
        Relation forest = multipolygon(Map.of("landuse", "forest"));
        assertUnclear(forest, Map.of("barrier", "fence", "landuse", "forest"));

        outline.remove("landuse");
        breakArea(forest, Map.of("landuse", "forest"));
        assertEquals(Map.of("barrier", "fence", "access", "private"), Map.copyOf(outline.getKeys()));
    }

    @Test
    void outlineThatIsTwoOtherThingsIsUnclear() {
        outline.setKeys(Map.of("barrier", "fence", "leisure", "park"));
        assertUnclear(multipolygon(Map.of("landuse", "forest")), Map.of("barrier", "fence", "leisure", "park"));
        assertUnclear(multipolygon(Map.of()), Map.of("barrier", "fence", "leisure", "park"));
    }

    @Test
    void simpleAreaThatIsTwoThingsIsUnclear() {
        outline.setKeys(Map.of("barrier", "fence", "landuse", "forest", "name", "Big Wood"));
        assertUnclear(outline, Map.of("barrier", "fence", "landuse", "forest"));

        outline.remove("barrier");
        breakArea(outline, Map.of("landuse", "forest", "name", "Big Wood"));
    }

    @Test
    void outlineThatIsTheSameTwoThingsIsClear() {
        Map<String, String> tags = Map.of("natural", "wood", "landuse", "forest");
        outline.setKeys(tags);
        breakArea(multipolygon(tags), tags);
        assertTrue(outline.isDeleted());
    }

    @Test
    void somethingThatIsNotThereDoesNotCount() {
        outline.setKeys(Map.of("landuse", "forest", "building", "no"));
        breakArea(multipolygon(Map.of("landuse", "forest")), Map.of("landuse", "forest", "building", "no"));
    }

    @Test
    void piecesGetTheOtherTagsOfAnOutlineThatIsTheSameThing() {
        outline.setKeys(Map.of("landuse", "forest", "access", "private", "source", "survey"));
        breakArea(multipolygon(Map.of("landuse", "forest", "name", "Big Wood")),
            Map.of("landuse", "forest", "name", "Big Wood", "access", "private"));
        assertTrue(outline.isDeleted());
    }

    @Test
    void contradictionIsUnclear() {
        outline.setKeys(Map.of("landuse", "forest", "name", "Small Wood"));
        assertUnclear(multipolygon(Map.of("landuse", "forest", "name", "Big Wood")), Map.of("name", "Small Wood"));
    }

    @Test
    void anotherThingCanHaveAnotherName() {
        outline.setKeys(Map.of("leisure", "park", "name", "Green Park"));
        breakArea(multipolygon(Map.of("landuse", "forest", "name", "Big Wood")),
            Map.of("landuse", "forest", "name", "Big Wood"));
        assertEquals(Map.of("leisure", "park", "name", "Green Park"), Map.copyOf(outline.getKeys()));
    }

    @Test
    void tagsDoNotMatterWhenThereIsNoRoad() {
        outline.setKeys(Map.of("barrier", "fence", "landuse", "forest"));
        Relation forest = multipolygon(Map.of("landuse", "forest"));
        ds.getWays().stream().filter(w -> w.hasKey("highway")).forEach(w -> w.setDeleted(true));
        assertNull(PolygonBreaker.analyze(forest, ds));
        assertFalse(PolygonBreaker.isOnlyStoppedByTags(forest, ds));
    }

    @Test
    void differentKindOfForestIsNotTheSame() {
        outline.setKeys(Map.of("natural", "scrub"));
        breakArea(multipolygon(Map.of("natural", "wood")), Map.of("natural", "wood"));
        assertFalse(outline.isDeleted());
        assertEquals("scrub", outline.get("natural"));
    }

    @Test
    void outlineThatSaysNothingNewIsDeleted() {
        outline.setKeys(Map.of("landuse", "forest", "source", "survey"));
        breakArea(multipolygon(Map.of("landuse", "forest", "name", "Big Wood")),
            Map.of("landuse", "forest", "name", "Big Wood"));
        assertTrue(outline.isDeleted());
    }

    @Test
    void outlineThatAnotherRelationNeedsIsNoForestAnyMore() {
        outline.put("landuse", "forest");
        Relation park = multipolygon(Map.of("leisure", "park"));
        breakArea(multipolygon(Map.of("landuse", "forest")), Map.of("landuse", "forest"));
        assertFalse(outline.isDeleted());
        assertFalse(outline.hasKeys(), "the pieces are the forest now");
        assertEquals(outline, park.getMember(0).getMember());
    }

    @Test
    void outlineWithUnknownParentsIsNotTouched() {
        outline.setKeys(Map.of("barrier", "fence", "access", "private"));
        outline.setReferrersDownloaded(false);
        Map<String, String> tags = Map.of("landuse", "forest", "access", "private");
        breakArea(multipolygon(tags), tags);
        assertFalse(outline.isDeleted());
        assertEquals(2, outline.getKeys().size());
    }

    @Test
    void multipolygonTaggedOnItsOutline() {
        outline.setKeys(Map.of("landuse", "forest"));
        breakArea(multipolygon(Map.of()), Map.of("landuse", "forest"));
        assertTrue(outline.isDeleted());
    }

    @Test
    void nodesThatNothingUsesAnyMoreAreDeleted() {
        breakArea(multipolygon(Map.of("landuse", "forest")), Map.of("landuse", "forest"));
        assertTrue(besideRoad.isDeleted());
        assertFalse(corner.isDeleted());

        UndoRedoHandler.getInstance().undo();
        assertFalse(besideRoad.isDeleted());
        assertTrue(outline.containsNode(besideRoad));
    }

    @Test
    void nodesOfASimpleAreaToo() {
        outline.put("landuse", "forest");
        breakArea(outline, Map.of("landuse", "forest"));
        assertTrue(besideRoad.isDeleted());
        assertFalse(corner.isDeleted());
    }

    @Test
    void nodesWithAUseStay() {
        outline.put("landuse", "forest");
        besideRoad.put("barrier", "gate");
        breakArea(outline, Map.of("landuse", "forest"));
        assertFalse(besideRoad.isDeleted());
    }

    @Test
    void nodesThatSomethingElseUsesStay() {
        outline.put("landuse", "forest");
        way(besideRoad, node(-3, 9)).put("barrier", "hedge");
        breakArea(outline, Map.of("landuse", "forest"));
        assertFalse(besideRoad.isDeleted());
    }

    @Test
    void nodesOfARelationStay() {
        outline.put("landuse", "forest");
        Relation route = new Relation(nextId++, 1);
        route.addMember(new RelationMember("", besideRoad));
        ds.addPrimitive(route);
        breakArea(outline, Map.of("landuse", "forest"));
        assertFalse(besideRoad.isDeleted());
    }

    @Test
    void nodesWithUnknownUsesStay() {
        outline.put("landuse", "forest");
        besideRoad.setReferrersDownloaded(false);
        breakArea(outline, Map.of("landuse", "forest"));
        assertFalse(besideRoad.isDeleted());
    }
}
