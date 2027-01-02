package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.plugins.multipolygone.Ground.GF;
import static org.openstreetmap.josm.plugins.multipolygone.Ground.coordinate;
import static org.openstreetmap.josm.plugins.multipolygone.Ground.minus;
import static org.openstreetmap.josm.plugins.multipolygone.Ground.polygonize;
import static org.openstreetmap.josm.plugins.multipolygone.Ground.ringArea;
import static org.openstreetmap.josm.plugins.multipolygone.Ground.union;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.locationtech.jts.algorithm.Angle;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Remembers a {@link RandomArea}, to find out if breaking it up went well. Shares no code with the
 * plugin on purpose, or both would make the same mistake.
 */
final class BreakJudge {

    private static final Set<String> INSIGNIFICANT = Set.of("source", "created_by");

    private record State(Map<String, String> keys, List<Node> nodes, List<RelationMember> members,
            Set<OsmPrimitive> referrers, EastNorth position) { }

    private final RandomArea map;
    private final Map<OsmPrimitive, State> before = new LinkedHashMap<>();
    /** The ground that the area covers, or null if that is not clear. */
    private final Geometry ground;
    private final Geometry inside;
    private boolean clearingsOverlap;
    /** What the roads cover at the very least, and at the very most: a road is as wide as its widest part. */
    private final Geometry narrowRoads;
    private final Geometry wideRoads;
    private final double metre;
    /** The outline crosses or touches itself, so it is fine to have no plan. */
    final boolean outlineOdd;
    private final List<String> problems = new ArrayList<>();
    /** Pieces smaller than this many square meters are left out. */
    private static final double TINY_PIECE = 10;

    BreakJudge(RandomArea map) {
        this.map = map;
        for (OsmPrimitive p : map.ds.allPrimitives()) {
            before.put(p, new State(p.getKeys(),
                p instanceof Way w ? w.getNodes() : List.of(),
                p instanceof Relation r ? r.getMembers() : List.of(),
                Set.copyOf(p.getReferrers()), p instanceof Node n ? n.getEastNorth() : null));
        }
        metre = Ground.metre(map.outline);

        List<Geometry> narrow = new ArrayList<>();
        List<Geometry> wide = new ArrayList<>();
        double least = map.roads.values().stream().mapToDouble(w -> w).min().orElse(0);
        double most = map.roads.values().stream().mapToDouble(w -> w).max().orElse(0);
        for (Way road : map.roads.keySet()) {
            narrow.addAll(Ground.segmentAreas(road, least / 2 * 0.98 * metre));
            wide.addAll(Ground.roundSegmentAreas(road, most / 2 * 1.02 * metre));
        }
        narrowRoads = union(narrow);
        wideRoads = union(wide);
        outlineOdd = !ringArea(map.outline).isValid();
        inside = GeometryFixer.fix(ringArea(map.outline));
        ground = findGround();
    }

    /** Returns the ground that the area covers: no matter how clearings lie, there is no forest in them. */
    private Geometry findGround() {
        // If the outline crosses itself, there is forest in each of its loops
        Geometry forest = inside;
        List<Geometry> clearings = polygonize(map.holes);
        if (clearings == null) return null;
        clearings.replaceAll(GeometryFixer::fix);
        if (clearings.isEmpty()) return forest;
        Geometry clearing = union(clearings);
        clearingsOverlap = clearings.stream().mapToDouble(Geometry::getArea).sum() - clearing.getArea() > tiny();
        return minus(forest, clearing);
    }

    /** Returns why there can be no plan, or null if there can be one. */
    String whyNoPlan() {
        if (map.area.getReferrers().stream().anyMatch(Relation.class::isInstance)) return "belongs to a relation";
        if (map.area != map.outline) {
            Map<String, String> tags = map.outline.getKeys();
            if (tags.containsKey("landuse") && tags.containsKey("barrier")) return "two things at once";
            if (tags.containsKey("landuse") && tags.containsKey("name")) return "two names";
        }
        return ground == null || clearingsOverlap ? "unclear" : null;
    }

    /** Returns true if roads clearly divide the area. */
    boolean isDivided() {
        return ground != null && !narrowRoads.isEmpty() && countParts(ground) > 1;
    }

    /** How many parts of an area, apart from bits next to roads, narrow roads leave. */
    private int countParts(Geometry area) {
        int count = 0;
        Geometry rest = minus(area, narrowRoads);
        for (int i = 0; i < rest.getNumGeometries(); i++) {
            if (minus(rest.getGeometryN(i), wideRoads).getArea() > TINY_PIECE * metre * metre) count++;
        }
        return count;
    }

    /** Looks for problems after the area has been broken up. */
    List<String> findProblems() {
        checkReferences();
        if (!problems.isEmpty()) return problems;
        before.forEach(this::checkOld);
        checkLeftovers();
        checkPieces();
        return problems;
    }

    private void checkReferences() {
        for (OsmPrimitive p : map.ds.allNonDeletedPrimitives()) {
            boolean broken = p instanceof Way w && (w.getNodesCount() == 0 || w.getNodes().stream().anyMatch(OsmPrimitive::isDeleted))
                || p instanceof Relation r && r.getMemberPrimitivesList().stream().anyMatch(OsmPrimitive::isDeleted);
            if (broken) problems.add("uses something deleted: " + p.getUniqueId());
        }
    }

    private void checkOld(OsmPrimitive p, State was) {
        if (p == map.area) {
            if (!p.isDeleted()) problems.add("area is still there");
            return;
        }
        boolean usedByOthers = was.referrers.stream().anyMatch(r -> r != map.area && r != map.outline && !map.holes.contains(r));
        if (p.isDeleted()) {
            if (usedByOthers) problems.add("deleted what others use: " + p.getUniqueId());
            if (!p.isReferrersDownloaded()) problems.add("deleted what others may use: " + p.getUniqueId());
            Map<String, String> tags = new HashMap<>(was.keys);
            tags.keySet().removeAll(INSIGNIFICANT);
            if (p == map.outline) tags.remove("landuse", "forest");
            if (!tags.isEmpty()) problems.add("tags lost: " + tags);
            if (p instanceof Relation) problems.add("other relation deleted");
            return;
        }
        Map<String, String> tags = new HashMap<>(was.keys);
        if (p == map.outline) {
            tags.remove("landuse", "forest");
            tags.remove("name", "Big Wood");
            Map<String, String> now = new HashMap<>(p.getKeys());
            boolean unknown = !p.isReferrersDownloaded();
            if (unknown ? !now.equals(was.keys) : !now.equals(tags)) problems.add("tags of the outline now " + now);
        } else if (!p.getKeys().equals(tags)) {
            problems.add("tags changed: " + p.getUniqueId());
        }
        if (p instanceof Node n && !n.getEastNorth().equals(was.position)) problems.add("node moved");
        if (p instanceof Way w && !w.getNodes().equals(was.nodes)) problems.add("other way changed: " + p.getUniqueId());
        if (p instanceof Relation r && !r.getMembers().equals(was.members)) problems.add("other relation changed");
    }

    private void checkLeftovers() {
        for (OsmPrimitive p : map.ds.allNonDeletedPrimitives()) {
            if (p instanceof Relation || !p.getReferrers().isEmpty() || !p.isReferrersDownloaded()) continue;
            if (before.containsKey(p) && before.get(p).referrers.isEmpty()) continue;
            Map<String, String> tags = new HashMap<>(p.getKeys());
            tags.keySet().removeAll(INSIGNIFICANT);
            if (tags.isEmpty()) problems.add("nothing uses " + p.getType() + " " + p.getUniqueId());
        }
    }

    private void checkPieces() {
        List<Geometry> pieces = new ArrayList<>();
        Set<Node> used = new HashSet<>();
        for (OsmPrimitive p : map.ds.allNonDeletedPrimitives()) {
            if (before.containsKey(p) || p instanceof Node) continue;
            if (p instanceof Way w) {
                checkRing(w);
                used.addAll(w.getNodes());
            }
            Map<String, String> tags = new HashMap<>(p.getKeys());
            if (p instanceof Way && tags.isEmpty()) continue; // edge of a piece, or of a hole
            if (p instanceof Relation && !"multipolygon".equals(tags.remove("type"))) problems.add("no multipolygon");
            if (!tags.equals(Map.of("landuse", "forest", "name", "Big Wood"))) problems.add("tags of a piece: " + tags);
            Geometry piece = p instanceof Way w ? properArea(w, "piece") : multipolygonArea((Relation) p);
            if (piece != null) pieces.add(piece);
        }
        if (pieces.size() < 2) problems.add("fewer than two pieces");
        if (ground == null || pieces.isEmpty()) return;

        Geometry all = union(pieces);
        double sum = pieces.stream().mapToDouble(Geometry::getArea).sum();
        if (sum - all.getArea() > tiny()) problems.add("pieces overlap: " + percent(sum - all.getArea()));
        Geometry more = minus(all, ground);
        if (isWide(more)) problems.add("covers more than before: " + percent(more.getArea()));
        Geometry lost = minus(minus(ground, all), wideRoads);
        for (int i = 0; i < lost.getNumGeometries(); i++) {
            Geometry part = lost.getGeometryN(i);
            if (isWide(part) && !isTinyPiece(part, all)) problems.add("ground lost: " + percent(part.getArea()));
        }
        checkJunctions(pieces);
        for (Geometry piece : pieces) {
            if (countParts(piece) > 1) problems.add("road runs through a piece");
        }

        // The pieces follow the old edge with the old nodes, but for example without its spikes
        if (outlineOdd) return;
        List<Node> old = new ArrayList<>(map.outline.isDeleted() ? before.get(map.outline).nodes : map.outline.getNodes());
        for (Node n : used) {
            if (before.containsKey(n)) continue;
            for (Node o : old) {
                if (!used.contains(o) && n.getEastNorth().distance(positionOf(o)) < 0.01 * metre) {
                    problems.add("new node instead of " + o.getUniqueId());
                }
            }
        }
        Geometry withoutSpikes = ground.buffer(-0.01 * metre);
        Geometry edgeWithoutSlits = ground.buffer(0.01 * metre).getBoundary();
        for (Node o : old) {
            Point position = GF.createPoint(coordinate(positionOf(o)));
            if (!used.contains(o) && position.distance(wideRoads) > metre && position.distance(all) < 0.01 * metre
                    && position.distance(withoutSpikes) < metre && position.distance(edgeWithoutSlits) < metre) {
                problems.add("no piece uses old node " + o.getUniqueId());
            }
        }
    }

    /** Returns true for ground that is a small piece of its own, and not a part of one of the pieces. */
    private boolean isTinyPiece(Geometry lost, Geometry pieces) {
        if (lost.getArea() >= TINY_PIECE * metre * metre) return false;
        // Parts of an odd outline can touch each other, and slivers can be right beside a piece
        return outlineOdd || lost.buffer(-0.05 * metre).isEmpty() || Ground.and(lost.getBoundary(), pieces.buffer(0.02 * metre)).getLength() < 0.2 * metre;
    }

    /** Where roads meet, the pieces must stay as far away as next to the roads, and not reach into the junction. */
    private void checkJunctions(List<Geometry> pieces) {
        Map<Node, Set<Node>> arms = new HashMap<>();
        Map<Node, Double> narrowest = new HashMap<>();
        map.roads.forEach((road, width) -> {
            for (int i = 1; i < road.getNodesCount(); i++) {
                Node a = road.getNode(i - 1);
                Node b = road.getNode(i);
                if (coordinate(a).equals2D(coordinate(b))) continue;
                arms.computeIfAbsent(a, k -> new HashSet<>()).add(b);
                arms.computeIfAbsent(b, k -> new HashSet<>()).add(a);
                narrowest.merge(a, width, Math::min);
                narrowest.merge(b, width, Math::min);
            }
        });
        List<Geometry> deadEnds = arms.entrySet().stream().filter(e -> e.getValue().size() == 1)
            .map(e -> (Geometry) GF.createPoint(coordinate(e.getKey()))).toList();
        arms.forEach((node, others) -> {
            // Roads in the same direction just end here
            if (others.stream().map(n -> Ground.line(node, n)).noneMatch(a -> others.stream().map(n -> Ground.line(node, n))
                .anyMatch(b -> Math.abs(Angle.diff(Angle.angle(a.getCoordinateN(0), a.getCoordinateN(1)),
                    Angle.angle(b.getCoordinateN(0), b.getCoordinateN(1)))) > 0.1))) return;
            Geometry middle = GF.createPoint(coordinate(node));
            double ownDistance = narrowest.get(node) / 2 * metre;
            // A wide road can end soon, where a narrow one goes on
            double distance = narrowest.entrySet().stream()
                .filter(e -> GF.createPoint(coordinate(e.getKey())).distance(middle) < 1.5 * ownDistance)
                .mapToDouble(e -> e.getValue() / 2 * metre).min().orElse(ownDistance);
            if (deadEnds.stream().anyMatch(end -> end.distance(middle) < 1.5 * ownDistance)) return;
            // Roads beside the area do not matter, and a clearing stays as it is if roads end in it
            if (others.stream().noneMatch(n -> Ground.line(node, n).intersects(inside))) return;
            if (map.holes.stream().anyMatch(hole -> !hole.isDeleted() && ringDistance(hole, middle) < distance)) return;
            // Roads that divide nothing remain within a piece
            if (pieces.stream().filter(piece -> piece.distance(middle) < distance * 0.97 - 0.02 * metre)
                    .anyMatch(piece -> others.stream().allMatch(n ->
                        Ground.and(Ground.line(node, n), piece).getLength() < 0.1 * metre))) {
                problems.add("piece reaches into the junction at node " + node.getUniqueId());
            }
        });
    }

    private static double ringDistance(Way way, Geometry point) {
        return GF.createLineString(way.getNodes().stream().map(Ground::coordinate).toArray(Coordinate[]::new)).distance(point);
    }

    private EastNorth positionOf(Node n) {
        return before.get(n).position;
    }

    private void checkRing(Way w) {
        if (!w.isClosed()) problems.add("piece not closed");
        if (new HashSet<>(w.getNodes()).size() != w.getNodesCount() - 1) problems.add("piece uses a node twice");
        for (int i = 1; i < w.getNodesCount(); i++) {
            if (w.getNode(i).getCoor().equals(w.getNode(i - 1).getCoor())) problems.add("two nodes at one place");
        }
    }

    private Geometry multipolygonArea(Relation r) {
        Geometry outer = null;
        List<Way> inners = new ArrayList<>();
        for (RelationMember m : r.getMembers()) {
            if ("inner".equals(m.getRole())) {
                inners.add(m.getWay());
            } else if (outer == null) {
                outer = properArea(m.getWay(), "piece");
            } else {
                problems.add("two outers");
            }
        }
        if (outer == null) return null;
        List<Geometry> holes = polygonize(inners);
        if (holes == null || holes.isEmpty()) {
            problems.add("holes of a piece are not closed");
            return outer;
        }
        inners.stream().filter(w -> !before.containsKey(w)).forEach(w -> properArea(w, "hole"));
        holes.replaceAll(GeometryFixer::fix);
        for (Geometry hole : holes) {
            if (ground == null) break;
            if (minus(hole, outer).getArea() > tiny()) problems.add("hole is not in its piece");
            if (hole.getBoundary().intersection(outer.getBoundary()).getLength() > metre
                    && ground.getBoundary().distance(hole.getBoundary()) < metre
                    && !touchedTheEdge(hole)) {
                problems.add("hole shares an edge with its piece");
            }
        }
        return minus(outer, union(holes));
    }

    private boolean touchedTheEdge(Geometry hole) {
        return ringArea(before.get(map.outline).nodes).getBoundary().intersection(hole.getBoundary()).getLength() > 0;
    }

    /** The area inside a way. Reports ways that cross themselves, except for rounding. */
    private Geometry properArea(Way w, String what) {
        Geometry area = ringArea(w);
        if (area.isValid()) return area;
        Geometry fixed = GeometryFixer.fix(area);
        double lap = Math.abs(fixed.getArea() - area.getArea());
        if (lap > tiny()) problems.add(what + " crosses itself: " + percent(lap));
        return fixed;
    }

    private String percent(double area) {
        return String.format(Locale.ROOT, "%.3f m2", area / metre / metre);
    }

    /** Returns false for the slivers that remain when an edge moves by no more than a centimetre. */
    private boolean isWide(Geometry area) {
        return area.getArea() > tiny() && !area.buffer(-0.01 * metre).isEmpty();
    }

    /** Half a square metre, in square units of the projection. */
    private double tiny() {
        return 0.5 * metre * metre;
    }

    /** The kinds of problems, without the details. */
    static Set<String> kinds(List<String> problems) {
        Set<String> kinds = new TreeSet<>();
        problems.forEach(p -> kinds.add(p.replaceAll(":.*| \\d+$", "")));
        return kinds;
    }


}
