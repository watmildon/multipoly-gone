package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 * Builds a forest of random shape, often with clearings, and random roads that run through it, past
 * it and along its edges. Other things use the same nodes and ways. Used for Break and Unglue. The
 * area is about 600 m across, but some are much smaller or larger.
 */
final class RandomArea {

    /** One metre, roughly, in degrees. */
    private static final double METRE = 1e-5;
    private static final double RADIUS = 300;
    private static final double[] LATITUDES = {0.5, 48, 48, -37, 69};

    /** Tags of roads that Break cuts along, and how wide each is without a width tag. */
    private static final Map<String[], Double> ROADS = new LinkedHashMap<>();

    static {
        ROADS.put(new String[] {"highway", "service"}, 3.0);
        ROADS.put(new String[] {"highway", "residential"}, 5.0);
        ROADS.put(new String[] {"highway", "track"}, 2.5);
        ROADS.put(new String[] {"waterway", "stream"}, 3.5);
        ROADS.put(new String[] {"waterway", "river"}, 12.0);
        ROADS.put(new String[] {"railway", "rail"}, 7.0);
    }

    final DataSet ds = new DataSet();
    final Way outline;
    /** The member ways of the clearings. Two or more can make up one clearing. */
    final List<Way> holes = new ArrayList<>();
    /** The roads and their widths in metres. */
    final Map<Way, Double> roads = new LinkedHashMap<>();
    /** The forest: a relation, or the outline itself. */
    final OsmPrimitive area;

    private final Map<String, Node> round = new HashMap<>();
    private final Random random;
    private final boolean glued;
    private final double latitude;
    private final double scale;
    /** All coordinates are multiples of this many metres, so that lines often meet exactly, or 0. */
    private final int step;
    private long nextId = 1;

    private RandomArea(long seed, boolean glued) {
        this.glued = glued;
        JosmTestSetup.restartNewIds();
        // Similar seeds give similar random numbers at first
        random = new Random(seed * 0x9E3779B97F4A7C15L);
        latitude = LATITUDES[random.nextInt(LATITUDES.length)];
        scale = oneIn(6) ? 0.15 : oneIn(6) ? 30 : 1;
        step = oneIn(4) ? 25 : 0;
        boolean messy = oneIn(4);

        List<Node> ring = blob(0, 0, RADIUS, oneIn(4) ? 12 + random.nextInt(30) : 4 + random.nextInt(9));
        if (oneIn(12)) makeOdd(ring);
        outline = addWay(ring);
        if (!oneIn(3)) addHoles(messy);
        int count = 1 + random.nextInt(6);
        for (int i = 0; i < count; i++) {
            addRoad();
        }
        area = holes.isEmpty() && random.nextBoolean() ? outline : addRelation();
        area.put("landuse", "forest");
        area.put("name", "Big Wood");
        area.put("source", "survey");
        if (area != outline) {
            if (oneIn(4)) outline.put("barrier", "fence");
            if (oneIn(8)) outline.put("landuse", "forest");
            if (oneIn(20)) outline.put("name", "Small Wood");
        }
        addOtherThings();
        if (glued) addThingsBesideRoads();
        addSquare(new Random(seed * 0x2545F4914F6CDD1DL));
        boolean someUnknown = oneIn(4);
        ds.allPrimitives().stream().sorted(Comparator.comparingLong(OsmPrimitive::getUniqueId))
            .forEach(p -> p.setReferrersDownloaded(!someUnknown || !oneIn(5)));
    }

    static RandomArea create(long seed) {
        return new RandomArea(seed, false);
    }

    /** Creates an area with more roads along its edges, and things right next to these roads. */
    static RandomArea createGlued(long seed) {
        return new RandomArea(seed, true);
    }

    private boolean oneIn(int n) {
        return random.nextInt(n) == 0;
    }

    /** Adds a node, or returns the one that is there already if all coordinates are round numbers. */
    private Node addNode(double exactX, double exactY) {
        double x = step == 0 ? exactX : Math.round(exactX / step) * step;
        double y = step == 0 ? exactY : Math.round(exactY / step) * step;
        return step == 0 ? newNode(x, y) : round.computeIfAbsent(x + "," + y, key -> newNode(x, y));
    }

    private Node newNode(double x, double y) {
        Node n = new Node(nextId++, 1);
        n.setCoor(new LatLon(latitude + y * scale * METRE, 11 + x * scale * METRE));
        ds.addPrimitive(n);
        return n;
    }

    private Way addWay(List<Node> nodes) {
        Way w = new Way(nextId++, 1);
        w.setNodes(nodes);
        ds.addPrimitive(w);
        return w;
    }

    /** A closed ring around a point, which never crosses itself. */
    private List<Node> blob(double x, double y, double radius, int corners) {
        List<Node> nodes = new ArrayList<>();
        double start = random.nextDouble() * 2 * Math.PI;
        for (int i = 0; i < corners; i++) {
            double angle = start + 2 * Math.PI * (i + 0.35 * random.nextDouble()) / corners;
            double distance = radius * (0.55 + 0.45 * random.nextDouble());
            nodes.add(addNode(x + distance * Math.cos(angle), y + distance * Math.sin(angle)));
        }
        List<Node> different = new ArrayList<>(new LinkedHashSet<>(nodes));
        if (different.size() < 3) return blob(x + step, y, radius + step, corners + 1);
        different.add(different.get(0));
        return different;
    }

    /** Makes an outline cross or touch itself, go straight back, or repeat a node. */
    private void makeOdd(List<Node> ring) {
        int i = 1 + random.nextInt(ring.size() - 3);
        switch (random.nextInt(4)) {
            case 0 -> Collections.swap(ring, i, i + 1);
            case 1 -> { // a spike
                ring.add(i + 1, ring.get(i));
                ring.add(i + 1, addNode(random.nextGaussian() * RADIUS, random.nextGaussian() * RADIUS));
            }
            case 2 -> { // a loop from one of the corners
                ring.add(i + 1, ring.get(i));
                ring.add(i + 1, addNode(random.nextGaussian() * RADIUS, random.nextGaussian() * RADIUS));
                ring.add(i + 1, addNode(random.nextGaussian() * RADIUS, random.nextGaussian() * RADIUS));
            }
            default -> ring.add(i + 1, ring.get(i));
        }
    }

    /** Clearings that keep clear of each other and of the edge, unless the map is messy. */
    private void addHoles(boolean messy) {
        List<double[]> circles = new ArrayList<>();
        int count = 1 + random.nextInt(4);
        for (int i = 0; i < count; i++) {
            double x = random.nextDouble() * RADIUS - RADIUS / 2;
            double y = random.nextDouble() * RADIUS - RADIUS / 2;
            double radius = 10 + random.nextInt(45);
            boolean clear = Math.hypot(x, y) + radius < RADIUS / 2
                && circles.stream().allMatch(c -> Math.hypot(c[0] - x, c[1] - y) > c[2] + radius + 1);
            if (!clear && !messy) continue;
            circles.add(new double[] {x, y, radius});
            List<Node> ring = blob(x, y, radius, 3 + random.nextInt(6));
            int half = ring.size() / 2;
            switch (random.nextInt(6)) {
                case 0 -> { // one clearing made up of two ways
                    holes.add(addWay(ring.subList(0, half + 1)));
                    holes.add(addWay(ring.subList(half, ring.size())));
                }
                case 1 -> { // two clearings side by side
                    if (ring.size() < 5) {
                        holes.add(addWay(ring));
                        continue;
                    }
                    List<Node> one = new ArrayList<>(ring.subList(0, half + 1));
                    List<Node> other = new ArrayList<>(ring.subList(half, ring.size()));
                    // The middle keeps the line between them inside the ring
                    Node middle = addNode(x, y);
                    one.add(middle);
                    one.add(one.get(0));
                    other.add(middle);
                    other.add(other.get(0));
                    holes.add(addWay(one));
                    holes.add(addWay(other));
                }
                default -> holes.add(addWay(ring));
            }
        }
        for (Way hole : holes) {
            if (oneIn(3)) hole.put("natural", "water");
        }
    }

    private Relation addRelation() {
        Relation r = new Relation(nextId++, 1);
        r.put("type", "multipolygon");
        r.addMember(new RelationMember(oneIn(10) ? "" : "outer", outline));
        holes.forEach(hole -> r.addMember(new RelationMember("inner", hole)));
        ds.addPrimitive(r);
        return r;
    }

    private void addRoad() {
        List<Node> nodes = new ArrayList<>();
        if (oneIn(glued ? 2 : 5)) {
            // Along an edge, perhaps coming from somewhere and going on
            List<Node> ring = new ArrayList<>((holes.isEmpty() || !oneIn(3) ? outline
                : holes.get(random.nextInt(holes.size()))).getNodes());
            int from = random.nextInt(ring.size() - 1);
            int to = from + 1 + random.nextInt(ring.size() - 1 - from);
            nodes.addAll(ring.subList(from, to + 1));
            if (glued && oneIn(3)) addNodesInBetween(nodes);
            if (random.nextBoolean()) nodes.add(0, someNode());
            if (random.nextBoolean()) nodes.add(someNode());
            if (random.nextBoolean()) Collections.reverse(nodes);
        } else {
            double angle = random.nextDouble() * 2 * Math.PI;
            double distance = oneIn(3) ? 120 : 380;
            double x = distance * Math.cos(angle);
            double y = distance * Math.sin(angle);
            double toX = -x + random.nextGaussian() * 150;
            double toY = -y + random.nextGaussian() * 150;
            int count = 2 + random.nextInt(6);
            for (int i = 0; i < count; i++) {
                double t = (double) i / (count - 1);
                nodes.add(oneIn(4) ? someNode() : addNode(x + (toX - x) * t + random.nextGaussian() * 25,
                    y + (toY - y) * t + random.nextGaussian() * 25));
            }
        }
        for (int i = nodes.size() - 1; i > 0; i--) {
            if (nodes.get(i) == nodes.get(i - 1)) nodes.remove(i);
        }
        if (nodes.size() > 2 && oneIn(12) && nodes.get(0) != nodes.get(nodes.size() - 1)) nodes.add(nodes.get(0));
        if (nodes.size() < 2) return;

        // Roads often consist of several ways
        int split = nodes.size() > 2 && oneIn(3) ? 1 + random.nextInt(nodes.size() - 2) : 0;
        if (split > 0) tagRoad(addWay(nodes.subList(0, split + 1)));
        tagRoad(addWay(nodes.subList(split, nodes.size())));
    }

    private void tagRoad(Way road) {
        if (oneIn(12)) {
            road.put("power", "line"); // nothing to cut along
            return;
        }
        List<Map.Entry<String[], Double>> kinds = new ArrayList<>(ROADS.entrySet());
        Map.Entry<String[], Double> kind = kinds.get(random.nextInt(kinds.size()));
        road.put(kind.getKey()[0], kind.getKey()[1]);
        double width = kind.getValue();
        if (random.nextBoolean()) {
            width = 2 + random.nextInt(12);
            road.put("width", String.valueOf((int) width));
        }
        roads.put(road, width);
    }

    /** Any node that is there already, most often of a road. */
    private Node someNode() {
        List<Node> nodes = new ArrayList<>();
        if (!roads.isEmpty() && !oneIn(4)) {
            roads.keySet().forEach(road -> nodes.addAll(road.getNodes()));
        } else {
            nodes.addAll(outline.getNodes());
            holes.forEach(hole -> nodes.addAll(hole.getNodes()));
        }
        return nodes.get(random.nextInt(nodes.size()));
    }

    /** Trees and houses, about as far from the middle of the road as its edge is. */
    /** Gives a road more nodes than the edge it runs along, which are hardly ever right on the edge. */
    private void addNodesInBetween(List<Node> nodes) {
        double off = (oneIn(4) ? 8 : 0.3) / 111_000;
        for (int i = nodes.size() - 1; i > 0; i--) {
            LatLon from = nodes.get(i - 1).getCoor();
            LatLon to = nodes.get(i).getCoor();
            if (from.equals(to) || random.nextBoolean()) continue;
            double t = 0.2 + 0.6 * random.nextDouble();
            Node between = new Node(nextId++, 1);
            between.setCoor(new LatLon(from.lat() + (to.lat() - from.lat()) * t + random.nextGaussian() * off,
                from.lon() + (to.lon() - from.lon()) * t + random.nextGaussian() * off));
            ds.addPrimitive(between);
            nodes.add(i, between);
        }
    }

    private void addThingsBesideRoads() {
        for (Map.Entry<Way, Double> road : List.copyOf(roads.entrySet())) {
            if (!oneIn(3)) continue;
            LatLon from = road.getKey().getNode(0).getCoor();
            LatLon to = road.getKey().getNode(1).getCoor();
            double x = to.lon() - from.lon();
            double y = to.lat() - from.lat();
            double length = Math.hypot(x, y);
            double side = (random.nextBoolean() ? 1 : -1) * (road.getValue() / 2 + random.nextGaussian() * 0.3) / 111_000;
            double t = random.nextInt(3) / 2.0;
            Node beside = new Node(nextId++, 1);
            beside.setCoor(new LatLon(from.lat() + y * t + x / length * side, from.lon() + x * t - y / length * side));
            ds.addPrimitive(beside);
            if (random.nextBoolean()) {
                beside.put("natural", "tree");
            } else {
                Node far = newNode(700, 700);
                addWay(List.of(beside, far, newNode(720, 700), beside)).put("building", "yes");
            }
        }
    }

    /**
     * Often adds something that has a tag like a road but is an area, such as a platform: beside the outline,
     * or across it. It has random numbers of its own, so that the rest of the map does not depend on it.
     */
    private void addSquare(Random dice) {
        if (dice.nextInt(3) > 0) return;
        List<Node> corners = new ArrayList<>();
        if (dice.nextInt(3) > 0) {
            int i = dice.nextInt(outline.getNodesCount() - 1);
            corners.addAll(outline.getNodes().subList(i, i + 2));
        } else {
            corners.add(newNode(dice.nextGaussian() * RADIUS, dice.nextGaussian() * RADIUS));
            corners.add(newNode(dice.nextGaussian() * RADIUS, dice.nextGaussian() * RADIUS));
        }
        corners.add(newNode(dice.nextGaussian() * RADIUS, dice.nextGaussian() * RADIUS));
        corners.add(corners.get(0));
        Way square = addWay(corners);
        switch (dice.nextInt(4)) {
            case 0 -> square.put("railway", "platform");
            case 1 -> square.put("waterway", "dam");
            default -> {
                square.put("highway", dice.nextBoolean() ? "service" : "pedestrian");
                square.put("area", "yes");
            }
        }
    }

    /** Tagged nodes, and neighbours and relations that use some of the nodes and ways. */
    private void addOtherThings() {
        List<Node> nodes = new ArrayList<>(outline.getNodes());
        holes.forEach(hole -> nodes.addAll(hole.getNodes()));
        for (Node n : nodes) {
            if (oneIn(20)) n.put("barrier", "gate");
        }
        if (oneIn(3)) {
            List<Node> meadow = new ArrayList<>(outline.getNodes().subList(0, 3));
            meadow.add(addNode(900, 900));
            meadow.add(meadow.get(0));
            addWay(meadow).put("landuse", "meadow");
        }
        if (oneIn(6)) {
            Relation other = new Relation(nextId++, 1);
            other.put("type", "multipolygon");
            other.put("natural", "heath");
            Way shared = holes.isEmpty() || random.nextBoolean() ? outline : holes.get(random.nextInt(holes.size()));
            if (shared != area) {
                other.addMember(new RelationMember("outer", shared));
                ds.addPrimitive(other);
            }
        }
        if (oneIn(40)) {
            Relation site = new Relation(nextId++, 1);
            site.put("type", "site");
            site.addMember(new RelationMember("", area));
            ds.addPrimitive(site);
        }
    }
}
