package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Builds a small map full of mistakes: outlines that cross themselves, run there and back or do
 * not close, ways with a single node, and members that make no sense together.
 */
final class MessyMap {

    private static final int SIZE = 5;

    private final DataSet ds = new DataSet();
    private final Random random;
    private final Node[][] grid = new Node[SIZE][SIZE];
    private long nextId = 1;

    private MessyMap(long seed) {
        random = new Random(seed);
    }

    static DataSet create(long seed) {
        JosmTestSetup.restartNewIds();
        MessyMap map = new MessyMap(seed);
        map.build();
        return map.ds;
    }

    private void build() {
        for (int row = 0; row < SIZE; row++) {
            for (int col = 0; col < SIZE; col++) {
                Node n = new Node(nextId++, 1);
                n.setCoor(new LatLon(row * 0.001, col * 0.001));
                ds.addPrimitive(n);
                grid[row][col] = n;
            }
        }
        List<Way> ways = new ArrayList<>();
        int relations = 1 + random.nextInt(2);
        for (int i = 0; i < relations; i++) {
            Relation r = new Relation(nextId++, 1);
            r.put("type", random.nextInt(6) == 0 ? "boundary" : "multipolygon");
            r.put("landuse", "forest");
            if (random.nextInt(6) == 0) r.put("name", "Name " + r.getUniqueId());
            int members = 1 + random.nextInt(5);
            for (int m = 0; m < members; m++) {
                Way w;
                if (!ways.isEmpty() && random.nextInt(5) == 0) {
                    w = ways.get(random.nextInt(ways.size()));
                } else {
                    w = addWay(shape());
                    if (random.nextInt(2) == 0) {
                        w.put(random.nextInt(3) == 0 ? "highway" : "natural", random.nextBoolean() ? "water" : "residential");
                    }
                    ways.add(w);
                }
                r.addMember(new RelationMember(m == 0 || random.nextInt(3) == 0 ? "outer" : "inner", w));
            }
            ds.addPrimitive(r);
        }
        if (random.nextInt(2) == 0) {
            addWay(List.of(anyNode(), anyNode())).put("highway", "residential");
        }
        for (OsmPrimitive p : ds.allPrimitives()) {
            p.setReferrersDownloaded(true);
        }
    }

    private Way addWay(List<Node> nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(nodes);
        ds.addPrimitive(w);
        return w;
    }

    private Node anyNode() {
        return grid[random.nextInt(SIZE)][random.nextInt(SIZE)];
    }

    private List<Node> shape() {
        Node a = anyNode();
        Node b = anyNode();
        Node c = anyNode();
        return switch (random.nextInt(10)) {
            case 0 -> List.of(a, b, a);
            case 1 -> random.nextBoolean() ? List.of(a) : List.of(a, a);
            case 2 -> List.of(a, b, c, b, a);
            case 3, 4, 5 -> rectangle();
            default -> {
                List<Node> nodes = new ArrayList<>();
                int count = 2 + random.nextInt(6);
                for (int i = 0; i < count; i++) {
                    nodes.add(anyNode());
                }
                if (random.nextInt(3) > 0) nodes.add(nodes.get(0));
                yield nodes;
            }
        };
    }

    private List<Node> rectangle() {
        int south = random.nextInt(SIZE - 1);
        int west = random.nextInt(SIZE - 1);
        int north = south + 1 + random.nextInt(SIZE - 1 - south);
        int east = west + 1 + random.nextInt(SIZE - 1 - west);
        List<Node> nodes = new ArrayList<>();
        for (int col = west; col < east; col++) nodes.add(grid[south][col]);
        for (int row = south; row < north; row++) nodes.add(grid[row][east]);
        for (int col = east; col > west; col--) nodes.add(grid[north][col]);
        for (int row = north; row > south; row--) nodes.add(grid[row][west]);
        nodes.add(nodes.get(0));
        if (random.nextInt(4) == 0) nodes.add(1, nodes.get(0)); // the same node twice in a row
        return nodes;
    }
}
