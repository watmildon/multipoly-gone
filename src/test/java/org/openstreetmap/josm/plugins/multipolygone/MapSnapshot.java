package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Remembers a map, to find out what a fix has done to it. Shares no code with the plugin on
 * purpose: {@link FixVerifier} already checks every fix, and a mistake in there must show up here.
 *
 * <p>Areas are compared on a lattice of points, so a map should be made of shapes that are large
 * compared to {@link #STEPS} points across the whole map.
 */
final class MapSnapshot {

    private static final int STEPS = 24;
    /** Tags that say nothing about what a way is. */
    private static final Set<String> INSIGNIFICANT = Set.of("source", "created_by");

    private record State(Map<String, String> keys, List<Node> nodes, List<RelationMember> members,
            Set<OsmPrimitive> referrers, boolean referrersKnown, LatLon coor) { }

    /** @param points where the area is, or null if its shape is not well defined */
    private record Area(OsmPrimitive primitive, Map<String, String> tags, BitSet points) { }

    private final DataSet ds;
    private final List<double[]> lattice = new ArrayList<>();
    private final Map<OsmPrimitive, State> before = new LinkedHashMap<>();
    private final List<Area> areasBefore;
    /** The ground in closed holes of relations whose shape is not well defined, for example because of a loose way. */
    private final Map<Relation, BitSet> holesBefore = new LinkedHashMap<>();
    private final String text;

    MapSnapshot(DataSet ds) {
        this.ds = ds;
        for (OsmPrimitive p : ds.allNonDeletedPrimitives()) {
            before.put(p, new State(p.getKeys(),
                p instanceof Way w ? w.getNodes() : List.of(),
                p instanceof Relation r ? r.getMembers() : List.of(),
                Set.copyOf(p.getReferrers()), p.isReferrersDownloaded(),
                p instanceof Node n ? n.getCoor() : null));
        }
        double south = ds.getNodes().stream().mapToDouble(Node::lat).min().orElse(0);
        double north = ds.getNodes().stream().mapToDouble(Node::lat).max().orElse(0);
        double west = ds.getNodes().stream().mapToDouble(Node::lon).min().orElse(0);
        double east = ds.getNodes().stream().mapToDouble(Node::lon).max().orElse(0);
        for (int row = 0; row < STEPS; row++) {
            for (int col = 0; col < STEPS; col++) {
                // Odd fractions, so that no point is on a line between two nodes
                lattice.add(new double[] {south + (north - south) * (row + 0.4142135) / STEPS,
                    west + (east - west) * (col + 0.5772156 + row * 1e-4) / STEPS});
            }
        }
        areasBefore = areas();
        for (Area area : areasBefore) {
            if (area.primitive instanceof Relation r && area.points == null) holesBefore.put(r, insideHoles(r));
        }
        text = describe();
    }

    /** Returns true if everything is exactly as it was, for example after undoing. */
    boolean isUnchanged() {
        return text.equals(describe());
    }

    /** Every object with its tags, nodes and members. */
    String describe() {
        StringBuilder sb = new StringBuilder();
        ds.allNonDeletedPrimitives().stream()
            .sorted(Comparator.comparing(OsmPrimitive::getType).thenComparing(OsmPrimitive::getUniqueId))
            .forEach(p -> {
                sb.append(p.getType()).append(' ').append(p.getUniqueId()).append(' ').append(new TreeMap<>(p.getKeys()));
                if (p instanceof Node n) sb.append(' ').append(n.getCoor());
                if (p instanceof Way w) w.getNodes().forEach(n -> sb.append(' ').append(n.getUniqueId()));
                if (p instanceof Relation r) {
                    r.getMembers().forEach(m -> sb.append(' ').append(m.getRole()).append(':')
                        .append(m.getType()).append(m.getUniqueId()));
                }
                sb.append('\n');
            });
        return sb.toString();
    }

    /**
     * Looks for damage that a fix has done.
     * @return the kinds of damage, each with the objects that show it
     */
    List<String> findDamage() {
        List<String> damage = new ArrayList<>();
        findBrokenReferences(damage);
        if (!damage.isEmpty()) return damage;
        before.forEach((p, was) -> {
            if (p instanceof Node n) checkNode(n, was, damage);
            if (p instanceof Way w) checkWay(w, was, damage);
            if (p instanceof Relation r) checkRelation(r, was, damage);
        });
        findLeftovers(damage);
        findChangedAreas(damage);
        return damage;
    }

    // ---- Objects ----

    private void findBrokenReferences(List<String> damage) {
        for (OsmPrimitive p : ds.allNonDeletedPrimitives()) {
            List<? extends OsmPrimitive> parts = p instanceof Way w ? w.getNodes()
                : p instanceof Relation r ? r.getMemberPrimitivesList() : List.of();
            for (OsmPrimitive part : parts) {
                if (part.isDeleted() || part.getDataSet() != ds) {
                    damage.add("uses something deleted: " + name(p) + " " + name(part));
                }
            }
            if (p instanceof Way w && w.getNodesCount() < 2 && !(before.containsKey(w) && before.get(w).nodes.size() < 2)) {
                damage.add("way without a line: " + name(w));
            }
            if (p instanceof Relation r && r.isEmpty() && !(before.containsKey(r) && before.get(r).members.isEmpty())) {
                damage.add("empty relation: " + name(r));
            }
        }
    }

    private void checkNode(Node n, State was, List<String> damage) {
        if (n.isDeleted()) {
            if (!was.keys.isEmpty()) damage.add("deleted node with tags: " + name(n));
            if (!was.referrersKnown) damage.add("deleted node with unknown uses: " + name(n));
            if (was.referrers.stream().anyMatch(Relation.class::isInstance)) {
                damage.add("deleted node of a relation: " + name(n));
            }
        } else if (!Objects.equals(n.getCoor(), was.coor)) {
            damage.add("moved node: " + name(n));
        } else if (!n.getKeys().equals(was.keys)) {
            damage.add("node with other tags: " + name(n));
        }
    }

    private void checkWay(Way w, State was, List<String> damage) {
        boolean meansSomething = !INSIGNIFICANT.containsAll(was.keys.keySet());
        if (w.isDeleted()) {
            if (meansSomething) damage.add("deleted way with tags: " + name(w) + was.keys);
            if (!was.referrersKnown) damage.add("deleted way with unknown uses: " + name(w));
            if (was.referrers.stream().anyMatch(r -> !isArea(r))) {
                damage.add("deleted way that something else uses: " + name(w));
            }
            return;
        }
        Map<String, String> gained = new HashMap<>(w.getKeys());
        gained.entrySet().removeAll(was.keys.entrySet());
        gained.remove("area", "yes");
        if (!w.getKeys().entrySet().containsAll(was.keys.entrySet())) {
            // A reused way takes the tags of what it becomes
            if (meansSomething) damage.add("way lost tags: " + name(w) + was.keys + " -> " + w.getKeys());
        }
        boolean reshaped = !w.getNodes().equals(was.nodes);
        if (reshaped) {
            if (meansSomething) damage.add("reshaped way with tags: " + name(w) + was.keys);
            if (!was.referrersKnown) damage.add("reshaped way with unknown uses: " + name(w));
            if (was.referrers.stream().anyMatch(r -> !isArea(r))) {
                damage.add("reshaped way that something else uses: " + name(w));
            }
            checkHistory(w, was, gained, damage);
        }
    }

    /**
     * A way that gets another shape may only turn into part of something that it already belonged
     * to. Otherwise the history of one feature ends up on its neighbour (issue #34).
     */
    private void checkHistory(Way w, State was, Map<String, String> gained, List<String> damage) {
        // An identical way may have stood in for this one first
        Set<OsmPrimitive> ownRelations = before.entrySet().stream()
            .filter(e -> e.getKey() instanceof Way && segments(e.getValue().nodes).equals(segments(was.nodes)))
            .flatMap(e -> e.getValue().referrers.stream()).filter(MapSnapshot::isArea).collect(Collectors.toSet());
        List<Map<String, String>> owners = ownRelations.stream()
            .map(r -> before.get(r).keys).collect(Collectors.toList());
        boolean ownTags = owners.stream().anyMatch(o -> o.entrySet().containsAll(gained.entrySet()));
        boolean ownRelation = w.getReferrers().stream().anyMatch(r -> ownRelations.contains(r)
            || !before.containsKey(r) && owners.contains(r.getKeys())); // split off
        // The outline of a relation without tags gets none when the relation is dissolved
        boolean noTags = was.referrers.isEmpty() || owners.stream().anyMatch(o -> Set.of("type").containsAll(o.keySet()));
        // Two relations can have had the same outline, each made of its own ways or one of a single way
        boolean wasWhole = was.nodes.get(0) == was.nodes.get(was.nodes.size() - 1)
            && before.values().stream().anyMatch(r -> isArea(r.keys) && r.keys.entrySet().containsAll(gained.entrySet())
                && outline(r).containsAll(segments(was.nodes)));
        boolean sameOutline = ownRelations.stream()
            .anyMatch(r -> outline(before.get(r)).containsAll(segments(w.getNodes())));
        if (!sameOutline && !wasWhole && (gained.isEmpty() ? !ownRelation && !noTags : !ownTags)) {
            damage.add("history of another feature: " + name(w) + gained + " was in " + owners + " and is now in "
                + w.getReferrers().stream().map(MapSnapshot::name).collect(Collectors.toList()));
        }
    }

    private Set<Set<Node>> outline(State relation) {
        return relation.members.stream().filter(m -> m.isWay() && before.containsKey(m.getMember()))
            .flatMap(m -> segments(before.get(m.getMember()).nodes).stream()).collect(Collectors.toSet());
    }

    private void checkRelation(Relation r, State was, List<String> damage) {
        boolean hasParent = !was.referrers.isEmpty();
        if (r.isDeleted()) {
            if (!isArea(was.keys)) damage.add("deleted relation that is not an area: " + name(r));
            if ("boundary".equals(was.keys.get("type"))) damage.add("deleted boundary: " + name(r));
            if (hasParent) damage.add("deleted relation that something else uses: " + name(r));
            if (!was.referrersKnown) damage.add("deleted relation with unknown uses: " + name(r));
        } else {
            if (!r.getKeys().equals(was.keys)) damage.add("relation with other tags: " + name(r));
            if (!isArea(was.keys) && !r.getMembers().equals(was.members)) {
                damage.add("relation that is not an area has other members: " + name(r));
            }
        }
        String name = was.keys.get("name");
        if (name != null) {
            if (ds.allNonDeletedPrimitives().stream().noneMatch(p -> name.equals(p.get("name")))) {
                damage.add("name lost: " + name(r));
            }
        }
    }

    private void findLeftovers(List<String> damage) {
        for (Way w : ds.getWays()) {
            if (!w.isDeleted() && !before.containsKey(w) && !w.hasKeys() && w.getReferrers().isEmpty()) {
                damage.add("new way that nothing uses: " + name(w));
            }
        }
        for (Node n : ds.getNodes()) {
            if (!n.isDeleted() && !before.containsKey(n) && n.getReferrers().isEmpty()) {
                damage.add("new node that nothing uses: " + name(n));
            }
        }
        before.forEach((p, was) -> {
            if (p.isDeleted() || !INSIGNIFICANT.containsAll(p.keySet()) || !was.referrersKnown || was.referrers.isEmpty()) return;
            if (p.getReferrers().isEmpty()) damage.add("left over " + p.getType() + ": " + name(p));
        });
    }

    // ---- Areas ----

    /** The ground covered by each set of tags must stay the same, whichever objects carry the tags. */
    private void findChangedAreas(List<String> damage) {
        List<Area> now = areas();
        Set<Map<String, String>> tagSets = areasBefore.stream()
            .filter(a -> a.primitive instanceof Relation && !a.tags.isEmpty()).map(Area::tags).collect(Collectors.toSet());
        for (Map<String, String> tags : tagSets) {
            int[] was = coverage(areasBefore, tags);
            int[] is = coverage(now, tags);
            if (was == null) continue;
            if (is == null) {
                damage.add("area without a proper outline: " + tags);
                continue;
            }
            int lost = 0;
            int gained = 0;
            int twice = 0;
            for (int i = 0; i < was.length; i++) {
                if (was[i] > 0 && is[i] == 0) lost++;
                if (was[i] == 0 && is[i] > 0) gained++;
                if (was[i] > 0 && is[i] > was[i]) twice++;
            }
            if (lost > 0) damage.add("area lost: " + tags + " at " + lost + " points");
            if (gained > 0) damage.add("area gained: " + tags + " at " + gained + " points");
            if (twice > 0) damage.add("area mapped twice: " + tags + " at " + twice + " points");
        }
        for (Area area : now) {
            BitSet holes = holesBefore.get(area.primitive);
            if (holes != null && area.points != null && holes.intersects(area.points)) {
                damage.add("hole filled in: " + name(area.primitive));
            }
        }
        Map<OsmPrimitive, Area> byPrimitive = areasBefore.stream().collect(Collectors.toMap(Area::primitive, a -> a));
        for (Area area : now) {
            Area was = byPrimitive.get(area.primitive);
            if (!(area.primitive instanceof Relation r) || was == null || was.points == null) continue;
            if (area.points == null) {
                damage.add("relation without a proper outline: " + name(r));
                continue;
            }
            BitSet gained = (BitSet) area.points.clone();
            gained.andNot(was.points);
            if (!gained.isEmpty()) damage.add("relation covers more than before: " + name(r));
            if (("boundary".equals(r.get("type")) || r.hasKey("name")) && !area.points.equals(was.points)) {
                damage.add("relation that must stay whole covers less than before: " + name(r));
            }
        }
    }

    /** The points in closed holes that no outer within the hole covers again. Empty if the outers have loose ends. */
    private BitSet insideHoles(Relation r) {
        Set<Way> outers = new HashSet<>();
        BitSet points = new BitSet();
        for (RelationMember m : r.getMembers()) {
            if (!m.isWay()) continue;
            Way w = m.getWay();
            if (!"inner".equals(m.getRole())) {
                outers.add(w);
            } else if (w.isClosed() && !w.isIncomplete() && !w.hasIncompleteNodes()) {
                points.or(inside(List.of(w)));
            }
        }
        List<List<Way>> outerShapes = shapes(outers);
        if (outerShapes == null) return new BitSet();
        int[] depth = new int[STEPS * STEPS];
        outerShapes.forEach(shape -> inside(shape).stream().forEach(i -> depth[i]++));
        for (int i = 0; i < depth.length; i++) {
            if (depth[i] > 1) points.clear(i);
        }
        return points;
    }

    /** How often each point is covered by something with all the tags, or null if a shape is not well defined. */
    private static int[] coverage(List<Area> areas, Map<String, String> tags) {
        int[] count = new int[STEPS * STEPS];
        for (Area area : areas) {
            if (!area.tags.entrySet().containsAll(tags.entrySet())) continue;
            if (area.points == null) return null;
            area.points.stream().forEach(i -> count[i]++);
        }
        return count;
    }

    private List<Area> areas() {
        List<Area> areas = new ArrayList<>();
        for (OsmPrimitive p : ds.allNonDeletedPrimitives()) {
            Map<String, String> tags = new HashMap<>(p.getKeys());
            tags.remove("type");
            tags.remove("area", "yes");
            if (p instanceof Way w && w.isClosed() && !w.hasIncompleteNodes() && !tags.isEmpty()) {
                areas.add(new Area(w, tags, inside(List.of(w))));
            } else if (p instanceof Relation r && isArea(r)) {
                areas.add(new Area(r, tags, inside(r)));
            }
        }
        return areas;
    }

    /** Each point must be in as many outlines as holes, or in one more. Anything else is not well defined. */
    private BitSet inside(Relation r) {
        Set<Way> outers = new HashSet<>();
        Set<Way> inners = new HashSet<>();
        for (RelationMember m : r.getMembers()) {
            if (m.isWay()) ("inner".equals(m.getRole()) ? inners : outers).add(m.getWay());
        }
        // Several ways with the same outline are one outer
        Set<Set<Set<Node>>> outlines = new HashSet<>();
        outers.removeIf(w -> w.isClosed() && !outlines.add(segments(w.getNodes())));
        List<List<Way>> outerShapes = shapes(outers);
        List<List<Way>> innerShapes = shapes(inners);
        if (outerShapes == null || innerShapes == null) return null;
        int[] depth = new int[STEPS * STEPS];
        outerShapes.forEach(shape -> inside(shape).stream().forEach(i -> depth[i]++));
        innerShapes.forEach(shape -> inside(shape).stream().forEach(i -> depth[i]--));
        BitSet points = new BitSet();
        for (int i = 0; i < depth.length; i++) {
            if (depth[i] < 0 || depth[i] > 1) return null;
            if (depth[i] == 1) points.set(i);
        }
        return points;
    }

    /**
     * Each closed way is a shape, and so are open ways that hang together. Which of those belong
     * together where more than two meet does not matter by the even-odd rule, so this does not guess.
     * Returns null if there are loose ends, or nodes that are not downloaded.
     */
    private static List<List<Way>> shapes(Set<Way> ways) {
        List<List<Way>> shapes = new ArrayList<>();
        Map<Node, List<Way>> ends = new LinkedHashMap<>();
        for (Way w : ways) {
            if (w.isIncomplete() || w.hasIncompleteNodes()) return null;
            if (w.isClosed()) {
                shapes.add(List.of(w));
            } else if (w.getNodesCount() > 1) {
                ends.computeIfAbsent(w.firstNode(), k -> new ArrayList<>()).add(w);
                ends.computeIfAbsent(w.lastNode(), k -> new ArrayList<>()).add(w);
            }
        }
        if (ends.values().stream().anyMatch(w -> w.size() % 2 > 0)) return null;
        Set<Way> done = new HashSet<>();
        for (List<Way> start : ends.values()) {
            List<Way> shape = new ArrayList<>();
            Deque<Way> toDo = new ArrayDeque<>(start);
            while (!toDo.isEmpty()) {
                Way w = toDo.poll();
                if (!done.add(w)) continue;
                shape.add(w);
                toDo.addAll(ends.get(w.firstNode()));
                toDo.addAll(ends.get(w.lastNode()));
            }
            if (!shape.isEmpty()) shapes.add(shape);
        }
        return shapes;
    }

    /** The points that the ways enclose by the even-odd rule. */
    private BitSet inside(List<Way> shape) {
        BitSet points = new BitSet();
        for (Way w : shape) {
            for (int i = 1; i < w.getNodesCount(); i++) {
                Node a = w.getNode(i - 1);
                Node b = w.getNode(i);
                if (a.lat() > b.lat()) { // the same rounding, whichever way round the line is drawn
                    Node swap = a;
                    a = b;
                    b = swap;
                }
                for (int p = 0; p < lattice.size(); p++) {
                    double lat = lattice.get(p)[0];
                    if (a.lat() <= lat && lat < b.lat()
                            && lattice.get(p)[1] < a.lon() + (lat - a.lat()) / (b.lat() - a.lat()) * (b.lon() - a.lon())) {
                        points.flip(p);
                    }
                }
            }
        }
        return points;
    }

    private static boolean isArea(OsmPrimitive p) {
        return p instanceof Relation && isArea(p.getKeys());
    }

    private static boolean isArea(Map<String, String> tags) {
        return "multipolygon".equals(tags.get("type")) || "boundary".equals(tags.get("type"));
    }

    private static Set<Set<Node>> segments(List<Node> nodes) {
        Set<Set<Node>> segments = new HashSet<>();
        for (int i = 1; i < nodes.size(); i++) {
            if (nodes.get(i - 1) != nodes.get(i)) segments.add(Set.of(nodes.get(i - 1), nodes.get(i)));
        }
        return segments;
    }

    private static String name(OsmPrimitive p) {
        return p.getType() + " " + p.getUniqueId();
    }

    /** Leaves only the kind of damage, to count similar cases together. */
    static Set<String> kinds(List<String> damage) {
        return damage.stream().map(d -> d.replaceAll(": .*", "")).collect(Collectors.toCollection(TreeSet::new));
    }
}
