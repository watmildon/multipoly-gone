package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Builds a small random map. Each relation covers a random set of cells of a wobbly grid. In some
 * maps neighbours use the same ways, in others each has its own along the same nodes. Nodes can
 * have tags, and nodes, ways and areas can belong to other relations. Uses positive IDs, so that
 * "referrers not downloaded" and "keeps its history" mean something.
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
    private final List<Way> closedWays = new ArrayList<>();
    /** Extra nodes halfway some cell edges. An edge that has none is mapped to its own first node. */
    private final Map<List<Node>, Node> middles = new HashMap<>();
    private long nextId = 1;
    private boolean useMiddles;
    private boolean longWays;
    private boolean ownWays;

    private RandomMap(long seed) {
        random = new Random(seed);
    }

    static DataSet create(long seed) {
        JosmTestSetup.restartNewIds();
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
        useMiddles = random.nextInt(3) == 0;
        longWays = random.nextInt(2) == 0;
        ownWays = random.nextInt(3) == 0;
        boolean[][] cells = null;
        int relations = 1 + random.nextInt(5);
        for (int i = 0; i < relations; i++) {
            // Now and then two relations cover the same ground
            if (cells == null || random.nextInt(4) > 0) cells = randomCells();
            List<List<Node>> loops = outlineOf(cells);
            // Now and then the relation also leaves out some tagged cells, often at its edge
            addRelation(loops, random.nextInt(3) == 0 ? cellsToLeaveOut(cells, loops) : List.of());
        }
        addThingsThatMustStay();
        boolean someUnknown = random.nextInt(3) == 0;
        for (OsmPrimitive p : inOrder(ds.allPrimitives())) {
            p.setReferrersDownloaded(!someUnknown || random.nextInt(4) > 0);
        }
    }

    /** JOSM's own order can differ from one run to the next, and a seed must always give the same map. */
    private static List<OsmPrimitive> inOrder(Collection<? extends OsmPrimitive> primitives) {
        return primitives.stream().sorted(Comparator.comparingLong(OsmPrimitive::getUniqueId))
            .collect(Collectors.toList());
    }

    /** Tags on nodes, and other relations that use nodes, ways and areas of the map. */
    private void addThingsThatMustStay() {
        if (random.nextInt(2) == 0) {
            for (OsmPrimitive n : inOrder(ds.getNodes())) {
                if (random.nextInt(6) == 0) n.put("barrier", "gate");
            }
        }
        if (random.nextInt(3) == 0) {
            Relation site = new Relation(nextId++, 1);
            site.put("type", "site");
            for (OsmPrimitive p : inOrder(ds.allPrimitives())) {
                if (random.nextInt(p instanceof Relation ? 4 : 10) == 0) site.addMember(new RelationMember("", p));
            }
            ds.addPrimitive(site);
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
        List<List<Node>> loops;
        if (random.nextInt(3) == 0) {
            loops = new ArrayList<>();
            for (int row = 1; row <= SIZE; row++) {
                for (int col = 1; col <= SIZE; col++) {
                    if (!out[row][col]) continue;
                    boolean[][] one = new boolean[SIZE + 2][SIZE + 2];
                    one[row][col] = true;
                    loops.addAll(outlineOf(one));
                }
            }
        } else {
            loops = outlineOf(out);
        }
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

    /** Adds the nodes halfway the cell edges. */
    private List<Node> expand(List<Node> loop) {
        if (!useMiddles) return loop;
        List<Node> out = new ArrayList<>();
        for (int i = 0; i + 1 < loop.size(); i++) {
            Node a = loop.get(i);
            Node b = loop.get(i + 1);
            out.add(a);
            List<Node> key = a.getUniqueId() < b.getUniqueId() ? List.of(a, b) : List.of(b, a);
            Node middle = middles.computeIfAbsent(key, k -> {
                if (random.nextInt(3) > 0) return a;
                Node n = new Node(nextId++, 1);
                n.setCoor(new LatLon((a.lat() + b.lat()) / 2, (a.lon() + b.lon()) / 2));
                ds.addPrimitive(n);
                return n;
            });
            if (middle != a && middle != b) out.add(middle);
        }
        out.add(loop.get(loop.size() - 1));
        return out;
    }

    private void addRelation(List<List<Node>> loops, List<List<Node>> leftOut) {
        boolean preferClosedWays = random.nextInt(3) == 0;
        boolean swapRole = random.nextInt(12) == 0;
        boolean holeIsNoInner = false;
        List<RelationMember> members = new ArrayList<>();
        for (List<Node> rawLoop : loops) {
            String role = isCounterClockwise(rawLoop) ? "outer" : "inner";
            if (swapRole && random.nextInt(3) == 0) role = role.equals("outer") ? "inner" : "outer";
            if (random.nextInt(15) == 0) role = "";
            holeIsNoInner |= !isCounterClockwise(rawLoop) && !"inner".equals(role);
            List<Node> loop = expand(rawLoop);
            if (preferClosedWays && random.nextInt(3) > 0) {
                Way w = random.nextInt(6) == 0 && !closedWays.isEmpty() && sameRing(closedWays, loop) != null
                    ? sameRing(closedWays, loop) : addWay(loop);
                closedWays.add(w);
                members.add(new RelationMember(role, w));
                continue;
            }
            int i = 0;
            while (i + 1 < loop.size()) {
                int run = longWays ? 1 + random.nextInt(4) : 1;
                int end = Math.min(loop.size() - 1, i + run);
                List<Node> part = new ArrayList<>(loop.subList(i, end + 1));
                if (part.size() > 2 && part.get(0) == part.get(part.size() - 1)) {
                    end--;
                    part.remove(part.size() - 1);
                }
                Node a = part.get(0);
                Node b = part.get(part.size() - 1);
                List<Node> key = new ArrayList<>(part);
                if (a.getUniqueId() > b.getUniqueId()) Collections.reverse(key);
                Way w = ownWays ? addWay(part) : edges.computeIfAbsent(key, this::addWay);
                members.add(new RelationMember(role, w));
                if (random.nextInt(40) == 0) members.add(new RelationMember(role, w));
                i = end;
            }
        }
        if (holeIsNoInner) {
            // One mistake at a time. MessyMap has relations with several.
            members = new ArrayList<>(new LinkedHashSet<>(members));
        }
        for (List<Node> rawLoop : leftOut) {
            Way w = addWay(expand(rawLoop));
            if (!w.hasKeys() && random.nextInt(4) > 0) w.put("leisure", "garden");
            members.add(new RelationMember("inner", w));
        }
        Relation r = new Relation(nextId++, 1);
        r.put("type", random.nextInt(8) == 0 ? "boundary" : "multipolygon");
        String[] tag = TAGS[random.nextInt(TAGS.length)];
        r.put(tag[0], tag[1]);
        if ("highway".equals(tag[0]) && random.nextBoolean()) r.put("area", "yes");
        if (random.nextInt(5) == 0) r.put("name", "Name " + r.getUniqueId());
        if (random.nextInt(6) == 0) r.put("boundary", "protected_area");
        if (random.nextInt(10) == 0) Collections.shuffle(members, random);
        r.setMembers(members);
        ds.addPrimitive(r);
    }

    private static Way sameRing(List<Way> ways, List<Node> loop) {
        for (Way w : ways) {
            if (w.getNodesCount() == loop.size() && new HashSet<>(w.getNodes()).equals(new HashSet<>(loop))) return w;
        }
        return null;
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
