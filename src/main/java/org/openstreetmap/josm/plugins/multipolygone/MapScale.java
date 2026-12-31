package org.openstreetmap.josm.plugins.multipolygone;

import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.coor.LatLon;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.Projection;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;

/**
 * How long the units of the map projection are on the ground near a way. That depends on the
 * projection and the place: a unit of Mercator is a meter only at the equator, one of UTM is about a
 * meter everywhere. In degrees (EPSG:4326) it even depends on the direction, so that a road of the
 * same width everywhere is not that on the map. It is measured, so it is right for any projection.
 */
final class MapScale {

    /** Meters on the ground for one unit to the east, and one to the north. */
    final double east;
    final double north;

    private MapScale(double east, double north) {
        this.north = north;
        // At the poles there is no east
        this.east = Math.max(east, north / 100);
    }

    static MapScale near(Way way) {
        Projection projection = ProjectionRegistry.getProjection();
        EastNorth center = projection.latlon2eastNorth(way.getBBox().getCenter());
        double step = 50 / projection.getMetersPerUnit();
        return new MapScale(
            distance(projection, center.add(-step, 0), center.add(step, 0)) / (2 * step),
            distance(projection, center.add(0, -step), center.add(0, step)) / (2 * step));
    }

    private static double distance(Projection projection, EastNorth a, EastNorth b) {
        LatLon from = projection.eastNorth2latlon(a);
        return from.greatCircleDistance(projection.eastNorth2latlon(b));
    }

    /** For tolerances, where it does not matter that it can be a bit less to the east. */
    double toUnits(double meters) {
        return meters / north;
    }

    /** Meters on the ground between two points that are not far apart. */
    double distance(EastNorth a, EastNorth b) {
        return Math.hypot((a.east() - b.east()) * east, (a.north() - b.north()) * north);
    }

    /** Converts from map units to meters on the ground. */
    Geometry toGround(Geometry onMap) {
        return AffineTransformation.scaleInstance(east, north).transform(onMap);
    }

    /** Converts from meters on the ground to map units. */
    Geometry toMap(Geometry onGround) {
        return AffineTransformation.scaleInstance(1 / east, 1 / north).transform(onGround);
    }
}
