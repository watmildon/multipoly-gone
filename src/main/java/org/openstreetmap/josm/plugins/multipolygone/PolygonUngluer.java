package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.locationtech.jts.algorithm.Area;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.tools.Logging;

/**
 * Analyzes an area feature (closed way or multipolygon) and detects where its
 * boundary shares nodes with centerline features (roads, waterways, railways, etc.).
 * Produces an {@link UngluePlan} that clips the area boundary away from the
 * centerline using JTS buffer/difference operations.
 */
class PolygonUngluer {

    private static final GeometryFactory GF = new GeometryFactory();

    /**
     * Returns the set of tag keys whose ways are considered "centerline" linear features,
     * from the configured preference (falling back to defaults).
     */
    private static Set<String> getCenterlineKeys() {
        String pref = org.openstreetmap.josm.spi.preferences.Config.getPref().get(
            MultipolyGonePreferences.PREF_CENTERLINE_TAGS,
            MultipolyGonePreferences.DEFAULT_CENTERLINE_TAGS);
        Set<String> keys = new LinkedHashSet<>();
        for (String key : pref.split(";")) {
            String trimmed = key.trim();
            if (!trimmed.isEmpty()) {
                keys.add(trimmed);
            }
        }
        return keys;
    }

    /** A plan, or what keeps us from pulling the edge off, or neither if the area is not glued to anything. */
    private record Result(UngluePlan plan, String problem) {
        static final Result NOT_GLUED = new Result(null, null);

        static Result of(String problem) {
            return new Result(null, problem);
        }
    }

    /** Two nodes that follow each other in an outline. The direction does not matter. */
    private record Edge(Node a, Node b) {
        @Override
        public boolean equals(Object o) {
            return o instanceof Edge e && (a == e.a && b == e.b || a == e.b && b == e.a);
        }

        @Override
        public int hashCode() {
            return a.hashCode() + b.hashCode();
        }
    }

    /** Returns the edges between nodes that follow each other, but not to points without a node (null). */
    private static Set<Edge> findEdges(List<Node> nodes) {
        Set<Edge> edges = new LinkedHashSet<>();
        for (int i = 1; i < nodes.size(); i++) {
            Node a = nodes.get(i - 1);
            Node b = nodes.get(i);
            if (a != null && b != null && a != b) edges.add(new Edge(a, b));
        }
        return edges;
    }

    /**
     * Analyzes whether the given primitive has boundary nodes glued to centerline features.
     *
     * @return an UngluePlan, or null if no glued segments are found, or if the area or
     *     a centerline it is glued to is missing nodes (issue #33), or for a reason that
     *     {@link #whyNoPlan} returns
     */
    static UngluePlan analyze(OsmPrimitive selected, DataSet ds) {
        return findPlan(selected).plan;
    }

    /** Returns why the edge of an area cannot be pulled off, or null if it is not glued to anything. */
    static String whyNoPlan(OsmPrimitive selected) {
        return findPlan(selected).problem;
    }

    private static Result findPlan(OsmPrimitive selected) {
        Way outline = findOutline(selected);
        if (outline == null) return Result.NOT_GLUED;
        try {
            return findPlan(outline, selected);
        } catch (TopologyException e) {
            Logging.info("Multipoly-Gone: no unglue plan for {0}: {1}", selected.getUniqueId(), e.getMessage());
            return Result.of(tr("Can''t unglue, its geometry is too complicated"));
        }
    }

    /** Returns the outline of an area if it is a single closed way whose nodes are all downloaded. */
    static Way findOutline(OsmPrimitive area) {
        if (area instanceof Relation rel) {
            String type = rel.get("type");
            if (!"multipolygon".equals(type) && !"boundary".equals(type)) return null;
        }
        Way outline = PolygonBreaker.findOutline(area);
        return outline == null || outline.isIncomplete() || outline.isDeleted() || outline.hasIncompleteNodes()
            || !outline.isClosed() || outline.getNodesCount() < 4 ? null : outline;
    }

    /**
     * Core analysis: finds centerline ways sharing nodes with the area boundary,
     * builds corridor buffers, and computes the clipped result geometry.
     *
     * @param areaWay the closed way defining the area boundary
     * @param source  the original primitive (Way or Relation)
     */
    private static Result findPlan(Way areaWay, OsmPrimitive source) {
        List<MultipolyGonePreferences.BreakTagWidth> tagWidths =
            MultipolyGonePreferences.getBreakTagWidths();

        List<Node> boundaryNodes = areaWay.getNodes();

        // Collect the set of ways that are part of this area (to exclude from centerline search)
        Set<Way> areaWays = new HashSet<>();
        areaWays.add(areaWay);
        if (source instanceof Relation rel) {
            for (RelationMember m : rel.getMembers()) {
                if (m.isWay()) areaWays.add(m.getWay());
            }
        }

        // Stage 1: Centerline detection
        // For each boundary node, find which centerline ways it belongs to
        Map<Node, Set<Way>> nodeCenterlines = findCenterlines(boundaryNodes, areaWays, tagWidths);
        Set<Way> seen = new HashSet<>();
        if (nodeCenterlines.values().stream().flatMap(Set::stream).allMatch(seen::add)) return Result.NOT_GLUED;

        // Stage 2: Only keep centerlines that share an edge (2+ consecutive
        // boundary nodes). A road that merely touches the area at a single
        // node (e.g., a T-junction) should NOT be buffered away.
        MapScale scale = MapScale.near(areaWay);
        double centimeter = scale.toUnits(0.01);
        Polygon outerRing = GeometryUtils.wayToJtsPolygon(areaWay);
        Geometry inside = outerRing == null ? null : PolygonBreaker.findArea(outerRing);
        Set<Edge> edges = findEdges(boundaryNodes);
        if (inside != null) {
            // Without a spike or a slit, which the new outline will not have, two other nodes can follow each other
            for (Polygon part : PolygonBreaker.extractPolygons(PolygonBreaker.subtract(inside, GF.createPolygon(), centimeter))) {
                edges.addAll(findEdges(PolygonBreaker.toResultRing(
                    part.getExteriorRing().getCoordinates(), boundaryNodes, centimeter).reusedNodes));
            }
        }
        Set<Way> gluedWays = findGluedWays(edges, nodeCenterlines);
        if (gluedWays.stream().anyMatch(Way::hasIncompleteNodes)) return Result.NOT_GLUED;
        Map<Way, List<Section>> gluedSections = new LinkedHashMap<>();
        for (Way w : gluedWays) {
            List<Section> sections = findGluedSections(edges, w, getWayWidth(w, tagWidths) / 2, scale);
            if (!sections.isEmpty()) gluedSections.put(w, sections);
        }

        if (gluedSections.isEmpty()) return Result.NOT_GLUED;
        if (isPartOfBoundary(areaWay, source)) return Result.of(tr("Can''t unglue, its outline is part of a boundary"));

        List<UngluePlan.CenterlineCorridor> corridors = new ArrayList<>();
        for (Way w : gluedSections.keySet()) {
            corridors.add(new UngluePlan.CenterlineCorridor(
                w, getWayWidth(w, tagWidths)));
        }

        // Stage 3: JTS buffer + difference
        if (inside == null) return Result.of(tr("Can''t unglue, its outline crosses itself"));

        List<Geometry> buffers = new ArrayList<>();
        Map<Coordinate, List<RoadEnd>> ends = new LinkedHashMap<>();
        for (UngluePlan.CenterlineCorridor corridor : corridors) {
            double halfWidth = corridor.getWidthMeters() / 2.0;
            List<Section> sections = gluedSections.get(corridor.getCenterlineWay());
            for (LineString part : findPartsAtEdge(corridor.getCenterlineWay(), inside, sections, centimeter)) {
                buffers.add(PolygonBreaker.createCorridor(part, halfWidth, scale));
                if (part.isClosed()) continue;
                for (LineString line : List.of(part, part.reverse())) {
                    sections.stream().flatMap(section -> Stream.of(section.line, section.line.reverse()))
                        .filter(section -> section.getCoordinateN(0).equals2D(line.getCoordinateN(0))
                            && section.getCoordinateN(1).equals2D(line.getCoordinateN(1)))
                        .findFirst().ifPresent(section -> ends.computeIfAbsent(line.getCoordinateN(0), k -> new ArrayList<>())
                            .add(new RoadEnd(line.getCoordinateN(1), section.getEndPoint().getCoordinate(), halfWidth)));
                }
            }
        }
        buffers.addAll(createBends(ends, scale));
        if (buffers.isEmpty()) return Result.NOT_GLUED;
        Geometry covered = OverlayNGRobust.union(buffers);
        for (UngluePlan.CenterlineCorridor corridor : corridors) {
            // Where a road meets itself at the edge, a corner of its corridor can be missing
            double halfWidth = corridor.getWidthMeters() / 2.0;
            for (Section section : gluedSections.get(corridor.getCenterlineWay())) {
                Geometry strip = PolygonBreaker.createCorridor(section.line, halfWidth, scale);
                if (!OverlayNGRobust.overlay(strip, covered, OverlayNG.DIFFERENCE).buffer(-centimeter).isEmpty()) {
                    buffers.add(strip);
                }
            }
        }

        List<Polygon> pieces = PolygonBreaker.extractPolygons(
            PolygonBreaker.subtract(inside, OverlayNGRobust.union(buffers), centimeter));
        if (pieces.isEmpty()) return Result.of(tr("Can''t unglue, the road covers all of it"));
        pieces.sort(Comparator.comparingDouble(Polygon::getArea).reversed());
        Polygon result = pieces.get(0);

        // The outline stays a single way, so everything else would be lost. Bits of up to
        // a square meter are left over where a road and an edge are almost parallel.
        double lost = pieces.stream().skip(1).mapToDouble(Polygon::getArea).sum()
            + GF.createPolygon(result.getExteriorRing().getCoordinates()).getArea() - result.getArea();
        if (lost * scale.east * scale.north > 1) return Result.of(tr("Can''t unglue, that would divide it"));

        if (source instanceof Relation rel) {
            String problem = findProblemWithHoles(rel, inside, result, centimeter);
            if (problem != null) return Result.of(problem);
        }

        // Stage 4: the new outline, in the same direction and from the same node as far as possible
        BreakPlan.ResultRing ring = PolygonBreaker.toResultRing(
            result.getExteriorRing().getCoordinates(), boundaryNodes, centimeter);
        if (ring.coordinates.size() < 4) return Result.of(tr("Can''t unglue, the road covers all of it"));
        if (ring.coordinates.size() > MultipolygonAnalyzer.MAX_WAY_NODES) {
            return Result.of(tr("Can''t unglue, its outline would have too many nodes"));
        }
        List<EastNorth> points = new ArrayList<>(ring.coordinates.subList(0, ring.coordinates.size() - 1));
        List<Node> reusedNodes = new ArrayList<>(ring.reusedNodes.subList(0, points.size()));
        if (Area.ofRingSigned(outerRing.getCoordinates()) > 0 != Area.ofRingSigned(result.getExteriorRing().getCoordinates()) > 0) {
            Collections.reverse(points);
            Collections.reverse(reusedNodes);
        }
        boundaryNodes.stream().mapToInt(reusedNodes::indexOf).filter(i -> i >= 0).findFirst().ifPresent(start -> {
            Collections.rotate(points, -start);
            Collections.rotate(reusedNodes, -start);
        });
        points.add(points.get(0));
        reusedNodes.add(reusedNodes.get(0));

        String desc = tr("{0} centerline(s) — clipped by half-width corridor buffer",
            corridors.size());
        return new Result(new UngluePlan(source, corridors, points, reusedNodes, desc), null);
    }

    /** Boundaries often follow a road on purpose, and moving a way moves everything that it is part of. */
    private static boolean isPartOfBoundary(Way outline, OsmPrimitive source) {
        return outline != source && outline.hasKey("boundary") || outline.getReferrers().stream().anyMatch(r -> r != source
            && r instanceof Relation && (r.hasTag("type", "boundary") || r.hasKey("boundary")));
    }

    /** Clearings must stay inside the outline. */
    private static String findProblemWithHoles(Relation rel, Geometry before, Geometry after, double centimeter) {
        List<Way> innerWays = rel.getMembers().stream()
            .filter(m -> m.isWay() && "inner".equals(m.getRole())).map(RelationMember::getWay).toList();
        if (innerWays.stream().anyMatch(w -> w.isIncomplete() || w.hasIncompleteNodes())) {
            return tr("Can''t unglue, it is not completely downloaded");
        }
        Geometry removed = GF.createMultiPolygon(PolygonBreaker.extractPolygons(
            PolygonBreaker.subtract(before, after, centimeter)).toArray(Polygon[]::new));
        List<WayChainBuilder.Ring> holes = PolygonBreaker.findHoles(innerWays);
        if (holes == null) return tr("Can''t unglue, its inner ways do not form closed rings");
        for (WayChainBuilder.Ring hole : holes) {
            Geometry area = PolygonBreaker.findArea(hole);
            if (area == null) return tr("Can''t unglue, one of its inner ways crosses itself");
            if (area.isEmpty()) continue;
            Geometry sticksOut = OverlayNGRobust.overlay(removed, area, OverlayNG.INTERSECTION);
            if (!sticksOut.buffer(-centimeter).isEmpty()) {
                return tr("Can''t unglue, one of its inner ways is too close to the road");
            }
        }
        return null;
    }

    /** A part of a centerline that runs along one edge of an area, from its node with one index to another. */
    private record Section(int from, int to, LineString line) { }

    /**
     * Where a road ends at a corner of the area.
     *
     * @param before    the point of the road before the corner
     * @param edgeEnd   the other end of the edge that the road runs along
     * @param halfWidth half the width of the road in meters
     */
    private record RoadEnd(Coordinate before, Coordinate edgeEnd, double halfWidth) { }

    /**
     * Returns what the bends cover where one way ends and another one goes on. Their corridors end square
     * to each way, so that the edge would go back to the road between them.
     */
    private static List<Geometry> createBends(Map<Coordinate, List<RoadEnd>> ends, MapScale scale) {
        List<Geometry> bends = new ArrayList<>();
        ends.forEach((point, roads) -> {
            for (int i = 0; i < roads.size(); i++) {
                for (int j = 0; j < i; j++) {
                    // Two roads along the same edge just end there
                    if (roads.get(i).edgeEnd.equals2D(roads.get(j).edgeEnd)) continue;
                    LineString bend = GF.createLineString(new Coordinate[] {roads.get(i).before, point, roads.get(j).before});
                    bends.add(PolygonBreaker.createCorridor(bend, Math.min(roads.get(i).halfWidth, roads.get(j).halfWidth), scale));
                }
            }
        });
        return bends;
    }

    /**
     * Returns the parts of a centerline that run along the edge of an area or outside of it. Where it
     * also runs through the area it is not glued to it, and cutting it out would divide the area.
     * A part goes on around bends, or the edge would go back to the road there.
     */
    private static List<LineString> findPartsAtEdge(Way centerline, Geometry area, List<Section> gluedSections,
                                                    double centimeter) {
        LineString line = GeometryUtils.wayToJtsLineString(centerline);
        if (line == null) return List.of();
        Geometry interior = area.buffer(-centimeter);
        if (interior.isEmpty()
            || OverlayNGRobust.overlay(line, interior, OverlayNG.INTERSECTION).getLength() < centimeter) return List.of(line);

        List<Coordinate> points = centerline.getNodes().stream().map(PolygonUngluer::toCoordinate).toList();
        int segments = points.size() - 1;
        boolean[] glued = new boolean[segments];
        for (Section section : gluedSections) {
            // Sections of a closed way can go on past its end
            for (int i = section.from; i < section.to; i++) glued[i % segments] = true;
        }
        List<List<Coordinate>> parts = new ArrayList<>();
        Set<List<Coordinate>> atEdge = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Coordinate> part = null;
        for (int i = 0; i < segments; i++) {
            Coordinate from = points.get(i);
            Coordinate to = points.get(i + 1);
            if (from.equals2D(to)) continue;
            for (Coordinate[] piece : glued[i] ? List.<Coordinate[]>of(new Coordinate[] {from, to})
                    : findPiecesOutside(from, to, interior, centimeter)) {
                if (part == null || !part.get(part.size() - 1).equals2D(piece[0])) {
                    part = new ArrayList<>(List.of(piece[0]));
                    parts.add(part);
                }
                part.add(piece[1]);
                if (glued[i]) atEdge.add(part);
            }
        }
        List<Coordinate> first = parts.isEmpty() ? null : parts.get(0);
        if (centerline.isClosed() && first != part && first.get(0).equals2D(points.get(0))
                && part.get(part.size() - 1).equals2D(points.get(0))) {
            part.addAll(first.subList(1, first.size()));
            if (atEdge.contains(first)) atEdge.add(part);
            parts.remove(0);
        }
        return parts.stream().filter(atEdge::contains)
            .map(p -> withoutStubs(GF.createLineString(p.toArray(Coordinate[]::new)), line, area, centimeter)).toList();
    }

    /** Returns the pieces of a straight line that are not inside an area, in the order and direction of the line. */
    private static List<Coordinate[]> findPiecesOutside(Coordinate from, Coordinate to, Geometry interior, double centimeter) {
        Geometry outside = OverlayNGRobust.overlay(GF.createLineString(new Coordinate[] {from, to}), interior, OverlayNG.DIFFERENCE);
        List<Coordinate[]> pieces = new ArrayList<>();
        for (int i = 0; i < outside.getNumGeometries(); i++) {
            Coordinate[] ends = outside.getGeometryN(i).getCoordinates();
            if (ends.length < 2) continue;
            Coordinate a = ends[0];
            Coordinate b = ends[ends.length - 1];
            if (a.distance(from) > b.distance(from)) {
                a = ends[ends.length - 1];
                b = ends[0];
            }
            // Exactly the ends of the line, so that the next one goes on there
            pieces.add(new Coordinate[] {a.distance(from) < centimeter / 100 ? from : a, b.distance(to) < centimeter / 100 ? to : b});
        }
        pieces.sort(Comparator.comparingDouble(piece -> piece[0].distance(from)));
        return pieces;
    }

    /**
     * Removes what is left of a road that comes from inside the area where it meets the edge. That is
     * hardly longer than a centimeter, but would decide the direction in which the corridor ends.
     */
    private static LineString withoutStubs(LineString part, LineString road, Geometry area, double centimeter) {
        Set<Coordinate> roadPoints = new HashSet<>(List.of(road.getCoordinates()));
        List<Coordinate> points = new ArrayList<>(List.of(part.getCoordinates()));
        for (int end = 0; end < 2; end++) {
            if (points.size() > 2 && !roadPoints.contains(points.get(0)) && roadPoints.contains(points.get(1))
                    && area.getBoundary().distance(GF.createPoint(points.get(1))) < centimeter / 10
                    && area.getBoundary().distance(GF.createPoint(points.get(0))) > centimeter / 2
                    && area.contains(GF.createPoint(points.get(0)))) {
                points.remove(0);
            }
            Collections.reverse(points);
        }
        return GF.createLineString(points.toArray(Coordinate[]::new));
    }

    // -----------------------------------------------------------------------
    // Glued segment detection
    // -----------------------------------------------------------------------

    /** Returns the centerline ways that each node belongs to, except for those that are part of the area. */
    private static Map<Node, Set<Way>> findCenterlines(List<Node> nodes, Set<Way> areaWays,
                                                       List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        Map<Node, Set<Way>> result = new HashMap<>();
        for (Node node : nodes) {
            result.computeIfAbsent(node, n -> n.getReferrers().stream()
                .filter(Way.class::isInstance).map(Way.class::cast)
                .filter(w -> !areaWays.contains(w) && !w.isDeleted() && !w.isIncomplete() && isCenterlineWay(w, tagWidths))
                .collect(Collectors.toCollection(LinkedHashSet::new)));
        }
        return result;
    }

    /**
     * Returns the centerline ways that share 2+ consecutive boundary nodes with the area. Centerlines
     * that only touch at a single node (e.g., a T-junction road) are excluded.
     */
    private static Set<Way> findGluedWays(Set<Edge> edges, Map<Node, Set<Way>> nodeCenterlines) {
        Set<Way> result = new LinkedHashSet<>();
        for (Edge edge : edges) {
            for (Way w : nodeCenterlines.get(edge.a)) {
                if (nodeCenterlines.get(edge.b).contains(w)) result.add(w);
            }
        }
        return result;
    }

    /**
     * Returns the sections of a centerline that run along an edge of the area. It can have more nodes there
     * than the outline and leave the edge a little, but if it takes a detour it is not glued to that edge.
     */
    private static List<Section> findGluedSections(Set<Edge> edges, Way centerline, double halfWidthMeters,
                                                      MapScale scale) {
        List<Node> roadNodes = new ArrayList<>(centerline.getNodes());
        if (centerline.isClosed()) roadNodes.addAll(centerline.getNodes().subList(1, centerline.getNodesCount()));
        Map<Node, List<Integer>> positions = new HashMap<>();
        for (int i = 0; i < roadNodes.size(); i++) {
            positions.computeIfAbsent(roadNodes.get(i), k -> new ArrayList<>()).add(i);
        }

        List<Section> sections = new ArrayList<>();
        for (Edge edge : edges) {
            Geometry edgeOnGround = scale.toGround(
                GF.createLineString(new Coordinate[] {toCoordinate(edge.a), toCoordinate(edge.b)}));
            Section shortest = null;
            for (int from : positions.getOrDefault(edge.a, List.of())) {
                for (int to : positions.getOrDefault(edge.b, List.of())) {
                    LineString section = GF.createLineString(roadNodes.subList(Math.min(from, to), Math.max(from, to) + 1)
                        .stream().map(PolygonUngluer::toCoordinate).toArray(Coordinate[]::new));
                    if ((shortest == null || section.getLength() < shortest.line.getLength())
                            && Stream.of(scale.toGround(section).getCoordinates())
                                .allMatch(c -> GF.createPoint(c).distance(edgeOnGround) <= halfWidthMeters)) {
                        shortest = new Section(Math.min(from, to), Math.max(from, to), section);
                    }
                }
            }
            if (shortest != null) sections.add(shortest);
        }
        return sections;
    }

    private static Coordinate toCoordinate(Node n) {
        return new Coordinate(n.getEastNorth().east(), n.getEastNorth().north());
    }

    // -----------------------------------------------------------------------
    // Centerline detection
    // -----------------------------------------------------------------------

    static boolean isCenterlineWay(Way w) {
        return isCenterlineWay(w, MultipolyGonePreferences.getBreakTagWidths());
    }

    /**
     * Determines whether a way is the middle of a road, waterway and so on, going by the configured keys
     * and tag filters. The outline of a square or platform is not.
     */
    private static boolean isCenterlineWay(Way w, List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        if (PolygonBreaker.isArea(w)) return false;
        for (String key : getCenterlineKeys()) {
            if (w.hasKey(key)) return true;
        }
        // Also match configured break-tag filters (captures things like aeroway=taxiway, etc.)
        for (MultipolyGonePreferences.BreakTagWidth tw : tagWidths) {
            if (tw.matches(w)) return true;
        }
        return false;
    }

    // -----------------------------------------------------------------------
    // Width determination
    // -----------------------------------------------------------------------

    /**
     * Determines the width of a centerline way, reusing PolygonBreaker's logic.
     */
    private static double getWayWidth(Way w, List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        // 1. Explicit "width" tag
        double width = PolygonBreaker.parseWidthTag(w.get("width"));
        if (width > 0) return width;

        // 2. Empirical median width from highway type + lane count
        width = PolygonBreaker.estimateWidthFromHighwayType(w);
        if (width > 0) return width;

        // 3. Flat lanes estimate (non-highway centerlines with lane tags)
        width = PolygonBreaker.estimateWidthFromLanes(w);
        if (width > 0) return width;

        // 4. Best matching tag filter
        double filterWidth = 0;
        for (MultipolyGonePreferences.BreakTagWidth tw : tagWidths) {
            if (tw.matches(w)) {
                filterWidth = Math.max(filterWidth, tw.widthMeters);
            }
        }
        if (filterWidth > 0) return filterWidth;

        // 5. Default
        return 3.5;
    }
}
