package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.spi.preferences.Config;

/**
 * Boundaries that share ways with their neighbours, and relations the user wants left alone (issue #30).
 *
 * <p>Two townlands side by side, sharing the way {@code middle}:
 * <pre>
 *   a ---- b ---- c
 *   | west | east |
 *   d ---- e ---- f
 * </pre>
 */
class SharedBoundaryTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    /** Positive IDs, because JOSM treats the referrers of new objects as always known. */
    private long nextId = 1;

    private final Node a = node(1, 0);
    private final Node b = node(1, 1);
    private final Node c = node(1, 2);
    private final Node d = node(0, 0);
    private final Node e = node(0, 1);
    private final Node f = node(0, 2);
    private final Way middle = way(b, e);
    private final Way westSide = way(b, a, d, e);
    private final Way eastSide = way(b, c, f, e);

    @BeforeEach
    void clearUndoStack() {
        UndoRedoHandler.getInstance().clean();
    }

    @AfterEach
    void resetPreference() {
        ignore(null);
    }

    private static void ignore(String tags) {
        Config.getPref().put(MultipolyGonePreferences.PREF_IGNORED_TAGS, tags);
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

    private Relation relation(String type, String key, String value, Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", type);
        r.put(key, value);
        List<RelationMember> members = new ArrayList<>();
        for (int i = 0; i < roleThenWay.length; i += 2) {
            members.add(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        r.setMembers(members);
        r.setReferrersDownloaded(true);
        ds.addPrimitive(r);
        return r;
    }

    private static List<Way> waysOf(Relation r) {
        return r.getMembers().stream().map(RelationMember::getWay).collect(Collectors.toList());
    }

    private Set<Relation> fixable() {
        return MultipolygonAnalyzer.findFixableRelations(ds).stream().map(FixPlan::getRelation)
            .collect(Collectors.toSet());
    }

    private AnalysisResult analyze() {
        return MultipolygonAnalyzer.analyzeAll(ds, null);
    }

    // ---- Shared ways ----

    @ParameterizedTest
    @ValueSource(strings = {"boundary", "multipolygon"})
    void neighbouringBoundaries_areLeftAlone(String type) {
        relation(type, "boundary", "administrative", "outer", middle, "outer", westSide);
        relation(type, "boundary", "administrative", "outer", middle, "outer", eastSide);

        AnalysisResult result = analyze();
        assertTrue(result.getFixPlans().isEmpty());
        assertEquals(List.of(SkipReason.BOUNDARY_SHARES_WAYS, SkipReason.BOUNDARY_SHARES_WAYS),
            result.getSkipResults().stream().map(SkipResult::getReason).collect(Collectors.toList()));
    }

    @Test
    void boundaryWithItsOwnWays_isStillJoined() {
        Relation west = relation("boundary", "boundary", "administrative", "outer", middle, "outer", westSide);
        assertEquals(Set.of(west), fixable());
    }

    /** Only neighbouring boundaries matter: a wood along the border does not stop anything. */
    @Test
    void wayAlsoUsedByAWood_isStillJoined() {
        Relation west = relation("boundary", "boundary", "administrative", "outer", middle, "outer", westSide);
        Relation wood = relation("multipolygon", "natural", "wood", "outer", middle, "outer", eastSide);
        assertEquals(Set.of(west, wood), fixable());
    }

    /** An exclave made of its own ways can be joined while the shared part stays as it is. */
    @Test
    void onlyTheSharedRingIsLeftAlone() {
        Node p = node(5, 0);
        Node q = node(5, 1);
        Node r = node(6, 1);
        Way exclave1 = way(p, q, r);
        Way exclave2 = way(r, p);
        Relation west = relation("boundary", "boundary", "administrative",
            "outer", middle, "outer", westSide, "outer", exclave1, "outer", exclave2);
        relation("boundary", "boundary", "administrative", "outer", middle, "outer", eastSide);

        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));

        assertEquals(3, west.getMembersCount());
        assertTrue(waysOf(west).containsAll(List.of(middle, westSide)));
        assertEquals(1, waysOf(west).stream().filter(Way::isClosed).count());
    }

    /** Two towns cut out of a county. Joining the holes would lay a new way over both town borders. */
    @Test
    void holesThatAreOtherBoundaries_areNotMerged() {
        Way westTown = way(a, b, e, d, a);
        Way eastTown = way(b, c, f, e, b);
        Node corner = node(-5, -5);
        Way border = way(corner, node(-5, 5), node(5, 5), node(5, -5), corner);
        relation("boundary", "boundary", "administrative", "outer", border, "inner", westTown, "inner", eastTown);
        assertFalse(fixable().isEmpty(), "Holes of its own are merged");
        relation("boundary", "boundary", "administrative", "outer", westTown);
        assertTrue(fixable().isEmpty());
    }

    // ---- Ignored tags ----

    @ParameterizedTest
    @ValueSource(strings = {"place=island", "place", "place=*", "pla*", "x=y; place=island "})
    void ignoredRelation_isNotListedAnywhere(String tags) {
        relation("multipolygon", "place", "island", "outer", middle, "outer", westSide);
        Relation wood = relation("multipolygon", "natural", "wood", "outer", middle, "outer", eastSide);
        assertEquals(2, fixable().size(), "Nothing is ignored by default");

        ignore(tags);

        assertEquals(Set.of(wood), fixable());
        assertTrue(analyze().getSkipResults().isEmpty());
    }

    @Test
    void otherValueOfAnIgnoredTag_isNotIgnored() {
        Relation islet = relation("multipolygon", "place", "islet", "outer", middle, "outer", westSide);
        ignore("place=island;boundary=administrative");
        assertEquals(Set.of(islet), fixable());
    }

    @Test
    void fixingANeighbour_doesNotChangeAnIgnoredRelation() {
        Relation island = relation("multipolygon", "place", "island", "outer", middle, "outer", westSide);
        relation("multipolygon", "natural", "wood", "outer", middle, "outer", eastSide);
        ignore("place=island");

        MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds));

        assertEquals(List.of(middle, westSide), waysOf(island));
        assertEquals(List.of(b, e), middle.getNodes());
        assertEquals(List.of(b, a, d, e), westSide.getNodes());
    }

    /** The same outline drawn twice is normally reduced to one way, but not inside an ignored relation. */
    @Test
    void duplicateWayInAnIgnoredRelation_isNotReplaced() {
        Way first = way(a, b, e, d, a);
        Way second = way(b, e, d, a, b);
        relation("boundary", "boundary", "administrative", "outer", first);
        Relation other = relation("boundary", "place", "island", "outer", second);
        assertEquals(Set.of(other), fixable());
        ignore("place=island");
        assertTrue(fixable().isEmpty());
    }
}
