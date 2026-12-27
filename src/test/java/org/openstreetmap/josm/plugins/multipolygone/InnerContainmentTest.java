package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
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

/** Every inner must stay with the outer it cuts a hole in, or the relation must be left alone. */
class InnerContainmentTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
    }

    private static List<SkipResult> skipsFor(DataSet ds) {
        AnalysisResult result = MultipolygonAnalyzer.analyzeAll(ds, null);
        assertTrue(result.getFixPlans().isEmpty(),
            () -> "Expected no plan, got: " + result.getFixPlans().get(0).getDescription());
        return result.getSkipResults();
    }

    private static Way ring(DataSet ds, double lat, double lon, double size) {
        List<Node> nodes = new ArrayList<>();
        for (double[] c : new double[][] {{0, 0}, {0, size}, {size, size}, {size, 0}}) {
            Node n = new Node(new LatLon(lat + c[0], lon + c[1]));
            ds.addPrimitive(n);
            nodes.add(n);
        }
        nodes.add(nodes.get(0));
        return way(ds, nodes);
    }

    private static Way way(DataSet ds, List<Node> nodes) {
        Way w = new Way();
        w.setNodes(nodes);
        ds.addPrimitive(w);
        return w;
    }

    private static Relation multipolygon(DataSet ds, Object... roleThenWay) {
        Relation r = new Relation();
        r.put("type", "multipolygon");
        r.put("natural", "wood");
        for (int i = 0; i < roleThenWay.length; i += 2) {
            r.addMember(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        ds.addPrimitive(r);
        return r;
    }

    // --- Issue #29: inners that are in no outer were dropped and the relation dissolved ---

    @Test
    void issue29_backwardsRoles_isSkipped() {
        DataSet ds = JosmTestSetup.loadDataSet("regression/real-data-backwards-inner-outer.osm");
        List<SkipResult> skips = skipsFor(ds);
        assertEquals(1, skips.size());
        assertEquals(SkipReason.INNER_NOT_CONTAINED_IN_OUTER, skips.get(0).getReason());
    }

    @Test
    void strayInner_whenEveryOuterWouldDissolve_isSkipped() {
        DataSet ds = new DataSet();
        multipolygon(ds, "outer", ring(ds, 0, 0, 0.01), "outer", ring(ds, 0, 0.02, 0.01),
            "inner", ring(ds, 0.05, 0.05, 0.002));
        assertEquals(SkipReason.INNER_NOT_CONTAINED_IN_OUTER, skipsFor(ds).get(0).getReason());
    }

    @Test
    void strayInner_whenRelationSurvives_staysMember() {
        DataSet ds = new DataSet();
        Way stray = ring(ds, 0.05, 0.05, 0.002);
        Relation r = multipolygon(ds, "outer", ring(ds, 0, 0, 0.01), "outer", ring(ds, 0, 0.02, 0.01),
            "inner", ring(ds, 0.002, 0.002, 0.002), "inner", stray);
        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));
        assertFalse(r.isDeleted());
        assertTrue(r.getMemberPrimitives().contains(stray));
        assertEquals(3, r.getMembersCount(), "One outer, its inner and the stray; the other outer is standalone");
    }

    @Test
    void taggedInnerAbuttingOuterFromOutside_becomesStandalone() {
        DataSet ds = new DataSet();
        Way outer = ring(ds, 0, 0, 0.01);
        Node a = new Node(new LatLon(0, 0.02));
        Node b = new Node(new LatLon(0.01, 0.02));
        ds.addPrimitive(a);
        ds.addPrimitive(b);
        // Shares the outer's east edge but lies to the east of it
        Way beside = way(ds, List.of(outer.getNode(1), a, b, outer.getNode(2), outer.getNode(1)));
        beside.put("landuse", "grass");
        Relation r = multipolygon(ds, "outer", outer, "inner", beside);

        // It cuts nothing out of the outer, so leaving the relation changes no area
        MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds));
        assertTrue(r.isDeleted());
        assertEquals("wood", outer.get("natural"));
        assertFalse(beside.isDeleted());
        assertEquals("grass", beside.get("landuse"));
    }

    @Test
    void innerWithUnbuildableOuter_staysInRelationWithThatOuter() {
        DataSet ds = new DataSet();
        // Two halves of a square that chain, next to an outer whose last side is missing
        Way whole = ring(ds, 0, 0, 0.01);
        List<Node> n = whole.getNodes();
        Way half1 = way(ds, List.of(n.get(0), n.get(1), n.get(2)));
        Way half2 = way(ds, List.of(n.get(2), n.get(3), n.get(0)));
        Way gappy = ring(ds, 0, 0.02, 0.01);
        Way open = way(ds, gappy.getNodes().subList(0, 4));
        ds.removePrimitive(whole);
        ds.removePrimitive(gappy);
        Way inner = ring(ds, 0.002, 0.022, 0.002);
        multipolygon(ds, "outer", half1, "outer", half2, "outer", open, "inner", inner);

        MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds));

        List<Relation> holders = ds.getRelations().stream().filter(r -> !r.isDeleted())
            .filter(r -> r.getMemberPrimitives().contains(inner)).collect(Collectors.toList());
        assertEquals(1, holders.size(), "The inner must not be lost");
        assertTrue(holders.get(0).getMemberPrimitives().contains(open),
            "The inner must stay with the outer that may contain it");
    }

    // --- Issue #26: an inner was matched to the first outer around it, not the nearest ---

    @Test
    void issue26_nestedPairs_eachInnerStaysWithItsOwnOuter() {
        DataSet ds = JosmTestSetup.loadDataSet("regression/real-data-nested-inner-outer.osm");
        Way pad = way(ds, 369605135L);
        Way circle = way(ds, 1420967918L);
        Way disc = way(ds, 1420967917L);
        Way cross = way(ds, 1420967916L);

        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));

        Set<Set<String>> pairs = new HashSet<>();
        for (Relation r : ds.getRelations()) {
            if (r.isDeleted()) continue;
            assertEquals("yes", r.get("building:part"));
            pairs.add(r.getMembers().stream().map(m -> m.getRole() + m.getUniqueId())
                .collect(Collectors.toSet()));
        }
        assertEquals(Set.of(
            Set.of("outer" + pad.getUniqueId(), "inner" + circle.getUniqueId()),
            Set.of("outer" + disc.getUniqueId(), "inner" + cross.getUniqueId())), pairs);
        assertFalse(disc.hasKey("building:part"), "The disc has a hole, so it cannot stand alone");
    }

    private static Way way(DataSet ds, long id) {
        Way w = (Way) ds.getPrimitiveById(id, OsmPrimitiveType.WAY);
        assertNotNull(w);
        return w;
    }
}
