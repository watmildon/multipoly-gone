package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.algorithm.Orientation;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.data.osm.AbstractPrimitive;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.tools.Logging;

/**
 * Checks that a batch of fixes did not damage the data (issue #23). Create one before the
 * commands run, then call {@link #findProblems} after.
 *
 * <p>Three things must hold:
 * <ul>
 *   <li>Nothing that still exists refers to something deleted.</li>
 *   <li>Ways and nodes that had tags of their own still have them.</li>
 *   <li>For the tags of every fixed relation, the ground covered by those tags is the same as
 *       before. It does not matter whether relations or ways carry the tags. If the ground
 *       was well defined before, it still is, and no more of it is mapped twice.</li>
 * </ul>
 */
class FixVerifier {

    /** Coverage may differ by a strip this wide along the outline, to allow for rounding. */
    private static final double TOLERANCE_METERS = 1e-4;

    private static final GeometryFactory GF = new GeometryFactory();

    /** @param total the size of all the parts together, which counts ground that is mapped twice twice */
    private record Coverage(Geometry area, double total) { }

    private final DataSet ds;
    private final List<Command> commands;
    /** Everything the fix can affect: the relations, their member ways, and command targets. */
    private final Set<OsmPrimitive> scope = new LinkedHashSet<>();
    /** Tags of the ways and nodes that have some of their own. */
    private final Map<OsmPrimitive, Map<String, String>> ownTagsBefore = new LinkedHashMap<>();
    /** Tags of the fixed relations, with the ground they covered before the fix. */
    private final Map<Map<String, String>, Coverage> coverageBefore = new LinkedHashMap<>();
    private final Map<Map<String, String>, List<Long>> relationIds = new HashMap<>();
    /** The fixed relations that the problems are about, as far as that is known. */
    private final Set<Long> suspects = new HashSet<>();
    /** Ways without a line and relations without members, which were like that already. */
    private final Set<OsmPrimitive> emptyBefore = new HashSet<>();

    /**
     * @param plans    the fixes about to be made
     * @param commands the commands that make them, not yet executed
     */
    FixVerifier(DataSet ds, List<FixPlan> plans, List<Command> commands) {
        this.ds = ds;
        this.commands = commands;
        for (FixPlan plan : plans) {
            scope.add(plan.getRelation());
            scope.addAll(plan.getMemberWays());
        }
        for (Command cmd : commands) {
            for (OsmPrimitive p : cmd.getParticipatingPrimitives()) {
                if (p.getDataSet() == ds) scope.add(p);
            }
        }
        // A chained ring may be replaced by an identical way that no command mentions
        for (OsmPrimitive p : List.copyOf(scope)) {
            if (p instanceof Way member && member.getDataSet() == ds) {
                for (OsmPrimitive referrer : member.firstNode().getReferrers()) {
                    if (referrer instanceof Way w && w.isClosed()) scope.add(w);
                }
            }
        }
        for (OsmPrimitive p : scope) {
            if (isEmpty(p)) emptyBefore.add(p);
        }
        Set<String> insignificant = new HashSet<>(MultipolygonFixer.getInsignificantTagsForMultipolygon());
        insignificant.addAll(MultipolygonFixer.getInsignificantTagsForBoundary());
        for (OsmPrimitive p : scope) {
            if (!(p instanceof Relation) && MultipolygonFixer.hasSignificantTags(p, insignificant)) {
                ownTagsBefore.put(p, p.getKeys());
            }
        }
        for (FixPlan plan : plans) {
            Map<String, String> tags = tagsOf(plan.getRelation());
            if (tags.isEmpty()) continue; // would match every way
            relationIds.computeIfAbsent(tags, k -> new ArrayList<>())
                .add(plan.getRelation().getUniqueId());
        }
        for (Map<String, String> tags : relationIds.keySet()) {
            Coverage coverage = coverageOf(tags, scope);
            if (coverage != null) {
                coverageBefore.put(tags, coverage);
            }
        }
    }

    /**
     * Checks the data after the commands have run.
     * @return a description of each problem, empty if the fix is sound
     */
    List<String> findProblems() {
        Set<OsmPrimitive> after = new LinkedHashSet<>(scope);
        for (Command cmd : commands) {
            after.addAll(cmd.getParticipatingPrimitives());
        }
        after.removeIf(p -> p.isDeleted() || p.getDataSet() != ds);

        List<String> problems = new ArrayList<>();
        findDanglingReferences(after, problems);
        ownTagsBefore.forEach((p, tags) -> {
            if (p.isDeleted() || !p.getKeys().entrySet().containsAll(tags.entrySet())) {
                problems.add(p.getType() + " " + p.getUniqueId() + " would lose its own tags " + tags);
            }
        });
        if (!problems.isEmpty()) {
            return problems; // no point measuring broken shapes
        }

        for (Map.Entry<Map<String, String>, Coverage> entry : coverageBefore.entrySet()) {
            Coverage coverageNow = coverageOf(entry.getKey(), after);
            int problemsBefore = problems.size();
            if (coverageNow == null) {
                suspects.addAll(relationIds.get(entry.getKey()));
                problems.add(String.format("relations with %s would no longer have a proper outline (relations %s)",
                    entry.getKey(), relationIds.get(entry.getKey())));
                continue;
            }
            Geometry before = entry.getValue().area;
            Geometry now = coverageNow.area;
            if (!isSameArea(before, now)) {
                double changed = overlay(before, now, OverlayNG.SYMDIFFERENCE).getArea();
                problems.add(String.format("the area covered by %s would change by %.1f%% (relations %s)",
                    entry.getKey(), 100 * changed / Math.max(before.getArea(), now.getArea()),
                    relationIds.get(entry.getKey())));
            } else if (coverageNow.total - entry.getValue().total > tolerance(before, now)) {
                problems.add(String.format("some of the area covered by %s would be mapped twice (relations %s)",
                    entry.getKey(), relationIds.get(entry.getKey())));
            }
            if (problems.size() > problemsBefore) suspects.addAll(relationIds.get(entry.getKey()));
        }
        return problems;
    }

    /** IDs of the relations that {@link #findProblems} found something wrong with. Can be empty even so. */
    Set<Long> getSuspects() {
        return suspects;
    }

    private void findDanglingReferences(Set<OsmPrimitive> touched, List<String> problems) {
        for (Relation r : ds.getRelations()) {
            if (r.isDeleted()) continue;
            for (RelationMember m : r.getMembers()) {
                if (m.getMember().isDeleted() || m.getMember().getDataSet() != ds) {
                    problems.add("relation " + r.getUniqueId() + " would contain deleted "
                        + m.getType() + " " + m.getUniqueId());
                }
            }
        }
        for (OsmPrimitive p : touched) {
            if (p instanceof Way w) {
                if (isEmpty(w) && !emptyBefore.contains(w)) {
                    problems.add("way " + w.getUniqueId() + " would have fewer than 2 nodes");
                }
                for (Node n : w.getNodes()) {
                    if (n.isDeleted() || n.getDataSet() != ds) {
                        problems.add("way " + w.getUniqueId() + " would contain deleted node "
                            + n.getUniqueId());
                    }
                }
            } else if (p instanceof Relation r && isEmpty(r) && !emptyBefore.contains(r)) {
                problems.add("relation " + r.getUniqueId() + " would have no members");
            }
        }
    }

    private static boolean isEmpty(OsmPrimitive p) {
        return p instanceof Way w ? w.getNodesCount() < 2 : p instanceof Relation r && r.isEmpty();
    }

    // ---- Coverage ----

    private static boolean isSameArea(Geometry a, Geometry b) {
        return overlay(a, b, OverlayNG.SYMDIFFERENCE).getArea() <= tolerance(a, b);
    }

    private static double tolerance(Geometry a, Geometry b) {
        return Math.max(a.getLength(), b.getLength()) * toleranceInProjection();
    }

    /** The distance that is put down to rounding, in units of the projection. */
    static double toleranceInProjection() {
        return TOLERANCE_METERS / ProjectionRegistry.getProjection().getMetersPerUnit();
    }

    /** Returns true if the closed ways together cover exactly the outer minus the inner. */
    static boolean coversOuterMinusInner(List<List<Node>> ways, List<Node> outer, List<Node> inner) {
        return cover(ways, overlay(ringArea(outer), ringArea(inner), OverlayNG.DIFFERENCE));
    }

    /** Returns true if a closed ring encloses one area and does not cross or touch itself. */
    static boolean isSimple(List<Node> ring) {
        return ring.size() >= 4 && GF.createPolygon(GeometryUtils.nodesToClosedCoords(ring)).isValid();
    }

    /** Returns true if two rings have ground in common, not just an edge. */
    static boolean overlap(List<Node> a, List<Node> b) {
        return !isSameArea(overlay(ringArea(a), ringArea(b), OverlayNG.INTERSECTION), GF.createPolygon());
    }

    /** Returns true if two rings have ground in common, and each has some that the other has not. */
    static boolean cross(List<Node> a, List<Node> b) {
        Geometry areaA = ringArea(a);
        Geometry areaB = ringArea(b);
        Geometry common = overlay(areaA, areaB, OverlayNG.INTERSECTION);
        return !isSameArea(common, GF.createPolygon()) && !isSameArea(common, areaA) && !isSameArea(common, areaB);
    }

    /** Returns true if the closed ways together cover exactly the area inside the ring. */
    static boolean coversRing(List<List<Node>> ways, List<Node> ring) {
        return cover(ways, ringArea(ring));
    }

    private static boolean cover(List<List<Node>> ways, Geometry expected) {
        List<Geometry> parts = new ArrayList<>();
        for (List<Node> way : ways) {
            if (way.size() < 4) return false;
            parts.add(ringArea(way));
        }
        return isSameArea(union(parts), expected);
    }

    /**
     * The relation's tags that describe the feature. Leaves out test annotations, source=* and what
     * JOSM discards, which do not have to survive, and area=yes: the fixer adds that when it
     * dissolves some relations, which would make their ways count towards other relations that had
     * it all along.
     */
    private static Map<String, String> tagsOf(Relation relation) {
        Map<String, String> tags = new HashMap<>(relation.getKeys());
        tags.remove("type");
        tags.remove("area", "yes");
        tags.remove(MultipolygonFixer.SOURCE);
        tags.keySet().removeAll(AbstractPrimitive.getDiscardableKeys());
        tags.keySet().removeIf(key -> key.startsWith("_"));
        return tags;
    }

    /**
     * Returns the ground covered by everything that has all the given tags, or null if part
     * of it has no well-defined shape (for example rings that do not close).
     */
    private static Coverage coverageOf(Map<String, String> tags, Collection<OsmPrimitive> primitives) {
        List<Geometry> parts = new ArrayList<>();
        for (OsmPrimitive p : primitives) {
            if (!p.getKeys().entrySet().containsAll(tags.entrySet())) continue;
            if (p instanceof Way w) {
                if (w.isClosed() && w.getNodesCount() >= 4 && !w.hasIncompleteNodes()) {
                    parts.add(ringArea(w.getNodes()));
                }
            } else if (p instanceof Relation r) {
                List<Geometry> areas = relationAreas(r);
                if (areas == null) return null;
                parts.addAll(areas);
            }
        }
        return new Coverage(union(parts), parts.stream().mapToDouble(Geometry::getArea).sum());
    }

    /** The area of each outer ring without its holes, or null if the relation has no well-defined shape. */
    private static List<Geometry> relationAreas(Relation relation) {
        // Sets, because listing a way twice does not make its area any larger
        Set<Way> outers = new LinkedHashSet<>();
        Set<Way> inners = new LinkedHashSet<>();
        for (RelationMember m : relation.getMembers()) {
            if (!m.isWay()) continue;
            Way w = m.getWay();
            if (w.isIncomplete() || w.hasIncompleteNodes()) return null;
            if (!"inner".equals(m.getRole())) {
                outers.add(w);
            } else {
                inners.add(w);
            }
        }
        Optional<List<WayChainBuilder.Ring>> outerRings = buildRings(List.copyOf(outers));
        if (outerRings.isEmpty()) return null;
        Map<WayChainBuilder.Ring, List<Geometry>> holes = new HashMap<>();
        if (!inners.isEmpty()) {
            Optional<List<WayChainBuilder.Ring>> innerRings = buildRings(List.copyOf(inners));
            if (innerRings.isEmpty()) return null;
            for (WayChainBuilder.Ring inner : innerRings.get()) {
                for (WayChainBuilder.Ring outer
                        : MultipolygonAnalyzer.findOutersWithHole(inner.getNodes(), outerRings.get())) {
                    holes.computeIfAbsent(outer, k -> new ArrayList<>()).add(ringArea(inner.getNodes()));
                }
            }
        }
        List<Geometry> parts = new ArrayList<>();
        for (WayChainBuilder.Ring outer : outerRings.get()) {
            Geometry area = ringArea(outer.getNodes());
            // Several ways with the same outline are one outer, so only one of them is in the map
            List<Geometry> cut = holes.containsKey(outer) ? holes.get(outer) : holes.entrySet().stream()
                .filter(e -> e.getKey().getNodeSet().equals(outer.getNodeSet())
                    && MultipolygonFixer.isSameOutline(e.getKey().getNodes(), outer.getNodes()))
                .map(Map.Entry::getValue).findFirst().orElse(null);
            parts.add(cut == null ? area : overlay(area, union(cut), OverlayNG.DIFFERENCE));
        }
        return parts;
    }

    /** Returns the rings that the ways form, or nothing if some of the ways are left over. */
    static Optional<List<WayChainBuilder.Ring>> buildRings(List<Way> ways) {
        Optional<List<WayChainBuilder.Ring>> rings = WayChainBuilder.buildRings(ways);
        if (rings.isPresent()) return rings;
        // Ways that run along a closed one can confuse it, although they form a ring of their own
        Map<Boolean, List<Way>> byClosed = ways.stream().collect(Collectors.partitioningBy(Way::isClosed));
        if (byClosed.get(true).isEmpty() || byClosed.get(false).isEmpty()) return rings;
        return WayChainBuilder.buildRings(byClosed.get(true)).flatMap(closed ->
            WayChainBuilder.buildRings(byClosed.get(false)).map(chained -> {
                List<WayChainBuilder.Ring> all = new ArrayList<>(closed);
                all.addAll(chained);
                return all;
            }));
    }

    /**
     * The area inside a ring by the even-odd rule, which is how JOSM draws it. A ring that
     * crosses or touches itself is cut into simple faces first.
     */
    private static Geometry ringArea(List<Node> nodes) {
        Coordinate[] coords = GeometryUtils.nodesToClosedCoords(nodes);
        if (coords.length < 4) return GF.createPolygon();
        Polygon polygon = GF.createPolygon(coords);
        if (polygon.isValid()) return polygon;

        LineString line = GF.createLineString(coords);
        Polygonizer polygonizer = new Polygonizer();
        polygonizer.add(OverlayNGRobust.union(line));
        List<Geometry> inside = new ArrayList<>();
        for (Object face : polygonizer.getPolygons()) {
            if (isInside(((Polygon) face).getInteriorPoint().getCoordinate(), coords)) {
                inside.add((Polygon) face);
            }
        }
        return union(inside);
    }

    /**
     * Even-odd rule. The point may be on a part of the ring that runs there and back: such a part
     * counts twice or not at all. (RayCrossingCounter only says that the point is on the ring.)
     */
    private static boolean isInside(Coordinate p, Coordinate[] ring) {
        boolean inside = false;
        for (int i = 1; i < ring.length; i++) {
            boolean up = ring[i - 1].y < ring[i].y;
            Coordinate low = up ? ring[i - 1] : ring[i];
            Coordinate high = up ? ring[i] : ring[i - 1];
            if (low.y <= p.y && p.y < high.y && Orientation.index(low, high, p) == Orientation.LEFT) {
                inside = !inside;
            }
        }
        return inside;
    }

    /**
     * Always joins the same parts in the same order. Otherwise the last digits can differ, and JTS
     * can then find large differences between two areas that are the same.
     */
    private static Geometry union(List<Geometry> parts) {
        if (parts.isEmpty()) return GF.createPolygon();
        if (parts.size() == 1) return parts.get(0);
        return OverlayNGRobust.union(GF.buildGeometry(
            parts.stream().flatMap(FixVerifier::polygonsIn).map(Geometry::norm).sorted().collect(Collectors.toList())));
    }

    private static java.util.stream.Stream<Geometry> polygonsIn(Geometry g) {
        return java.util.stream.IntStream.range(0, g.getNumGeometries())
            .mapToObj(g::getGeometryN).filter(p -> p instanceof Polygon && !p.isEmpty());
    }

    /** Only returns areas, without the lines and points where the two merely touch: JTS rejects a mix as input. */
    private static Geometry overlay(Geometry a, Geometry b, int op) {
        List<Geometry> areas = polygonsIn(OverlayNGRobust.overlay(a, b, op)).collect(Collectors.toList());
        return areas.isEmpty() ? GF.createPolygon() : GF.buildGeometry(areas);
    }

    /** Runs the commands, undoing the ones that ran if any of them fails. */
    static void execute(List<Command> commands) {
        int done = 0;
        try {
            for (Command cmd : commands) {
                cmd.executeCommand();
                done++;
            }
        } catch (RuntimeException e) {
            Logging.error("Multipoly-Gone: command {0} of {1} failed, undoing", done + 1, commands.size());
            undo(commands.subList(0, done));
            throw e;
        }
    }

    static void undo(List<Command> commands) {
        for (int i = commands.size() - 1; i >= 0; i--) {
            commands.get(i).undoCommand();
        }
    }
}
