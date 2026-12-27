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
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * A fix keeps the ID of an existing way where it can (issue #28).
 *
 * <p>Most tests use this outline: {@code a b c d e f a}, all corners of one area.
 */
class HistoryKeeperTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs: only ways that exist on the server have a history to keep. */
    private long nextId = 1;

    private final Node a = node(0, 0);
    private final Node b = node(0, 4);
    private final Node c = node(2, 6);
    private final Node d = node(4, 4);
    private final Node e = node(4, 0);
    private final Node f = node(2, -2);
    private final Set<Node> corners = Set.of(a, b, c, d, e, f);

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

    private Relation wood(Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", "multipolygon");
        r.put("natural", "wood");
        List<RelationMember> members = new ArrayList<>();
        for (int i = 0; i < roleThenWay.length; i += 2) {
            members.add(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        r.setMembers(members);
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    private Way pond() {
        Node p = node(1, 1);
        return way(p, node(1, 2), node(2, 2), node(2, 1), p);
    }

    private void fixAll() {
        MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds));
    }

    private Set<Way> ways() {
        return ds.getWays().stream().filter(w -> !w.isDeleted()).collect(Collectors.toSet());
    }

    @Test
    void chainedWays_longestLivesOn() {
        Way shorter = way(a, b, c);
        Way longer = way(c, d, e, f, a);
        Relation wood = wood("outer", shorter, "outer", longer);

        fixAll();

        assertEquals(Set.of(longer), ways());
        assertEquals("wood", longer.get("natural"));
        assertEquals(corners, Set.copyOf(longer.getNodes()));
        assertTrue(longer.isClosed());
        assertTrue(wood.isDeleted());

        UndoRedoHandler.getInstance().undo();
        assertEquals(Set.of(shorter, longer), ways());
        assertEquals(List.of(c, d, e, f, a), longer.getNodes());
        assertFalse(longer.hasKeys());
    }

    @Test
    void equallyLongWays_oldestLivesOn() {
        Way older = way(a, b, c, d);
        wood("outer", way(d, e, f, a), "outer", older);
        fixAll();
        assertEquals(Set.of(older), ways());
    }

    @Test
    void relationThatStays_refersToTheReusedWay() {
        Way longer = way(c, d, e, f, a);
        Way pond = pond();
        Relation wood = wood("outer", way(a, b, c), "outer", longer, "inner", pond);
        fixAll();
        assertEquals(List.of(new RelationMember("outer", longer), new RelationMember("inner", pond)),
            wood.getMembers());
        assertEquals(corners, Set.copyOf(longer.getNodes()));
    }

    @Test
    void touchingInnerCutOut_outerLivesOn() {
        Node p = node(2, 2);
        Way outer = way(a, b, c, d, e, f, a);
        wood("outer", outer, "inner", way(a, node(1, 2), p, node(2, 1), a));
        fixAll();
        assertFalse(outer.isDeleted());
        assertEquals("wood", outer.get("natural"));
        assertTrue(outer.containsNode(p));
    }

    /** A new way is needed when the old ones have to stay as they are. */
    @Test
    void waysNeededElsewhere_areNotChanged() {
        Way first = way(a, b, c, d);
        Way second = way(d, e, f, a);
        wood("outer", first, "outer", second);
        wood("outer", first, "outer", second).put("type", "site"); // not something the plugin works on
        fixAll();
        assertEquals(List.of(a, b, c, d), first.getNodes());
        assertEquals(List.of(d, e, f, a), second.getNodes());
        assertEquals(3, ways().size());
    }

    @Test
    void unknownReferrers_wayIsNotChanged() {
        Way unknown = way(c, d, e, f, a);
        Way known = way(a, b, c);
        unknown.setReferrersDownloaded(false);
        wood("outer", unknown, "outer", known);
        fixAll();
        assertEquals(List.of(c, d, e, f, a), unknown.getNodes());
        assertEquals(Set.of(unknown, known), ways());
        assertEquals(corners, Set.copyOf(known.getNodes()));
    }

    /**
     * Two areas drawn with separate ways along the same edge: a way must not turn into the
     * neighbour, even if it makes up more of the neighbour's outline than the neighbour's own ways.
     */
    @Test
    void neighboursWithSeparateWaysAlongTheirEdge_keepTheirOwnHistory() {
        Node g = node(10, 10);
        Node h = node(-6, 10);
        Way woodEdge = way(a, b, c);
        Way woodEdge2 = way(c, d, e);
        Way woodRest = way(e, f, a);
        Way lakeEdge = way(a, b, c, d, e);
        Way lakeRest = way(e, g, h, a);
        wood("outer", woodEdge, "outer", woodEdge2, "outer", woodRest);
        wood("outer", lakeEdge, "outer", lakeRest).put("natural", "water");

        fixAll();

        assertEquals(Set.of(woodEdge, lakeEdge), ways());
        assertEquals("wood", woodEdge.get("natural"));
        assertEquals(corners, Set.copyOf(woodEdge.getNodes()));
        assertEquals("water", lakeEdge.get("natural"));
        assertEquals(Set.of(a, b, c, d, e, g, h), Set.copyOf(lakeEdge.getNodes()));
    }

    /** Two relations that share all their ways also share the joined way. */
    @Test
    void outlineSharedByTwoRelations_isReusedOnce() {
        Way first = way(a, b, c, d, e);
        Way second = way(e, f, a);
        Relation one = wood("outer", first, "outer", second, "inner", pond());
        Relation two = wood("outer", first, "outer", second, "inner", pond());
        two.put("natural", "scrub");
        fixAll();
        assertEquals(first, one.getMember(0).getMember());
        assertEquals(first, two.getMember(0).getMember());
        assertTrue(second.isDeleted());
        assertEquals(3, ways().size());
    }
}
