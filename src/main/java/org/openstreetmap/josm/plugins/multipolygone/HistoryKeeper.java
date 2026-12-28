package org.openstreetmap.josm.plugins.multipolygone;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.openstreetmap.josm.command.AddCommand;
import org.openstreetmap.josm.command.ChangeCommand;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.command.DeleteCommand;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Keeps the ID and history of existing ways (issue #28). Where a fix would delete a way and add
 * a new one that contains most of it, the existing way is changed into the new one instead.
 *
 * <p>The result is the same as without this step, apart from the IDs. Only ways that the fix has
 * already found safe to delete are reused, so nothing else can depend on them. A way only turns
 * into part of a relation that it already belongs to, and never from a hole into an outline or
 * the other way round, so its history stays with its feature.
 */
final class HistoryKeeper {

    /** An existing way that could live on as a new one, and how many segments they share. */
    private record Match(Way old, Way added, int shared) { }

    private HistoryKeeper() { }

    /** @param madeFor the relation that each new way was made for */
    static void reuseDeletedWays(List<Command> commands, Map<Way, Relation> madeFor) {
        List<Way> added = new ArrayList<>();
        Set<Way> deleted = new HashSet<>();
        Set<PrimitiveId> changed = new HashSet<>();
        Set<OsmPrimitive> newInners = new HashSet<>();
        for (Command cmd : commands) {
            if (cmd instanceof ChangeCommand change) {
                // Does not list its object as a participant until it has been executed
                changed.add(change.getNewOsmPrimitive().getPrimitiveId());
                addInners(change.getNewOsmPrimitive(), newInners);
                continue;
            }
            for (OsmPrimitive primitive : cmd.getParticipatingPrimitives()) {
                if (cmd instanceof AddCommand) addInners(primitive, newInners);
                if (cmd instanceof AddCommand && primitive instanceof Way way) {
                    added.add(way);
                } else if (cmd instanceof DeleteCommand && primitive instanceof Way way && !way.isNew()) {
                    deleted.add(way);
                } else {
                    changed.add(primitive.getPrimitiveId());
                }
            }
        }
        deleted.removeIf(way -> changed.contains(way.getPrimitiveId()));

        Map<Way, Way> oldByNew = new HashMap<>();
        Set<Way> reused = new HashSet<>();
        for (Match match : findMatches(deleted, added, madeFor, newInners)) {
            if (!oldByNew.containsKey(match.added) && reused.add(match.old)) {
                oldByNew.put(match.added, match.old);
            }
        }
        if (!oldByNew.isEmpty()) {
            rewrite(commands, oldByNew, reused);
        }
    }

    /** Best matches first: the old way that makes up most of the new one, then the oldest. */
    private static List<Match> findMatches(Set<Way> deleted, List<Way> added, Map<Way, Relation> madeFor,
            Set<OsmPrimitive> newInners) {
        Map<Set<Node>, List<Way>> addedBySegment = new HashMap<>();
        for (Way way : added) {
            segments(way).forEach(s -> addedBySegment.computeIfAbsent(s, k -> new ArrayList<>()).add(way));
        }
        List<Match> matches = new ArrayList<>();
        for (Way old : deleted) {
            Set<Set<Node>> segments = segments(old);
            Map<Way, Integer> shared = new HashMap<>();
            for (Set<Node> segment : segments) {
                addedBySegment.getOrDefault(segment, List.of()).forEach(w -> shared.merge(w, 1, Integer::sum));
            }
            shared.forEach((way, count) -> {
                if (count * 2 >= segments.size()
                        && isMember(old, madeFor.get(way), newInners.contains(way))) {
                    matches.add(new Match(old, way, count));
                }
            });
        }
        matches.sort(Comparator.comparingInt((Match m) -> -m.shared)
            .thenComparingLong(m -> m.old.getUniqueId())
            .thenComparingInt(m -> added.indexOf(m.added)));
        return matches;
    }

    private static void addInners(OsmPrimitive primitive, Set<OsmPrimitive> inners) {
        if (primitive instanceof Relation relation) {
            relation.getMembers().stream().filter(m -> "inner".equals(m.getRole()))
                .forEach(m -> inners.add(m.getMember()));
        }
    }

    private static boolean isMember(Way way, Relation relation, boolean asInner) {
        return relation.getMembers().stream()
            .anyMatch(m -> m.getMember() == way && "inner".equals(m.getRole()) == asInner);
    }

    private static Set<Set<Node>> segments(Way way) {
        Set<Set<Node>> segments = new HashSet<>();
        List<Node> nodes = way.getNodes();
        for (int i = 1; i < nodes.size(); i++) {
            if (nodes.get(i - 1) != nodes.get(i)) {
                segments.add(Set.of(nodes.get(i - 1), nodes.get(i)));
            }
        }
        return segments;
    }

    private static void rewrite(List<Command> commands, Map<Way, Way> oldByNew, Set<Way> reused) {
        commands.removeIf(cmd -> cmd instanceof DeleteCommand
            && cmd.getParticipatingPrimitives().stream().anyMatch(reused::contains));
        commands.replaceAll(cmd -> {
            if (cmd instanceof ChangeCommand change) {
                replaceMembers(change.getNewOsmPrimitive(), oldByNew);
            } else if (cmd instanceof AddCommand) {
                OsmPrimitive primitive = cmd.getParticipatingPrimitives().iterator().next();
                replaceMembers(primitive, oldByNew);
                Way old = oldByNew.get(primitive);
                if (old != null) {
                    Way changed = new Way(old);
                    changed.setNodes(((Way) primitive).getNodes());
                    changed.setKeys(primitive.getKeys());
                    return new ChangeCommand(old, changed);
                }
            }
            return cmd;
        });
    }

    private static void replaceMembers(OsmPrimitive primitive, Map<Way, Way> oldByNew) {
        if (primitive instanceof Relation relation
                && relation.getMemberPrimitives().stream().anyMatch(oldByNew::containsKey)) {
            relation.setMembers(relation.getMembers().stream()
                .map(m -> m.isWay() && oldByNew.containsKey(m.getWay())
                    ? new RelationMember(m.getRole(), oldByNew.get(m.getWay())) : m)
                .collect(Collectors.toList()));
        }
    }
}
