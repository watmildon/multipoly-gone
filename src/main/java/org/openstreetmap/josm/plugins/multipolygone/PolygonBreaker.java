package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;
import static org.openstreetmap.josm.tools.I18n.trn;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.CoordinateArrays;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.MultiPolygon;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.TopologyException;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.noding.snap.SnappingNoder;
import org.locationtech.jts.operation.buffer.BufferOp;
import org.locationtech.jts.operation.buffer.BufferParameters;
import org.locationtech.jts.operation.overlayng.OverlayNG;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.simplify.TopologyPreservingSimplifier;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.osm.BBox;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.tools.Logging;

/**
 * Analyzes a selected polygon and finds intersecting roads that can split it.
 * Uses JTS polygon boolean operations (buffer + difference) to compute the split.
 */
class PolygonBreaker {

    private static final GeometryFactory GF = new GeometryFactory();

    /** Smaller pieces are left out. */
    private static final int MIN_PIECE_SQUARE_METERS = 10;

    /** A plan, or what keeps us from breaking up the area, or neither if no road divides it. */
    private record Result(BreakPlan plan, String problem) {
        static final Result NOTHING = new Result(null, null);

        static Result of(String problem) {
            return new Result(null, problem);
        }
    }

    /**
     * Analyzes whether the given primitive (closed way or multipolygon relation)
     * can be split by intersecting roads.
     *
     * <p>Also returns null if the polygon, or any road touching it, is missing nodes
     * (issue #33). A way can be complete and still refer to nodes that were never
     * downloaded, which leaves gaps we cannot safely cut along.
     *
     * <p>Also returns null if the tags of its outline are unclear, see {@link #findUnclearOutlineTags},
     * or if the area belongs to a relation, see {@link #findParent}. If that is
     * not known yet there can be a plan, but {@link PolygonBreakFixer} does not carry it out.
     *
     * @return a BreakPlan, or null if no splitting is possible
     */
    static BreakPlan analyze(OsmPrimitive selected, DataSet ds) {
        return findUnclearOutlineTags(selected).isEmpty() ? findPlan(selected, ds).plan : null;
    }

    /** Returns why the pieces would be no good, or null if it is something else or there is a plan. */
    static String whyNoGoodPieces(OsmPrimitive selected, DataSet ds) {
        return findPlan(selected, ds).problem;
    }

    /** Returns true if the outline crosses itself, so that it is not clear what area it is. */
    static boolean isOutlineOdd(OsmPrimitive area) {
        Way outline = findOutline(area);
        if (outline == null || !outline.isClosed() || outline.hasIncompleteNodes()) return false;
        Polygon polygon = wayToJtsPolygon(outline);
        return polygon != null && findArea(polygon) == null;
    }

    /**
     * Returns the area inside a ring, or null if the ring crosses itself. The ring may touch itself,
     * go somewhere and straight back, or have a node twice in a row. The area is empty if the whole ring
     * just goes there and back.
     */
    static Geometry findArea(Polygon polygon) {
        if (polygon.isValid()) return polygon;
        Geometry area = GeometryFixer.fix(polygon);
        // Loops in opposite directions cancel each other out in the area of the polygon, others count twice
        if (area.getArea() == 0) return GF.createPolygon();
        return Math.abs(polygon.getArea() / area.getArea() - 1) < 1e-4 ? area : null;
    }

    /** Returns true if the edge of a hole crosses itself, so that it is not clear what area the hole is. */
    static boolean isHoleOdd(List<WayChainBuilder.Ring> holes) {
        return holes.stream().anyMatch(hole -> findArea(hole) == null);
    }

    static Geometry findArea(WayChainBuilder.Ring hole) {
        return hole.getNodes().size() < 4 ? GF.createPolygon() : findArea(GeometryUtils.nodesToJtsPolygon(hole.getNodes()));
    }

    /** Finds a plan without looking at the tags. */
    private static Result findPlan(OsmPrimitive selected, DataSet ds) {
        try {
            return findPlanOrFail(selected, ds);
        } catch (TopologyException e) {
            Logging.info("Multipoly-Gone: no break plan for {0}: {1}", selected.getUniqueId(), e.getMessage());
            return Result.NOTHING;
        }
    }

    private static Result findPlanOrFail(OsmPrimitive selected, DataSet ds) {
        if (findParent(selected) != null) return Result.NOTHING;
        if (selected instanceof Way way) {
            if (way.isIncomplete() || way.isDeleted() || way.hasIncompleteNodes()) return Result.NOTHING;
            if (!way.isClosed() || way.getNodesCount() < 4) return Result.NOTHING;
            return analyzeClosedWay(way, way, ds, List.of());
        } else if (selected instanceof Relation rel) {
            return analyzeMultipolygon(rel, ds);
        }
        return Result.NOTHING;
    }

    /**
     * Breaking an area deletes it, so it must not belong to a relation: that would lose a member.
     *
     * @return a relation that the area belongs to, as far as is known, or null
     */
    static Relation findParent(OsmPrimitive area) {
        return area.getReferrers().stream()
            .filter(r -> r instanceof Relation && !r.isDeleted())
            .map(Relation.class::cast)
            .findFirst().orElse(null);
    }

    /**
     * Keys that say what something is, unlike keys that describe it further, such as name or access.
     * Mostly the primary features on the OSM wiki.
     */
    private static final Set<String> FEATURE_KEYS = Set.of(
        "aerialway", "aeroway", "amenity", "barrier", "boundary", "building", "craft", "emergency",
        "geological", "golf", "healthcare", "highway", "historic", "landcover", "landuse", "leisure",
        "man_made", "military", "natural", "office", "place", "playground", "power", "public_transport",
        "railway", "shop", "telecom", "tourism", "water", "waterway");

    /** Returns the way that is the outline of the area, or null if there is not exactly one. */
    static Way findOutline(OsmPrimitive area) {
        if (area instanceof Way way) return way;
        if (!(area instanceof Relation rel)) return null;
        List<Way> outerWays = rel.getMembers().stream()
            .filter(m -> m.isWay() && ("outer".equals(m.getRole()) || m.getRole().isEmpty()))
            .map(RelationMember::getWay).toList();
        return outerWays.size() == 1 ? outerWays.get(0) : null;
    }

    /** Returns the tags of keys that say what something is. */
    private static Map<String, String> getFeatureTags(OsmPrimitive p) {
        Map<String, String> tags = new TreeMap<>(p.getKeys());
        tags.entrySet().removeIf(tag -> !FEATURE_KEYS.contains(tag.getKey()) || "no".equals(tag.getValue()));
        // water=* says which kind of natural=water it is
        if (tags.containsKey("natural")) tags.remove("water");
        return tags;
    }

    /** Returns the tags that matter, so without type=* and the likes of source=*. */
    private static Map<String, String> getSignificantTags(OsmPrimitive p, OsmPrimitive area) {
        Map<String, String> tags = new TreeMap<>(p.getKeys());
        tags.keySet().removeAll(getInsignificantTags(area));
        tags.remove("type");
        return tags;
    }

    static Set<String> getInsignificantTags(OsmPrimitive area) {
        return "boundary".equals(area.get("type"))
            ? MultipolygonFixer.getInsignificantTagsForBoundary()
            : MultipolygonFixer.getInsignificantTagsForMultipolygon();
    }

    /**
     * Returns true if the outline is tagged as the same thing as the relation, or instead of it,
     * so that all of its tags are about the area.
     */
    private static boolean isOutlineTaggedAsArea(Relation rel, Way outline) {
        Map<String, String> features = getFeatureTags(outline);
        return !features.isEmpty() && rel.getKeys().entrySet().containsAll(features.entrySet())
            || getSignificantTags(rel, rel).isEmpty();
    }

    /**
     * Finds tags on a closed way, or on the outline of a multipolygon, that a human has to look at
     * before the area can be broken up (issue #41): if the way is several things at once, we cannot tell
     * which of them the pieces should be, or which of them its other tags belong to. If an outline is
     * the same thing as the multipolygon, the two must not contradict each other.
     */
    static Map<String, String> findUnclearOutlineTags(OsmPrimitive area) {
        Way outline = findOutline(area);
        if (outline == null) return Map.of();

        Map<String, String> features = getFeatureTags(outline);
        if (!(area instanceof Relation rel)) return features.size() > 1 ? features : Map.of();
        if (features.size() > 1 && !rel.getKeys().entrySet().containsAll(features.entrySet())) return features;
        if (!isOutlineTaggedAsArea(rel, outline)) return Map.of();
        Map<String, String> contradictions = getSignificantTags(outline, area);
        contradictions.entrySet().removeIf(tag -> !rel.hasKey(tag.getKey()) || rel.hasTag(tag.getKey(), tag.getValue()));
        return contradictions;
    }

    /** Returns true if the area could be broken up, if it were not for the tags of its outline. */
    static boolean isOnlyStoppedByTags(OsmPrimitive area, DataSet ds) {
        return !findUnclearOutlineTags(area).isEmpty() && findPlan(area, ds).plan != null;
    }

    /**
     * Returns the tags for the pieces: those of the area, without type=* and source=*. If the outline of a
     * multipolygon is tagged as the same thing, the pieces get its other tags as well.
     */
    static Map<String, String> getPieceTags(OsmPrimitive area) {
        Map<String, String> tags = new HashMap<>(area.getKeys());
        tags.remove("type");
        if (area instanceof Relation rel && isOutlineTaggedAsArea(rel, findOutline(rel))) {
            tags.putAll(getSignificantTags(findOutline(rel), area));
        }
        tags.remove(MultipolygonFixer.SOURCE);
        return tags;
    }

    private static Result analyzeMultipolygon(Relation rel, DataSet ds) {
        String type = rel.get("type");
        if (!"multipolygon".equals(type) && !"boundary".equals(type)) return Result.NOTHING;
        if (rel.hasIncompleteMembers()) return Result.NOTHING;

        // Find outer way(s) and inner way(s)
        List<Way> outerWays = new ArrayList<>();
        List<Way> innerWays = new ArrayList<>();

        for (RelationMember m : rel.getMembers()) {
            if (!(m.getMember() instanceof Way w)) continue;
            if (w.isDeleted() || w.isIncomplete() || w.hasIncompleteNodes()
                || w.getNodesCount() < 2) return Result.NOTHING;
            String role = m.getRole();
            if ("outer".equals(role) || role.isEmpty()) {
                outerWays.add(w);
            } else if ("inner".equals(role)) {
                innerWays.add(w);
            }
        }

        if (outerWays.isEmpty()) return Result.NOTHING;

        // For now, handle single closed outer way only
        if (outerWays.size() != 1 || !outerWays.get(0).isClosed()) return Result.NOTHING;

        return analyzeClosedWay(outerWays.get(0), rel, ds, innerWays);
    }

    /**
     * Core analysis: finds roads crossing the polygon, buffers them,
     * computes the difference, and builds a BreakPlan.
     *
     * @param polygonWay the closed outer way defining the polygon boundary
     * @param source     the original primitive (Way or Relation) for the plan
     * @param ds         the dataset to search for roads
     * @param innerWays  inner ways (for multipolygons), can be empty
     */
    private static Result analyzeClosedWay(Way polygonWay, OsmPrimitive source,
                                               DataSet ds, List<Way> innerWays) {
        // 1. Convert polygon to JTS
        Polygon outerRing = wayToJtsPolygon(polygonWay);
        Geometry jtsPolygon = outerRing == null ? null : findArea(outerRing);
        if (jtsPolygon == null) return Result.NOTHING;

        // Without knowing where the holes are, we cannot tell what the pieces should cover
        List<WayChainBuilder.Ring> holes = findHoles(innerWays);
        if (holes == null) return Result.NOTHING;
        Map<WayChainBuilder.Ring, Geometry> holeAreas = new LinkedHashMap<>();
        for (WayChainBuilder.Ring hole : holes) {
            Geometry area = findArea(hole);
            if (area == null) return Result.NOTHING;
            holeAreas.put(hole, area);
        }

        // 2. Find and chain crossing roads
        Set<Way> excludeWays = new HashSet<>();
        if (source instanceof Relation rel) {
            for (RelationMember m : rel.getMembers()) {
                if (m.getMember() instanceof Way w) excludeWays.add(w);
            }
        } else {
            excludeWays.add(polygonWay);
        }

        // 3. Get configured tag filters from preferences
        List<MultipolyGonePreferences.BreakTagWidth> tagWidths =
            MultipolyGonePreferences.getBreakTagWidths();

        List<RoadChain> roadChains = findAndChainRoads(polygonWay, jtsPolygon, ds, excludeWays, tagWidths);
        if (roadChains.isEmpty()) return Result.NOTHING;
        for (RoadChain chain : roadChains) {
            if (chain.sourceWays.stream().anyMatch(Way::hasIncompleteNodes)) return Result.NOTHING;
        }

        // 4. Buffer each road chain and build corridors
        MapScale scale = MapScale.near(polygonWay);

        List<Geometry> corridorGeometries = new ArrayList<>();
        List<BreakPlan.RoadCorridor> corridors = new ArrayList<>();
        Map<Node, List<RoadEnd>> ends = new LinkedHashMap<>();

        for (RoadChain chain : roadChains) {
            double width = getChainWidth(chain, tagWidths);

            org.locationtech.jts.geom.LineString jtsLine = chainToJtsLineString(chain);
            if (jtsLine == null) continue;

            Geometry corridor = createCorridor(jtsLine, width / 2.0, scale);

            if (!corridor.isEmpty()) {
                corridorGeometries.add(corridor);
                corridors.add(new BreakPlan.RoadCorridor(chain.sourceWays, width));
                List<Coordinate> points = List.of(CoordinateArrays.removeRepeatedPoints(jtsLine.getCoordinates()));
                if (points.size() > 1 && !jtsLine.isClosed()) {
                    addRoadEnd(ends, chain.nodes.get(0), points.get(1), width / 2);
                    addRoadEnd(ends, chain.nodes.get(chain.nodes.size() - 1), points.get(points.size() - 2), width / 2);
                }
            }
        }
        addRoadsThatGoOnOutside(ends, roadChains, excludeWays, tagWidths);
        corridorGeometries.addAll(createBends(ends, scale));

        if (corridorGeometries.isEmpty()) return Result.NOTHING;

        // 5. Union all corridors, and the holes: roads and holes together can divide the polygon
        double centimeter = scale.toUnits(0.01);
        Geometry difference;
        try {
            List<Geometry> toRemove = new ArrayList<>(corridorGeometries);
            toRemove.addAll(holeAreas.values());

            // 6. Compute difference
            difference = subtract(jtsPolygon, OverlayNGRobust.union(toRemove), centimeter);
        } catch (Exception e) {
            Logging.warn("Multipoly-Gone: JTS difference failed: " + e.getMessage());
            return Result.NOTHING;
        }

        if (difference.isEmpty()) return Result.NOTHING;

        // 7. Extract result polygons
        List<Polygon> resultJtsPolygons = extractPolygons(difference);
        // Where a road meets a corner of the area or of a hole, rounding can leave specks
        resultJtsPolygons.removeIf(piece -> piece.getArea() < centimeter * centimeter);
        if (resultJtsPolygons.size() <= jtsPolygon.getNumGeometries()) return Result.NOTHING; // no actual split

        // Bits between a road and the edge, or between two roads, are no use to anyone
        Predicate<Polygon> isTiny = piece -> piece.getArea() * scale.east * scale.north < MIN_PIECE_SQUARE_METERS;
        resultJtsPolygons.removeIf(isTiny);
        if (resultJtsPolygons.size() <= extractPolygons(jtsPolygon).stream().filter(isTiny.negate()).count()) {
            return Result.of(tr("No plan: that would only cut off pieces smaller than {0} m\u00b2",
                MIN_PIECE_SQUARE_METERS));
        }

        // 8. Convert to BreakPlan with node reuse and arc simplification
        List<Node> originalNodes = new ArrayList<>(polygonWay.getNodes());
        holes.forEach(hole -> originalNodes.addAll(hole.getNodes()));
        List<BreakPlan.ResultPolygon> resultPolygons = new ArrayList<>();
        Set<WayChainBuilder.Ring> cutHoles = new LinkedHashSet<>(holes);

        // An outline that touches itself can go around a gap, which has no inner way
        List<Polygon> outlineGaps = extractPolygons(jtsPolygon).stream()
            .flatMap(p -> IntStream.range(0, p.getNumInteriorRing()).mapToObj(p::getInteriorRingN))
            .map(ring -> GF.createPolygon(ring.getCoordinates())).toList();

        for (Polygon resultPoly : resultJtsPolygons) {
            // Roads can enclose another piece, for example a loop. Other gaps in a piece are one or
            // more of the original holes, or a road that ends within the piece, which does not matter.
            Geometry area = GF.createPolygon(resultPoly.getExteriorRing().getCoordinates());
            List<BreakPlan.ResultRing> newInnerRings = new ArrayList<>();
            for (int i = 0; i < resultPoly.getNumInteriorRing(); i++) {
                Coordinate[] ring = resultPoly.getInteriorRingN(i).getCoordinates();
                Polygon enclosed = GF.createPolygon(ring);
                if (Stream.concat(resultJtsPolygons.stream(), outlineGaps.stream())
                        .anyMatch(p -> p != resultPoly && enclosed.contains(p.getInteriorPoint()))) {
                    newInnerRings.add(toResultRing(ring, originalNodes, centimeter));
                    area = OverlayNGRobust.overlay(area, enclosed, OverlayNG.DIFFERENCE);
                }
            }

            List<Way> keptInnerWays = new ArrayList<>();
            for (WayChainBuilder.Ring hole : holes) {
                if (!holeAreas.get(hole).isEmpty() && area.contains(holeAreas.get(hole).getInteriorPoint())) {
                    keptInnerWays.addAll(hole.getSourceWays());
                    cutHoles.remove(hole);
                }
            }

            resultPolygons.add(new BreakPlan.ResultPolygon(
                toResultRing(resultPoly.getExteriorRing().getCoordinates(), originalNodes, centimeter),
                keptInnerWays, newInnerRings));
        }

        if (resultPolygons.stream().flatMap(piece -> Stream.concat(Stream.of(piece), piece.newInnerRings.stream()))
                .anyMatch(ring -> ring.coordinates.size() > MultipolygonAnalyzer.MAX_WAY_NODES)) {
            return Result.of(tr("No plan: the result would have too many nodes"));
        }

        // 9. Validate
        List<org.locationtech.jts.geom.LineString> roadLineStrings = new ArrayList<>();
        for (RoadChain chain : roadChains) {
            org.locationtech.jts.geom.LineString ls = chainToJtsLineString(chain);
            if (ls != null) roadLineStrings.add(ls);
        }

        if (!validate(resultJtsPolygons, roadLineStrings, centimeter * 100)) {
            Logging.info("Multipoly-Gone: break validation failed");
            return Result.NOTHING;
        }

        // 10. Build description
        String desc = trn("Breaks into {0} piece", "Breaks into {0} pieces", resultPolygons.size(), resultPolygons.size());

        return new Result(new BreakPlan(source, corridors, resultPolygons,
            innerWays, cutHoles.stream().flatMap(hole -> hole.getSourceWays().stream()).toList(), desc), null);
    }

    /**
     * Where a road ends.
     *
     * @param before    the point of the road before its end
     * @param halfWidth half the width of the road in meters
     */
    private record RoadEnd(Coordinate before, double halfWidth) { }

    private static void addRoadEnd(Map<Node, List<RoadEnd>> ends, Node node, Coordinate before, double halfWidth) {
        ends.computeIfAbsent(node, k -> new ArrayList<>()).add(new RoadEnd(before, halfWidth));
    }

    /** A road can end right beside the area, where another one goes on that does not touch the area. */
    private static void addRoadsThatGoOnOutside(Map<Node, List<RoadEnd>> ends, List<RoadChain> chains, Set<Way> excludeWays,
                                                List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        Set<Way> known = new HashSet<>(excludeWays);
        chains.forEach(chain -> known.addAll(chain.sourceWays));
        ends.forEach((node, roads) -> {
            for (Way w : node.getParentWays()) {
                if (known.contains(w) || w.isDeleted() || w.hasIncompleteNodes()
                    || !matchesAnyTagFilter(w, tagWidths) || isArea(w)) continue;
                double halfWidth = getChainWidth(new RoadChain(List.of(w), w.getNodes()), tagWidths) / 2;
                for (Node next : w.getNeighbours(node)) {
                    roads.add(new RoadEnd(toCoordinate(next), halfWidth));
                }
            }
        });
    }

    private static Coordinate toCoordinate(Node n) {
        return new Coordinate(n.getEastNorth().east(), n.getEastNorth().north());
    }

    /**
     * Returns what the bends cover where roads end at a junction. Each of their corridors ends square, so
     * that on the outer side a piece could reach into the junction between them.
     */
    private static List<Geometry> createBends(Map<Node, List<RoadEnd>> ends, MapScale scale) {
        List<Geometry> bends = new ArrayList<>();
        ends.forEach((node, roads) -> {
            Coordinate point = toCoordinate(node);
            for (int i = 0; i < roads.size(); i++) {
                for (int j = 0; j < i; j++) {
                    org.locationtech.jts.geom.LineString bend = GF.createLineString(
                        new Coordinate[] {roads.get(i).before, point, roads.get(j).before});
                    // Two roads in the same direction just end here
                    if (!bend.isSimple()) continue;
                    bends.add(createCorridor(bend, Math.min(roads.get(i).halfWidth, roads.get(j).halfWidth), scale));
                }
            }
        });
        return bends;
    }

    /** Returns the closed rings that the inner ways form, or null if they do not. */
    static List<WayChainBuilder.Ring> findHoles(List<Way> innerWays) {
        return innerWays.isEmpty() ? List.of() : FixVerifier.buildRings(innerWays).orElse(null);
    }

    /**
     * Subtracts one area from another. Points and lines up to a centimeter apart count as touching: OSM
     * does not store positions any more precisely, and a road that ends at the edge of a hole has to
     * reach it in spite of rounding.
     */
    static Geometry subtract(Geometry area, Geometry toRemove, double centimeter) {
        try {
            return OverlayNG.overlay(area, toRemove, OverlayNG.DIFFERENCE, new SnappingNoder(centimeter));
        } catch (TopologyException e) {
            return OverlayNGRobust.overlay(area, toRemove, OverlayNG.DIFFERENCE);
        }
    }

    /** Rounding can give the same point twice in a row, which counts only once. */
    static BreakPlan.ResultRing toResultRing(Coordinate[] coords, List<Node> originalNodes,
                                               double tolerance) {
        List<EastNorth> points = new ArrayList<>();
        List<Node> reusedNodes = new ArrayList<>();
        for (int i = 0; i < coords.length - 1; i++) {
            EastNorth en = new EastNorth(coords[i].x, coords[i].y);
            Node node = findMatchingNode(en, originalNodes, tolerance);
            int last = points.size() - 1;
            if (last >= 0 && isSamePoint(en, node, points.get(last), reusedNodes.get(last))) continue;
            points.add(en);
            // Where a piece is very narrow, both sides can be close to the same node
            boolean usedBefore = node != null && reusedNodes.contains(node)
                && !(i == coords.length - 2 && node == reusedNodes.get(0));
            reusedNodes.add(usedBefore ? null : node);
        }
        int last = points.size() - 1;
        if (last > 0 && isSamePoint(points.get(0), reusedNodes.get(0), points.get(last), reusedNodes.get(last))) {
            points.remove(last);
            reusedNodes.remove(last);
        }
        points.add(points.get(0));
        reusedNodes.add(reusedNodes.get(0));
        return new BreakPlan.ResultRing(points, reusedNodes);
    }

    private static boolean isSamePoint(EastNorth a, Node nodeA, EastNorth b, Node nodeB) {
        return nodeA != null && nodeA == nodeB || isSamePoint(a, b);
    }

    // -----------------------------------------------------------------------
    // Road discovery and chaining
    // -----------------------------------------------------------------------

    /** A chain of connected road ways forming a logical road. */
    private static class RoadChain {
        final List<Way> sourceWays;
        final List<Node> nodes; // ordered nodes of the full chain

        RoadChain(List<Way> sourceWays, List<Node> nodes) {
            this.sourceWays = sourceWays;
            this.nodes = nodes;
        }
    }

    /**
     * Finds highway ways that cross or lie inside the polygon and chains
     * connected ways into logical road polylines.
     */
    private static List<RoadChain> findAndChainRoads(Way polygonWay, Geometry jtsPolygon,
                                                      DataSet ds, Set<Way> excludeWays,
                                                      List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        BBox bbox = polygonWay.getBBox();

        PreparedGeometry polygon = PreparedGeometryFactory.prepare(jtsPolygon);

        // Find candidate ways matching any configured tag filter
        List<Way> candidates = new ArrayList<>();
        for (Way w : ds.searchWays(bbox)) {
            if (w.isDeleted() || w.getNodesCount() < 2) continue;
            if (!matchesAnyTagFilter(w, tagWidths) || isArea(w)) continue;
            if (excludeWays.contains(w)) continue;
            // Don't skip closed highway ways — internal ring roads need to be
            // included as dividers (they create cutouts inside the polygon)

            // Check if any segment actually intersects or is inside the polygon
            if (wayIntersectsOrInsidePolygon(w, polygon)) {
                candidates.add(w);
            }
        }

        if (candidates.isEmpty()) return Collections.emptyList();

        // Chain connected ways by shared endpoints
        return chainWays(candidates);
    }

    /**
     * Chains ways sharing endpoints into logical road polylines.
     * Only chains through degree-2 junctions (exactly 2 ways share an endpoint).
     * Junctions with 3+ ways (T-junctions, crossroads) break the chain.
     */
    private static List<RoadChain> chainWays(List<Way> ways) {
        if (ways.size() == 1) {
            Way w = ways.get(0);
            return List.of(new RoadChain(List.of(w), w.getNodes()));
        }

        // Build adjacency: node → list of ways that have that node as an endpoint
        Map<Node, List<Way>> endpointIndex = new HashMap<>();
        for (Way w : ways) {
            Node first = w.firstNode();
            Node last = w.lastNode();
            endpointIndex.computeIfAbsent(first, k -> new ArrayList<>()).add(w);
            if (first != last) {
                endpointIndex.computeIfAbsent(last, k -> new ArrayList<>()).add(w);
            }
        }

        // Find which nodes are simple continuations (exactly 2 ways meet)
        // vs junctions (3+ ways meet)
        Set<Node> junctionNodes = new HashSet<>();
        for (Map.Entry<Node, List<Way>> entry : endpointIndex.entrySet()) {
            if (entry.getValue().size() > 2) {
                junctionNodes.add(entry.getKey());
            }
        }

        // Trace chains: only follow through degree-2 connections
        Set<Way> visited = new HashSet<>();
        List<RoadChain> chains = new ArrayList<>();

        for (Way startWay : ways) {
            if (visited.contains(startWay)) continue;

            // Walk forward from startWay, chaining through degree-2 junctions only
            LinkedList<Way> chainWays = new LinkedList<>();
            chainWays.add(startWay);
            visited.add(startWay);

            // Extend forward from last node
            extendChain(chainWays, true, endpointIndex, junctionNodes, visited);
            // Extend backward from first node
            extendChain(chainWays, false, endpointIndex, junctionNodes, visited);

            // Build ordered node list from chain
            List<Node> orderedNodes = buildOrderedNodes(chainWays);
            if (orderedNodes.size() >= 2) {
                chains.add(new RoadChain(new ArrayList<>(chainWays), orderedNodes));
            }
        }

        return chains;
    }

    /**
     * Extends a chain of ways forward or backward through degree-2 junctions.
     */
    private static void extendChain(LinkedList<Way> chain, boolean forward,
                                     Map<Node, List<Way>> endpointIndex,
                                     Set<Node> junctionNodes, Set<Way> visited) {
        while (true) {
            Way tip = forward ? chain.getLast() : chain.getFirst();
            Node endpoint = forward ? tip.lastNode() : tip.firstNode();

            // Stop at junctions
            if (junctionNodes.contains(endpoint)) break;

            // Find the unvisited way at this endpoint
            List<Way> connected = endpointIndex.getOrDefault(endpoint, Collections.emptyList());
            Way next = null;
            for (Way w : connected) {
                if (!visited.contains(w)) {
                    next = w;
                    break;
                }
            }
            if (next == null) break;

            visited.add(next);
            if (forward) {
                chain.addLast(next);
            } else {
                chain.addFirst(next);
            }
        }
    }

    /**
     * Builds an ordered node list from a chain of ways, handling direction flips.
     */
    private static List<Node> buildOrderedNodes(List<Way> chain) {
        if (chain.size() == 1) {
            return new ArrayList<>(chain.get(0).getNodes());
        }

        List<Node> result = new ArrayList<>();

        for (int i = 0; i < chain.size(); i++) {
            Way w = chain.get(i);
            List<Node> wayNodes = w.getNodes();

            if (i == 0) {
                // Determine direction from connection to next way
                Way next = chain.get(1);
                Node sharedNode = findSharedEndpoint(w, next);
                if (sharedNode != null && sharedNode.equals(w.firstNode())) {
                    // Need to reverse this way
                    List<Node> reversed = new ArrayList<>(wayNodes);
                    Collections.reverse(reversed);
                    wayNodes = reversed;
                }
                result.addAll(wayNodes);
            } else {
                // Connect to previous: shared node should match result's last node
                Node lastResult = result.get(result.size() - 1);
                if (w.firstNode().equals(lastResult)) {
                    // Same direction: skip first node (it's the shared one)
                    for (int j = 1; j < wayNodes.size(); j++) {
                        result.add(wayNodes.get(j));
                    }
                } else if (w.lastNode().equals(lastResult)) {
                    // Reversed: walk backward, skip last node
                    for (int j = wayNodes.size() - 2; j >= 0; j--) {
                        result.add(wayNodes.get(j));
                    }
                } else {
                    // No shared node — shouldn't happen in a valid chain
                    result.addAll(wayNodes);
                }
            }
        }

        return result;
    }

    /** Finds the shared endpoint node between two ways, or null. */
    private static Node findSharedEndpoint(Way a, Way b) {
        if (a.firstNode().equals(b.firstNode()) || a.firstNode().equals(b.lastNode()))
            return a.firstNode();
        if (a.lastNode().equals(b.firstNode()) || a.lastNode().equals(b.lastNode()))
            return a.lastNode();
        return null;
    }

    // -----------------------------------------------------------------------
    // JTS conversion
    // -----------------------------------------------------------------------

    /** Converts a closed OSM Way to a JTS Polygon. Delegates to GeometryUtils. */
    private static Polygon wayToJtsPolygon(Way way) {
        return GeometryUtils.wayToJtsPolygon(way);
    }

    /** Converts a RoadChain to a JTS LineString. */
    private static org.locationtech.jts.geom.LineString chainToJtsLineString(RoadChain chain) {
        if (chain.nodes.size() < 2) return null;

        Coordinate[] coords = new Coordinate[chain.nodes.size()];
        for (int i = 0; i < chain.nodes.size(); i++) {
            EastNorth en = chain.nodes.get(i).getEastNorth();
            coords[i] = new Coordinate(en.east(), en.north());
        }

        try {
            return GF.createLineString(coords);
        } catch (Exception e) {
            return null;
        }
    }

    // -----------------------------------------------------------------------
    // Geometry helpers
    // -----------------------------------------------------------------------

    /**
     * Checks if any segment of a way intersects or lies inside the polygon.
     * Nodes that are not downloaded have no position and are passed over.
     */
    private static boolean wayIntersectsOrInsidePolygon(Way way, PreparedGeometry jtsPolygon) {
        for (int i = 0; i < way.getNodesCount(); i++) {
            EastNorth en = way.getNode(i).getEastNorth();
            if (en == null) continue;
            Coordinate c = new Coordinate(en.east(), en.north());
            if (jtsPolygon.contains(GF.createPoint(c))) {
                return true;
            }
        }
        // Also check if any segment crosses the polygon boundary
        for (int i = 0; i < way.getNodesCount() - 1; i++) {
            EastNorth en1 = way.getNode(i).getEastNorth();
            EastNorth en2 = way.getNode(i + 1).getEastNorth();
            if (en1 == null || en2 == null) continue;
            org.locationtech.jts.geom.LineString seg = GF.createLineString(new Coordinate[]{
                new Coordinate(en1.east(), en1.north()),
                new Coordinate(en2.east(), en2.north())
            });
            if (jtsPolygon.intersects(seg)) {
                return true;
            }
        }
        return false;
    }

    /** Meters per lane — US standard is 12 ft (3.66m); 3.5m is a conservative international default. */
    static final double METERS_PER_LANE = 3.5;

    /**
     * Empirically-derived median highway widths from real OSM data, keyed by
     * highway type → lane count → width in meters.  Lane count 0 means
     * "unspecified" (no lanes tag).  Source: osm_guesstimator (MIT license),
     * https://github.com/PizzaTreeIsland/osm_guesstimator
     */
    private static final Map<String, Map<Integer, Double>> HIGHWAY_WIDTH_TABLE = buildHighwayWidthTable();

    private static Map<String, Map<Integer, Double>> buildHighwayWidthTable() {
        Map<String, Map<Integer, Double>> t = new HashMap<>();
        // lane count 0 = "unspecified" (default for that highway type)
        addWidths(t, "motorway",       12.0, 6.0, 7.5, 11.5, 15.0, 19.0, 21.9, 22.0, 35.0);
        addWidths(t, "motorway_link",   4.7, 0, 10.0, 12.0, 14.8, 22.0, 28.0, 35.0, 0);
        addWidths(t, "trunk",           7.0, 5.3, 7.7, 10.0, 13.4, 18.29, 21.0, 26.82, 29.26);
        addWidths(t, "trunk_link",      7.0, 6.0, 7.9, 10.0, 10.0, 0, 0, 0, 0);
        addWidths(t, "primary",         7.0, 5.0, 8.0, 10.97, 14.0, 18.0, 20.1, 20.73, 27.0);
        addWidths(t, "primary_link",    7.0, 5.0, 7.8, 9.0, 12.0, 0, 14.0, 0, 0);
        addWidths(t, "secondary",       6.0, 5.0, 8.0, 10.5, 14.0, 17.8, 20.73, 24.5, 25.6);
        addWidths(t, "secondary_link",  9.0, 5.0, 8.5, 9.0, 8.0, 0, 12.0, 0, 0);
        addWidths(t, "tertiary",        5.2, 4.0, 6.0, 10.0, 12.0, 17.0, 19.0, 23.47, 24.99);
        addWidths(t, "tertiary_link",   5.5, 4.0, 7.0, 12.0, 12.0, 0, 0, 0, 0);
        addWidths(t, "residential",     5.0, 4.0, 9.1, 9.5, 9.0, 15.2, 20.0, 0, 0);
        addWidths(t, "unclassified",    4.0, 3.5, 5.0, 10.0, 12.2, 17.84, 21.95, 27.5, 0);
        addWidths(t, "service",         3.0, 3.0, 6.0, 10.0, 10.0, 12.5, 21.9, 21.0, 25.5);
        addWidths(t, "living_street",   3.0, 2.0, 3.0, 6.0, 5.0, 0, 5.0, 0, 0);
        addWidths(t, "pedestrian",      4.0, 4.0, 5.45, 8.0, 10.0, 0, 0, 0, 0);
        addWidths(t, "track",           2.5, 3.0, 4.0, 5.75, 0, 0, 0, 0, 0);
        addWidths(t, "road",            3.0, 2.75, 6.0, 0, 0, 0, 0, 0, 0);
        addWidths(t, "busway",          5.0, 3.0, 5.5, 9.0, 0, 0, 0, 0, 0);
        addWidths(t, "cycleway",        2.4, 2.0, 2.5, 4.5, 4.4, 0, 0, 0, 0);
        addWidths(t, "footway",         1.52, 1.5, 2.0, 3.0, 3.0, 0, 6.5, 0, 8.0);
        addWidths(t, "path",            1.0, 2.0, 3.0, 0, 4.0, 0, 0, 0, 10.0);
        addWidths(t, "bridleway",       1.95, 1.0, 6.0, 0, 0, 0, 0, 0, 0);
        addWidths(t, "steps",           1.8, 1.25, 1.75, 0, 0, 0, 0, 0, 0);
        return Collections.unmodifiableMap(t);
    }

    /**
     * Helper to populate the width table.  Args: default (0 lanes), then lanes 1-8.
     * A value of 0 means no data for that lane count.
     */
    private static void addWidths(Map<String, Map<Integer, Double>> table,
                                   String type, double def,
                                   double l1, double l2, double l3, double l4,
                                   double l5, double l6, double l7, double l8) {
        Map<Integer, Double> m = new HashMap<>();
        m.put(0, def);
        if (l1 > 0) m.put(1, l1);
        if (l2 > 0) m.put(2, l2);
        if (l3 > 0) m.put(3, l3);
        if (l4 > 0) m.put(4, l4);
        if (l5 > 0) m.put(5, l5);
        if (l6 > 0) m.put(6, l6);
        if (l7 > 0) m.put(7, l7);
        if (l8 > 0) m.put(8, l8);
        table.put(type, Collections.unmodifiableMap(m));
    }

    /**
     * Estimates width from the highway type and optional lane count using the
     * empirical median width table.  Returns 0 if the highway type is unknown.
     */
    static double estimateWidthFromHighwayType(Way w) {
        String highwayType = w.get("highway");
        if (highwayType == null) return 0;
        Map<Integer, Double> byLanes = HIGHWAY_WIDTH_TABLE.get(highwayType);
        if (byLanes == null) return 0;

        // Try lane-specific lookup first
        int lanes = parseTotalLanes(w);
        if (lanes > 0) {
            Double laneWidth = byLanes.get(lanes);
            if (laneWidth != null) return laneWidth;
        }
        // Fall back to the type default (lane count 0 = "unspecified")
        Double def = byLanes.get(0);
        return def != null ? def : 0;
    }

    /** Parses total lane count from lane tags, returns 0 if not available. */
    private static int parseTotalLanes(Way w) {
        String lanesStr = w.get("lanes");
        if (lanesStr != null) {
            try {
                int n = Integer.parseInt(lanesStr.trim());
                if (n > 0) return n;
            } catch (NumberFormatException e) { /* fall through */ }
        }
        int total = parseLaneCount(w.get("lanes:forward"))
                  + parseLaneCount(w.get("lanes:backward"))
                  + parseLaneCount(w.get("lanes:both_ways"));
        return total;
    }

    /**
     * Returns true for a way that goes around something, such as a square, a platform or a dam, though it has
     * a tag like a road. It is not the middle of anything. Also used by Unglue.
     */
    static boolean isArea(Way w) {
        if (w.hasTag("waterway", "riverbank") || w.hasTag("railway", "platform_edge")) return true; // even if open
        for (String key : List.of("highway", "railway", "waterway", "aeroway")) {
            // The tags are on the outline as well as on the multipolygon
            if (w.hasKey(key) && w.getReferrers().stream().anyMatch(r ->
                    r.hasTag("type", "multipolygon") && r.hasTag(key, w.get(key)))) return true;
        }
        if (!w.isClosed() || w.hasTag("area", "no")) return false;
        if (w.hasTag("area", "yes")) return true;
        // The grass in the middle of a roundabout is sometimes mapped with the road around it
        if (w.hasTag("junction", "roundabout", "circular")) return false;
        return w.hasAreaTags() || w.hasKey("public_transport")
            || w.hasTag("highway", "platform", "services", "rest_area", "elevator")
            || w.hasTag("railway", "platform", "station", "yard", "turntable", "roundhouse", "workshop", "engine_shed",
                "wash", "container_terminal", "loading_ramp", "signal_box", "crossing_box")
            || w.hasTag("waterway", "dock", "boatyard", "dam", "weir")
            || w.hasTag("aeroway", "aerodrome", "apron", "helipad", "terminal", "hangar");
    }

    /** Returns true if the way matches at least one configured tag filter. */
    private static boolean matchesAnyTagFilter(Way w,
                                                List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        for (MultipolyGonePreferences.BreakTagWidth tw : tagWidths) {
            if (tw.matches(w)) return true;
        }
        return false;
    }

    /** Determines the buffer width for a road chain based on OSM tags or configured tag filters. */
    private static double getChainWidth(RoadChain chain,
                                         List<MultipolyGonePreferences.BreakTagWidth> tagWidths) {
        // Use the widest way in the chain
        double maxWidth = 0;
        for (Way w : chain.sourceWays) {
            // 1. Explicit OSM "width" tag (most authoritative)
            double wayWidth = parseWidthTag(w.get("width"));
            if (wayWidth > 0) {
                maxWidth = Math.max(maxWidth, wayWidth);
                continue;
            }
            // 2. Empirical median width from highway type + lane count
            wayWidth = estimateWidthFromHighwayType(w);
            if (wayWidth > 0) {
                maxWidth = Math.max(maxWidth, wayWidth);
                continue;
            }
            // 3. Flat lanes estimate (non-highway centerlines with lane tags)
            wayWidth = estimateWidthFromLanes(w);
            if (wayWidth > 0) {
                maxWidth = Math.max(maxWidth, wayWidth);
                continue;
            }
            // 4. Best matching tag filter width (use largest if multiple filters match)
            double filterWidth = 0;
            for (MultipolyGonePreferences.BreakTagWidth tw : tagWidths) {
                if (tw.matches(w)) {
                    filterWidth = Math.max(filterWidth, tw.widthMeters);
                }
            }
            if (filterWidth > 0) {
                maxWidth = Math.max(maxWidth, filterWidth);
            }
        }
        // Default width if nothing matched
        return maxWidth > 0 ? maxWidth : 3.5;
    }

    /**
     * Estimates road width from OSM lane tags.
     * Checks "lanes", then falls back to "lanes:forward" + "lanes:backward" + "lanes:both_ways".
     * Returns 0 if no lane tags are present or parseable.
     */
    static double estimateWidthFromLanes(Way w) {
        String lanesStr = w.get("lanes");
        if (lanesStr != null) {
            try {
                int lanes = Integer.parseInt(lanesStr.trim());
                if (lanes > 0) return lanes * METERS_PER_LANE;
            } catch (NumberFormatException e) {
                // fall through
            }
        }
        // Try directional lane tags
        int total = parseLaneCount(w.get("lanes:forward"))
                  + parseLaneCount(w.get("lanes:backward"))
                  + parseLaneCount(w.get("lanes:both_ways"));
        return total > 0 ? total * METERS_PER_LANE : 0;
    }

    private static int parseLaneCount(String value) {
        if (value == null) return 0;
        try {
            int n = Integer.parseInt(value.trim());
            return n > 0 ? n : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Parses an OSM "width" tag value into meters.
     * Supports: plain numbers (meters), "X m", "X ft", "X'Y\"" (feet/inches).
     * Returns 0 if the value is null or unparseable.
     */
    static double parseWidthTag(String value) {
        if (value == null || value.isEmpty()) return 0;
        String v = value.trim();

        // Feet+inches format: 12'6" or 12'
        if (v.contains("'")) {
            try {
                String[] parts = v.replace("\"", "").split("'");
                double feet = Double.parseDouble(parts[0].trim());
                double inches = parts.length > 1 && !parts[1].trim().isEmpty()
                        ? Double.parseDouble(parts[1].trim()) : 0;
                return (feet + inches / 12.0) * 0.3048;
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        // Strip unit suffix
        double multiplier = 1.0;
        if (v.endsWith("ft")) {
            v = v.substring(0, v.length() - 2).trim();
            multiplier = 0.3048;
        } else if (v.endsWith("m")) {
            v = v.substring(0, v.length() - 1).trim();
        }

        try {
            return Double.parseDouble(v) * multiplier;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Returns the area that a road covers, with flat ends. The road and the area are in map units. */
    static Geometry createCorridor(org.locationtech.jts.geom.LineString road, double halfWidthMeters, MapScale scale) {
        return scale.toMap(createCorridor((org.locationtech.jts.geom.LineString) scale.toGround(road), halfWidthMeters));
    }

    private static Geometry createCorridor(org.locationtech.jts.geom.LineString road, double halfWidth) {
        BufferParameters params = new BufferParameters();
        params.setEndCapStyle(BufferParameters.CAP_FLAT);
        params.setQuadrantSegments(8);
        Geometry corridor = BufferOp.bufferOp(road, halfWidth, params);
        double tolerance = halfWidth / 100;
        if (road.isSimple()
            && OverlayNGRobust.overlay(road, corridor, OverlayNG.DIFFERENCE).getLength() < tolerance) return corridor;

        // For a road that follows itself, for example one that repeats its first segment after a loop,
        // JTS sometimes fills the loop, or leaves out a part of the road. It can also leave out short
        // segments of a wide road. So compare with the road built up from its segments and bends,
        // which has more points than needed.
        List<Coordinate> points = new ArrayList<>(List.of(CoordinateArrays.removeRepeatedPoints(road.getCoordinates())));
        if (points.size() < 3) return corridor;
        if (road.isClosed()) points.add(points.get(1));
        List<Geometry> parts = new ArrayList<>();
        for (int i = 2; i < points.size(); i++) {
            Coordinate bend = points.get(i - 1);
            org.locationtech.jts.geom.LineString part = GF.createLineString(
                new Coordinate[] {points.get(i - 2), bend, points.get(i)});
            if (part.isSimple()) {
                parts.add(BufferOp.bufferOp(part, halfWidth, params));
            } else { // straight back
                parts.add(BufferOp.bufferOp(GF.createLineString(new Coordinate[] {points.get(i - 2), bend}), halfWidth, params));
                parts.add(BufferOp.bufferOp(GF.createLineString(new Coordinate[] {bend, points.get(i)}), halfWidth, params));
                parts.add(GF.createPoint(bend).buffer(halfWidth));
            }
        }
        Geometry assembled = OverlayNGRobust.union(parts);
        return OverlayNGRobust.overlay(corridor, assembled, OverlayNG.SYMDIFFERENCE).buffer(-tolerance).isEmpty()
            ? corridor : TopologyPreservingSimplifier.simplify(assembled, tolerance / 10);
    }

    /** Extracts all Polygon geometries from a JTS Geometry (handles Multi/GeometryCollection). */
    static List<Polygon> extractPolygons(Geometry geom) {
        List<Polygon> result = new ArrayList<>();
        if (geom instanceof Polygon p) {
            if (!p.isEmpty() && p.getArea() > 0) {
                result.add(p);
            }
        } else if (geom instanceof MultiPolygon mp) {
            for (int i = 0; i < mp.getNumGeometries(); i++) {
                Geometry sub = mp.getGeometryN(i);
                if (sub instanceof Polygon p && !p.isEmpty() && p.getArea() > 0) {
                    result.add(p);
                }
            }
        } else if (geom instanceof org.locationtech.jts.geom.GeometryCollection gc) {
            for (int i = 0; i < gc.getNumGeometries(); i++) {
                result.addAll(extractPolygons(gc.getGeometryN(i)));
            }
        }
        return result;
    }

    /**
     * Finds the node from the original polygon or its holes that is closest to the given coordinate,
     * or returns null if none is within the tolerance.
     */
    private static Node findMatchingNode(EastNorth point, List<Node> originalNodes, double tolerance) {
        Node closest = null;
        double least = tolerance;
        for (Node n : originalNodes) {
            double distance = n.getEastNorth().distance(point);
            if (distance <= least && (closest == null || distance < least)) {
                closest = n;
                least = distance;
            }
        }
        return closest;
    }

    private static boolean isSamePoint(EastNorth a, EastNorth b) {
        double tol = 1e-8; // tight tolerance for coordinate matching
        return Math.abs(a.east() - b.east()) < tol && Math.abs(a.north() - b.north()) < tol;
    }

    // -----------------------------------------------------------------------
    // Validation
    // -----------------------------------------------------------------------

    /** Returns false if two geometries are clearly apart, which is much faster than comparing them. */
    private static boolean haveCommonGround(Geometry a, Geometry b) {
        return a.getEnvelopeInternal().intersects(b.getEnvelopeInternal());
    }

    /**
     * Validates the break result before offering it to the user.
     * Returns false if any invariant is violated.
     */
    private static boolean validate(List<Polygon> resultPolygons,
                                    List<org.locationtech.jts.geom.LineString> roadLines, double meter) {
        // 1. No overlap between result polygons
        for (int i = 0; i < resultPolygons.size(); i++) {
            for (int j = i + 1; j < resultPolygons.size(); j++) {
                if (!haveCommonGround(resultPolygons.get(i), resultPolygons.get(j))) continue;
                Geometry intersection = OverlayNGRobust.overlay(
                    resultPolygons.get(i), resultPolygons.get(j), OverlayNG.INTERSECTION);
                if (intersection.getArea() > 1e-4 * meter * meter) {
                    Logging.warn("Multipoly-Gone: result polygons {0} and {1} overlap (area={2})",
                        i, j, intersection.getArea());
                    return false;
                }
            }
        }

        // 2. No result polygon interior intersects a road centerline
        for (int i = 0; i < resultPolygons.size(); i++) {
            Polygon rp = resultPolygons.get(i);
            for (org.locationtech.jts.geom.LineString road : roadLines) {
                if (!haveCommonGround(road, rp)) continue;
                Geometry clipped = OverlayNGRobust.overlay(road, rp, OverlayNG.INTERSECTION);
                // Allow touching (boundary) but not crossing through interior. At a sharp bend
                // the corridor can miss a few centimeters of the road.
                if (clipped.getLength() > meter && rp.contains(clipped)) {
                    Logging.warn("Multipoly-Gone: road crosses through result polygon {0}", i);
                    return false;
                }
            }
        }

        return true;
    }
}
