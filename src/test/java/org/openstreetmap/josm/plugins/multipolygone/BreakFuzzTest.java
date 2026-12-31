package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Level;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.projection.Projection;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.data.projection.Projections;
import org.openstreetmap.josm.tools.Logging;

/**
 * Breaks up random areas along random roads, and looks at the pieces. Even seeds use degrees, odd ones
 * Mercator, which is JOSM's default. The seed in a message always gives the same map again.
 *
 * <p>To look for new problems: ./gradlew test --tests "*BreakFuzzTest" -PfuzzMinutes=30
 */
class BreakFuzzTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static Level logLevel;
    private static Projection projection;

    /** The kinds of problems found, how often, and an example of each. */
    final Map<String, Integer> counts = new TreeMap<>();
    final Map<String, String> examples = new TreeMap<>();
    int broken;

    @BeforeAll
    static void logLess() {
        logLevel = Logging.getLogger().getLevel();
        Logging.setLogLevel(Logging.LEVEL_ERROR);
        projection = ProjectionRegistry.getProjection();
    }

    @AfterEach
    void restoreProjection() {
        ProjectionRegistry.setProjection(projection);
    }

    @AfterAll
    static void logAgain() {
        Logging.setLogLevel(logLevel);
        UndoRedoHandler.getInstance().clean();
    }

    @Test
    void randomAreas() {
        for (long seed = 0; seed < 1500; seed++) {
            useMap(seed);
        }
        assertEquals(Map.of(), examples);
        assertTrue(broken > 700, "Roads should divide most of the areas, got " + broken);
    }

    @Test
    @EnabledIfSystemProperty(named = "fuzzMinutes", matches = "\\d+")
    void lookForProblems() {
        long start = Long.getLong("fuzzSeed", System.currentTimeMillis() * 1000);
        long end = System.currentTimeMillis() + Long.getLong("fuzzMinutes") * 60_000;
        long seed = start;
        for (; System.currentTimeMillis() < end; seed++) {
            useMap(seed);
        }
        StringBuilder report = new StringBuilder();
        counts.forEach((kind, count) -> report.append(String.format("%n%6d x %s%n         %s", count, kind, examples.get(kind))));
        System.out.printf("%d areas from seed %d, %d broken up%s%n", seed - start, start, broken, report);
        assertEquals(Map.of(), counts, report.toString());
    }

    void useMap(long seed) {
        ProjectionRegistry.setProjection(Projections.getProjectionByCode(seed % 2 == 0 ? "EPSG:4326" : "EPSG:3857"));
        RandomArea map = RandomArea.create(seed);
        try {
            breakUp(map, "area " + seed);
        } catch (RuntimeException e) {
            // Leave out IDs and numbers, to count similar cases together
            report(String.valueOf(e).replaceAll("\\([^)]*\\)|\\{[^}]*\\}|-?\\d[\\d.]*", "#"), "area " + seed + ": " + e);
        }
    }

    private void report(String kind, String example) {
        counts.merge(kind, 1, Integer::sum);
        examples.putIfAbsent(kind, example);
    }

    private void breakUp(RandomArea map, String where) {
        UndoRedoHandler undoRedo = UndoRedoHandler.getInstance();
        undoRedo.clean();
        BreakJudge judge = new BreakJudge(map);
        MapSnapshot before = new MapSnapshot(map.ds);

        BreakPlan plan = PolygonBreaker.analyze(map.area, map.ds);
        if (!before.isUnchanged()) report("looking for a plan changes the map", where);
        String whyNot = judge.whyNoPlan();
        if (plan == null) {
            if (whyNot == null && !judge.outlineOdd && judge.isDivided()) report("no plan, though roads divide the area", where);
            return;
        }
        if (whyNot != null && !whyNot.equals("unclear")) report("plan, though it " + whyNot, where);

        PolygonBreakFixer.execute(plan);
        if (!undoRedo.hasUndoCommands()) {
            if (map.area.isReferrersDownloaded()) report("nothing done", where);
            return;
        }
        broken++;
        List<String> problems = judge.findProblems();
        for (String kind : BreakJudge.kinds(problems)) {
            report(kind + (whyNot == null ? "" : ", " + whyNot + " area") + (judge.outlineOdd ? ", odd outline" : ""), where + ": " + problems);
        }
        String after = before.describe();
        undoRedo.undo();
        if (!before.isUnchanged()) report("undo does not bring everything back", where);
        undoRedo.redo();
        if (!after.equals(before.describe())) report("redo gives something else", where);
    }
}
