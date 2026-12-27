package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.openstreetmap.josm.command.AddCommand;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.command.DeleteCommand;
import org.openstreetmap.josm.command.SequenceCommand;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;
import org.openstreetmap.josm.data.projection.ProjectionRegistry;
import org.openstreetmap.josm.tools.Logging;

/**
 * Builds JOSM commands to execute a {@link BreakPlan}.
 * Creates new nodes at offset points, new ways for each sub-polygon,
 * and deletes the original polygon.
 */
class PolygonBreakFixer {

    /**
     * Executes a break plan: builds commands, wraps them in an undoable
     * sequence, and submits to JOSM's undo/redo handler.
     */
    static void execute(BreakPlan plan) {
        List<Command> commands = buildCommands(plan);
        if (commands.isEmpty()) {
            Logging.info("Multipoly-Gone: no commands generated for break plan");
            return;
        }

        Logging.info("Multipoly-Gone: executing {0} commands for polygon break", commands.size());

        // Execute all commands to populate the DataSet, then undo them
        // so JOSM's UndoRedoHandler.add can replay the full sequence.
        for (Command cmd : commands) {
            cmd.executeCommand();
        }
        try {
            Command seq = SequenceCommand.wrapIfNeeded(
                tr("Break polygon along roads"), commands);
            // Undo before handing to UndoRedoHandler (it will replay)
            for (int i = commands.size() - 1; i >= 0; i--) {
                commands.get(i).undoCommand();
            }
            UndoRedoHandler.getInstance().add(seq);
        } catch (RuntimeException e) {
            // Ensure undo even if wrapping/adding fails
            for (int i = commands.size() - 1; i >= 0; i--) {
                commands.get(i).undoCommand();
            }
            throw e;
        }
    }

    /**
     * Builds the list of JOSM commands for a break plan.
     */
    static List<Command> buildCommands(BreakPlan plan) {
        List<Command> commands = new ArrayList<>();
        OsmPrimitive source = plan.getSource();
        DataSet ds = source.getDataSet();
        if (ds == null) return commands;
        if (!source.isReferrersDownloaded() || PolygonBreaker.findParent(source) != null) {
            Logging.info("Multipoly-Gone: not breaking {0} {1}, it belongs to a relation or that is not known",
                source.getType(), source.getUniqueId());
            return commands;
        }

        // Collect the tags from the original polygon
        // For relations, use the relation's tags (not the outer way's tags)
        Map<String, String> originalTags = source.getKeys();
        // Remove type=multipolygon from tags — only added to relations that need it
        originalTags.remove("type");

        // Create a way for each sub-polygon, or a multipolygon if it has holes
        Set<Node> usedNodes = new HashSet<>();
        for (BreakPlan.ResultPolygon piece : plan.getResultPolygons()) {
            if (piece.coordinates.size() < 4) continue;

            Way outer = addWay(piece, ds, commands);
            usedNodes.addAll(outer.getNodes());
            if (piece.innerWays.isEmpty() && piece.newInnerRings.isEmpty()) {
                outer.setKeys(originalTags);
                continue;
            }

            Relation rel = new Relation();
            rel.put("type", "multipolygon");
            originalTags.forEach(rel::put);
            rel.addMember(new RelationMember("outer", outer));
            for (Way inner : piece.innerWays) {
                rel.addMember(new RelationMember("inner", inner));
            }
            for (BreakPlan.ResultRing ring : piece.newInnerRings) {
                Way inner = addWay(ring, ds, commands);
                usedNodes.addAll(inner.getNodes());
                rel.addMember(new RelationMember("inner", inner));
            }
            commands.add(new AddCommand(ds, rel));
        }

        // Delete the original source (way or relation)
        // For relations, also delete the outer way, unless another relation (possibly) needs it
        if (source instanceof Relation rel) {
            // Delete relation first, then the outer way
            commands.add(new DeleteCommand(rel));
            for (RelationMember m : rel.getMembers()) {
                if (m.getMember() instanceof Way way
                    && ("outer".equals(m.getRole()) || m.getRole().isEmpty())
                    && !way.isDeleted() && way.isReferrersDownloaded()
                    && way.getReferrers().stream().noneMatch(r -> r instanceof Relation && r != rel)) {
                    commands.add(new DeleteCommand(way));
                }
            }
            deleteCutInnerWays(plan, usedNodes, commands);
        } else {
            commands.add(new DeleteCommand(source));
        }

        return commands;
    }

    private static Way addWay(BreakPlan.ResultRing ring, DataSet ds, List<Command> commands) {
        List<Node> wayNodes = new ArrayList<>();
        // The last point is the first one again: use the same node, so that JOSM sees a closed way
        for (int i = 0; i < ring.coordinates.size() - 1; i++) {
            Node node = ring.reusedNodes.get(i);
            if (node == null) {
                node = new Node(ProjectionRegistry.getProjection().eastNorth2latlon(ring.coordinates.get(i)));
                commands.add(new AddCommand(ds, node));
            }
            wayNodes.add(node);
        }
        wayNodes.add(wayNodes.get(0));

        Way way = new Way();
        way.setNodes(wayNodes);
        commands.add(new AddCommand(ds, way));
        return way;
    }

    /**
     * Deletes the ways of holes that the new areas now go around, with their nodes, unless
     * they have tags of their own or something else (possibly) needs them.
     */
    private static void deleteCutInnerWays(BreakPlan plan, Set<Node> usedNodes, List<Command> commands) {
        Set<String> insignificantTags = MultipolygonFixer.getInsignificantTagsForMultipolygon();
        Set<Way> deleted = new LinkedHashSet<>();
        for (Way way : plan.getCutInnerWays()) {
            if (!MultipolygonFixer.hasSignificantTags(way, insignificantTags) && way.isReferrersDownloaded()
                    && way.getReferrers().stream().allMatch(r -> r == plan.getSource())) {
                deleted.add(way);
            }
        }
        deleted.forEach(way -> commands.add(new DeleteCommand(way)));

        Set<Node> nodes = new LinkedHashSet<>();
        deleted.forEach(way -> nodes.addAll(way.getNodes()));
        nodes.removeAll(usedNodes);
        for (Node node : nodes) {
            if (!MultipolygonFixer.hasSignificantTags(node, insignificantTags) && node.isReferrersDownloaded()
                    && deleted.containsAll(node.getReferrers())) {
                commands.add(new DeleteCommand(node));
            }
        }
    }
}
