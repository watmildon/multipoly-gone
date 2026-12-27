package org.openstreetmap.josm.plugins.multipolygone;

import java.util.Collections;
import java.util.List;

import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Way;

/**
 * A plan to split a polygon (closed way or multipolygon relation) along intersecting roads.
 */
class BreakPlan {

    private final OsmPrimitive source;
    private final List<RoadCorridor> corridors;
    private final List<ResultPolygon> resultPolygons;
    private final List<Way> innerWays;
    private final List<Way> cutInnerWays;
    private final String description;

    BreakPlan(OsmPrimitive source, List<RoadCorridor> corridors,
              List<ResultPolygon> resultPolygons, List<Way> innerWays,
              List<Way> cutInnerWays, String description) {
        this.source = source;
        this.corridors = Collections.unmodifiableList(corridors);
        this.resultPolygons = Collections.unmodifiableList(resultPolygons);
        this.innerWays = Collections.unmodifiableList(innerWays);
        this.cutInnerWays = Collections.unmodifiableList(cutInnerWays);
        this.description = description;
    }

    OsmPrimitive getSource() {
        return source;
    }

    List<RoadCorridor> getCorridors() {
        return corridors;
    }

    List<ResultPolygon> getResultPolygons() {
        return resultPolygons;
    }

    /** Convenience: extracts just the coordinate lists from result polygons. */
    List<List<EastNorth>> getResultCoordinates() {
        return resultPolygons.stream()
            .map(rp -> rp.coordinates)
            .toList();
    }

    /** Inner ways from the original multipolygon, empty for simple closed ways. */
    List<Way> getInnerWays() {
        return innerWays;
    }

    /** The inner ways that no result polygon has as a hole, because its edge follows them instead. */
    List<Way> getCutInnerWays() {
        return cutInnerWays;
    }

    String getDescription() {
        return description;
    }

    @Override
    public String toString() {
        return description;
    }

    // -----------------------------------------------------------------------

    /**
     * A road that crosses through the polygon.
     */
    static class RoadCorridor {
        private final List<Way> sourceWays;
        private final double widthMeters;

        RoadCorridor(List<Way> sourceWays, double widthMeters) {
            this.sourceWays = Collections.unmodifiableList(sourceWays);
            this.widthMeters = widthMeters;
        }

        List<Way> getSourceWays() { return sourceWays; }
        double getWidthMeters() { return widthMeters; }

        /** Returns the first source way (convenience for display). */
        Way getPrimaryWay() { return sourceWays.isEmpty() ? null : sourceWays.get(0); }
    }

    /**
     * A closed ring of coordinates, with optional references to reused original nodes.
     */
    static class ResultRing {
        /** Closed ring of coordinates (first == last). */
        final List<EastNorth> coordinates;
        /**
         * Parallel to {@link #coordinates}. Non-null entries are existing nodes
         * from the original polygon that should be reused instead of creating new ones.
         */
        final List<Node> reusedNodes;

        ResultRing(List<EastNorth> coordinates, List<Node> reusedNodes) {
            this.coordinates = Collections.unmodifiableList(coordinates);
            this.reusedNodes = Collections.unmodifiableList(reusedNodes);
        }
    }

    /**
     * One result polygon from the split operation: its outer ring, and its holes.
     */
    static class ResultPolygon extends ResultRing {
        /** Holes that are the same as before. */
        final List<Way> innerWays;
        /** Holes that there is no way for yet. */
        final List<ResultRing> newInnerRings;

        ResultPolygon(ResultRing outer, List<Way> innerWays, List<ResultRing> newInnerRings) {
            super(outer.coordinates, outer.reusedNodes);
            this.innerWays = Collections.unmodifiableList(innerWays);
            this.newInnerRings = Collections.unmodifiableList(newInnerRings);
        }
    }
}
