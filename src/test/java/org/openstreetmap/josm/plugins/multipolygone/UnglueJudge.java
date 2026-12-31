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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Remembers a {@link RandomArea}, to find out if pulling its edge off the roads went well. Shares no
 * code with the plugin on purpose, or both would make the same mistake.
 */
final class UnglueJudge {

    /** How far the edge may be from where it should be, in metres: it uses nodes that are there already. */
    private static final double TOLERANCE = 0.55;

    private record State(Map<String, String> keys, List<Node> nodes, List<RelationMember> members,
            Set<OsmPrimitive> referrers, LatLon position) { }

    private final RandomArea map;
    private final Map<OsmPrimitive, State> before = new LinkedHashMap<>();
    private final double metre;
    /** The area inside the outline, and what the roads that the outline is glued to cover. */
    private final Geometry inside;
    private final Geometry gluedRoads;
    private final Geometry exactRoads;
    private final Geometry gluedSegments;
    private final Set<Way> glued = new LinkedHashSet<>();
    final boolean outlineOdd;
    private final List<String> problems = new ArrayList<>();

    UnglueJudge(RandomArea map) {
        this.map = map;
        for (OsmPrimitive p : map.ds.allPrimitives()) {
            before.put(p, new State(p.getKeys(),
                p instanceof Way w ? w.getNodes() : List.of(),
                p instanceof Relation r ? r.getMembers() : List.of(),
                Set.copyOf(p.getReferrers()), p instanceof Node n ? n.getCoor() : null));
        }
        metre = Ground.metre(map.outline);
        outlineOdd = !ringArea(map.outline).isValid();
        inside = GeometryFixer.fix(ringArea(map.outline));

        Set<Set<Node>> edges = segments(map.outline);
        List<Geometry> roads = new ArrayList<>();
        List<Geometry> exact = new ArrayList<>();
        List<Geometry> parts = new ArrayList<>();
        map.roads.forEach((road, width) -> {
            boolean isGlued = false;
            for (int i = 1; i < road.getNodesCount(); i++) {
                if (!edges.contains(Set.of(road.getNode(i - 1), road.getNode(i)))) continue;
                isGlued = true;
                parts.add(Ground.segmentAreas(road, Math.max(0.1, width / 2 - TOLERANCE - 0.05) * metre).get(i - 1));
            }
            // An edge between two nodes of the same road counts as glued as well, even if the road takes a detour
            boolean almost = map.outline.getNodePairs(false).stream()
                .anyMatch(pair -> road.containsNode(pair.a) && road.containsNode(pair.b))
                || runsAlongEdge(road);
            if (isGlued || almost) roads.addAll(Ground.roundSegmentAreas(road, (width / 2 * 1.02 + TOLERANCE) * metre));
            if (isGlued || almost) exact.addAll(Ground.segmentAreas(road, width / 2 * metre));
            if (isGlued) glued.add(road);
        });
        gluedRoads = union(roads);
        exactRoads = union(exact);
        gluedSegments = union(parts);
    }

    /** Returns true for a road beside a spike of the outline: without the spike, the edge is glued to it as well. */
    private boolean runsAlongEdge(Way road) {
        Geometry edge = inside.getBoundary().buffer(0.01 * metre);
        for (int i = 1; i < road.getNodesCount(); i++) {
            if (map.outline.containsNode(road.getNode(i - 1)) && map.outline.containsNode(road.getNode(i))
                && edge.covers(Ground.line(road.getNode(i - 1), road.getNode(i)))) return true;
        }
        return false;
    }

    private static Set<Set<Node>> segments(Way way) {
        Set<Set<Node>> segments = new HashSet<>();
        for (int i = 1; i < way.getNodesCount(); i++) {
            if (way.getNode(i - 1) != way.getNode(i)) segments.add(Set.of(way.getNode(i - 1), way.getNode(i)));
        }
        return segments;
    }

    /** Returns true if the edge is glued to a road, and pulling it off would leave the area in one piece. */
    boolean isPlanExpected() {
        if (glued.isEmpty() || outlineOdd || areClearingsOdd()) return false;
        Geometry rest = minus(inside, gluedRoads);
        return isOnePart(rest) && isOnePart(minus(inside, exactRoads)) && rest.getArea() > inside.getArea() / 2
            && holesFit(rest) && map.holes.stream().allMatch(w -> GeometryFixer.fix(gluedRoads).disjoint(line(w)));
    }

    /** Returns true if there is one part, apart from crumbs that can be lost. */
    private boolean isOnePart(Geometry area) {
        int parts = 0;
        for (int i = 0; i < area.getNumGeometries(); i++) {
            if (area.getGeometryN(i).getArea() > tiny()) parts++;
        }
        return parts == 1;
    }

    /** Returns true if clearings share an edge, so that it is unclear which is which, or cross themselves. */
    private boolean areClearingsOdd() {
        List<Set<Node>> edges = map.holes.stream().flatMap(w -> segments(w).stream()).toList();
        return edges.size() != new HashSet<>(edges).size()
            || map.holes.stream().anyMatch(w -> w.isClosed() && !ringArea(w).isValid());
    }

    private static Geometry line(Way way) {
        return GF.createLineString(way.getNodes().stream().map(Ground::coordinate).toArray(Coordinate[]::new));
    }

    private boolean holesFit(Geometry area) {
        List<Geometry> holes = polygonize(map.holes);
        return holes != null && holes.stream().map(GeometryFixer::fix).noneMatch(h -> isWide(minus(h, area)));
    }

    /** Looks for problems after the edge has been pulled off. */
    List<String> findProblems() {
        for (OsmPrimitive p : map.ds.allNonDeletedPrimitives()) {
            if (p instanceof Way w && w.getNodes().stream().anyMatch(OsmPrimitive::isDeleted)) {
                problems.add("uses something deleted: " + p.getUniqueId());
            }
        }
        if (map.outline.isDeleted() || map.area.isDeleted()) problems.add("area is gone");
        if (!problems.isEmpty()) return problems;

        before.forEach(this::checkOld);
        for (OsmPrimitive p : map.ds.allNonDeletedPrimitives()) {
            boolean unusedBefore = before.containsKey(p) && before.get(p).referrers.isEmpty();
            if (p instanceof Node && p.getReferrers().isEmpty() && !p.hasKeys() && p.isReferrersDownloaded() && !unusedBefore) {
                problems.add("nothing uses node " + p.getUniqueId());
            }
            if (!(p instanceof Node) && !before.containsKey(p)) problems.add("new way or relation");
        }
        checkOutline();
        return problems;
    }

    private void checkOld(OsmPrimitive p, State was) {
        if (p.isDeleted()) {
            boolean usedByOthers = was.referrers.stream().anyMatch(r -> r != map.outline);
            if (!(p instanceof Node) || usedByOthers || !p.isReferrersDownloaded() || !was.keys.isEmpty()) {
                problems.add("deleted: " + p.getUniqueId());
            }
            return;
        }
        if (!new HashMap<>(p.getKeys()).equals(new HashMap<>(was.keys))) problems.add("tags changed: " + p.getUniqueId());
        if (p instanceof Node n && !n.getCoor().equals(was.position)) problems.add("node moved");
        if (p instanceof Way w && w != map.outline && !w.getNodes().equals(was.nodes)) problems.add("other way changed: " + p.getUniqueId());
        if (p instanceof Relation r && !r.getMembers().equals(was.members)) problems.add("relation changed");
    }

    private void checkOutline() {
        Way outline = map.outline;
        if (!outline.isClosed() || outline.getNodesCount() < 4) {
            problems.add("outline is not an area any more");
            return;
        }
        if (!outlineOdd && new HashSet<>(outline.getNodes()).size() != outline.getNodesCount() - 1) problems.add("outline uses a node twice");
        for (int i = 1; i < outline.getNodesCount(); i++) {
            if (outline.getNode(i) == outline.getNode(i - 1)) problems.add("outline has a node twice in a row");
        }
        if (Ground.isClockwise(outline.getNodes()) != Ground.isClockwise(before.get(outline).nodes) && !outlineOdd) {
            problems.add("outline goes the other way round");
        }

        Geometry now = ringArea(outline);
        if (!now.isValid()) {
            Geometry fixed = GeometryFixer.fix(now);
            double lap = Math.abs(fixed.getArea() - now.getArea());
            if (lap > tiny()) problems.add("outline crosses itself: " + squareMetres(lap));
            now = fixed;
        }
        Geometry lost = minus(minus(inside, now), gluedRoads);
        if (isWide(lost)) problems.add("ground lost: " + squareMetres(lost.getArea()));
        Geometry more = minus(now, inside.buffer(TOLERANCE * metre));
        if (isWide(more)) problems.add("covers more than before: " + squareMetres(more.getArea()));
        Geometry onRoad = Ground.and(now.buffer(-TOLERANCE * metre), gluedSegments);
        if (isWide(onRoad)) problems.add("still on the road: " + squareMetres(onRoad.getArea()));
        if (holesFit(inside) && !holesFit(now)) problems.add("clearing sticks out");

        Set<Set<Node>> edges = segments(outline);
        for (Way road : map.roads.keySet()) {
            if (segments(road).stream().anyMatch(edges::contains)) problems.add("still shares an edge with road " + road.getUniqueId());
        }
        List<Node> old = before.get(outline).nodes;
        if (!outlineOdd) findNodesBetweenGluedEdges().stream().filter(outline::containsNode)
            .forEach(n -> problems.add("still on the road at a bend: node " + n.getUniqueId()));
        for (Node n : outline.getNodes()) {
            if (old.contains(n) || !before.containsKey(n)) continue;
            if (before.get(n).referrers.isEmpty()) problems.add("outline uses a loose node: " + n.getKeys());
            if (n.getReferrers().stream().anyMatch(map.roads::containsKey)) problems.add("outline uses a node of a road");
            if (n.getReferrers().stream().anyMatch(r -> r.hasKey("power", "barrier") && r.getReferrers().isEmpty())) {
                problems.add("outline uses a node of a power line or a fence");
            }
            if (n.getReferrers().stream().anyMatch(r -> r.hasKey("building"))) problems.add("outline uses a corner of a building");
        }
        if (outlineOdd) return;
        // The tip of a spike, or of a slit without any width, is not on the edge of anything
        Geometry withoutSpikes = inside.buffer(-0.02 * metre);
        Geometry edgeWithoutSlits = inside.buffer(0.02 * metre).getBoundary();
        for (Node n : old) {
            Point position = GF.createPoint(coordinate(n));
            if (position.distance(withoutSpikes) > 0.5 * metre || position.distance(edgeWithoutSlits) > 0.5 * metre) continue;
            if (!outline.containsNode(n) && position.distance(gluedRoads) > metre) {
                problems.add("outline has lost node " + n.getUniqueId());
            }
        }
    }

    /** Returns the nodes where roads ran along both edges, so that the new edge goes around them. */
    private Set<Node> findNodesBetweenGluedEdges() {
        List<Node> ring = before.get(map.outline).nodes;
        Set<Set<Node>> gluedEdges = new HashSet<>();
        map.roads.forEach((road, width) -> {
            int start = -1;
            for (int end = 0; end < road.getNodesCount(); end++) {
                if (!ring.contains(road.getNode(end))) continue;
                if (start >= 0 && staysClose(road.getNodes().subList(start, end + 1), width / 2 * 0.98)) {
                    gluedEdges.add(new HashSet<>(List.of(road.getNode(start), road.getNode(end))));
                }
                start = end;
            }
        });
        Set<Node> on = new HashSet<>();
        Set<Node> notOn = new HashSet<>();
        for (int i = 1; i < ring.size(); i++) {
            Set<Node> edge = new HashSet<>(List.of(ring.get(i - 1), ring.get(i)));
            (gluedEdges.contains(edge) ? on : notOn).addAll(edge);
        }
        on.removeAll(notOn);
        return on;
    }

    /** Returns true if a road is never further away than this many metres from the line between its ends. */
    private boolean staysClose(List<Node> road, double distance) {
        Geometry edge = Ground.line(road.get(0), road.get(road.size() - 1));
        return road.stream().allMatch(n -> GF.createPoint(coordinate(n)).distance(edge) <= distance * metre);
    }

    private boolean isWide(Geometry area) {
        return area.getArea() > tiny() && !area.buffer(-0.02 * metre).isEmpty();
    }

    private double tiny() {
        return 0.5 * metre * metre;
    }

    private String squareMetres(double area) {
        return String.format(Locale.ROOT, "%.3f m2", area / metre / metre);
    }
}
