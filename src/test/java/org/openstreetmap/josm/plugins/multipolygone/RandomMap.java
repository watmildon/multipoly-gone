package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Builds a small random map. Each relation covers a random set of cells of a wobbly grid, and
 * its outline is made of ways that the other relations use too. Uses positive IDs, so that
 * "referrers not downloaded" means something.
 */
final class RandomMap {

    private static final int SIZE = 6;
    private static final String[][] TAGS = {
        {"landuse", "forest"}, {"natural", "water"}, {"natural", "wood"}, {"landuse", "grass"},
        {"highway", "pedestrian"}};

    private final DataSet ds = new DataSet();
    private final Random random;
    private final Node[][] grid = new Node[SIZE + 1][SIZE + 1];
    private final Map<List<Node>, Way> edges = new HashMap<>();
    private long nextId = 1;

    private RandomMap(long seed) {
        random = new Random(seed);
    }

    static DataSet create(long seed) {
        RandomMap map = new RandomMap(seed);
        map.build();
        return map.ds;
    }

    private void build() {
        for (int row = 0; row <= SIZE; row++) {
            for (int col = 0; col <= SIZE; col++) {
                Node n = new Node(nextId++, 1);
                n.setCoor(new LatLon(row * 0.001 + random.nextDouble() * 3e-4,
                    col * 0.001 + random.nextDouble() * 3e-4));
                ds.addPrimitive(n);
                grid[row][col] = n;
            }
        }
        boolean[][] cells = null;
        int relations = 1 + random.nextInt(4);
        for (int i = 0; i < relations; i++) {
            // Now and then two relations cover the same ground
            if (cells == null || random.nextInt(4) > 0) cells = randomCells();
            List<List<Node>> loops = outlineOf(cells);
            // Now and then the relation also leaves out some tagged cells, often at its edge
            addRelation(loops, random.nextInt(3) == 0 ? cellsToLeaveOut(cells, loops) : List.of());
        }
        boolean someUnknown = random.nextInt(3) == 0;
        for (OsmPrimitive p : ds.allPrimitives()) {
            p.setReferrersDownloaded(!someUnknown || random.nextInt(4) > 0);
        }
    }

    /** Random walks over the grid. The border row and column stay empty. */
    private boolean[][] randomCells() {
        boolean[][] cells = new boolean[SIZE + 2][SIZE + 2];
        int walks = 1 + random.nextInt(3);
        for (int walk = 0; walk < walks; walk++) {
            int row = 1 + random.nextInt(SIZE);
            int col = 1 + random.nextInt(SIZE);
            int steps = 3 + random.nextInt(12);
            for (int step = 0; step < steps; step++) {
                cells[row][col] = true;
                if (random.nextBoolean()) {
                    row = Math.max(1, Math.min(SIZE, row + random.nextInt(3) - 1));
                } else {
                    col = Math.max(1, Math.min(SIZE, col + random.nextInt(3) - 1));
                }
            }
        }
        return cells;
    }

    /** Up to three cells, joined into areas where they touch. Never the whole of an outline loop. */
    private List<List<Node>> cellsToLeaveOut(boolean[][] cells, List<List<Node>> outline) {
        List<int[]> covered = new ArrayList<>();
        for (int row = 1; row <= SIZE; row++) {
            for (int col = 1; col <= SIZE; col++) {
                if (cells[row][col]) covered.add(new int[] {row, col});
            }
        }
        boolean[][] out = new boolean[SIZE + 2][SIZE + 2];
        int count = Math.min(1 + random.nextInt(3), covered.size() - 1);
        for (int i = 0; i < count; i++) {
            int[] cell = covered.remove(random.nextInt(covered.size()));
            out[cell[0]][cell[1]] = true;
        }
        List<List<Node>> loops = outlineOf(out);
        loops.removeIf(loop -> !isCounterClockwise(loop)
            || outline.stream().anyMatch(o -> new HashSet<>(o).equals(new HashSet<>(loop))));
        return loops;
    }

    /** The outline as closed loops with the covered cells on their left. */
    private List<List<Node>> outlineOf(boolean[][] cells) {
        Map<Node, List<Node>> next = new LinkedHashMap<>();
        for (int row = 1; row <= SIZE; row++) {
            for (int col = 1; col <= SIZE; col++) {
                if (!cells[row][col]) continue;
                Node sw = grid[row - 1][col - 1];
                Node se = grid[row - 1][col];
                Node ne = grid[row][col];
                Node nw = grid[row][col - 1];
                if (!cells[row - 1][col]) next.computeIfAbsent(sw, k -> new ArrayList<>()).add(se);
                if (!cells[row][col + 1]) next.computeIfAbsent(se, k -> new ArrayList<>()).add(ne);
                if (!cells[row + 1][col]) next.computeIfAbsent(ne, k -> new ArrayList<>()).add(nw);
                if (!cells[row][col - 1]) next.computeIfAbsent(nw, k -> new ArrayList<>()).add(sw);
            }
        }
        List<List<Node>> loops = new ArrayList<>();
        while (!next.isEmpty()) {
            List<Node> path = new ArrayList<>();
            Node current = next.keySet().iterator().next();
            path.add(current);
            while (next.containsKey(current)) {
                List<Node> choices = next.get(current);
                Node following = choices.remove(random.nextInt(choices.size()));
                if (choices.isEmpty()) next.remove(current);
                int seen = path.indexOf(following);
                path.add(following);
                if (seen >= 0) { // close the loop here, so that no loop touches itself
                    loops.add(new ArrayList<>(path.subList(seen, path.size())));
                    path.subList(seen + 1, path.size()).clear();
                }
                current = following;
            }
        }
        return loops;
    }

    private void addRelation(List<List<Node>> loops, List<List<Node>> leftOut) {
        boolean preferClosedWays = random.nextInt(3) == 0;
        List<RelationMember> members = new ArrayList<>();
        for (List<Node> loop : loops) {
            String role = isCounterClockwise(loop) ? "outer" : "inner";
            if (preferClosedWays && random.nextInt(3) > 0) {
                members.add(new RelationMember(role, addWay(loop)));
                continue;
            }
            for (int i = 0; i + 1 < loop.size(); i++) {
                Node a = loop.get(i);
                Node b = loop.get(i + 1);
                List<Node> key = a.getUniqueId() < b.getUniqueId() ? List.of(a, b) : List.of(b, a);
                members.add(new RelationMember(role, edges.computeIfAbsent(key, this::addWay)));
            }
        }
        for (List<Node> loop : leftOut) {
            Way w = addWay(loop);
            if (!w.hasKeys()) w.put("leisure", "garden");
            members.add(new RelationMember("inner", w));
        }
        Relation r = new Relation(nextId++, 1);
        r.put("type", random.nextInt(8) == 0 ? "boundary" : "multipolygon");
        String[] tag = TAGS[random.nextInt(TAGS.length)];
        r.put(tag[0], tag[1]);
        if ("highway".equals(tag[0]) && random.nextBoolean()) r.put("area", "yes");
        if (random.nextInt(5) == 0) r.put("name", "Name " + r.getUniqueId());
        r.setMembers(members);
        ds.addPrimitive(r);
    }

    private Way addWay(List<Node> nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(nodes);
        switch (random.nextInt(12)) {
            case 0 -> w.put("barrier", "fence");
            case 1 -> w.put("highway", "path");
            case 2 -> w.put("source", "survey");
            default -> { }
        }
        ds.addPrimitive(w);
        return w;
    }

    private static boolean isCounterClockwise(List<Node> loop) {
        double sum = 0;
        for (int i = 0; i + 1 < loop.size(); i++) {
            Node a = loop.get(i);
            Node b = loop.get(i + 1);
            sum += a.lon() * b.lat() - b.lon() * a.lat();
        }
        return sum > 0;
    }
}
