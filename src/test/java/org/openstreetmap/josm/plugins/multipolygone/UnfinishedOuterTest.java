package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
 * When some outer ways cannot be joined to a ring, the rest can still be simplified, but nothing
 * may get lost that has to do with those ways (issue #39).
 */
class UnfinishedOuterTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    /** The wood is 10 by 10. A pond lies in it, on the south edge between x and y. */
    private final Node x = node(0, 0);
    private final Node y = node(0, 1);
    private final Node ne = node(10, 10);
    private final Node nw = node(10, 0);
    private final Way south = way(x, y, node(0, 10), ne);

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

    private Way box(double lat1, double lon1, double lat2, double lon2) {
        Node start = node(lat1, lon1);
        return way(start, node(lat1, lon2), node(lat2, lon2), node(lat2, lon1), start);
    }

    private Way pond() {
        Way pond = way(x, y, node(1, 1), node(1, 0), x);
        pond.put("natural", "water");
        return pond;
    }

    /** Another part of the wood, south of the pond. */
    private Way neighbour() {
        return way(x, node(-1, 0), node(-1, 1), y, x);
    }

    private Relation wood(List<Way> outers, Way... inners) {
        Relation rel = new Relation(nextId++, 1);
        rel.put("type", "multipolygon");
        rel.put("natural", "wood");
        List<RelationMember> members = new ArrayList<>();
        outers.forEach(w -> members.add(new RelationMember("outer", w)));
        Arrays.stream(inners).forEach(w -> members.add(new RelationMember("inner", w)));
        rel.setMembers(members);
        rel.setReferrersDownloaded(true);
        ds.addPrimitive(rel);
        return rel;
    }

    private void fixAll() {
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
    }

    /** The ways that some wood still has as inner. */
    private Set<OsmPrimitive> holes() {
        return members("inner");
    }

    private Set<OsmPrimitive> members(String role) {
        Set<OsmPrimitive> result = new HashSet<>();
        for (Relation r : ds.getRelations()) {
            if (r.isDeleted()) continue;
            r.getMembers().stream().filter(m -> role.equals(m.getRole())).forEach(m -> result.add(m.getMember()));
        }
        return result;
    }

    @Test
    void outerWithTooManyNodes() {
        List<Node> nodes = new ArrayList<>(List.of(ne));
        for (int i = 1; i < 2100; i++) {
            nodes.add(node(10 + (i % 2) * 0.01, 10 - 10.0 * i / 2100));
        }
        nodes.addAll(List.of(nw, x));
        Way pond = pond();
        wood(List.of(south, way(nodes.toArray(new Node[0])), neighbour()), pond);
        fixAll();
        assertTrue(holes().contains(pond));
    }

    @Test
    void outerWithAGap() {
        Way pond = pond();
        Way north = way(nw, x); // nothing goes from ne to nw
        wood(List.of(south, north, neighbour()), pond);
        fixAll();
        assertTrue(holes().contains(pond));
        assertTrue(members("outer").containsAll(Set.of(south, north)));
    }

    @Test
    void outerSharedWithAnotherBoundary() {
        Way pond = pond();
        Way north = way(ne, nw, x);
        Relation park = wood(List.of(south, north, neighbour()), pond);
        park.put("boundary", "protected_area");
        Relation county = wood(List.of(north));
        county.put("type", "boundary");
        fixAll();
        assertTrue(holes().contains(pond));
    }

    /** The other hole of the neighbour can go: the neighbour is a ring, and changes its outline. */
    @Test
    void holeInAFinishedOuterCanStillGo() {
        Node a = node(-3, 0);
        Node b = node(-3, 1);
        Way garden = way(a, b, node(-2, 1), node(-2, 0), a);
        garden.put("leisure", "garden");
        Way neighbour = way(x, node(0, -1), node(-3, -1), a, b, node(-3, 2), node(0, 2), y, x);
        Way pond = pond();
        wood(List.of(south, way(nw, x), neighbour), pond, garden);
        fixAll();
        assertEquals(Set.of(pond), holes());
        assertTrue(neighbour.getNodes().containsAll(garden.getNodes()), "it goes around the garden now");
    }

    /** Splitting off the finished parts must not forget the way that is in none of them. */
    @Test
    void unfinishedOuterSurvivesASplit() {
        Node a = node(23, 23);
        Node b = node(24, 24);
        wood(List.of(south, box(20, 20, 30, 30), box(40, 40, 42, 42)),
            way(a, node(23, 24), b), way(b, node(24, 23), a));
        fixAll();
        assertTrue(members("outer").contains(south), "no longer part of any wood");
        assertEquals(1, holes().size());
    }

    @Test
    void unfinishedInnerSurvivesASplit() {
        Way north = way(ne, nw, x);
        Way loose = way(node(5, 5), node(5, 6));
        wood(List.of(south, north, box(20, 20, 22, 22)), box(3, 3, 4, 4), loose);
        fixAll();
        assertTrue(holes().contains(loose), "no longer part of any wood");
    }
}
