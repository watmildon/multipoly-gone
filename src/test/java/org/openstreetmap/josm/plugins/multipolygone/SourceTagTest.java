package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
 * Simplify drops source=* where it moves tags to another object or makes one way out of several,
 * so that nothing is credited to a source that it did not come from. What stays as it is keeps it.
 */
class SourceTagTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private final Map<String, Node> nodes = new HashMap<>();
    private long nextId = 1;

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
    }

    private <T extends OsmPrimitive> T add(T primitive) {
        primitive.setReferrersDownloaded(true);
        ds.addPrimitive(primitive);
        return primitive;
    }

    private Node node(String rowAndColumn) {
        return nodes.computeIfAbsent(rowAndColumn, k -> {
            String[] rc = k.split(",");
            Node n = new Node(nextId++, 1);
            n.setCoor(new LatLon(Integer.parseInt(rc[0]) * 0.001, Integer.parseInt(rc[1]) * 0.001));
            return add(n);
        });
    }

    private Way way(String nodesByRowAndColumn, Map<String, String> tags) {
        Way w = new Way(nextId++, 1);
        w.setNodes(Stream.of(nodesByRowAndColumn.split(" ")).map(this::node).collect(Collectors.toList()));
        w.setKeys(tags);
        return add(w);
    }

    private Relation wood(Map<String, String> moreTags, Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.setKeys(moreTags);
        r.put("type", "multipolygon");
        r.put("natural", "wood");
        for (int i = 0; i < roleThenWay.length; i += 2) {
            r.addMember(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        return add(r);
    }

    private void gone() {
        assertEquals(Map.of(), MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds)));
    }

    private List<Way> woods() {
        return ds.getWays().stream().filter(w -> !w.isDeleted() && w.hasTag("natural", "wood")).toList();
    }

    @Test
    void dissolved_wayGetsNoSourceAndLosesItsOwn() {
        Way outer = way("0,0 0,4 4,4 4,0 0,0", Map.of("source", "survey"));
        Relation r = wood(Map.of("source", "Bing"), "outer", outer);
        gone();
        assertTrue(r.isDeleted());
        assertEquals(Map.of("natural", "wood"), Map.copyOf(outer.getKeys()));

        UndoRedoHandler.getInstance().undo();
        assertFalse(r.isDeleted());
        assertEquals("Bing", r.get("source"));
        assertEquals(Map.of("source", "survey"), Map.copyOf(outer.getKeys()));
    }

    /** Otherwise the way would need a twin with the other source. */
    @Test
    void dissolved_wayThatIsTheFeatureAlready_staysAsItIs() {
        Way outer = way("0,0 0,4 4,4 4,0 0,0", Map.of("natural", "wood", "source", "survey"));
        Relation r = wood(Map.of("source", "Bing"), "outer", outer);
        gone();
        assertTrue(r.isDeleted());
        assertEquals(List.of(outer), woods());
        assertEquals("survey", outer.get("source"));
    }

    @Test
    void chained_reusedWayLosesItsSource() {
        Way longest = way("0,0 0,2 0,4 4,4", Map.of("source", "survey"));
        Way fence = way("4,4 4,0", Map.of("barrier", "fence", "source", "Bing"));
        Way hole = way("1,1 1,2 2,2 1,1", Map.of("source", "survey"));
        Relation r = wood(Map.of("source", "Bing"), "outer", longest, "outer", fence,
            "outer", way("4,0 0,0", Map.of()), "inner", hole);
        gone();
        assertTrue(longest.isClosed(), "Precondition: the way is reused for the whole ring");
        assertNull(longest.get("source"));
        // These are the same as before
        assertEquals("Bing", fence.get("source"));
        assertEquals("survey", hole.get("source"));
        assertEquals("Bing", r.get("source"));
    }

    @Test
    void split_newRelationGetsNoSource() {
        Relation r = wood(Map.of("source", "Bing"),
            "outer", way("0,0 0,4 4,4 4,0 0,0", Map.of()), "inner", way("1,1 1,2 2,2 1,1", Map.of()),
            "outer", way("0,10 0,14 4,14 4,10 0,10", Map.of()), "inner", way("1,11 1,12 2,12 1,11", Map.of()));
        gone();
        List<Relation> relations = ds.getRelations().stream().filter(x -> !x.isDeleted()).toList();
        assertEquals(2, relations.size());
        for (Relation relation : relations) {
            assertEquals("wood", relation.get("natural"));
            assertEquals(relation == r ? "Bing" : null, relation.get("source"));
        }
    }

    /** The outline follows the edge of the scrub afterwards, which can come from anywhere. */
    @Test
    void innerExtracted_reshapedOuterLosesItsSource() {
        Way outer = way("0,0 0,1 0,2 0,4 4,4 4,0 0,0", Map.of("source", "survey"));
        Way scrub = way("0,1 0,2 1,2 1,1 0,1", Map.of("natural", "scrub", "source", "Bing"));
        wood(Map.of(), "outer", outer, "inner", scrub, "inner", way("2,2 2,3 3,3 2,2", Map.of()));
        gone();
        assertTrue(outer.containsNode(node("1,1")), "Precondition: the way is changed in place");
        assertNull(outer.get("source"));
        assertEquals("Bing", scrub.get("source"));
    }

    /**
     * Relation 13566168 in the log of issue #45: a wood was dissolved into a way with a source of its
     * own, which made it look like part of the other wood with that source.
     */
    @Test
    void sameSourceOnAnotherOutline_isNotMistakenForDamage() {
        wood(Map.of("source", "Bing"), "outer", way("0,0 0,4 4,4 4,0 0,0", Map.of()),
            "outer", way("0,10 0,14 4,14 4,10 0,10", Map.of()));
        wood(Map.of(), "outer", way("0,20 0,24 4,24 4,20 0,20", Map.of("source", "Bing")));
        gone();
        assertEquals(3, woods().size());
        assertTrue(ds.getRelations().stream().allMatch(Relation::isDeleted));
        assertTrue(ds.getWays().stream().noneMatch(w -> w.hasKey("source")));
    }
}
