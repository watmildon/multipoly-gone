package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.openstreetmap.josm.command.AddCommand;
import org.openstreetmap.josm.command.ChangeNodesCommand;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.command.DeleteCommand;
import org.openstreetmap.josm.command.SequenceCommand;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.coor.EastNorth;
import org.openstreetmap.josm.data.osm.BBox;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.Projection;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.tools.Logging;

/**
 * Builds JOSM commands to execute an {@link UngluePlan}.
 * Replaces glued boundary nodes with new offset nodes, preserving the
 * original way's tags and relation memberships.
 */
class PolygonUnglueFixer {

    /**
     * Tolerance in meters for matching an offset position to an existing node.
     * With JTS buffer/difference, adjacent areas may produce slightly different
     * vertex positions along the corridor edge, so we use a generous tolerance.
     */
    private static final double REUSE_TOLERANCE_METERS = 0.5;

    /**
     * Executes an unglue plan: builds commands, wraps them in an undoable
     * sequence, and submits to JOSM's undo/redo handler.
     */
    static void execute(UngluePlan plan) {
        execute(List.of(plan), tr("Unglue area from centerline"));
    }

    /**
     * Executes multiple unglue plans as a single atomic undo operation.
     * Commands are built and executed sequentially (so later plans can
     * reuse nodes created by earlier ones), then wrapped in one SequenceCommand.
     */
    static void executeAll(List<UngluePlan> plans) {
        execute(plans, tr("Unglue all areas from centerlines"));
    }

    private static void execute(List<UngluePlan> plans, String name) {
        List<Command> executed = new ArrayList<>();
        Set<Way> changed = new HashSet<>();
        try {
            for (UngluePlan plan : plans) {
                // A way can be an area itself and the outline of another one. Its plans are the same.
                if (!changed.add(PolygonUngluer.findOutline(plan.getSource()))) continue;
                for (Command cmd : buildCommands(plan)) {
                    cmd.executeCommand();
                    executed.add(cmd);
                }
            }
        } finally {
            // Undo before handing to UndoRedoHandler (it will replay), or because something went wrong
            for (int i = executed.size() - 1; i >= 0; i--) {
                executed.get(i).undoCommand();
            }
        }
        if (executed.isEmpty()) {
            Logging.info("Multipoly-Gone: no commands generated for unglue plan");
            return;
        }
        Logging.info("Multipoly-Gone: executing {0} commands for {1} unglue plans", executed.size(), plans.size());
        UndoRedoHandler.getInstance().add(SequenceCommand.wrapIfNeeded(name, executed));
    }

    /**
     * Builds the list of JOSM commands for an unglue plan.
     * Creates new nodes at offset positions, changes the way's node list, and deletes the old
     * nodes that nothing needs any more.
     * When a node of a neighbouring area already occupies the target offset
     * position (e.g., from a previously executed unglue on an adjacent area),
     * that node is reused to maintain connectivity.
     */
    static List<Command> buildCommands(UngluePlan plan) {
        List<Command> commands = new ArrayList<>();
        OsmPrimitive source = plan.getSource();
        DataSet ds = source.getDataSet();
        Way outline = PolygonUngluer.findOutline(source);
        if (ds == null || outline == null) return commands;
        if (!outline.isReferrersDownloaded()) {
            Logging.info("Multipoly-Gone: not ungluing {0} {1}, it is not known what uses way {2}",
                source.getType(), source.getUniqueId(), outline.getUniqueId());
            return commands;
        }

        List<Node> nodes = findNodes(plan, ds, outline);
        for (Node node : new LinkedHashSet<>(nodes)) {
            if (node.getDataSet() == null) commands.add(new AddCommand(ds, node));
        }
        commands.add(new ChangeNodesCommand(outline, nodes));

        Set<Node> unused = new LinkedHashSet<>(outline.getNodes());
        nodes.forEach(unused::remove);
        Set<String> insignificantTags = PolygonBreaker.getInsignificantTags(source);
        for (Node node : unused) {
            if (!MultipolygonFixer.hasSignificantTags(node, insignificantTags) && node.isReferrersDownloaded()
                    && node.getReferrers().stream().allMatch(r -> r == outline)) {
                commands.add(new DeleteCommand(node));
            }
        }
        return commands;
    }

    /** Returns the nodes for the new outline: old ones, ones of neighbouring areas, and new ones. */
    private static List<Node> findNodes(UngluePlan plan, DataSet ds, Way outline) {
        List<EastNorth> points = plan.getResultGeometry();
        MapScale scale = MapScale.near(outline);

        // Each node goes to the point that it is closest to
        Map<Node, Integer> pointOfNeighbour = new HashMap<>();
        for (int i = 0; i < points.size() - 1; i++) {
            if (plan.getResultReusedNodes().get(i) != null) continue;
            EastNorth point = points.get(i);
            for (Node node : findNeighbourNodes(ds, outline, point, scale)) {
                pointOfNeighbour.merge(node, i, (was, now) -> scale.distance(node.getEastNorth(), points.get(was))
                    <= scale.distance(node.getEastNorth(), point) ? was : now);
            }
        }
        Node[] neighbours = new Node[points.size() - 1];
        pointOfNeighbour.forEach((node, i) -> {
            if (neighbours[i] == null || scale.distance(node.getEastNorth(), points.get(i))
                    < scale.distance(neighbours[i].getEastNorth(), points.get(i))) neighbours[i] = node;
        });

        List<Node> nodes = toNodes(plan, neighbours);
        // The nodes of the neighbours are not exactly in the right place, which can make the edge cross itself
        return GeometryUtils.nodesToJtsPolygon(nodes).isValid() ? nodes : toNodes(plan, new Node[points.size() - 1]);
    }

    private static List<Node> toNodes(UngluePlan plan, Node[] neighbours) {
        Projection projection = ProjectionRegistry.getProjection();
        List<Node> nodes = new ArrayList<>();
        for (int i = 0; i < neighbours.length; i++) {
            Node old = plan.getResultReusedNodes().get(i);
            nodes.add(old != null ? old : neighbours[i] != null ? neighbours[i]
                : new Node(projection.eastNorth2latlon(plan.getResultGeometry().get(i))));
        }
        nodes.add(nodes.get(0));
        return nodes;
    }

    /**
     * Finds the nodes near a position that belong to nothing but neighbouring areas. An area must not
     * be glued to another road instead, or to a tree or a building that happens to be there.
     */
    private static List<Node> findNeighbourNodes(DataSet ds, Way outline, EastNorth position, MapScale scale) {
        Projection projection = ProjectionRegistry.getProjection();
        BBox bbox = new BBox();
        double east = REUSE_TOLERANCE_METERS / scale.east;
        double north = REUSE_TOLERANCE_METERS / scale.north;
        bbox.add(projection.eastNorth2latlon(position.add(-east, -north)));
        bbox.add(projection.eastNorth2latlon(position.add(east, north)));
        return ds.searchNodes(bbox).stream()
            .filter(n -> !n.isDeleted() && !n.isIncomplete() && !n.hasKeys() && !outline.containsNode(n)
                && scale.distance(n.getEastNorth(), position) <= REUSE_TOLERANCE_METERS)
            .filter(n -> n.getReferrers().stream().allMatch(PolygonUnglueFixer::isEdgeOfArea)
                && n.getReferrers().stream().anyMatch(Way.class::isInstance))
            .toList();
    }

    private static boolean isEdgeOfArea(OsmPrimitive p) {
        return p instanceof Way w && !w.hasKey("building") && !PolygonUngluer.isCenterlineWay(w)
            && (w.isClosed() && !isLine(w) || w.getReferrers().stream().anyMatch(r -> r.hasTag("type", "multipolygon")));
    }

    /** Returns true for something that is a line even if it ends where it starts, such as a fence around a field. */
    private static boolean isLine(Way w) {
        return !w.hasAreaTags() && (w.hasKey("barrier", "aerialway", "route")
            || w.hasTag("power", "line", "minor_line", "cable")
            || w.hasTag("telecom", "line")
            || w.hasTag("man_made", "pipeline", "embankment", "dyke", "cutline")
            || w.hasTag("natural", "cliff", "tree_row", "coastline", "ridge", "arete", "earth_bank"));
    }
}
