package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.openstreetmap.josm.command.AddCommand;
import org.openstreetmap.josm.command.ChangeCommand;
import org.openstreetmap.josm.command.ChangePropertyCommand;
import org.openstreetmap.josm.command.Command;
import org.openstreetmap.josm.command.DeleteCommand;
import org.openstreetmap.josm.command.SequenceCommand;
import org.openstreetmap.josm.data.UndoRedoHandler;
import org.openstreetmap.josm.data.osm.AbstractPrimitive;
import org.openstreetmap.josm.data.osm.DataSet;
import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.OsmPrimitive;
import org.openstreetmap.josm.data.osm.PrimitiveId;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.Logging;

public class MultipolygonFixer {

    private static final int MAX_ITERATIONS = 10;
    /** Tries at finding relations that cannot be fixed together. After that, the ones not yet cleared are left alone. */
    private static final int MAX_ATTEMPTS = 100;

    /**
     * Result of selecting or creating a target way for ring consolidation.
     */
    private static class ConsolidationTarget {
        final Way targetWay;
        final Set<Way> toCleanup;

        ConsolidationTarget(Way targetWay, Set<Way> toCleanup) {
            this.targetWay = targetWay;
            this.toCleanup = toCleanup;
        }
    }

    /** Existing ways that plans in one batch rely on, so that they do not work against each other. */
    private static class SharedWays {
        /** Chosen to stand in for another ring or way, so their nodes must not change. */
        final Set<Way> relyingOnShape = new HashSet<>();
        /** Ways whose nodes are being changed, so they no longer match their old shape. */
        final Set<Way> reshaped = new HashSet<>();
    }

    /**
     * Not carried over when tags move to another object, or when a way is made up from several: it would credit things to a source that they did not come from. The history has it.
     */
    static final String SOURCE = "source";

    /**
     * Selects or creates a target way for a consolidated ring.
     * Handles reusing existing matching ways, reusing untagged source ways when
     * tagged sources exist, or creating new ways.
     */
    private static ConsolidationTarget selectConsolidationTarget(
            List<Node> ringNodes, List<Way> sourceWays,
            Relation relation, DataSet ds, Set<String> insignificantTags,
            SharedWays sharedWays, List<Command> commands) {
        Set<Way> sourceSet = new HashSet<>(sourceWays);
        Set<Way> toCleanup = new HashSet<>();

        // Check if an existing closed way in the DataSet already has this geometry
        Way existingMatch = findMatchingWayInDataSet(ringNodes, sourceSet);
        if (existingMatch != null && !sharedWays.reshaped.contains(existingMatch)) {
            sharedWays.relyingOnShape.add(existingMatch);
            toCleanup.addAll(sourceWays);
            return new ConsolidationTarget(existingMatch, toCleanup);
        }

        // Check if any source way has significant tags; if so, reuse the longest untagged source way
        boolean anyTagged = false;
        Way reusableWay = null;
        for (Way src : sourceWays) {
            if (hasSignificantTags(src, insignificantTags)) {
                anyTagged = true;
            } else if ((reusableWay == null || src.getNodesCount() > reusableWay.getNodesCount())
                    && !isSharedWithOtherRelation(src, relation)
                    && !sharedWays.relyingOnShape.contains(src)) {
                reusableWay = src;
            }
        }

        Way targetWay;
        if (anyTagged && reusableWay != null) {
            Way modified = new Way(reusableWay);
            modified.setNodes(ringNodes);
            modified.remove(SOURCE);
            commands.add(new ChangeCommand(reusableWay, modified));
            sharedWays.reshaped.add(reusableWay);
            targetWay = reusableWay;
            for (Way src : sourceWays) {
                if (src != reusableWay && !hasSignificantTags(src, insignificantTags)) {
                    toCleanup.add(src);
                }
            }
        } else {
            targetWay = new Way();
            targetWay.setNodes(ringNodes);
            commands.add(new AddCommand(ds, targetWay));
            toCleanup.addAll(sourceWays);
        }

        return new ConsolidationTarget(targetWay, toCleanup);
    }

    /**
     * Tags a ring's way with the given tags. Handles ways already in DataSet
     * (via ChangePropertyCommand) vs new ways (direct setKeys). For already-closed
     * rings not yet consolidated, creates a new way if the source has significant tags.
     * For non-closed rings not yet consolidated, creates a new way and schedules
     * source ways for cleanup via the returned set.
     *
     * @param taggedWays ways given a feature's tags by this batch, with the tags they will have
     * @return set of source ways that should be cleaned up (empty unless a new way was
     *         created for a non-closed ring)
     */
    private static Set<Way> tagRingWay(WayChainBuilder.Ring ring,
            Map<WayChainBuilder.Ring, Way> ringToWay,
            Map<String, String> tags, DataSet ds, Set<String> insignificantTags,
            Map<Way, Map<String, String>> taggedWays, List<Command> commands) {
        Way targetWay = ringToWay.get(ring);
        if (targetWay == null) {
            if (!ring.isAlreadyClosed()) {
                // Non-closed ring not yet consolidated — create a new way
                addTaggedWay(ring, tags, ds, commands);
                return new HashSet<>(ring.getSourceWays());
            }
            targetWay = ring.getSourceWays().get(0);
        }

        // The commands have not run yet, so include tags given to the way by other plans
        Map<String, String> currentTags = taggedWays.getOrDefault(targetWay, targetWay.getKeys());
        if (currentTags.entrySet().containsAll(tags.entrySet())) {
            // Already has all the tags we'd transfer — reuse as-is (issue #16)
            taggedWays.put(targetWay, currentTags);
        } else if (hasSignificantTags(currentTags, insignificantTags)) {
            // The way already represents another feature, which must keep its own tags
            addTaggedWay(ring, tags, ds, commands);
        } else {
            Map<String, String> newTags = new HashMap<>(currentTags);
            newTags.remove(SOURCE);
            newTags.putAll(tags);
            taggedWays.put(targetWay, newTags);
            if (targetWay.getDataSet() != null) {
                if (targetWay.hasKey(SOURCE)) {
                    commands.add(new ChangePropertyCommand(targetWay, SOURCE, null));
                }
                for (Map.Entry<String, String> tag : tags.entrySet()) {
                    commands.add(new ChangePropertyCommand(targetWay, tag.getKey(), tag.getValue()));
                }
            } else {
                targetWay.setKeys(newTags);
            }
        }
        return Set.of();
    }

    /**
     * Gives the outers of an EXTRACT_INNERS operation their new shape. Changes the existing way
     * where only this relation uses it, which keeps its history, and makes a new way otherwise.
     *
     * @return the ways for outers that fell into more than one piece, apart from each first piece
     */
    private static List<Way> reshapeOuters(FixOp op, Relation relation, DataSet ds,
            Set<String> insignificantTags, Map<WayChainBuilder.Ring, Way> ringToWay,
            Map<Way, Way> memberReplacements, Set<Way> waysToCleanup, SharedWays sharedWays,
            Collection<Way> waysOfOtherPlans, List<Command> commands) {
        List<Way> extraWays = new ArrayList<>();
        op.getReshapedOuters().forEach((outer, pieces) -> {
            Way consolidated = ringToWay.get(outer);
            Way current = consolidated != null ? consolidated : outer.getSourceWays().get(0);
            boolean madeHere = current.getDataSet() == null && !waysOfOtherPlans.contains(current);
            boolean canChange = current.getDataSet() != null
                && !hasSignificantTags(current, insignificantTags)
                && !isSharedWithOtherRelation(current, relation)
                && !sharedWays.relyingOnShape.contains(current)
                && memberReplacements.getOrDefault(current, current) == current;

            for (int i = 0; i < pieces.size(); i++) {
                Way way;
                if (i == 0 && madeHere) {
                    way = current;
                    way.setNodes(pieces.get(i).getNodes());
                } else if (i == 0 && canChange) {
                    way = current;
                    Way modified = new Way(way);
                    modified.setNodes(pieces.get(i).getNodes());
                    modified.remove(SOURCE);
                    commands.add(new ChangeCommand(way, modified));
                    sharedWays.reshaped.add(way);
                } else {
                    way = new Way();
                    way.setNodes(pieces.get(i).getNodes());
                    commands.add(new AddCommand(ds, way));
                }
                ringToWay.put(pieces.get(i), way);
                if (i > 0) {
                    extraWays.add(way);
                    continue;
                }
                if (way == current) continue;
                for (Way src : outer.getSourceWays()) {
                    waysToCleanup.add(src);
                    // The outer itself may be mapped to a duplicate that still has the old shape
                    if (src == current || memberReplacements.get(src) == current) {
                        memberReplacements.put(src, way);
                    }
                }
            }
        });
        return extraWays;
    }

    private static void addTaggedWay(WayChainBuilder.Ring ring, Map<String, String> tags,
            DataSet ds, List<Command> commands) {
        Way newWay = new Way();
        newWay.setNodes(ring.getNodes());
        newWay.setKeys(tags);
        commands.add(new AddCommand(ds, newWay));
    }

    public static Map<Relation, String> fixRelations(List<FixPlan> plans) {
        return fixRelations(plans, PlanFilter.ALL);
    }

    /**
     * @param filter plans that no longer match it when they are re-analyzed are left out,
     *     so nothing is done that the user has not seen in the filtered list
     * @return the relations left alone because fixing them would have damaged data, and what was wrong
     */
    static Map<Relation, String> fixRelations(List<FixPlan> plans, PlanFilter filter) {
        Map<Relation, String> leftAlone = new LinkedHashMap<>();
        List<Command> allCommands = buildAndExecute(plans, filter, leftAlone);
        if (allCommands.isEmpty()) {
            return leftAlone;
        }
        FixVerifier.undo(allCommands); // UndoRedoHandler runs them again as one step

        Logging.info("Multipoly-Gone: executing {0} commands for {1} plan(s)", allCommands.size(), plans.size());
        Command cmd = SequenceCommand.wrapIfNeeded(
            tr("Fix multipolygon/boundary relation(s)"), allCommands);
        UndoRedoHandler.getInstance().add(cmd);
        return leftAlone;
    }

    /**
     * Fail-closed: the relation could belong to another one that has not been downloaded, so it
     * must not be deleted or split. The user is asked to download before the first pass, but a
     * later pass can come across more of these. They stay in the list for the next time.
     */
    private static boolean parentsAreUnknown(FixPlan plan) {
        boolean unknown = plan.needsKnownParents() && !plan.getRelation().isReferrersDownloaded();
        if (unknown) {
            Logging.info("Multipoly-Gone: relation {0} left alone, its parent relations are not downloaded",
                plan.getRelation().getUniqueId());
        }
        return unknown;
    }

    /**
     * Runs one pass of fixes and checks the result, leaving the commands executed. If the result
     * is not sound, looks for the relations that cause it and fixes only the others.
     *
     * @param leftAlone relations not to touch. The ones found to cause damage are added.
     * @return the executed commands
     */
    private static List<Command> buildAndExecute(List<FixPlan> plans, PlanFilter filter,
            Map<Relation, String> leftAlone) {
        List<FixPlan> wanted = plans.stream()
            .filter(plan -> !leftAlone.containsKey(plan.getRelation())).collect(Collectors.toList());
        Attempt attempt = tryToFix(wanted, filter);
        if (attempt.problem == null) {
            return attempt.commands;
        }

        Logging.warn("Multipoly-Gone: a fix would have damaged data, looking for the relation. {0}", attempt.problem);
        // Nearly always it is one that fails on its own too. Trying them one by one takes about as
        // long as trying all of them together.
        for (FixPlan plan : attempt.selectSuspects(wanted, true)) {
            Attempt alone = tryToFix(List.of(plan), filter);
            if (alone.problem == null) {
                FixVerifier.undo(alone.commands);
            } else {
                leaveAlone(plan, alone.problem, leftAlone);
            }
        }
        wanted.removeIf(plan -> leftAlone.containsKey(plan.getRelation()));
        attempt = tryToFix(wanted, filter);
        return attempt.problem == null ? attempt.commands : fixWhatGoesTogether(wanted, attempt, filter, leftAlone);
    }

    /**
     * Fixes as many relations as possible of some that are sound each on its own, but not together.
     *
     * @param failed what came of trying them all
     */
    private static List<Command> fixWhatGoesTogether(List<FixPlan> plans, Attempt failed, PlanFilter filter,
            Map<Relation, String> leftAlone) {
        List<FixPlan> sound = new ArrayList<>();
        Deque<List<FixPlan>> toTry = new ArrayDeque<>(
            List.of(failed.selectSuspects(plans, false), failed.selectSuspects(plans, true)));
        for (int attempts = 1; !toTry.isEmpty(); attempts++) {
            List<FixPlan> part = toTry.poll();
            if (part.isEmpty()) continue;
            List<FixPlan> together = new ArrayList<>(sound);
            together.addAll(part);
            Attempt attempt = tryToFix(together, filter);
            if (attempt.problem == null) {
                FixVerifier.undo(attempt.commands);
                sound = together;
            } else if (part.size() > 1 && attempts < MAX_ATTEMPTS) {
                toTry.push(part.subList(part.size() / 2, part.size()));
                toTry.push(part.subList(0, part.size() / 2));
            } else {
                part.forEach(plan -> leaveAlone(plan, attempt.problem, leftAlone));
            }
        }

        Attempt attempt = tryToFix(sound, filter);
        if (attempt.problem != null) {
            throw new IllegalStateException(
                "Multipoly-Gone stopped a fix that would have damaged data. Nothing was changed. " + attempt.problem);
        }
        return attempt.commands;
    }

    private static void leaveAlone(FixPlan plan, String problem, Map<Relation, String> leftAlone) {
        leftAlone.put(plan.getRelation(), problem);
        Logging.warn("Multipoly-Gone: relation {0} left alone. {1}", plan.getRelation().getUniqueId(), problem);
    }

    /**
     * What came of trying to fix some relations.
     *
     * @param commands the commands, which have been executed if there is no problem
     * @param problem  what is wrong with the result, or null. Everything has been undone in that case.
     * @param suspects IDs of the relations that the problem is about, if known
     */
    private record Attempt(List<Command> commands, String problem, Set<Long> suspects) {

        /** Returns the plans that the problem could be about (all of them if not known), or the others. */
        List<FixPlan> selectSuspects(List<FixPlan> plans, boolean suspect) {
            return plans.stream()
                .filter(plan -> suspect == (suspects.isEmpty() || suspects.contains(plan.getRelation().getUniqueId())))
                .collect(Collectors.toList());
        }
    }

    private static Attempt tryToFix(List<FixPlan> plans, PlanFilter filter) {
        try {
            // Every time anew, because the plans contain new nodes that belong to the commands
            List<FixPlan> freshPlans = refreshPlans(plans);
            freshPlans.removeIf(plan -> !filter.test(plan) || parentsAreUnknown(plan));
            if (freshPlans.isEmpty()) {
                return new Attempt(List.of(), null, Set.of());
            }
            List<Command> commands = buildAllCommands(freshPlans);
            FixVerifier verifier = new FixVerifier(
                freshPlans.get(0).getRelation().getDataSet(), freshPlans, commands);
            FixVerifier.execute(commands);
            List<String> problems;
            try {
                problems = verifier.findProblems();
            } catch (RuntimeException e) {
                FixVerifier.undo(commands);
                throw e;
            }
            if (problems.isEmpty()) {
                return new Attempt(commands, null, Set.of());
            }
            FixVerifier.undo(commands);
            return new Attempt(List.of(), String.join("; ", problems), verifier.getSuspects());
        } catch (RuntimeException e) {
            Logging.error(e);
            return new Attempt(List.of(), e.toString(), Set.of());
        }
    }

    /**
     * Fixes all given plans, then re-analyzes the DataSet for newly fixable relations
     * and repeats until convergence. All changes are wrapped in a single SequenceCommand
     * so that Ctrl+Z undoes the entire operation.
     */
    public static Map<Relation, String> fixRelationsUntilConvergence(List<FixPlan> initialPlans) {
        return fixRelationsUntilConvergence(initialPlans, PlanFilter.ALL);
    }

    /**
     * @param filter applies to every pass, see {@link #fixRelations(List, PlanFilter)}
     * @return the relations left alone, see there. Earlier passes may have changed them.
     */
    static Map<Relation, String> fixRelationsUntilConvergence(List<FixPlan> initialPlans, PlanFilter filter) {
        Map<Relation, String> leftAlone = new LinkedHashMap<>();
        if (initialPlans.isEmpty()) {
            return leftAlone;
        }

        DataSet ds = initialPlans.get(0).getRelation().getDataSet();
        List<Command> allCommands = new ArrayList<>();
        List<FixPlan> currentPlans = initialPlans;
        Set<Set<String>> seen = new HashSet<>(Set.of(describe(initialPlans)));

        for (int iteration = 0; iteration < MAX_ITERATIONS && !currentPlans.isEmpty(); iteration++) {
            // Runs the commands directly to mutate the DataSet (without UndoRedoHandler)
            List<Command> passCommands;
            try {
                passCommands = buildAndExecute(currentPlans, filter, leftAlone);
            } catch (RuntimeException e) {
                FixVerifier.undo(allCommands); // earlier passes too
                throw e;
            }
            if (passCommands.isEmpty()) {
                break;
            }
            allCommands.addAll(passCommands);

            // Re-analyze for newly fixable relations
            List<FixPlan> newPlans = MultipolygonAnalyzer.findFixableRelations(ds);
            newPlans.removeIf(plan -> leftAlone.containsKey(plan.getRelation())
                || !filter.test(plan) || parentsAreUnknown(plan));
            // As long as something else is left to do than before, the next pass has a point
            boolean isNew = seen.add(describe(newPlans));
            if (newPlans.size() >= currentPlans.size() && !isNew) {
                Logging.warn("Multipoly-Gone: iteration changed nothing about the {0} fixable relations, stopping",
                    newPlans.size());
                break;
            }
            currentPlans = newPlans;
        }

        if (allCommands.isEmpty()) {
            return leftAlone;
        }

        // Undo all commands to restore original DataSet state
        FixVerifier.undo(allCommands);

        // Wrap everything and add to UndoRedoHandler (which replays as a single undoable unit)
        Command cmd = SequenceCommand.wrapIfNeeded(
            tr("Fix multipolygon/boundary relation(s)"), allCommands);
        UndoRedoHandler.getInstance().add(cmd);
        return leftAlone;
    }

    /** With the members, because the same can be left to do for other ones. */
    private static Set<String> describe(List<FixPlan> plans) {
        return plans.stream().map(plan -> plan.getRelation().getUniqueId() + " "
                + plan.getRelation().getMemberPrimitivesList().stream().map(OsmPrimitive::getUniqueId).collect(Collectors.toList()) + " " + plan.getDescription())
            .collect(Collectors.toSet());
    }

    /**
     * Re-analyzes the plans' relations against the current data and drops plans that no
     * longer apply.
     */
    private static List<FixPlan> refreshPlans(List<FixPlan> plans) {
        // Sort plans by relation ID for deterministic processing order
        List<FixPlan> sortedPlans = new ArrayList<>(plans);
        sortedPlans.sort(Comparator.comparingLong(p -> p.getRelation().getUniqueId()));

        // Re-analyze all relations upfront to get fresh plans with current geometry.
        // This prevents crashes when the user modifies the dataset (e.g., deletes or
        // adds nodes) between clicking Refresh and clicking Gone (issue #14).
        // Dedup ops are re-verified rather than re-analyzed (they're cross-relation).
        List<FixPlan> freshPlans = new ArrayList<>();
        for (FixPlan stalePlan : sortedPlans) {
            Relation relation = stalePlan.getRelation();
            if (relation.isDeleted()) {
                continue;
            }
            if (isDedupPlan(stalePlan)) {
                // Pure dedup plan — just re-verify
                if (isDedupStillValid(stalePlan)) {
                    freshPlans.add(stalePlan);
                }
            } else {
                // Extract any dedup ops from a merged plan, re-verify them separately
                List<FixOp> verifiedDedupOps = new ArrayList<>();
                for (FixOp op : stalePlan.getOperations()) {
                    if (op.getType() == FixOpType.DEDUPLICATE_WAYS) {
                        // Build a temporary plan to re-verify
                        FixPlan tempDedup = new FixPlan(relation, List.of(op), "",
                            stalePlan.isBoundary());
                        if (isDedupStillValid(tempDedup)) {
                            verifiedDedupOps.add(op);
                        }
                    }
                }
                FixPlan fresh = MultipolygonAnalyzer.reanalyze(relation);
                if (fresh != null && !verifiedDedupOps.isEmpty()) {
                    // Re-merge verified dedup ops with fresh per-relation plan
                    List<FixOp> merged = new ArrayList<>(verifiedDedupOps);
                    merged.addAll(fresh.getOperations());
                    freshPlans.add(new FixPlan(relation, merged,
                        fresh.getDescription(), fresh.isBoundary()));
                } else if (fresh != null) {
                    freshPlans.add(fresh);
                } else if (!verifiedDedupOps.isEmpty()) {
                    freshPlans.add(new FixPlan(relation, verifiedDedupOps,
                        "Deduplicate ways", stalePlan.isBoundary()));
                }
            }
        }

        return freshPlans;
    }

    private static List<Command> buildAllCommands(List<FixPlan> freshPlans) {
        Set<String> mpInsignificantTags = getInsignificantTagsForMultipolygon();
        Set<String> boundaryInsignificantTags = getInsignificantTagsForBoundary();

        // All processed relations should be ignored for cleanup referrer checks,
        // whether they are deleted or just modified
        Set<Relation> processedRelations = freshPlans.stream()
            .map(FixPlan::getRelation)
            .collect(Collectors.toSet());

        DataSet ds = freshPlans.get(0).getRelation().getDataSet();
        List<Command> allCommands = new ArrayList<>();
        Set<Way> waysToCleanup = new HashSet<>();
        Set<Way> waysRetainedByPlans = new HashSet<>();
        // Track {source-way-set} → consolidated-way across all plans so that when
        // multiple relations reference the exact same set of ways, consolidation is shared
        Map<Set<Way>, Way> globalConsolidations = new HashMap<>();
        // Ways that carry a dissolved relation's tags, so that no other plan retags or deletes them
        Map<Way, Map<String, String>> taggedWays = new HashMap<>();
        SharedWays sharedWays = new SharedWays();
        for (FixPlan plan : freshPlans) {
            for (FixOp op : plan.getOperations()) {
                if (op.getType() == FixOpType.DEDUPLICATE_WAYS) {
                    op.getDuplicateReplacements().forEach(r -> sharedWays.relyingOnShape.add(r.getSurvivor()));
                }
            }
        }

        Map<Way, Relation> newWaysMadeFor = new HashMap<>();
        for (FixPlan plan : freshPlans) {
            Set<String> insignificantTags = plan.isBoundary()
                ? boundaryInsignificantTags : mpInsignificantTags;
            List<Command> planCommands = buildCommandsForPlan(plan, waysToCleanup, waysRetainedByPlans,
                globalConsolidations, insignificantTags, taggedWays, sharedWays);
            for (Command cmd : planCommands) {
                if (cmd instanceof AddCommand) {
                    for (OsmPrimitive added : cmd.getParticipatingPrimitives()) {
                        if (added instanceof Way way) newWaysMadeFor.put(way, plan.getRelation());
                    }
                }
            }
            allCommands.addAll(planCommands);
        }

        // Cleanup pass: delete unused source ways.
        // Use the union of both tag sets — ways only enter waysToCleanup if the plan
        // that added them already deemed them cleanup-worthy using the correct per-type set.
        Set<String> unionInsignificantTags = new HashSet<>();
        unionInsignificantTags.addAll(mpInsignificantTags);
        unionInsignificantTags.addAll(boundaryInsignificantTags);

        Set<Way> waysAlreadyDeleted = new HashSet<>();
        for (Way way : waysToCleanup) {
            if (!waysAlreadyDeleted.contains(way)
                    && !waysRetainedByPlans.contains(way)
                    && !taggedWays.containsKey(way)
                    && isUnusedAfterBatch(way, processedRelations, unionInsignificantTags)) {
                allCommands.add(new DeleteCommand(way));
                waysAlreadyDeleted.add(way);
            }
        }

        dropUnusedNewWays(allCommands);

        // A plan can change a way in one step and then do away with it in the next
        allCommands.removeIf(cmd -> cmd instanceof ChangeCommand change
            && waysAlreadyDeleted.stream().anyMatch(way ->
                way.getPrimitiveId().equals(change.getNewOsmPrimitive().getPrimitiveId())));
        deleteUnusedNodes(ds, allCommands, waysAlreadyDeleted, unionInsignificantTags);

        HistoryKeeper.reuseDeletedWays(allCommands, newWaysMadeFor);
        return allCommands;
    }

    /**
     * Deletes the nodes that no way uses any more, and does not add new ones that none will use.
     * A node stays if it has tags of its own, if anything else uses it, or if that is not known.
     * Goes after the commands for the ways, so that undo brings back the nodes before the ways.
     */
    private static void deleteUnusedNodes(DataSet ds, List<Command> commands, Set<Way> deletedWays,
            Set<String> insignificantTags) {
        Set<Node> needed = new HashSet<>();
        // A way can be changed more than once, and only how it ends up counts
        Map<PrimitiveId, List<Node>> changedWays = new HashMap<>();
        Set<OsmPrimitive> losingNodes = new LinkedHashSet<>(deletedWays);
        for (Command cmd : commands) {
            if (cmd instanceof AddCommand) {
                for (OsmPrimitive added : cmd.getParticipatingPrimitives()) {
                    if (added instanceof Way w) needed.addAll(w.getNodes());
                }
            } else if (cmd instanceof ChangeCommand change && change.getNewOsmPrimitive() instanceof Way w) {
                changedWays.put(w.getPrimitiveId(), w.getNodes());
                losingNodes.add(ds.getPrimitiveById(w.getPrimitiveId()));
            }
        }
        changedWays.values().forEach(needed::addAll);
        commands.removeIf(cmd -> cmd instanceof AddCommand && cmd.getParticipatingPrimitives().stream()
            .allMatch(p -> p instanceof Node && !needed.contains(p)));

        Set<Node> candidates = new LinkedHashSet<>();
        losingNodes.forEach(way -> candidates.addAll(((Way) way).getNodes()));
        for (Node node : candidates) {
            if (!needed.contains(node) && node.isReferrersDownloaded()
                    && !hasSignificantTags(node, insignificantTags)
                    && losingNodes.containsAll(node.getReferrers())) {
                commands.add(new DeleteCommand(node));
            }
        }
    }

    /**
     * Drops new ways that would end up without tags and in no relation. A plan makes these
     * when a later step replaces the way that an earlier step made, for example when a
     * chained outer is then merged with its inner.
     * Only decided once all plans are built, because plans can share a new way.
     */
    private static void dropUnusedNewWays(List<Command> commands) {
        Set<OsmPrimitive> members = new HashSet<>();
        for (Command cmd : commands) {
            Collection<? extends OsmPrimitive> results = cmd instanceof ChangeCommand change
                ? List.of(change.getNewOsmPrimitive())
                : cmd instanceof AddCommand ? cmd.getParticipatingPrimitives() : List.of();
            for (OsmPrimitive result : results) {
                if (result instanceof Relation r) members.addAll(r.getMemberPrimitives());
            }
        }
        commands.removeIf(cmd -> cmd instanceof AddCommand && cmd.getParticipatingPrimitives().stream()
            .allMatch(p -> p instanceof Way && !p.hasKeys() && !members.contains(p)));
    }

    private static List<Command> buildCommandsForPlan(FixPlan plan, Set<Way> waysToCleanup,
            Set<Way> waysRetainedByPlans,
            Map<Set<Way>, Way> globalConsolidations, Set<String> insignificantTags,
            Map<Way, Map<String, String>> taggedWays, SharedWays sharedWays) {
        List<Command> commands = new ArrayList<>();
        Relation relation = plan.getRelation();
        DataSet ds = relation.getDataSet();
        Map<String, String> tags = plan.isBoundary()
            ? java.util.Collections.emptyMap()
            : getTransferrableTags(relation);

        // Track Ring -> Way mapping for cross-stage references
        Map<WayChainBuilder.Ring, Way> ringToWay = new HashMap<>();

        // Track relation member modifications
        Set<Way> membersToRemove = new HashSet<>();
        Map<Way, Way> memberReplacements = new HashMap<>();
        // Extra members to add (e.g., additional decomposed sub-ring ways for boundaries)
        List<RelationMember> extraMembers = new ArrayList<>();
        // Duplicate way -> identical way that takes its place in whatever members remain
        Map<Way, Way> survivors = new HashMap<>();
        boolean relationDeleted = false;
        boolean splitHandled = false;

        for (FixOp op : plan.getOperations()) {
            switch (op.getType()) {
                case CONSOLIDATE_RINGS -> {
                    for (WayChainBuilder.Ring ring : op.getRings()) {
                        Set<Way> sourceSet = new HashSet<>(ring.getSourceWays());
                        // Check if these exact source ways were already consolidated by a prior plan
                        Way existing = globalConsolidations.get(sourceSet);
                        if (existing != null) {
                            ringToWay.put(ring, existing);
                            for (Way src : ring.getSourceWays()) {
                                memberReplacements.put(src, existing);
                            }
                        } else {
                            ConsolidationTarget ct = selectConsolidationTarget(
                                ring.getNodes(), ring.getSourceWays(),
                                relation, ds, insignificantTags, sharedWays, commands);
                            waysToCleanup.addAll(ct.toCleanup);
                            ringToWay.put(ring, ct.targetWay);
                            for (Way src : ring.getSourceWays()) {
                                memberReplacements.put(src, ct.targetWay);
                            }
                            globalConsolidations.put(sourceSet, ct.targetWay);
                        }
                    }
                }

                case DECOMPOSE_SELF_INTERSECTIONS -> {
                    for (DecomposedRing decomp : op.getDecomposedRings()) {
                        // Add new intersection nodes to the DataSet
                        for (Node node : decomp.getNewIntersectionNodes()) {
                            commands.add(new AddCommand(ds, node));
                        }
                        // Create a Way for each sub-ring
                        for (WayChainBuilder.Ring subRing : decomp.getSubRings()) {
                            Way newWay = new Way();
                            newWay.setNodes(subRing.getNodes());
                            commands.add(new AddCommand(ds, newWay));
                            ringToWay.put(subRing, newWay);
                        }
                        // Queue original source ways for cleanup
                        waysToCleanup.addAll(decomp.getOriginalRing().getSourceWays());
                        // Map source ways to the first sub-ring way for member replacement
                        Way firstSubWay = ringToWay.get(decomp.getSubRings().get(0));
                        for (Way src : decomp.getOriginalRing().getSourceWays()) {
                            memberReplacements.put(src, firstSubWay);
                        }
                        // If the relation survives, the other sub-rings are members too
                        for (int i = 1; i < decomp.getSubRings().size(); i++) {
                            extraMembers.add(new RelationMember("outer",
                                ringToWay.get(decomp.getSubRings().get(i))));
                        }
                    }
                }

                case CONSOLIDATE_INNERS -> {
                    for (ConsolidatedInnerGroup group :
                            op.getConsolidatedInnerGroups()) {
                        WayChainBuilder.Ring mergedRing = group.getMergedRing();
                        List<Way> allSourceWays = new ArrayList<>();
                        for (WayChainBuilder.Ring srcRing : group.getSourceRings()) {
                            allSourceWays.addAll(srcRing.getSourceWays());
                        }

                        ConsolidationTarget ct = selectConsolidationTarget(
                            mergedRing.getNodes(), allSourceWays,
                            relation, ds, insignificantTags, sharedWays, commands);
                        waysToCleanup.addAll(ct.toCleanup);
                        ringToWay.put(mergedRing, ct.targetWay);
                        for (Way src : allSourceWays) {
                            memberReplacements.put(src, ct.targetWay);
                        }
                    }
                }

                case EXTRACT_OUTERS -> {
                    for (WayChainBuilder.Ring ring : op.getRings()) {
                        waysToCleanup.addAll(
                            tagRingWay(ring, ringToWay, tags, ds, insignificantTags, taggedWays, commands));
                        // Mark the consolidated way (if any) and source ways for removal from relation
                        Way consolidated = ringToWay.get(ring);
                        if (consolidated != null) {
                            membersToRemove.add(consolidated);
                        }
                        membersToRemove.addAll(ring.getSourceWays());
                    }
                }

                case EXTRACT_INNERS -> {
                    // Remove edge-sharing tagged inners from the relation.
                    // The source ways are NOT deleted — they remain as standalone tagged ways.
                    for (WayChainBuilder.Ring ring : op.getRings()) {
                        membersToRemove.addAll(ring.getSourceWays());
                    }
                    for (Way extra : reshapeOuters(op, relation, ds, insignificantTags, ringToWay,
                            memberReplacements, waysToCleanup, sharedWays, globalConsolidations.values(), commands)) {
                        extraMembers.add(new RelationMember("outer", extra));
                    }
                }

                case DISSOLVE -> {
                    for (WayChainBuilder.Ring ring : op.getRings()) {
                        waysToCleanup.addAll(
                            tagRingWay(ring, ringToWay, tags, ds, insignificantTags, taggedWays, commands));
                    }
                    commands.add(new DeleteCommand(relation));
                    relationDeleted = true;
                }

                case TOUCHING_INNER_MERGE -> {
                    // Add any new intersection nodes (e.g., from self-intersecting inner merges)
                    if (op.getNewNodes() != null) {
                        for (Node newNode : op.getNewNodes()) {
                            commands.add(new AddCommand(ds, newNode));
                        }
                    }
                    for (List<Node> wayNodes : op.getMergedWays()) {
                        Way newWay = new Way();
                        newWay.setNodes(wayNodes);
                        newWay.setKeys(tags);
                        commands.add(new AddCommand(ds, newWay));
                    }
                    // Collect source ways from relation members for cleanup
                    for (RelationMember member : relation.getMembers()) {
                        if (member.isWay() && !membersToRemove.contains(member.getWay())) {
                            waysToCleanup.add(member.getWay());
                        }
                    }
                    commands.add(new DeleteCommand(relation));
                    relationDeleted = true;
                }

                case SPLIT_RELATION -> {
                    relationDeleted = buildCommandsForSplit(op, relation, ds, tags,
                        insignificantTags, commands, waysToCleanup, waysRetainedByPlans,
                        taggedWays, sharedWays, survivors, membersToRemove);
                    splitHandled = true;
                }

                case DEDUPLICATE_WAYS -> {
                    for (DuplicateWayReplacement repl : op.getDuplicateReplacements()) {
                        survivors.putIfAbsent(repl.getDuplicate(), repl.getSurvivor());
                        waysToCleanup.add(repl.getDuplicate());
                        if (relation.getMemberPrimitives().contains(repl.getSurvivor())) {
                            // Whatever happens to that one, nothing has to take the duplicate's place
                            membersToRemove.add(repl.getDuplicate());
                        }
                    }
                }
            }
        }

        // If the relation survives (partial ops), apply accumulated member changes
        if (!relationDeleted && !splitHandled && (!membersToRemove.isEmpty() || !memberReplacements.isEmpty()
                || !extraMembers.isEmpty() || !survivors.isEmpty())) {
            Relation modified = new Relation(relation);
            List<RelationMember> newMembers = new ArrayList<>();
            Set<RelationMember> alreadyReplaced = new HashSet<>();
            Set<RelationMember> alreadyAdded = new HashSet<>();

            for (RelationMember member : relation.getMembers()) {
                if (!member.isWay()) {
                    newMembers.add(member);
                    continue;
                }
                Way way = member.getWay();

                // Was this way replaced by a consolidated ring?
                if (memberReplacements.containsKey(way)) {
                    Way replacement = memberReplacements.get(way);
                    RelationMember newMember = new RelationMember(member.getRole(), replacement);
                    // Skip if the replacement was itself extracted (e.g., consolidated then extracted)
                    if (!membersToRemove.contains(replacement) && addOnce(newMember, alreadyReplaced)) {
                        newMembers.add(newMember);
                    }
                    continue;
                }

                // Was this way extracted?
                if (membersToRemove.contains(way)) {
                    continue;
                }

                // Deduplicate: skip if this way was already added (handles input relations
                // with the same way listed as a member multiple times)
                if (!addOnce(member, alreadyAdded)) {
                    continue;
                }

                newMembers.add(member);
            }
            // Add any extra members (e.g., additional decomposed sub-ring ways)
            for (RelationMember extra : extraMembers) {
                if (!membersToRemove.contains(extra.getWay())) {
                    newMembers.add(extra);
                }
            }
            newMembers = replaceDuplicates(newMembers, survivors, sharedWays);
            modified.setMembers(newMembers);
            commands.add(new ChangeCommand(relation, modified));

            // Record retained way members so the cross-plan cleanup pass
            // does not delete ways still needed by this surviving relation
            for (RelationMember m : newMembers) {
                if (m.isWay()) {
                    waysRetainedByPlans.add(m.getWay());
                }
            }
        } else if (!relationDeleted && !splitHandled) {
            // Relation survives without member changes — all current members are retained
            for (RelationMember m : relation.getMembers()) {
                if (m.isWay()) {
                    waysRetainedByPlans.add(m.getWay());
                }
            }
        }

        return commands;
    }

    /**
     * Adds a member to the set. A way can be there as an outer and as an inner, but it makes no
     * difference whether an outer has the role "outer" or none.
     *
     * @return false if it was there already
     */
    private static boolean addOnce(RelationMember member, Set<RelationMember> added) {
        return added.add(new RelationMember("inner".equals(member.getRole()) ? "inner" : "outer", member.getMember()));
    }

    /**
     * Puts the surviving way in the place of each duplicate. Done last, on the members that remain:
     * other steps know the relation's ways by the duplicate, and may have used it up already.
     */
    private static List<RelationMember> replaceDuplicates(List<RelationMember> members,
            Map<Way, Way> survivors, SharedWays sharedWays) {
        List<RelationMember> result = new ArrayList<>();
        Set<RelationMember> added = new HashSet<>();
        for (RelationMember member : members) {
            if (member.isWay()) addOnce(member, added);
        }
        for (RelationMember member : members) {
            Way survivor = member.isWay() ? survivors.get(member.getWay()) : null;
            if (survivor == null || sharedWays.reshaped.contains(member.getWay())) {
                result.add(member);
                continue;
            }
            RelationMember replacement = new RelationMember(member.getRole(), survivor);
            if (addOnce(replacement, added)) {
                result.add(replacement);
            }
        }
        return result;
    }

    /**
     * Builds commands for a SPLIT_RELATION operation. Each component is processed
     * independently through the sub-operation pipeline, then non-dissolving components
     * become sub-relations while the largest is kept in the original relation.
     *
     * @param survivors see {@link #replaceDuplicates}
     * @return true if the relation was deleted (all components dissolved)
     */
    private static boolean buildCommandsForSplit(FixOp op, Relation relation, DataSet ds,
            Map<String, String> tags, Set<String> insignificantTags,
            List<Command> commands, Set<Way> waysToCleanup,
            Set<Way> waysRetainedByPlans,
            Map<Way, Map<String, String>> taggedWays, SharedWays sharedWays, Map<Way, Way> survivors,
            Set<Way> duplicates) {
        Set<Way> waysToRemoveFromRelation = new HashSet<>(duplicates);
        Map<Way, Way> splitReplacements = new HashMap<>();
        List<List<RelationMember>> subRelationMemberLists = new ArrayList<>();

        for (ComponentResult comp : op.getComponents()) {
            if (comp == null) continue;

            Map<WayChainBuilder.Ring, Way> compRingToWay = new HashMap<>();
            Map<Way, Way> compReplacements = new HashMap<>();
            List<Way> compExtraOuters = new ArrayList<>();
            Set<Way> compExtracted = new HashSet<>();

            for (FixOp subOp : comp.getOperations()) {
                switch (subOp.getType()) {
                    case CONSOLIDATE_RINGS -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            ConsolidationTarget ct = selectConsolidationTarget(
                                ring.getNodes(), ring.getSourceWays(),
                                relation, ds, insignificantTags, sharedWays, commands);
                            waysToCleanup.addAll(ct.toCleanup);
                            compRingToWay.put(ring, ct.targetWay);
                            for (Way src : ring.getSourceWays()) {
                                splitReplacements.put(src, ct.targetWay);
                                compReplacements.put(src, ct.targetWay);
                            }
                        }
                    }
                    case CONSOLIDATE_INNERS -> {
                        for (ConsolidatedInnerGroup group :
                                subOp.getConsolidatedInnerGroups()) {
                            WayChainBuilder.Ring mergedRing = group.getMergedRing();
                            List<Way> allSrcWays = new ArrayList<>();
                            for (WayChainBuilder.Ring srcRing : group.getSourceRings()) {
                                allSrcWays.addAll(srcRing.getSourceWays());
                            }

                            ConsolidationTarget ct = selectConsolidationTarget(
                                mergedRing.getNodes(), allSrcWays,
                                relation, ds, insignificantTags, sharedWays, commands);
                            waysToCleanup.addAll(ct.toCleanup);
                            compRingToWay.put(mergedRing, ct.targetWay);
                            for (Way src : allSrcWays) {
                                splitReplacements.put(src, ct.targetWay);
                                compReplacements.put(src, ct.targetWay);
                            }
                        }
                    }
                    case DECOMPOSE_SELF_INTERSECTIONS -> {
                        for (DecomposedRing decomp : subOp.getDecomposedRings()) {
                            for (Node node : decomp.getNewIntersectionNodes()) {
                                commands.add(new AddCommand(ds, node));
                            }
                            for (WayChainBuilder.Ring subRing : decomp.getSubRings()) {
                                Way newWay = new Way();
                                newWay.setNodes(subRing.getNodes());
                                commands.add(new AddCommand(ds, newWay));
                                compRingToWay.put(subRing, newWay);
                            }
                            waysToCleanup.addAll(decomp.getOriginalRing().getSourceWays());
                            Way firstSubWay = compRingToWay.get(decomp.getSubRings().get(0));
                            for (Way src : decomp.getOriginalRing().getSourceWays()) {
                                splitReplacements.put(src, firstSubWay);
                                compReplacements.put(src, firstSubWay);
                            }
                            for (WayChainBuilder.Ring subRing : decomp.getSubRings()) {
                                Way subWay = compRingToWay.get(subRing);
                                if (subWay != firstSubWay) compExtraOuters.add(subWay);
                            }
                        }
                    }
                    case EXTRACT_INNERS -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            waysToRemoveFromRelation.addAll(ring.getSourceWays());
                        }
                        compExtraOuters.addAll(reshapeOuters(subOp, relation, ds, insignificantTags,
                            compRingToWay, compReplacements, waysToCleanup, sharedWays, List.of(), commands));
                        splitReplacements.putAll(compReplacements);
                    }
                    case EXTRACT_OUTERS -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            waysToCleanup.addAll(
                                tagRingWay(ring, compRingToWay, tags, ds, insignificantTags, taggedWays, commands));
                            waysToRemoveFromRelation.addAll(ring.getSourceWays());
                            Way consolidated = compRingToWay.get(ring);
                            compExtracted.addAll(consolidated != null ? List.of(consolidated) : ring.getSourceWays());
                        }
                    }
                    case DISSOLVE -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            waysToCleanup.addAll(
                                tagRingWay(ring, compRingToWay, tags, ds, insignificantTags, taggedWays, commands));
                        }
                        waysToRemoveFromRelation.addAll(comp.getOuterWays());
                        waysToRemoveFromRelation.addAll(comp.getInnerWays());
                    }
                    case TOUCHING_INNER_MERGE -> {
                        if (subOp.getNewNodes() != null) {
                            for (Node newNode : subOp.getNewNodes()) {
                                commands.add(new AddCommand(ds, newNode));
                            }
                        }
                        for (List<Node> wayNodes : subOp.getMergedWays()) {
                            Way newWay = new Way();
                            newWay.setNodes(wayNodes);
                            newWay.setKeys(tags);
                            commands.add(new AddCommand(ds, newWay));
                        }
                        waysToRemoveFromRelation.addAll(comp.getOuterWays());
                        waysToRemoveFromRelation.addAll(comp.getInnerWays());
                        waysToCleanup.addAll(comp.getOuterWays());
                        waysToCleanup.addAll(comp.getInnerWays());
                    }
                    default -> { }
                }
            }

            // Non-dissolving component: build member list for a sub-relation
            if (!comp.dissolvesCompletely()) {
                Set<Way> compWaySet = new HashSet<>();
                compWaySet.addAll(comp.getOuterWays());
                compWaySet.addAll(comp.getInnerWays());
                List<RelationMember> subMembers = new ArrayList<>();
                Set<RelationMember> alreadyReplacedInComp = new HashSet<>();
                Set<RelationMember> alreadyAddedInComp = new HashSet<>();

                for (RelationMember member : relation.getMembers()) {
                    if (!member.isWay()) continue;
                    Way way = member.getWay();
                    if (!compWaySet.contains(way)) continue;

                    if (compReplacements.containsKey(way)) {
                        Way replacement = compReplacements.get(way);
                        RelationMember newMember = new RelationMember(member.getRole(), replacement);
                        if (!compExtracted.contains(replacement) && addOnce(newMember, alreadyReplacedInComp)) {
                            subMembers.add(newMember);
                        }
                    } else if (!compExtracted.contains(way) && addOnce(member, alreadyAddedInComp)) {
                        subMembers.add(member);
                    }
                }
                for (Way extra : compExtraOuters) {
                    if (!compExtracted.contains(extra)) subMembers.add(new RelationMember("outer", extra));
                }
                if (!subMembers.isEmpty()) {
                    subRelationMemberLists.add(subMembers);
                }
                waysToRemoveFromRelation.addAll(comp.getOuterWays());
                waysToRemoveFromRelation.addAll(comp.getInnerWays());
            }
        }

        // Create sub-relations: keep the largest in the original relation,
        // create new relations for the rest
        List<RelationMember> keptMembers = List.of();
        if (!subRelationMemberLists.isEmpty()) {
            int largestIdx = 0;
            for (int i = 1; i < subRelationMemberLists.size(); i++) {
                if (subRelationMemberLists.get(i).size() > subRelationMemberLists.get(largestIdx).size()) {
                    largestIdx = i;
                }
            }

            Map<String, String> relTags = new java.util.LinkedHashMap<>(relation.getKeys());
            relTags.remove(SOURCE);
            for (int i = 0; i < subRelationMemberLists.size(); i++) {
                if (i == largestIdx) continue;
                Relation subRel = new Relation();
                subRel.setKeys(relTags);
                List<RelationMember> subMembers =
                    replaceDuplicates(subRelationMemberLists.get(i), survivors, sharedWays);
                subRel.setMembers(subMembers);
                commands.add(new AddCommand(ds, subRel));
                for (RelationMember m : subMembers) {
                    if (m.isWay()) {
                        waysRetainedByPlans.add(m.getWay());
                    }
                }
            }

            // Un-mark the largest component's ways from removal
            keptMembers = subRelationMemberLists.get(largestIdx);
            Set<Way> keptWays = new HashSet<>();
            for (RelationMember m : keptMembers) {
                if (m.isWay()) {
                    keptWays.add(m.getWay());
                    waysToRemoveFromRelation.remove(m.getWay());
                }
            }
            for (Map.Entry<Way, Way> entry : splitReplacements.entrySet()) {
                if (keptWays.contains(entry.getValue())) {
                    waysToRemoveFromRelation.remove(entry.getKey());
                }
            }
        }

        // Modify the original relation: remove consumed/split-out members,
        // replace consolidated ones
        Relation modified = new Relation(relation);
        List<RelationMember> splitMembers = new ArrayList<>();
        Set<RelationMember> alreadyReplacedInSplit = new HashSet<>();
        Set<RelationMember> alreadyAddedInSplit = new HashSet<>();

        for (RelationMember member : relation.getMembers()) {
            if (!member.isWay()) {
                splitMembers.add(member);
                continue;
            }
            Way way = member.getWay();

            if (waysToRemoveFromRelation.contains(way)) {
                continue;
            }

            if (splitReplacements.containsKey(way)) {
                Way replacement = splitReplacements.get(way);
                RelationMember newMember = new RelationMember(member.getRole(), replacement);
                if (addOnce(newMember, alreadyReplacedInSplit)) {
                    splitMembers.add(newMember);
                }
                continue;
            }

            if (!addOnce(member, alreadyAddedInSplit)) {
                continue;
            }
            splitMembers.add(member);
        }
        // Outers that this fix made from part of a member
        for (RelationMember m : keptMembers) {
            if (m.isWay() && m.getWay().getDataSet() == null
                    && splitMembers.stream().noneMatch(s -> s.getMember() == m.getMember())) {
                splitMembers.add(m);
            }
        }

        if (splitMembers.isEmpty()) {
            commands.add(new DeleteCommand(relation));
            return true;
        } else {
            splitMembers = replaceDuplicates(splitMembers, survivors, sharedWays);
            modified.setMembers(splitMembers);
            commands.add(new ChangeCommand(relation, modified));
            for (RelationMember m : splitMembers) {
                if (m.isWay()) {
                    waysRetainedByPlans.add(m.getWay());
                }
            }
            return false;
        }
    }

    /** Returns true if the plan consists solely of DEDUPLICATE_WAYS operations. */
    private static boolean isDedupPlan(FixPlan plan) {
        return plan.getOperations().stream()
            .allMatch(op -> op.getType() == FixOpType.DEDUPLICATE_WAYS);
    }

    /**
     * Re-verifies that a dedup plan is still valid: the relation still has the
     * duplicate way as a member, the duplicate and survivor still exist and still
     * have matching geometry, and the tag preconditions still hold.
     */
    private static boolean isDedupStillValid(FixPlan plan) {
        Set<Way> memberWays = plan.getMemberWays();
        for (FixOp op : plan.getOperations()) {
            if (op.getDuplicateReplacements() == null) return false;
            for (DuplicateWayReplacement repl : op.getDuplicateReplacements()) {
                Way dup = repl.getDuplicate();
                Way surv = repl.getSurvivor();
                if (dup.isDeleted() || surv.isDeleted()) return false;
                if (!memberWays.contains(dup)) return false;
                if (!dup.isClosed() || !surv.isClosed()) return false;
                if (!isSameOutline(dup.getNodes(), surv.getNodes())) return false;
            }
        }
        return true;
    }

    private static Map<String, String> getTransferrableTags(Relation relation) {
        Map<String, String> tags = new java.util.LinkedHashMap<>(relation.getKeys());
        tags.remove("type");
        tags.remove(SOURCE);
        tags.keySet().removeIf(k -> k.startsWith("_"));
        // When the multipolygon confers area status to tags that are linear by
        // default (e.g. highway=pedestrian), add area=yes so the closed way
        // retains area semantics after dissolution.  Uses JOSM's own
        // hasAreaTags() logic to decide.
        if (!tags.containsKey("area")) {
            Way probe = new Way();
            probe.setKeys(tags);
            if (!probe.hasAreaTags()) {
                tags.put("area", "yes");
            }
        }
        return tags;
    }

    private static boolean isUnusedAfterBatch(Way way, Set<Relation> processedRelations,
            Set<String> insignificantTags) {
        // Fail-closed: without complete referrer info we cannot prove the way is unused.
        // Refuse to delete rather than risk breaking a parent relation we haven't seen.
        if (!way.isReferrersDownloaded()) {
            return false;
        }
        for (OsmPrimitive referrer : way.getReferrers()) {
            if (referrer instanceof Relation r && !processedRelations.contains(r)) {
                return false;
            }
        }

        for (String key : way.getKeys().keySet()) {
            if (!insignificantTags.contains(key)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns true if the given way is referenced by any relation other than {@code currentRelation}.
     * A shared way must not be reused (geometry-changed) because other relations depend on its nodes.
     */
    private static boolean isSharedWithOtherRelation(Way way, Relation currentRelation) {
        // Fail-closed: without complete referrer info we cannot prove the way is unshared.
        // Treat it as shared to prevent silently rewriting its nodes under a parent we
        // haven't downloaded.
        if (!way.isReferrersDownloaded()) {
            return true;
        }
        for (OsmPrimitive referrer : way.getReferrers()) {
            if (referrer instanceof Relation r && r != currentRelation) {
                return true;
            }
        }
        return false;
    }

    static boolean hasSignificantTags(OsmPrimitive primitive, Set<String> insignificantTags) {
        return hasSignificantTags(primitive.getKeys(), insignificantTags);
    }

    static boolean hasSignificantTags(Map<String, String> tags, Set<String> insignificantTags) {
        for (String key : tags.keySet()) {
            if (!insignificantTags.contains(key)) {
                return true;
            }
        }
        return false;
    }

    static Set<String> getInsignificantTagsForMultipolygon() {
        return loadInsignificantTags(MultipolyGonePreferences.PREF_INSIGNIFICANT_TAGS_MP);
    }

    static Set<String> getInsignificantTagsForBoundary() {
        return loadInsignificantTags(MultipolyGonePreferences.PREF_INSIGNIFICANT_TAGS_BOUNDARY);
    }

    private static Set<String> loadInsignificantTags(String prefKey) {
        Set<String> tags = new HashSet<>();

        String pref = Config.getPref().get(prefKey,
            MultipolyGonePreferences.DEFAULT_INSIGNIFICANT_TAGS);
        for (String tag : pref.split(";")) {
            String trimmed = tag.trim();
            if (!trimmed.isEmpty()) {
                tags.add(trimmed);
            }
        }

        if (Config.getPref().getBoolean(MultipolyGonePreferences.PREF_USE_DISCARDABLE_KEYS, true)) {
            tags.addAll(AbstractPrimitive.getDiscardableKeys());
        }

        return tags;
    }

    /**
     * Searches the DataSet for a closed way whose node sequence represents
     * the same cyclic ring as {@code ringNodes}, considering rotations and
     * reversals. Candidate ways that are source ways of this ring are excluded.
     *
     * @param ringNodes  the closed node list [A,B,C,...,A] (first == last)
     * @param sourceWays ways being consumed to form this ring (excluded from search)
     * @return matching Way if found, or null
     */
    static Way findMatchingWayInDataSet(List<Node> ringNodes, Set<Way> sourceWays) {
        int ringSize = ringNodes.size();
        Node anchor = ringNodes.get(0);
        for (OsmPrimitive referrer : anchor.getReferrers()) {
            if (!(referrer instanceof Way candidate)) continue;
            if (candidate.isDeleted() || candidate.isIncomplete()) continue;
            if (sourceWays.contains(candidate)) continue;
            if (!candidate.isClosed()) continue;
            if (candidate.getNodesCount() != ringSize) continue;
            if (ringsMatch(ringNodes, candidate.getNodes())) {
                return candidate;
            }
        }
        return null;
    }

    /** Like {@link #ringsMatch}, but a node that is there twice in a row counts once. */
    static boolean isSameOutline(List<Node> a, List<Node> b) {
        return ringsMatch(withoutRepeats(a), withoutRepeats(b));
    }

    private static List<Node> withoutRepeats(List<Node> nodes) {
        List<Node> result = new ArrayList<>(nodes.size());
        for (Node node : nodes) {
            if (result.isEmpty() || result.get(result.size() - 1) != node) result.add(node);
        }
        return result;
    }

    /**
     * Returns true if {@code candidateNodes} represents the same cyclic ring
     * as {@code ringNodes} (same nodes in same cyclic order, forward or reverse).
     * Both lists must have the same length and represent closed ways (first == last).
     */
    static boolean ringsMatch(List<Node> ringNodes, List<Node> candidateNodes) {
        if (ringNodes.size() != candidateNodes.size()) return false;
        int n = ringNodes.size() - 1; // unique node count (exclude closing duplicate)
        Node startNode = ringNodes.get(0);
        for (int startIdx = 0; startIdx < n; startIdx++) {
            if (!candidateNodes.get(startIdx).equals(startNode)) continue;
            // Try forward direction
            boolean forward = true;
            for (int i = 0; i < n && forward; i++) {
                if (!candidateNodes.get((startIdx + i) % n).equals(ringNodes.get(i))) {
                    forward = false;
                }
            }
            if (forward) return true;
            // Try reverse direction
            boolean reverse = true;
            for (int i = 0; i < n && reverse; i++) {
                if (!candidateNodes.get((startIdx - i + n) % n).equals(ringNodes.get(i))) {
                    reverse = false;
                }
            }
            if (reverse) return true;
        }
        return false;
    }
}
