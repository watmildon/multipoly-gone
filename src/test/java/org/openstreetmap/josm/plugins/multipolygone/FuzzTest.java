package org.openstreetmap.josm.plugins.multipolygone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.LongFunction;
import java.util.logging.Level;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.tools.Logging;

/**
 * Works on random maps the way a user does, and compares each result with the map as it was. The
 * seed in a message always gives the same map again.
 *
 * <p>To look for new problems: ./gradlew test --tests "*FuzzTest" -PfuzzMinutes=30
 * Each run uses new maps, unless -PfuzzSeed says where to start.
 */
class FuzzTest {

    @RegisterExtension
    static JosmTestSetup josm = new JosmTestSetup();

    private static Level logLevel;

    /** The kinds of problems found, how often, and an example of each. */
    private final Map<String, Integer> counts = new TreeMap<>();
    private final Map<String, String> examples = new TreeMap<>();
    private int fixes;

    @BeforeAll
    static void logLess() {
        logLevel = Logging.getLogger().getLevel();
        Logging.setLogLevel(Logging.LEVEL_ERROR);
    }

    @AfterAll
    static void logAgain() {
        Logging.setLogLevel(logLevel);
        UndoRedoHandler.getInstance().clean();
    }

    /** Relations that share edges, touch themselves and nest, with other things attached to them. */
    @Test
    void randomMaps() {
        for (long seed = 0; seed < 1500; seed++) {
            useMap("RandomMap", RandomMap::create, seed);
        }
        assertEquals(Map.of(), examples);
        assertTrue(fixes > 1000, "Maps should give the fixer plenty to do, got " + fixes);
    }

    /** Whatever a mapper has done, it must not cause an error, or keep All Gone from fixing the rest. */
    @Test
    void messyMaps() {
        for (long seed = 0; seed < 3000; seed++) {
            useMap("MessyMap", MessyMap::create, seed);
        }
        assertEquals(Map.of(), examples);
        assertTrue(fixes > 800, "Maps should give the fixer plenty to do, got " + fixes);
    }

    @Test
    @EnabledIfSystemProperty(named = "fuzzMinutes", matches = "\\d+")
    void lookForProblems() {
        long start = Long.getLong("fuzzSeed", System.currentTimeMillis() * 1000);
        long end = System.currentTimeMillis() + Long.getLong("fuzzMinutes") * 60_000;
        long seed = start;
        for (; System.currentTimeMillis() < end; seed++) {
            useMap("RandomMap", RandomMap::create, seed);
            useMap("MessyMap", MessyMap::create, seed);
        }
        StringBuilder report = new StringBuilder();
        counts.forEach((kind, count) -> report.append(String.format("%n%6d x %s%n         %s", count, kind, examples.get(kind))));
        System.out.printf("%d maps of each kind from seed %d, %d fixes%s%n", seed - start, start, fixes, report);
        assertEquals(Map.of(), counts, report.toString());
    }

    private void useMap(String kind, LongFunction<DataSet> maps, long seed) {
        DataSet map = maps.apply(seed);
        String where = kind + " " + seed;
        try {
            select(map);
            fix(map, new Random(seed), where);
        } catch (RuntimeException e) {
            // Leave out IDs and numbers, to count similar cases together
            report(String.valueOf(e).replaceAll("\\([^)]*\\)|\\{[^}]*\\}|-?\\d[\\d.]*", "#"), where + ": " + e);
        }
    }

    private void report(String kind, String example) {
        counts.merge(kind, 1, Integer::sum);
        examples.putIfAbsent(kind, example);
    }

    /** The panel analyzes whatever is selected, so nothing on the map may cause an error. */
    private static void select(DataSet map) {
        for (OsmPrimitive p : map.allPrimitives()) {
            if (p instanceof Node) continue;
            PolygonBreaker.analyze(p, map);
            PolygonBreaker.isOnlyStoppedByTags(p, map);
            PolygonUngluer.analyze(p, map);
        }
    }

    /** Now and then fixes some relations one pass at a time, and in the end everything. */
    private void fix(DataSet map, Random random, String where) {
        UndoRedoHandler undoRedo = UndoRedoHandler.getInstance();
        boolean everything = false;
        Set<Relation> leftAloneAtLast = new HashSet<>();
        for (int step = 0; step < 3 && !everything; step++) {
            undoRedo.clean();
            MapSnapshot before = new MapSnapshot(map);
            List<FixPlan> plans = new ArrayList<>(MultipolygonAnalyzer.findFixableRelations(map));
            if (plans.isEmpty()) return;
            plans.sort(Comparator.comparingLong(plan -> plan.getRelation().getUniqueId()));
            everything = step == 2 || random.nextBoolean();
            Map<Relation, String> leftAlone;
            if (everything) {
                leftAlone = MultipolygonFixer.fixRelationsUntilConvergence(plans);
            } else {
                Collections.shuffle(plans, random);
                leftAlone = MultipolygonFixer.fixRelations(plans.subList(0, 1 + random.nextInt(plans.size())));
            }
            fixes++;
            // No harm done, but the plan was wrong
            leftAlone.forEach((relation, problem) ->
                report("left alone, because the fix would have damaged data", where + ": " + problem));
            leftAloneAtLast.clear();
            leftAloneAtLast.addAll(leftAlone.keySet());

            List<String> damage = before.findDamage();
            for (String kind : MapSnapshot.kinds(damage)) {
                report(kind, where + ", step " + step + ": " + damage);
            }
            if (!damage.isEmpty()) return;
            if (undoRedo.hasUndoCommands()) {
                String after = before.describe();
                undoRedo.undo();
                if (!before.isUnchanged()) report("undo does not bring everything back", where);
                undoRedo.redo();
                if (!after.equals(before.describe())) report("redo gives something else", where);
            }
        }
        List<FixPlan> left = MultipolygonAnalyzer.findFixableRelations(map);
        left.removeIf(plan -> leftAloneAtLast.contains(plan.getRelation())
            || plan.needsKnownParents() && !plan.getRelation().isReferrersDownloaded());
        if (!left.isEmpty()) {
            report("All Gone leaves something to fix", where + ": " + left.get(0).getDescription());
        }
    }
}
