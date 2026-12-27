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
import org.openstreetmap.josm.command.ChangePropertyCommand;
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

        Set<String> insignificantTags = PolygonBreaker.getInsignificantTags(source);
        Way outline = PolygonBreaker.findOutline(source);
        Map<String, String> pieceTags = PolygonBreaker.getPieceTags(source);

        // Create a way for each sub-polygon, or a multipolygon if it has holes
        Set<Node> usedNodes = new HashSet<>();
        for (BreakPlan.ResultPolygon piece : plan.getResultPolygons()) {
            if (piece.coordinates.size() < 4) continue;

            Way outer = addWay(piece, ds, commands);
            usedNodes.addAll(outer.getNodes());
            if (piece.innerWays.isEmpty() && piece.newInnerRings.isEmpty()) {
                outer.setKeys(pieceTags);
                continue;
            }

            Relation rel = new Relation();
            rel.put("type", "multipolygon");
            pieceTags.forEach(rel::put);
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

        // Delete the original relation first, then the ways that were only there for its sake
        Set<Way> unusedWays = new LinkedHashSet<>();
        if (source instanceof Relation) {
            commands.add(new DeleteCommand(source));
            Map<String, String> ownTags = new HashMap<>(outline.getKeys());
            ownTags.entrySet().removeAll(pieceTags.entrySet());
            if (isOnlyUsedBy(source, outline) && !MultipolygonFixer.hasSignificantTags(ownTags, insignificantTags)) {
                unusedWays.add(outline);
            } else if (outline.isReferrersDownloaded()) {
                removeTags(outline, pieceTags, insignificantTags, ds, commands);
            }
            for (Way inner : plan.getCutInnerWays()) {
                if (isOnlyUsedBy(source, inner) && !MultipolygonFixer.hasSignificantTags(inner, insignificantTags)) {
                    unusedWays.add(inner);
                }
            }
        } else {
            unusedWays.add(outline);
        }
        deleteWithNodes(unusedWays, usedNodes, insignificantTags, commands);

        return commands;
    }

    private static boolean isOnlyUsedBy(OsmPrimitive user, Way way) {
        return way.isReferrersDownloaded() && way.getReferrers().stream().allMatch(r -> r == user);
    }

    /**
     * Removes the tags that the pieces have from an outline that stays: they are about the area, which
     * would otherwise be mapped twice. That is not certain for area=yes, which can go with any tag.
     */
    private static void removeTags(Way outline, Map<String, String> pieceTags, Set<String> insignificantTags,
                                   DataSet ds, List<Command> commands) {
        Map<String, String> toRemove = new HashMap<>();
        outline.getKeys().forEach((key, value) -> {
            if (value.equals(pieceTags.get(key)) && !"area".equals(key) && !insignificantTags.contains(key)) {
                toRemove.put(key, null);
            }
        });
        if (!toRemove.isEmpty()) {
            commands.add(new ChangePropertyCommand(ds, List.of(outline), toRemove));
        }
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
     * Deletes ways, and those of their nodes that have no tags and that nothing else (possibly) needs.
     */
    private static void deleteWithNodes(Set<Way> ways, Set<Node> usedNodes, Set<String> insignificantTags,
                                        List<Command> commands) {
        Set<Node> nodes = new LinkedHashSet<>();
        for (Way way : ways) {
            commands.add(new DeleteCommand(way));
            nodes.addAll(way.getNodes());
        }
        nodes.removeAll(usedNodes);
        for (Node node : nodes) {
            if (!MultipolygonFixer.hasSignificantTags(node, insignificantTags) && node.isReferrersDownloaded()
                    && ways.containsAll(node.getReferrers())) {
                commands.add(new DeleteCommand(node));
            }
        }
    }
}
