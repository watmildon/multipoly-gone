package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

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

/** A relation may only be deleted or split if it is known which relations it belongs to. */
class UnknownParentTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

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

    private Node[] square(double lat, double lon, double size) {
        Node a = node(lat, lon);
        return new Node[] {a, node(lat, lon + size), node(lat + size, lon + size), node(lat + size, lon), a};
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
        ds.addPrimitive(r);
        assertFalse(r.isReferrersDownloaded(), "Test setup: the parents must be unknown");
        return r;
    }

    private Relation dissolvable() {
        return wood("outer", way(square(0, 0, 4)));
    }

    /** One way is listed twice, so the first pass only chains the two rings and the second dissolves them. */
    private Relation dissolvableInTwoPasses() {
        Node j = node(20, 20);
        Node a = node(24, 24);
        Node b = node(16, 16);
        Way twice = way(j, node(16, 20), b);
        return wood("outer", way(j, node(24, 20), a), "outer", way(a, node(20, 24), j),
            "outer", twice, "outer", twice, "outer", way(b, node(20, 16), j));
    }

    private Relation splittable() {
        Node[] a = square(0, 0, 6);
        Node[] b = square(0, 10, 6);
        return wood("outer", way(a[0], a[1], a[2]), "outer", way(a[2], a[3], a[0]), "inner", way(square(1, 1, 1)),
            "outer", way(b[0], b[1], b[2]), "outer", way(b[2], b[3], b[0]), "inner", way(square(1, 11, 1)));
    }

    private List<FixPlan> plans() {
        return MultipolygonAnalyzer.findFixableRelations(ds);
    }

    @Test
    void relationIsNotDeleted() {
        Relation wood = dissolvable();
        MultipolygonFixer.fixRelations(plans());
        assertFalse(wood.isDeleted());

        wood.setReferrersDownloaded(true);
        MultipolygonFixer.fixRelations(plans());
        assertTrue(wood.isDeleted());
    }

    @Test
    void relationIsNotDeletedInALaterPass() {
        Relation other = dissolvable();
        other.setReferrersDownloaded(true);
        Relation wood = dissolvableInTwoPasses();
        MultipolygonFixer.fixRelationsUntilConvergence(plans());
        assertTrue(other.isDeleted());
        assertFalse(wood.isDeleted());
        assertEquals(2, wood.getMembersCount(), "The first pass is safe");

        assertEquals(1, plans().size(), "Still listed, so that the user can go on");
        assertEquals(Set.of(wood), MultipolyGoneDialog.findPrimitivesNeedingReferrers(plans()));
    }

    @Test
    void knownParents_laterPassDeletes() {
        dissolvable().setReferrersDownloaded(true);
        Relation wood = dissolvableInTwoPasses();
        wood.setReferrersDownloaded(true);
        MultipolygonFixer.fixRelationsUntilConvergence(plans());
        assertTrue(wood.isDeleted());
    }

    @Test
    void relationIsNotSplit() {
        Relation wood = splittable();
        int members = wood.getMembersCount();
        MultipolygonFixer.fixRelationsUntilConvergence(plans());
        assertEquals(members, wood.getMembersCount());
        assertEquals(1, ds.getRelations().size());

        wood.setReferrersDownloaded(true);
        MultipolygonFixer.fixRelations(plans());
        assertEquals(2, ds.getRelations().size());
    }

    @Test
    void userIsAskedBeforeDeletingOrSplitting() {
        Set<Relation> needed = Set.of(dissolvable(), splittable());
        dissolvableInTwoPasses(); // only chained at first
        assertEquals(needed, MultipolyGoneDialog.findPrimitivesNeedingReferrers(plans()));
    }
}
