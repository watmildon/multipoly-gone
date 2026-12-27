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
 * Replacing a duplicate way in the same step as another fix of the same relation.
 *
 * <p>In all tests a lake has an outer that is drawn a second time as part of a wood.
 */
class DuplicateWaysTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private long nextId = 1;

    private final Node[] shore = square(2, 2, 2);
    /** Survives, because it has the lowest ID. */
    private final Way lakeOuter = way(shore);
    {
        relation("water", "outer", lakeOuter, "inner", way(square(2.5, 2.5, 0.5)));
    }

    private final Way duplicate = way(shore);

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

    private Relation relation(String natural, Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", "multipolygon");
        r.put("natural", natural);
        List<RelationMember> members = new ArrayList<>();
        for (int i = 0; i < roleThenWay.length; i += 2) {
            members.add(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        r.setMembers(members);
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    private void fix(Relation relation, FixOpType... expectedOps) {
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds).stream()
            .filter(p -> p.getRelation() == relation).collect(Collectors.toList());
        assertEquals(1, plans.size());
        assertEquals(List.of(expectedOps), plans.get(0).getOperations().stream()
            .map(FixOp::getType).collect(Collectors.toList()));
        MultipolygonFixer.fixRelations(plans);
    }

    private static List<Way> members(Relation r, String role) {
        return r.getMembers().stream().filter(m -> role.equals(m.getRole()))
            .map(RelationMember::getWay).collect(Collectors.toList());
    }

    private List<Way> waysWith(String natural) {
        return ds.getWays().stream()
            .filter(w -> !w.isDeleted() && natural.equals(w.get("natural"))).collect(Collectors.toList());
    }

    private void assertNoStrayWays() {
        assertEquals(List.of(), ds.getWays().stream()
            .filter(w -> !w.isDeleted() && !w.hasKeys() && w.getReferrers().isEmpty()).collect(Collectors.toList()));
    }

    @Test
    void duplicateInThePartThatStays() {
        Node[] a = square(0, 0, 6);
        Node[] b = square(0, 10, 6);
        Relation wood = relation("wood",
            "outer", way(a[0], a[1], a[2]), "outer", way(a[2], a[3], a[0]), "inner", duplicate,
            "outer", way(b[0], b[1], b[2]), "outer", way(b[2], b[3], b[0]));

        fix(wood, FixOpType.DEDUPLICATE_WAYS, FixOpType.SPLIT_RELATION);

        assertEquals(2, wood.getMembersCount());
        assertEquals(List.of(lakeOuter), members(wood, "inner"));
        assertEquals(Set.copyOf(List.of(a)), Set.copyOf(members(wood, "outer").get(0).getNodes()));
        assertTrue(duplicate.isDeleted());
        assertEquals(1, waysWith("wood").size());
        assertEquals(Set.copyOf(List.of(b)), Set.copyOf(waysWith("wood").get(0).getNodes()));
        assertNoStrayWays();
    }

    @Test
    void duplicateInThePartThatIsSplitOff() {
        Node[] a = square(0, 0, 6);
        Node[] b = square(0, 10, 6);
        Relation wood = relation("wood",
            "outer", way(a[0], a[1], a[2]), "outer", way(a[2], a[3], a[0]), "inner", duplicate,
            "outer", way(b[0], b[1], b[2]), "outer", way(b[2], b[3], b[0]),
            "inner", way(square(1, 11, 1)), "inner", way(square(3, 11, 1)));

        fix(wood, FixOpType.DEDUPLICATE_WAYS, FixOpType.SPLIT_RELATION);

        assertEquals(Set.copyOf(List.of(b)), Set.copyOf(members(wood, "outer").get(0).getNodes()));
        assertEquals(2, members(wood, "inner").size());
        Relation splitOff = ds.getRelations().stream().filter(Relation::isNew).findFirst().orElseThrow();
        assertEquals(Set.copyOf(List.of(a)), Set.copyOf(members(splitOff, "outer").get(0).getNodes()));
        assertEquals(List.of(lakeOuter), members(splitOff, "inner"));
        assertTrue(duplicate.isDeleted());
        assertNoStrayWays();
    }

    /** The duplicate leaves the relation, so nothing may take its place there. */
    @Test
    void duplicateThatIsExtracted() {
        Way bigOuter = way(square(0, 10, 6));
        Way hole = way(square(1, 11, 1));
        Relation wood = relation("wood", "outer", duplicate, "outer", bigOuter, "inner", hole);

        fix(wood, FixOpType.DEDUPLICATE_WAYS, FixOpType.EXTRACT_OUTERS);

        assertEquals(List.of(bigOuter), members(wood, "outer"));
        assertEquals(List.of(hole), members(wood, "inner"));
        assertEquals(1, waysWith("wood").size());
        assertEquals(Set.copyOf(List.of(shore)), Set.copyOf(waysWith("wood").get(0).getNodes()));
        assertFalse(lakeOuter.isDeleted());
        assertFalse(lakeOuter.hasKeys());
        assertNoStrayWays();
    }

}
