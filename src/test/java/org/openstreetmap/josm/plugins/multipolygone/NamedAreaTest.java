package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** A name means one single feature, so a named area must not become several ways with that name. */
class NamedAreaTest {

    /** Touches the outline on both sides of the wood, and so cuts it in two. */
    private static final String HOLE_RIGHT_ACROSS = "0,2 1,3 3,2 1,1 0,2";
    private static final String HOLE_AT_THE_EDGE = "0,0 0,2 1,2 1,1 0,0";

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private final Map<String, Node> nodes = new HashMap<>();

    private Way way(String nodesByRowAndColumn) {
        Way w = new Way();
        w.setNodes(Stream.of(nodesByRowAndColumn.split(" ")).map(key -> nodes.computeIfAbsent(key, k -> {
            String[] rc = k.split(",");
            Node n = new Node(new LatLon(Integer.parseInt(rc[0]) * 0.001, Integer.parseInt(rc[1]) * 0.001));
            ds.addPrimitive(n);
            return n;
        })).collect(Collectors.toList()));
        ds.addPrimitive(w);
        return w;
    }

    private Relation wood(String hole, String key, String value, String... outline) {
        Relation r = new Relation();
        r.put("type", "multipolygon");
        r.put("natural", "wood");
        r.put(key, value);
        for (String outer : outline) {
            r.addMember(new RelationMember("outer", way(outer)));
        }
        r.addMember(new RelationMember("inner", way(hole)));
        ds.addPrimitive(r);
        return r;
    }

    private void allGone() {
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
    }

    private long countWoodWays() {
        return ds.getWays().stream().filter(w -> !w.isDeleted() && w.hasTag("natural", "wood")).count();
    }

    @Test
    void namedAreaInTwoPieces_staysARelation() {
        Relation r = wood(HOLE_RIGHT_ACROSS, "name", "Big Wood", "0,0 0,2 0,4 3,4 3,2 3,0 0,0");
        assertEquals(List.of(SkipReason.IDENTITY_PROTECTED_NO_OPS), MultipolygonAnalyzer.analyzeAll(ds, null)
            .getSkipResults().stream().map(SkipResult::getReason).collect(Collectors.toList()));
        allGone();
        assertFalse(r.isDeleted());
        assertEquals(0, countWoodWays());
    }

    @Test
    void outlineOfNamedArea_isStillChained() {
        Relation r = wood(HOLE_RIGHT_ACROSS, "name", "Big Wood", "0,0 0,2 0,4 3,4", "3,4 3,2 3,0 0,0");
        allGone();
        assertFalse(r.isDeleted());
        assertEquals("Big Wood", r.get("name"));
        assertEquals(2, r.getMembersCount());
        assertEquals(0, countWoodWays());
    }

    @Test
    void namedAreaInOnePiece_becomesAWay() {
        Relation r = wood(HOLE_AT_THE_EDGE, "name", "Big Wood", "0,0 0,2 0,4 3,4 3,0 0,0");
        allGone();
        assertTrue(r.isDeleted());
        assertEquals(1, countWoodWays());
    }

    @Test
    void areaWithOnlyANote_isCutUp() {
        Relation r = wood(HOLE_RIGHT_ACROSS, "note", "from survey", "0,0 0,2 0,4 3,4 3,2 3,0 0,0");
        allGone();
        assertTrue(r.isDeleted());
        assertEquals(2, countWoodWays());
    }
}
