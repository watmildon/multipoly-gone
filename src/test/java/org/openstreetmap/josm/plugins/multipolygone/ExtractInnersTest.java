package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitiveType;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * A tagged inner that shares an edge with its outer can leave the relation, but only if the
 * outer then runs along the inner's other side (issue #25).
 *
 * <p>Most tests use this wood, 6 by 6, with a garden (p, q, r, s) on its west edge:
 * <pre>
 *   nw --------- ne
 *   q ---- r     |
 *   | garden|    |     (pond somewhere in the east)
 *   p ---- s     |
 *   sw --------- se
 * </pre>
 */
class ExtractInnersTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    private final Node sw = node(0, 0);
    private final Node se = node(0, 6);
    private final Node ne = node(6, 6);
    private final Node nw = node(6, 0);
    private final Node p = node(2, 0);
    private final Node q = node(4, 0);
    private final Node r = node(4, 2);
    private final Node s = node(2, 2);

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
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

    private Way garden() {
        Way w = way(p, q, r, s, p);
        w.put("leisure", "garden");
        return w;
    }

    private Way pond() {
        Node a = node(2, 4);
        return way(a, node(2, 5), node(4, 5), node(4, 4), a);
    }

    private Relation wood(Object... roleThenWay) {
        Relation rel = new Relation(nextId++, 1);
        rel.put("type", "multipolygon");
        rel.put("natural", "wood");
        List<RelationMember> members = new ArrayList<>();
        for (int i = 0; i < roleThenWay.length; i += 2) {
            members.add(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        rel.setMembers(members);
        rel.setReferrersDownloaded(true);
        ds.addPrimitive(rel);
        return rel;
    }

    private void fixAll() {
        MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds));
    }

    private List<Way> woodWays() {
        return ds.getWays().stream().filter(w -> !w.isDeleted() && "wood".equals(w.get("natural")))
            .collect(Collectors.toList());
    }

    private static List<Way> members(Relation rel, String role) {
        return rel.getMembers().stream().filter(m -> role.equals(m.getRole()))
            .map(RelationMember::getWay).collect(Collectors.toList());
    }

    private static Set<Node> nodesOf(Way way) {
        return Set.copyOf(way.getNodes());
    }

    @Test
    void outerRunsAroundTheInner_andKeepsItsId() {
        Way outer = way(sw, se, ne, nw, q, p, sw);
        Way garden = garden();
        Way pond = pond();
        Relation rel = wood("outer", outer, "inner", garden, "inner", pond);

        fixAll();

        assertEquals(List.of(outer), members(rel, "outer"), "Same way, so its history is kept");
        assertEquals(List.of(pond), members(rel, "inner"));
        assertEquals(Set.of(sw, se, ne, nw, q, r, s, p), nodesOf(outer));
        assertEquals("garden", garden.get("leisure"));

        UndoRedoHandler.getInstance().undo();
        assertEquals(Set.of(sw, se, ne, nw, q, p), nodesOf(outer), "One undo restores everything");
        assertEquals(3, rel.getMembersCount());
    }

    @Test
    void onlyInner_relationBecomesOneWay() {
        Way outer = way(sw, se, ne, nw, q, p, sw);
        Relation rel = wood("outer", outer, "inner", garden());
        fixAll();
        assertTrue(rel.isDeleted());
        assertEquals(List.of(outer), woodWays());
        assertEquals(Set.of(sw, se, ne, nw, q, r, s, p), nodesOf(outer));
    }

    @Test
    void chainedOuter_isReshapedWithoutStrayWays() {
        Way south = way(p, sw, se);
        Way north = way(se, ne, nw, q, p);
        Way pond = pond();
        Relation rel = wood("outer", south, "outer", north, "inner", garden(), "inner", pond);
        fixAll();
        assertEquals(1, members(rel, "outer").size());
        assertEquals(Set.of(sw, se, ne, nw, q, r, s, p), nodesOf(members(rel, "outer").get(0)));
        assertTrue(south.isDeleted());
        assertTrue(north.isDeleted());
        assertEquals(3, ds.getWays().stream().filter(w -> !w.isDeleted()).count(), "Outer, garden and pond");
    }

    @Test
    void outerUsedByAnotherRelation_isLeftAlone() {
        Way outer = way(sw, se, ne, nw, q, p, sw);
        Relation other = wood("outer", outer);
        other.put("type", "site"); // not something the plugin works on
        Relation rel = wood("outer", outer, "inner", garden(), "inner", pond());
        fixAll();
        assertEquals(Set.of(sw, se, ne, nw, q, p), nodesOf(outer));
        assertEquals(List.of(outer), members(other, "outer"));
        assertFalse(members(rel, "outer").contains(outer));
        assertEquals(Set.of(sw, se, ne, nw, q, r, s, p), nodesOf(members(rel, "outer").get(0)));
    }

    /** A fence around the whole wood is its own feature and must keep its shape. */
    @Test
    void outerWithItsOwnTags_isLeftAlone() {
        Way fence = way(sw, se, ne, nw, q, p, sw);
        fence.put("barrier", "fence");
        Relation rel = wood("outer", fence, "inner", garden(), "inner", pond());
        fixAll();
        assertEquals(Set.of(sw, se, ne, nw, q, p), nodesOf(fence));
        assertEquals("fence", fence.get("barrier"));
        assertEquals(Set.of(sw, se, ne, nw, q, r, s, p), nodesOf(members(rel, "outer").get(0)));
    }

    /** The outer way says the garden is wood, the relation says it is not. Not ours to settle. */
    @Test
    void outerTaggedAsTheFeatureItself_innerStays() {
        Way outer = way(sw, se, ne, nw, q, p, sw);
        outer.put("natural", "wood");
        Way garden = garden();
        Relation rel = wood("outer", outer, "inner", garden, "inner", pond());
        fixAll();
        assertTrue(members(rel, "inner").contains(garden));
        assertEquals(Set.of(sw, se, ne, nw, q, p), nodesOf(outer));
    }

    @Test
    void innerAcrossTheWholeOuter_leavesTwoPieces() {
        Node e1 = node(2, 6);
        Node e2 = node(4, 6);
        Way outer = way(sw, se, e1, e2, ne, nw, q, p, sw);
        Way road = way(p, q, e2, e1, p);
        road.put("landuse", "railway");
        Node a = node(0.5, 1);
        Way pond = way(a, node(0.5, 2), node(1, 2), node(1, 1), a);
        Relation rel = wood("outer", outer, "inner", road, "inner", pond);

        fixAll();

        List<Set<Node>> outers = members(rel, "outer").stream().map(ExtractInnersTest::nodesOf)
            .collect(Collectors.toList());
        assertEquals(2, outers.size());
        assertTrue(outers.contains(Set.of(sw, se, e1, p)), outers::toString);
        assertTrue(outers.contains(Set.of(nw, ne, e2, q)), outers::toString);
        assertEquals(List.of(pond), members(rel, "inner"));
    }

    @Test
    void twoInnersOnTheSameEdge_areBothLeftOut() {
        Node p2 = node(4.5, 0);
        Node q2 = node(5, 0);
        Way outer = way(sw, se, ne, nw, q2, p2, q, p, sw);
        Way second = way(p2, q2, node(5, 2), node(4.5, 2), p2);
        second.put("landuse", "allotments");
        Way pond = pond();
        Relation rel = wood("outer", outer, "inner", garden(), "inner", second, "inner", pond);
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
        assertEquals(List.of(pond), members(rel, "inner"));
        assertEquals(List.of(outer), members(rel, "outer"));
        assertTrue(outer.containsNode(r));
        assertTrue(outer.getNodes().containsAll(second.getNodes()));
    }

    /** The reported relation: https://www.openstreetmap.org/relation/20067228 */
    @Test
    void issue25_woodGivesUpTheGrass() {
        DataSet data = JosmTestSetup.loadDataSet("regression/real-data-edge-sharing-inner.osm");
        Way outer = (Way) data.getPrimitiveById(655998825L, OsmPrimitiveType.WAY);
        Way grass = (Way) data.getPrimitiveById(1466046291L, OsmPrimitiveType.WAY);
        double before = Math.abs(GeometryUtils.computeSignedArea(outer.getNodes()));
        double inner = Math.abs(GeometryUtils.computeSignedArea(grass.getNodes()));

        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(data));

        assertEquals(before - inner, Math.abs(GeometryUtils.computeSignedArea(outer.getNodes())), before * 1e-9);
        assertTrue(outer.getNodes().containsAll(grass.getNodes()) || grass.getReferrers().isEmpty());
        assertEquals("grass", grass.get("landuse"));
    }
}
