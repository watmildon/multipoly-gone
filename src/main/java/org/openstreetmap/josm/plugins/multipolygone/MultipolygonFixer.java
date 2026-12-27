package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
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
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

import org.openstreetmap.josm.spi.preferences.Config;
import org.openstreetmap.josm.tools.Logging;

public class MultipolygonFixer {

    private static final int MAX_ITERATIONS = 10;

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

    /**
     * Selects or creates a target way for a consolidated ring.
     * Handles reusing existing matching ways, reusing untagged source ways when
     * tagged sources exist, or creating new ways.
     */
    private static ConsolidationTarget selectConsolidationTarget(
            List<Node> ringNodes, List<Way> sourceWays,
            Relation relation, DataSet ds, Set<String> insignificantTags,
            List<Command> commands) {
        Set<Way> sourceSet = new HashSet<>(sourceWays);
        Set<Way> toCleanup = new HashSet<>();

        // Check if an existing closed way in the DataSet already has this geometry
        Way existingMatch = findMatchingWayInDataSet(ringNodes, sourceSet);
        if (existingMatch != null) {
            toCleanup.addAll(sourceWays);
            return new ConsolidationTarget(existingMatch, toCleanup);
        }

        // Check if any source way has significant tags; if so, reuse an untagged source way
        boolean anyTagged = false;
        Way reusableWay = null;
        for (Way src : sourceWays) {
            if (hasSignificantTags(src, insignificantTags)) {
                anyTagged = true;
            } else if (reusableWay == null && !isSharedWithOtherRelation(src, relation)) {
                reusableWay = src;
            }
        }

        Way targetWay;
        if (anyTagged && reusableWay != null) {
            Way modified = new Way(reusableWay);
            modified.setNodes(ringNodes);
            commands.add(new ChangeCommand(reusableWay, modified));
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
            newTags.putAll(tags);
            taggedWays.put(targetWay, newTags);
            if (targetWay.getDataSet() != null) {
                for (Map.Entry<String, String> tag : tags.entrySet()) {
                    commands.add(new ChangePropertyCommand(targetWay, tag.getKey(), tag.getValue()));
                }
            } else {
                targetWay.setKeys(newTags);
            }
        }
        return Set.of();
    }

    private static void addTaggedWay(WayChainBuilder.Ring ring, Map<String, String> tags,
            DataSet ds, List<Command> commands) {
        Way newWay = new Way();
        newWay.setNodes(ring.getNodes());
        newWay.setKeys(tags);
        commands.add(new AddCommand(ds, newWay));
    }

    /**
     * Schedules nodes for deferred cleanup. Nodes from {@code sourceWays} that are not
     * referenced by the merged ways and not used by any non-cleanup way are added to
     * {@code nodesToCleanup}.
     */
    private static void scheduleNodeCleanup(Set<Node> mergedNodes,
            List<Way> sourceWays, Set<Way> waysToCleanup, Set<Node> nodesToCleanup) {
        Set<Node> sourceNodes = new HashSet<>();
        for (Way w : sourceWays) {
            sourceNodes.addAll(w.getNodes());
        }
        for (Node node : sourceNodes) {
            if (!mergedNodes.contains(node)) {
                // Fail-closed: if we don't know all the node's referrers, don't delete it.
                if (!node.isReferrersDownloaded()) {
                    continue;
                }
                boolean usedElsewhere = node.getReferrers().stream()
                    .anyMatch(r -> r instanceof Way w && !waysToCleanup.contains(w));
                if (!usedElsewhere) {
                    nodesToCleanup.add(node);
                }
            }
        }
    }

    public static void fixRelations(List<FixPlan> plans) {
        if (plans.isEmpty()) {
            return;
        }

        List<Command> allCommands = buildAndExecute(plans);
        if (allCommands.isEmpty()) {
            return;
        }
        FixVerifier.undo(allCommands); // UndoRedoHandler runs them again as one step

        Logging.info("Multipoly-Gone: executing {0} commands for {1} plan(s)", allCommands.size(), plans.size());
        Command cmd = SequenceCommand.wrapIfNeeded(
            tr("Fix multipolygon/boundary relation(s)"), allCommands);
        UndoRedoHandler.getInstance().add(cmd);
    }

    /**
     * Runs one pass of fixes and checks the result, leaving the commands executed.
     *
     * @return the executed commands
     * @throws IllegalStateException if the fixes would damage the data (issue #23). Nothing
     *     is left changed, and JOSM reports the error to the user.
     */
    private static List<Command> buildAndExecute(List<FixPlan> plans) {
        List<FixPlan> freshPlans = refreshPlans(plans);
        if (freshPlans.isEmpty()) {
            return List.of();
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
        if (!problems.isEmpty()) {
            FixVerifier.undo(commands);
            throw new IllegalStateException(
                "Multipoly-Gone stopped a fix that would have damaged data. Nothing was changed. "
                + String.join("; ", problems));
        }
        return commands;
    }

    /**
     * Fixes all given plans, then re-analyzes the DataSet for newly fixable relations
     * and repeats until convergence. All changes are wrapped in a single SequenceCommand
     * so that Ctrl+Z undoes the entire operation.
     */
    public static void fixRelationsUntilConvergence(List<FixPlan> initialPlans) {
        if (initialPlans.isEmpty()) {
            return;
        }

        DataSet ds = initialPlans.get(0).getRelation().getDataSet();
        List<Command> allCommands = new ArrayList<>();
        List<FixPlan> currentPlans = initialPlans;

        for (int iteration = 0; iteration < MAX_ITERATIONS && !currentPlans.isEmpty(); iteration++) {
            // Runs the commands directly to mutate the DataSet (without UndoRedoHandler)
            List<Command> passCommands;
            try {
                passCommands = buildAndExecute(currentPlans);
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
            if (newPlans.size() >= currentPlans.size()) {
                Logging.warn("Multipoly-Gone: iteration did not reduce fixable count ({0} -> {1}), stopping",
                    currentPlans.size(), newPlans.size());
                break;
            }
            currentPlans = newPlans;
        }

        if (allCommands.isEmpty()) {
            return;
        }

        // Undo all commands to restore original DataSet state
        FixVerifier.undo(allCommands);

        // Wrap everything and add to UndoRedoHandler (which replays as a single undoable unit)
        Command cmd = SequenceCommand.wrapIfNeeded(
            tr("Fix multipolygon/boundary relation(s)"), allCommands);
        UndoRedoHandler.getInstance().add(cmd);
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

        List<Command> allCommands = new ArrayList<>();
        Set<Way> waysToCleanup = new HashSet<>();
        Set<Way> waysRetainedByPlans = new HashSet<>();
        Set<Node> nodesToCleanup = new HashSet<>();
        // Track {source-way-set} → consolidated-way across all plans so that when
        // multiple relations reference the exact same set of ways, consolidation is shared
        Map<Set<Way>, Way> globalConsolidations = new HashMap<>();
        // Ways that carry a dissolved relation's tags, so that no other plan retags or deletes them
        Map<Way, Map<String, String>> taggedWays = new HashMap<>();

        for (FixPlan plan : freshPlans) {
            Set<String> insignificantTags = plan.isBoundary()
                ? boundaryInsignificantTags : mpInsignificantTags;
            allCommands.addAll(buildCommandsForPlan(plan, waysToCleanup, waysRetainedByPlans,
                nodesToCleanup, globalConsolidations, insignificantTags, taggedWays));
        }

        // Cleanup pass: delete unused source ways first, then unused nodes.
        // Order matters for undo: on undo (reverse), nodes are restored before ways,
        // so ways can safely reference those nodes during Way.load().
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

        // Delete orphaned nodes after ways, so undo restores nodes before ways.
        // Re-check each node: only delete if all its referrer ways are being deleted.
        // The earlier check (during plan building) may have used stale cross-plan state.
        // Fail-closed: skip if referrer info is incomplete.
        // The ways being added or reshaped are not among the node's referrers yet.
        for (Command cmd : allCommands) {
            if (cmd instanceof AddCommand) {
                for (OsmPrimitive added : cmd.getParticipatingPrimitives()) {
                    if (added instanceof Way w) w.getNodes().forEach(nodesToCleanup::remove);
                }
            } else if (cmd instanceof ChangeCommand change && change.getNewOsmPrimitive() instanceof Way w) {
                w.getNodes().forEach(nodesToCleanup::remove);
            }
        }
        for (Node node : nodesToCleanup) {
            if (!node.isDeleted() && node.isReferrersDownloaded()) {
                boolean safeToDelete = node.getReferrers().stream()
                    .filter(Way.class::isInstance)
                    .map(Way.class::cast)
                    .allMatch(waysAlreadyDeleted::contains);
                if (safeToDelete) {
                    allCommands.add(new DeleteCommand(node));
                }
            }
        }

        return allCommands;
    }

    /**
     * Drops new ways that would end up without tags and in no relation. A plan makes these
     * when a later step replaces the way that an earlier step made, for example when a
     * chained outer is then merged with its inner.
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
            Set<Way> waysRetainedByPlans, Set<Node> nodesToCleanup,
            Map<Set<Way>, Way> globalConsolidations, Set<String> insignificantTags,
            Map<Way, Map<String, String>> taggedWays) {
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
                                relation, ds, insignificantTags, commands);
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
                        // Remove the AddCommand for the consolidated way created in CONSOLIDATE_RINGS,
                        // since it will be replaced by the decomposed sub-rings
                        Way consolidatedWay = ringToWay.get(decomp.getOriginalRing());
                        if (consolidatedWay != null) {
                            commands.removeIf(cmd -> cmd instanceof AddCommand
                                && ((AddCommand) cmd).getParticipatingPrimitives().contains(consolidatedWay));
                        }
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
                            // If this source ring was created by a prior CONSOLIDATE_RINGS,
                            // remove its AddCommand since it's being superseded
                            Way priorWay = ringToWay.get(srcRing);
                            if (priorWay != null) {
                                commands.removeIf(cmd -> cmd instanceof AddCommand
                                    && ((AddCommand) cmd).getParticipatingPrimitives()
                                        .contains(priorWay));
                            }
                        }

                        ConsolidationTarget ct = selectConsolidationTarget(
                            mergedRing.getNodes(), allSourceWays,
                            relation, ds, insignificantTags, commands);
                        waysToCleanup.addAll(ct.toCleanup);
                        ringToWay.put(mergedRing, ct.targetWay);
                        for (Way src : allSourceWays) {
                            memberReplacements.put(src, ct.targetWay);
                        }

                        // Twin-edge elimination strands the interior nodes of the eliminated
                        // shared edge — they were on the boundary of two rings, now on neither.
                        // Schedule them for cleanup if nothing else references them.
                        scheduleNodeCleanup(new HashSet<>(mergedRing.getNodes()),
                            allSourceWays, waysToCleanup, nodesToCleanup);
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
                    // Collect all nodes referenced by the new merged ways
                    Set<Node> mergedNodes = new HashSet<>();
                    for (List<Node> wayNodes : op.getMergedWays()) {
                        Way newWay = new Way();
                        newWay.setNodes(wayNodes);
                        newWay.setKeys(tags);
                        commands.add(new AddCommand(ds, newWay));
                        mergedNodes.addAll(wayNodes);
                    }
                    // Collect source ways from relation members for cleanup
                    List<Way> sourceWays = new ArrayList<>();
                    for (RelationMember member : relation.getMembers()) {
                        if (member.isWay() && !membersToRemove.contains(member.getWay())) {
                            waysToCleanup.add(member.getWay());
                            sourceWays.add(member.getWay());
                        }
                    }
                    scheduleNodeCleanup(mergedNodes, sourceWays, waysToCleanup, nodesToCleanup);
                    commands.add(new DeleteCommand(relation));
                    relationDeleted = true;
                }

                case SPLIT_RELATION -> {
                    relationDeleted = buildCommandsForSplit(op, relation, ds, tags,
                        insignificantTags, commands, waysToCleanup, waysRetainedByPlans,
                        nodesToCleanup, taggedWays);
                    splitHandled = true;
                }

                case DEDUPLICATE_WAYS -> {
                    for (DuplicateWayReplacement repl : op.getDuplicateReplacements()) {
                        memberReplacements.put(repl.getDuplicate(), repl.getSurvivor());
                        waysToCleanup.add(repl.getDuplicate());
                    }
                }
            }
        }

        // If the relation survives (partial ops), apply accumulated member changes
        if (!relationDeleted && (!membersToRemove.isEmpty() || !memberReplacements.isEmpty() || !extraMembers.isEmpty())) {
            Relation modified = new Relation(relation);
            List<RelationMember> newMembers = new ArrayList<>();
            Set<Way> alreadyReplaced = new HashSet<>();
            Set<Way> alreadyAdded = new HashSet<>();

            for (RelationMember member : relation.getMembers()) {
                if (!member.isWay()) {
                    newMembers.add(member);
                    continue;
                }
                Way way = member.getWay();

                // Was this way replaced by a consolidated ring?
                if (memberReplacements.containsKey(way)) {
                    Way replacement = memberReplacements.get(way);
                    // Skip if the replacement was itself extracted (e.g., consolidated then extracted)
                    if (!membersToRemove.contains(replacement)
                            && !alreadyReplaced.contains(replacement)) {
                        newMembers.add(new RelationMember(member.getRole(), replacement));
                        alreadyReplaced.add(replacement);
                    }
                    continue;
                }

                // Was this way extracted?
                if (membersToRemove.contains(way)) {
                    continue;
                }

                // Deduplicate: skip if this way was already added (handles input relations
                // with the same way listed as a member multiple times)
                if (!alreadyAdded.add(way)) {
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
     * Builds commands for a SPLIT_RELATION operation. Each component is processed
     * independently through the sub-operation pipeline, then non-dissolving components
     * become sub-relations while the largest is kept in the original relation.
     *
     * @return true if the relation was deleted (all components dissolved)
     */
    private static boolean buildCommandsForSplit(FixOp op, Relation relation, DataSet ds,
            Map<String, String> tags, Set<String> insignificantTags,
            List<Command> commands, Set<Way> waysToCleanup,
            Set<Way> waysRetainedByPlans, Set<Node> nodesToCleanup,
            Map<Way, Map<String, String>> taggedWays) {
        Set<Way> waysToRemoveFromRelation = new HashSet<>();
        Map<Way, Way> splitReplacements = new HashMap<>();
        List<List<RelationMember>> subRelationMemberLists = new ArrayList<>();

        for (ComponentResult comp : op.getComponents()) {
            if (comp == null) continue;

            Map<WayChainBuilder.Ring, Way> compRingToWay = new HashMap<>();
            Map<Way, Way> compReplacements = new HashMap<>();

            for (FixOp subOp : comp.getOperations()) {
                switch (subOp.getType()) {
                    case CONSOLIDATE_RINGS -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            ConsolidationTarget ct = selectConsolidationTarget(
                                ring.getNodes(), ring.getSourceWays(),
                                relation, ds, insignificantTags, commands);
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
                                Way priorWay = compRingToWay.get(srcRing);
                                if (priorWay != null) {
                                    commands.removeIf(cmd -> cmd instanceof AddCommand
                                        && ((AddCommand) cmd).getParticipatingPrimitives()
                                            .contains(priorWay));
                                }
                            }

                            ConsolidationTarget ct = selectConsolidationTarget(
                                mergedRing.getNodes(), allSrcWays,
                                relation, ds, insignificantTags, commands);
                            waysToCleanup.addAll(ct.toCleanup);
                            compRingToWay.put(mergedRing, ct.targetWay);
                            for (Way src : allSrcWays) {
                                splitReplacements.put(src, ct.targetWay);
                                compReplacements.put(src, ct.targetWay);
                            }

                            // Twin-edge elimination strands nodes interior to the eliminated
                            // shared edge — they were on the boundary of two rings, now on neither.
                            scheduleNodeCleanup(new HashSet<>(mergedRing.getNodes()),
                                allSrcWays, waysToCleanup, nodesToCleanup);
                        }
                    }
                    case DECOMPOSE_SELF_INTERSECTIONS -> {
                        for (DecomposedRing decomp : subOp.getDecomposedRings()) {
                            Way consolidatedWay = compRingToWay.get(decomp.getOriginalRing());
                            if (consolidatedWay != null) {
                                commands.removeIf(cmd -> cmd instanceof AddCommand
                                    && ((AddCommand) cmd).getParticipatingPrimitives().contains(consolidatedWay));
                            }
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
                        }
                    }
                    case EXTRACT_INNERS -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            waysToRemoveFromRelation.addAll(ring.getSourceWays());
                        }
                    }
                    case EXTRACT_OUTERS -> {
                        for (WayChainBuilder.Ring ring : subOp.getRings()) {
                            waysToCleanup.addAll(
                                tagRingWay(ring, compRingToWay, tags, ds, insignificantTags, taggedWays, commands));
                            waysToRemoveFromRelation.addAll(ring.getSourceWays());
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
                        Set<Node> mergedNodesComp = new HashSet<>();
                        for (List<Node> wayNodes : subOp.getMergedWays()) {
                            Way newWay = new Way();
                            newWay.setNodes(wayNodes);
                            newWay.setKeys(tags);
                            commands.add(new AddCommand(ds, newWay));
                            mergedNodesComp.addAll(wayNodes);
                        }
                        waysToRemoveFromRelation.addAll(comp.getOuterWays());
                        waysToRemoveFromRelation.addAll(comp.getInnerWays());
                        List<Way> compSourceWays = new ArrayList<>();
                        compSourceWays.addAll(comp.getOuterWays());
                        compSourceWays.addAll(comp.getInnerWays());
                        waysToCleanup.addAll(compSourceWays);
                        scheduleNodeCleanup(mergedNodesComp, compSourceWays,
                            waysToCleanup, nodesToCleanup);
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
                Set<Way> alreadyReplacedInComp = new HashSet<>();
                Set<Way> alreadyAddedInComp = new HashSet<>();

                for (RelationMember member : relation.getMembers()) {
                    if (!member.isWay()) continue;
                    Way way = member.getWay();
                    if (!compWaySet.contains(way)) continue;

                    if (compReplacements.containsKey(way)) {
                        Way replacement = compReplacements.get(way);
                        if (!alreadyReplacedInComp.contains(replacement)) {
                            subMembers.add(new RelationMember(member.getRole(), replacement));
                            alreadyReplacedInComp.add(replacement);
                        }
                    } else if (alreadyAddedInComp.add(way)) {
                        subMembers.add(member);
                    }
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
        if (!subRelationMemberLists.isEmpty()) {
            int largestIdx = 0;
            for (int i = 1; i < subRelationMemberLists.size(); i++) {
                if (subRelationMemberLists.get(i).size() > subRelationMemberLists.get(largestIdx).size()) {
                    largestIdx = i;
                }
            }

            Map<String, String> relTags = new java.util.LinkedHashMap<>(relation.getKeys());
            for (int i = 0; i < subRelationMemberLists.size(); i++) {
                if (i == largestIdx) continue;
                Relation subRel = new Relation();
                subRel.setKeys(relTags);
                subRel.setMembers(subRelationMemberLists.get(i));
                commands.add(new AddCommand(ds, subRel));
                for (RelationMember m : subRelationMemberLists.get(i)) {
                    if (m.isWay()) {
                        waysRetainedByPlans.add(m.getWay());
                    }
                }
            }

            // Un-mark the largest component's ways from removal
            List<RelationMember> keptMembers = subRelationMemberLists.get(largestIdx);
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
        Set<Way> alreadyReplacedInSplit = new HashSet<>();
        Set<Way> alreadyAddedInSplit = new HashSet<>();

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
                if (!alreadyReplacedInSplit.contains(replacement)) {
                    splitMembers.add(new RelationMember(member.getRole(), replacement));
                    alreadyReplacedInSplit.add(replacement);
                }
                continue;
            }

            if (!alreadyAddedInSplit.add(way)) {
                continue;
            }
            splitMembers.add(member);
        }

        if (splitMembers.isEmpty()) {
            commands.add(new DeleteCommand(relation));
            return true;
        } else {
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
                if (dup.getNodesCount() != surv.getNodesCount()) return false;
                if (!ringsMatch(dup.getNodes(), surv.getNodes())) return false;
            }
        }
        return true;
    }

    private static Map<String, String> getTransferrableTags(Relation relation) {
        Map<String, String> tags = new java.util.LinkedHashMap<>(relation.getKeys());
        tags.remove("type");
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

    static boolean hasSignificantTags(Way way, Set<String> insignificantTags) {
        return hasSignificantTags(way.getKeys(), insignificantTags);
    }

    private static boolean hasSignificantTags(Map<String, String> tags, Set<String> insignificantTags) {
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

    /**
     * Returns true if {@code candidateNodes} represents the same cyclic ring
     * as {@code ringNodes} (same nodes in same cyclic order, forward or reverse).
     * Both lists must have the same length and represent closed ways (first == last).
     */
    static boolean ringsMatch(List<Node> ringNodes, List<Node> candidateNodes) {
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
