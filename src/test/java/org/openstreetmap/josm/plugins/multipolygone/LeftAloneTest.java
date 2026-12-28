package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

/** A relation whose fix would damage data is left alone, and the others are fixed all the same. */
class LeftAloneTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private final Map<String, Node> nodes = new HashMap<>();
    private long nextId = 1;
    private final List<Relation> good = new ArrayList<>();
    private Relation bad;

    /** The bad one goes in the middle. All have the same tags, so any of them could be the culprit. */
    @BeforeEach
    void createMap() {
        UndoRedoHandler.getInstance().clean();
        addGood(10);
        // The analyzer gets this one wrong: an open way that is listed twice, and holes that fill
        // the outer up. If that is ever put right, this needs another relation that fails.
        Way twice = way("0,0 0,1");
        bad = wood("outer", twice, "outer", twice, "outer", way("0,1 0,2"), "outer", way("0,2 1,2"),
            "outer", way("1,1 1,2"), "outer", way("1,0 1,1"), "outer", way("0,0 1,0"),
            "outer", way("2,5 2,6 3,6 4,6 5,6 5,5 4,5 3,5 2,5"),
            "inner", way("0,0 0,1 1,1 1,0 0,0"), "inner", way("0,1 0,2 1,2 1,1 0,1"));
        addGood(10);
    }

    private void addGood(int count) {
        for (int i = 0; i < count; i++) {
            int row = 10 + 2 * good.size();
            good.add(wood("outer", way(row + ",0 " + row + ",1 " + (row + 1) + ",1"),
                "outer", way((row + 1) + ",1 " + (row + 1) + ",0 " + row + ",0")));
        }
    }

    private Way way(String nodesByRowAndColumn) {
        Way w = new Way(nextId++, 1);
        w.setNodes(Stream.of(nodesByRowAndColumn.split(" ")).map(this::node).collect(Collectors.toList()));
        return add(w);
    }

    private Node node(String rowAndColumn) {
        return nodes.computeIfAbsent(rowAndColumn, k -> {
            String[] rc = k.split(",");
            Node n = new Node(nextId++, 1);
            n.setCoor(new LatLon(Integer.parseInt(rc[0]) * 0.001, Integer.parseInt(rc[1]) * 0.001));
            return add(n);
        });
    }

    private Relation wood(Object... roleThenWay) {
        Relation r = new Relation(nextId++, 1);
        r.put("type", "multipolygon");
        r.put("natural", "wood");
        for (int i = 0; i < roleThenWay.length; i += 2) {
            r.addMember(new RelationMember((String) roleThenWay[i], (Way) roleThenWay[i + 1]));
        }
        return add(r);
    }

    private <T extends OsmPrimitive> T add(T primitive) {
        primitive.setReferrersDownloaded(true);
        ds.addPrimitive(primitive);
        return primitive;
    }

    private void assertOnlyGoodOnesAreFixed(MapSnapshot before, Map<Relation, String> leftAlone) {
        assertEquals(Set.of(bad), leftAlone.keySet());
        assertTrue(leftAlone.get(bad).contains("the area covered by"), leftAlone.get(bad));
        assertFalse(bad.isDeleted());
        assertEquals(10, bad.getMembersCount());
        assertTrue(good.stream().allMatch(Relation::isDeleted), "The others should be fixed");
        assertEquals(List.of(), before.findDamage());
        UndoRedoHandler.getInstance().undo();
        assertTrue(before.isUnchanged(), "Should be a single step to undo");
        assertFalse(UndoRedoHandler.getInstance().hasUndoCommands());
    }

    @Test
    void gone_fixesTheOthers() {
        MapSnapshot before = new MapSnapshot(ds);
        assertOnlyGoodOnesAreFixed(before,
            MultipolygonFixer.fixRelations(MultipolygonAnalyzer.findFixableRelations(ds)));
    }

    @Test
    void allGone_fixesTheOthers() {
        MapSnapshot before = new MapSnapshot(ds);
        assertOnlyGoodOnesAreFixed(before,
            MultipolygonFixer.fixRelationsUntilConvergence(MultipolygonAnalyzer.findFixableRelations(ds)));
    }

    @Test
    void onItsOwn_changesNothing() {
        MapSnapshot before = new MapSnapshot(ds);
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds);
        plans.removeIf(plan -> plan.getRelation() != bad);
        assertEquals(Set.of(bad), MultipolygonFixer.fixRelations(plans).keySet());
        assertTrue(before.isUnchanged());
        assertFalse(UndoRedoHandler.getInstance().hasUndoCommands());
    }

    @Test
    void nothingWrong_leavesNothingOut() {
        List<FixPlan> plans = MultipolygonAnalyzer.findFixableRelations(ds);
        plans.removeIf(plan -> plan.getRelation() == bad);
        assertEquals(Map.of(), MultipolygonFixer.fixRelations(plans));
        assertTrue(good.stream().allMatch(Relation::isDeleted));
    }
}
