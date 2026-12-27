package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/** Break looks at every area that is selected, so an odd outline must not make it fail. */
class BreakSelfCrossingTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private final DataSet ds = new DataSet();
    private final Node[][] grid = new Node[5][5];

    BreakSelfCrossingTest() {
        for (int row = 0; row < 5; row++) {
            for (int col = 0; col < 5; col++) {
                grid[row][col] = new Node(new LatLon(row * 0.002, col * 0.002));
                ds.addPrimitive(grid[row][col]);
            }
        }
    }

    /** Each number is a row and a column of the grid. */
    private Way way(int... rowAndColumn) {
        Way w = new Way();
        for (int rc : rowAndColumn) {
            w.addNode(grid[rc / 10][rc % 10]);
        }
        ds.addPrimitive(w);
        return w;
    }

    private Way forest(int... rowAndColumn) {
        Way forest = way(rowAndColumn);
        forest.put("landuse", "forest");
        return forest;
    }

    @Test
    void everyRoadThroughOddOutlines() {
        List<Way> outlines = List.of(
            forest(0, 44, 4, 40, 0),                       // hourglass
            forest(0, 2, 22, 24, 44, 42, 22, 20, 0),       // two squares that meet in a corner
            forest(0, 4, 44, 40, 0, 12, 22, 21, 0),        // a hole that hangs on a corner
            forest(0, 40, 31, 22, 4, 31, 0),
            forest(0, 2, 4, 2, 24, 0));                    // there and back
        for (int from = 0; from < 25; from++) {
            for (int to = from + 1; to < 25; to++) {
                Way road = way(from / 5 * 10 + from % 5, to / 5 * 10 + to % 5);
                road.put("highway", "residential");
                for (Way outline : outlines) {
                    assertDoesNotThrow(() -> PolygonBreaker.analyze(outline, ds), () -> outline.getNodes() + " " + road.getNodes());
                }
                ds.removePrimitive(road);
            }
        }
    }

    @Test
    void outlineIsNamedAsTheReason() {
        assertTrue(PolygonBreaker.isOutlineOdd(forest(0, 44, 4, 40, 0)));
        assertFalse(PolygonBreaker.isOutlineOdd(forest(0, 4, 44, 40, 0)));
        assertFalse(PolygonBreaker.isOutlineOdd(way(0, 4)));

        Relation rel = new Relation();
        rel.put("type", "multipolygon");
        rel.addMember(new RelationMember("outer", forest(0, 42, 2, 40, 0)));
        ds.addPrimitive(rel);
        assertTrue(PolygonBreaker.isOutlineOdd(rel));
    }

    @Test
    void ordinaryOutlineStillWorks() {
        Way forest = forest(0, 4, 44, 40, 0);
        way(2, 42).put("highway", "residential");
        BreakPlan plan = PolygonBreaker.analyze(forest, ds);
        assertNotNull(plan);
        assertEquals(2, plan.getResultPolygons().size());
    }
}
