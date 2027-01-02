package org.openstreetmap.josm.plugins.multipolygone;

import static org.openstreetmap.josm.tools.I18n.marktr;
import static org.openstreetmap.josm.tools.I18n.tr;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.openstreetmap.josm.data.osm.Node;
import org.openstreetmap.josm.data.osm.Relation;
import org.openstreetmap.josm.data.osm.RelationMember;
import org.openstreetmap.josm.data.osm.Way;

/**
 * Data model classes for the multipolygon analysis pipeline.
 * These were extracted from MultipolygonAnalyzer to reduce file size.
 */
class AnalyzerModel {
    // This class exists only as a namespace. All model classes are top-level in this file.
    private AnalyzerModel() {}
}

// ---- Enums ----

enum FixOpType {
    /** Chain open outer ways into closed rings within the relation. */
    CONSOLIDATE_RINGS,
    /** Merge abutting closed inner rings sharing edges into fewer larger rings. */
    CONSOLIDATE_INNERS,
    /** Decompose self-intersecting rings into non-self-intersecting sub-rings. */
    DECOMPOSE_SELF_INTERSECTIONS,
    /** Extract edge-sharing tagged inner rings from the relation as standalone ways. */
    EXTRACT_INNERS,
    /** Extract standalone outer rings (no inners) as independent tagged ways. */
    EXTRACT_OUTERS,
    /** Push relation tags to remaining outer ways, delete relation. */
    DISSOLVE,
    /** Merge 1 outer + 1 inner sharing nodes into closed way(s), delete relation. */
    TOUCHING_INNER_MERGE,
    /** Split relation into disconnected components, each analyzed independently. */
    SPLIT_RELATION,
    /** Replace a duplicate member way with an identical-geometry way from another relation. */
    DEDUPLICATE_WAYS
}

/** Reason why a multipolygon/boundary relation was not fixable. */
enum SkipReason {
    INCOMPLETE_MEMBERS(marktr("Not completely downloaded"),
        marktr("Download the rest of the relation")),
    NON_WAY_MEMBER(marktr("Has members that are not ways"),
        marktr("Remove them, or check whether this should be another type of relation")),
    DELETED_OR_INCOMPLETE_WAY(marktr("Has ways that are incomplete or have fewer than 2 nodes"),
        marktr("Download the rest of the way, or remove the way if it is broken")),
    UNEXPECTED_WAY_ROLE(marktr("A way has an unexpected role"),
        marktr("The role should be \"outer\" or \"inner\", or empty")),
    WAY_RUNS_BACK(marktr("A way runs back along itself (mapping error)"),
        marktr("Remove the part that goes there and back, or the whole way if that is all there is")),
    OUTERS_OVERLAP(marktr("Outer rings overlap where there is a hole (mapping error)"),
        marktr("Correct the outlines, so that it is clear what the hole is cut out of")),
    OUTER_IS_ALSO_INNER(marktr("The same ring is an outer and an inner (mapping error)"),
        marktr("Remove one of the two from the relation")),
    NO_OUTER_WAYS(marktr("No outer ways"),
        marktr("Add the outline to the relation, with the role \"outer\"")),
    OUTERS_CANT_FORM_RINGS(marktr("Outer ways do not form closed rings"),
        marktr("Look for gaps between the ways")),
    INNER_WAYS_CANT_FORM_RINGS(marktr("Inner ways do not form closed rings"),
        marktr("Look for gaps between the ways")),
    CONSOLIDATED_RING_TOO_LARGE(marktr("Joined way would have over 2000 nodes"),
        marktr("OSM does not accept ways that long, so nothing needs to be done")),
    NESTED_OUTER_RINGS(marktr("An outer ring lies inside another (mapping error)"),
        marktr("Check whether it should be an inner")),
    INNER_NOT_CONTAINED_IN_OUTER(marktr("An inner ring lies outside all outer rings"),
        marktr("Check whether inner and outer are swapped")),
    INNER_ACROSS_OUTERS(marktr("An inner ring lies across several outers"),
        marktr("Merge the outers into one outline, or split the inner where they meet")),
    GEOMETRY_TOO_COMPLICATED(marktr("Its geometry is too complicated"),
        marktr("Look for outlines that cross themselves or each other")),
    BOUNDARY_SHARES_WAYS(marktr("Shares ways with another boundary"),
        marktr("Neighbouring boundaries are meant to share ways, so nothing needs to be done")),
    BOUNDARY_NO_OPS(marktr("Boundary that is already as simple as it can be"),
        marktr("Nothing needs to be done")),
    IDENTITY_PROTECTED_NO_OPS(marktr("Has a name or similar tag, so it stays one feature"),
        marktr("Simplifying it would turn it into several separate features")),
    HAS_PARENT_RELATION(marktr("Member of another relation"),
        marktr("The other relation needs it, so it cannot be dissolved or split")),
    NO_OPERATIONS_APPLICABLE(marktr("Already as simple as it can be"),
        marktr("Nothing needs to be done"));

    private final String message;
    private final String hint;

    /** Both are in English, and marked for translation with marktr. */
    SkipReason(String message, String hint) {
        this.message = message;
        this.hint = hint;
    }

    public String getMessage() { return tr(message); }
    public String getHint() { return tr(hint); }
}

// ---- Data Classes ----

/** A relation that was analyzed but not fixable, with the reason why. */
class SkipResult {
    private final Relation relation;
    private final SkipReason reason;
    private final String detail;

    SkipResult(Relation relation, SkipReason reason, String detail) {
        this.relation = relation;
        this.reason = reason;
        this.detail = detail;
    }

    public Relation getRelation() { return relation; }
    public SkipReason getReason() { return reason; }
    public String getDetail() { return detail; }
}

/** Combined result of analyzing all relations: both fixable plans and skip reasons. */
class AnalysisResult {
    private final List<FixPlan> fixPlans;
    private final List<SkipResult> skipResults;

    AnalysisResult(List<FixPlan> fixPlans, List<SkipResult> skipResults) {
        this.fixPlans = fixPlans;
        this.skipResults = skipResults;
    }

    public List<FixPlan> getFixPlans() { return fixPlans; }
    public List<SkipResult> getSkipResults() { return skipResults; }
}

/**
 * Result of analyzing one connected component of a split relation.
 */
class ComponentResult {
    private final List<Way> outerWays;
    private final List<Way> innerWays;
    private final List<FixOp> operations;
    private final boolean dissolvesCompletely;
    private final List<WayChainBuilder.Ring> retainedOuterRings;
    private final List<WayChainBuilder.Ring> retainedInnerRings;
    private final String description;

    ComponentResult(List<Way> outerWays, List<Way> innerWays, List<FixOp> operations,
            boolean dissolvesCompletely,
            List<WayChainBuilder.Ring> retainedOuterRings,
            List<WayChainBuilder.Ring> retainedInnerRings,
            String description) {
        this.outerWays = outerWays;
        this.innerWays = innerWays;
        this.operations = operations;
        this.dissolvesCompletely = dissolvesCompletely;
        this.retainedOuterRings = retainedOuterRings;
        this.retainedInnerRings = retainedInnerRings;
        this.description = description;
    }

    public List<Way> getOuterWays() { return outerWays; }
    public List<Way> getInnerWays() { return innerWays; }
    public List<FixOp> getOperations() { return operations; }
    public boolean dissolvesCompletely() { return dissolvesCompletely; }
    public List<WayChainBuilder.Ring> getRetainedOuterRings() { return retainedOuterRings; }
    public List<WayChainBuilder.Ring> getRetainedInnerRings() { return retainedInnerRings; }
    public String getDescription() { return description; }

    /**
     * Validates that this component result will not produce invalid multipolygon states.
     * @param relId identifier string for error messages
     */
    void validate(String relId) {
        // Non-dissolving component must have outer ways
        if (!dissolvesCompletely && outerWays.isEmpty()) {
            throw new IllegalStateException(
                relId + ": non-dissolving component has no outer ways");
        }

        // Non-dissolving component with inners must have retained outers
        if (!dissolvesCompletely && !innerWays.isEmpty()) {
            if (retainedOuterRings == null || retainedOuterRings.isEmpty()) {
                // Check if there are operations that account for all outers (e.g., all extracted)
                // If so, the component would leave inners without any outer
                boolean hasExtractOrDissolve = operations.stream()
                    .anyMatch(op -> op.getType() == FixOpType.EXTRACT_OUTERS
                        || op.getType() == FixOpType.DISSOLVE
                        || op.getType() == FixOpType.TOUCHING_INNER_MERGE);
                if (!hasExtractOrDissolve) {
                    // No-op component retained as sub-relation — outerWays are present, this is fine
                } else {
                    throw new IllegalStateException(
                        relId + ": non-dissolving component has inners but no retained outer rings");
                }
            }
        }

        // Validate sub-operations
        for (FixOp op : operations) {
            switch (op.getType()) {
                case CONSOLIDATE_RINGS ->
                    FixPlan.validateRingsClosed(op.getRings(), relId, "component CONSOLIDATE_RINGS");
                case CONSOLIDATE_INNERS -> {
                    if (op.getConsolidatedInnerGroups() != null) {
                        for (ConsolidatedInnerGroup group : op.getConsolidatedInnerGroups()) {
                            FixPlan.validateRingsClosed(
                                List.of(group.getMergedRing()), relId, "component CONSOLIDATE_INNERS");
                        }
                    }
                }
                case DECOMPOSE_SELF_INTERSECTIONS -> {
                    if (op.getDecomposedRings() != null) {
                        for (DecomposedRing decomp : op.getDecomposedRings()) {
                            FixPlan.validateRingsClosed(decomp.getSubRings(), relId, "component DECOMPOSE sub-ring");
                        }
                    }
                }
                case EXTRACT_INNERS -> {
                    FixPlan.validateRingsClosed(op.getRings(), relId, "component EXTRACT_INNERS");
                    op.getReshapedOuters().values().forEach(rings ->
                        FixPlan.validateRingsClosed(rings, relId, "component EXTRACT_INNERS outer"));
                }
                case TOUCHING_INNER_MERGE -> {
                    if (op.getMergedWays() != null) {
                        for (int i = 0; i < op.getMergedWays().size(); i++) {
                            List<Node> wayNodes = op.getMergedWays().get(i);
                            if (wayNodes.size() < 4) {
                                throw new IllegalStateException(
                                    relId + ": component TOUCHING_INNER_MERGE way " + i
                                    + " has only " + wayNodes.size() + " nodes (minimum 4)");
                            }
                            if (!wayNodes.get(0).equals(wayNodes.get(wayNodes.size() - 1))) {
                                throw new IllegalStateException(
                                    relId + ": component TOUCHING_INNER_MERGE way " + i + " is not closed");
                            }
                        }
                    }
                }
                default -> { }
            }
        }
    }

    /**
     * Returns a canonical fingerprint for this component for cross-run comparison.
     */
    String fingerprint() {
        TreeSet<Long> outerIds = new TreeSet<>();
        for (Way w : outerWays) outerIds.add(w.getUniqueId());
        TreeSet<Long> innerIds = new TreeSet<>();
        for (Way w : innerWays) innerIds.add(w.getUniqueId());
        StringBuilder sb = new StringBuilder();
        sb.append("{outers=").append(outerIds);
        sb.append(" inners=").append(innerIds);
        sb.append(" dissolves=").append(dissolvesCompletely);
        sb.append(" ops=[");
        for (int i = 0; i < operations.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(FixPlan.fingerprintOp(operations.get(i)));
        }
        sb.append("]}");
        return sb.toString();
    }
}

/**
 * Result of decomposing a self-intersecting ring into non-self-intersecting sub-rings.
 */
class DecomposedRing {
    private final WayChainBuilder.Ring originalRing;
    private final List<WayChainBuilder.Ring> subRings;
    private final List<Node> newIntersectionNodes;

    DecomposedRing(WayChainBuilder.Ring originalRing, List<WayChainBuilder.Ring> subRings,
            List<Node> newIntersectionNodes) {
        this.originalRing = originalRing;
        this.subRings = subRings;
        this.newIntersectionNodes = newIntersectionNodes;
    }

    public WayChainBuilder.Ring getOriginalRing() { return originalRing; }
    public List<WayChainBuilder.Ring> getSubRings() { return subRings; }
    public List<Node> getNewIntersectionNodes() { return newIntersectionNodes; }
}

/**
 * Result of merging abutting closed inner rings into a single larger ring.
 */
class ConsolidatedInnerGroup {
    private final List<WayChainBuilder.Ring> sourceRings;
    private final WayChainBuilder.Ring mergedRing;

    ConsolidatedInnerGroup(List<WayChainBuilder.Ring> sourceRings, WayChainBuilder.Ring mergedRing) {
        this.sourceRings = sourceRings;
        this.mergedRing = mergedRing;
    }

    public List<WayChainBuilder.Ring> getSourceRings() { return sourceRings; }
    public WayChainBuilder.Ring getMergedRing() { return mergedRing; }
}

/**
 * Describes a single way replacement within a DEDUPLICATE_WAYS operation:
 * replace {@code duplicate} with {@code survivor} in the relation's membership.
 */
class DuplicateWayReplacement {
    private final Way duplicate;
    private final Way survivor;

    DuplicateWayReplacement(Way duplicate, Way survivor) {
        this.duplicate = duplicate;
        this.survivor = survivor;
    }

    public Way getDuplicate() { return duplicate; }
    public Way getSurvivor() { return survivor; }
}

class FixOp {
    private final FixOpType type;
    private final List<WayChainBuilder.Ring> rings;
    private final List<List<Node>> mergedWays;
    private final List<ComponentResult> components;
    private final List<DecomposedRing> decomposedRings;
    private final List<ConsolidatedInnerGroup> consolidatedInnerGroups;
    private final List<Node> newNodes;
    private final List<DuplicateWayReplacement> duplicateReplacements;
    private Map<WayChainBuilder.Ring, List<WayChainBuilder.Ring>> reshapedOuters = Map.of();

    /**
     * EXTRACT_INNERS: the inners that leave the relation, and for each outer that has to give up
     * their ground, the ring or rings that replace it.
     */
    static FixOp extractInners(List<WayChainBuilder.Ring> inners,
            Map<WayChainBuilder.Ring, List<WayChainBuilder.Ring>> reshapedOuters) {
        FixOp op = new FixOp(FixOpType.EXTRACT_INNERS, inners, null);
        op.reshapedOuters = reshapedOuters;
        return op;
    }

    FixOp(FixOpType type, List<WayChainBuilder.Ring> rings, List<List<Node>> mergedWays) {
        this(type, rings, mergedWays, null);
    }

    FixOp(FixOpType type, List<WayChainBuilder.Ring> rings, List<List<Node>> mergedWays, List<Node> newNodes) {
        this.type = type;
        this.rings = rings;
        this.mergedWays = mergedWays;
        this.components = null;
        this.decomposedRings = null;
        this.consolidatedInnerGroups = null;
        this.newNodes = newNodes;
        this.duplicateReplacements = null;
    }

    FixOp(FixOpType type, List<ComponentResult> components) {
        this.type = type;
        this.rings = null;
        this.mergedWays = null;
        this.components = components;
        this.decomposedRings = null;
        this.consolidatedInnerGroups = null;
        this.newNodes = null;
        this.duplicateReplacements = null;
    }

    FixOp(FixOpType type, List<DecomposedRing> decomposedRings, @SuppressWarnings("unused") Void marker) {
        this.type = type;
        this.rings = null;
        this.mergedWays = null;
        this.components = null;
        this.decomposedRings = decomposedRings;
        this.consolidatedInnerGroups = null;
        this.newNodes = null;
        this.duplicateReplacements = null;
    }

    FixOp(FixOpType type, List<ConsolidatedInnerGroup> groups, @SuppressWarnings("unused") int marker) {
        this.type = type;
        this.rings = null;
        this.mergedWays = null;
        this.components = null;
        this.decomposedRings = null;
        this.consolidatedInnerGroups = groups;
        this.newNodes = null;
        this.duplicateReplacements = null;
    }

    FixOp(FixOpType type, List<DuplicateWayReplacement> replacements, @SuppressWarnings("unused") boolean marker) {
        this.type = type;
        this.rings = null;
        this.mergedWays = null;
        this.components = null;
        this.decomposedRings = null;
        this.consolidatedInnerGroups = null;
        this.newNodes = null;
        this.duplicateReplacements = replacements;
    }

    public FixOpType getType() {
        return type;
    }

    public List<WayChainBuilder.Ring> getRings() {
        return rings;
    }

    /** EXTRACT_INNERS only: outer rings mapped to the rings that replace them. */
    public Map<WayChainBuilder.Ring, List<WayChainBuilder.Ring>> getReshapedOuters() {
        return reshapedOuters;
    }

    public List<List<Node>> getMergedWays() {
        return mergedWays;
    }

    public List<ComponentResult> getComponents() {
        return components;
    }

    public List<DecomposedRing> getDecomposedRings() {
        return decomposedRings;
    }

    public List<ConsolidatedInnerGroup> getConsolidatedInnerGroups() {
        return consolidatedInnerGroups;
    }

    public List<Node> getNewNodes() {
        return newNodes;
    }

    public List<DuplicateWayReplacement> getDuplicateReplacements() {
        return duplicateReplacements;
    }
}

class FixPlan {
    private final Relation relation;
    private final List<FixOp> operations;
    private final String description;
    private final boolean boundary;

    FixPlan(Relation relation, List<FixOp> operations, String description) {
        this(relation, operations, description, false);
    }

    FixPlan(Relation relation, List<FixOp> operations, String description, boolean boundary) {
        this.relation = relation;
        this.operations = operations;
        this.description = description;
        this.boundary = boundary;
    }

    public boolean isBoundary() {
        return boundary;
    }

    public Relation getRelation() {
        return relation;
    }

    public List<FixOp> getOperations() {
        return operations;
    }

    /** What the plan does, translated, for the user to read. */
    public String getDescription() {
        return description;
    }

    /**
     * Returns what kind of operations there are and how many things each is about. Unlike
     * {@link #fingerprint()}, this is the same again if only new nodes or ways are different.
     */
    String summarize() {
        return operations.stream().map(op -> op.getType() + " "
                + Stream.of(op.getRings(), op.getMergedWays(), op.getComponents(), op.getDecomposedRings(),
                        op.getConsolidatedInnerGroups())
                    .filter(Objects::nonNull).map(list -> String.valueOf(list.size())).collect(Collectors.joining("/"))
                + (op.getDuplicateReplacements() == null ? "" : op.getDuplicateReplacements().stream()
                    .map(d -> d.getDuplicate().getUniqueId() + ">" + d.getSurvivor().getUniqueId()).toList()))
            .collect(Collectors.joining(", "));
    }

    public boolean dissolvesRelation() {
        if (boundary) return false;
        return operations.stream().anyMatch(op -> {
            if (op.getType() == FixOpType.DISSOLVE || op.getType() == FixOpType.TOUCHING_INNER_MERGE) {
                return true;
            }
            if (op.getType() == FixOpType.SPLIT_RELATION && op.getComponents() != null) {
                return op.getComponents().stream()
                    .allMatch(c -> c == null || c.dissolvesCompletely());
            }
            return false;
        });
    }

    /**
     * Returns true if the relation would be deleted or split, which is only allowed if it is
     * known that it does not belong to another relation.
     */
    boolean needsKnownParents() {
        return dissolvesRelation()
            || operations.stream().anyMatch(op -> op.getType() == FixOpType.SPLIT_RELATION);
    }

    /** Returns the set of all member ways referenced by this plan's relation. */
    public Set<Way> getMemberWays() {
        Set<Way> ways = new HashSet<>();
        for (RelationMember member : relation.getMembers()) {
            if (member.isWay()) {
                ways.add(member.getWay());
            }
        }
        return ways;
    }

    /**
     * Validates that this plan will not produce invalid multipolygon states.
     * Throws IllegalStateException if any invariant is violated.
     * Called during development to catch bugs early.
     */
    public void validate() {
        String relId = "relation " + relation.getUniqueId();

        for (FixOp op : operations) {
            switch (op.getType()) {
                case CONSOLIDATE_RINGS -> validateRingsClosed(op.getRings(), relId, "CONSOLIDATE_RINGS");
                case CONSOLIDATE_INNERS -> {
                    if (op.getConsolidatedInnerGroups() != null) {
                        for (ConsolidatedInnerGroup group : op.getConsolidatedInnerGroups()) {
                            validateRingsClosed(
                                List.of(group.getMergedRing()), relId, "CONSOLIDATE_INNERS");
                        }
                    }
                }
                case DECOMPOSE_SELF_INTERSECTIONS -> {
                    if (op.getDecomposedRings() != null) {
                        for (DecomposedRing decomp : op.getDecomposedRings()) {
                            validateRingsClosed(decomp.getSubRings(), relId, "DECOMPOSE sub-ring");
                        }
                    }
                }
                case EXTRACT_INNERS -> {
                    validateRingsClosed(op.getRings(), relId, "EXTRACT_INNERS");
                    op.getReshapedOuters().values().forEach(rings ->
                        validateRingsClosed(rings, relId, "EXTRACT_INNERS outer"));
                }
                case TOUCHING_INNER_MERGE -> {
                    if (op.getMergedWays() != null) {
                        for (int i = 0; i < op.getMergedWays().size(); i++) {
                            List<Node> wayNodes = op.getMergedWays().get(i);
                            if (wayNodes.size() < 4) {
                                throw new IllegalStateException(
                                    relId + ": TOUCHING_INNER_MERGE way " + i
                                    + " has only " + wayNodes.size() + " nodes (minimum 4)");
                            }
                            if (!wayNodes.get(0).equals(wayNodes.get(wayNodes.size() - 1))) {
                                throw new IllegalStateException(
                                    relId + ": TOUCHING_INNER_MERGE way " + i + " is not closed");
                            }
                        }
                    }
                }
                case SPLIT_RELATION -> {
                    if (op.getComponents() != null) {
                        for (ComponentResult comp : op.getComponents()) {
                            if (comp != null) {
                                comp.validate(relId);
                            }
                        }
                    }
                }
                default -> { }
            }
        }

        // If the relation survives, verify it will still have at least one outer
        if (!dissolvesRelation()) {
            validateSurvivingRelationHasOuters(relId);
        }
    }

    private void validateSurvivingRelationHasOuters(String relId) {
        // Count current outer members
        long outerCount = relation.getMembers().stream()
            .filter(m -> !"inner".equals(m.getRole()) && m.isWay())
            .count();

        // Subtract outers removed by EXTRACT_OUTERS
        for (FixOp op : operations) {
            if (op.getType() == FixOpType.EXTRACT_OUTERS && op.getRings() != null) {
                // Each extracted ring removes its source ways from the relation
                Set<Way> extractedSources = new HashSet<>();
                for (WayChainBuilder.Ring ring : op.getRings()) {
                    extractedSources.addAll(ring.getSourceWays());
                }
                outerCount -= relation.getMembers().stream()
                    .filter(m -> !"inner".equals(m.getRole()) && m.isWay()
                        && extractedSources.contains(m.getWay()))
                    .count();
            }
        }

        if (outerCount <= 0) {
            throw new IllegalStateException(
                relId + ": plan does not dissolve relation but would leave 0 outer members");
        }
    }

    static void validateRingsClosed(List<WayChainBuilder.Ring> rings, String relId, String context) {
        if (rings == null) return;
        for (int i = 0; i < rings.size(); i++) {
            WayChainBuilder.Ring ring = rings.get(i);
            List<Node> nodes = ring.getNodes();
            if (nodes.size() < 4) {
                throw new IllegalStateException(
                    relId + ": " + context + " ring " + i
                    + " has only " + nodes.size() + " nodes (minimum 4)");
            }
            if (!nodes.get(0).equals(nodes.get(nodes.size() - 1))) {
                throw new IllegalStateException(
                    relId + ": " + context + " ring " + i + " is not closed"
                    + " (first=" + nodes.get(0).getUniqueId()
                    + ", last=" + nodes.get(nodes.size() - 1).getUniqueId() + ")");
            }
        }
    }

    /**
     * Returns a canonical fingerprint string for this plan that can be compared
     * across multiple analysis runs to detect non-determinism. The fingerprint
     * captures the structural content (op types, way IDs, node IDs) in a sorted,
     * order-independent form so that semantically identical plans with different
     * internal ordering produce the same fingerprint.
     */
    public String fingerprint() {
        StringBuilder sb = new StringBuilder();
        sb.append("rel=").append(relation.getUniqueId());
        sb.append(" dissolves=").append(dissolvesRelation());
        sb.append(" ops=[");
        for (int i = 0; i < operations.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(fingerprintOp(operations.get(i)));
        }
        sb.append("]");
        return sb.toString();
    }

    static String fingerprintOp(FixOp op) {
        StringBuilder sb = new StringBuilder();
        sb.append(op.getType());
        switch (op.getType()) {
            case CONSOLIDATE_RINGS -> {
                if (op.getRings() != null) {
                    sb.append(" rings=").append(fingerprintRings(op.getRings()));
                }
            }
            case CONSOLIDATE_INNERS -> {
                if (op.getConsolidatedInnerGroups() != null) {
                    List<String> gs = new ArrayList<>();
                    for (ConsolidatedInnerGroup g : op.getConsolidatedInnerGroups()) {
                        gs.add("sources=" + fingerprintRings(g.getSourceRings())
                            + " merged=" + fingerprintRing(g.getMergedRing()));
                    }
                    gs.sort(String::compareTo);
                    sb.append(" groups=").append(gs);
                }
            }
            case DECOMPOSE_SELF_INTERSECTIONS -> {
                if (op.getDecomposedRings() != null) {
                    // Sort decomposed rings by original ring's sorted source way IDs
                    List<String> decomps = new ArrayList<>();
                    for (DecomposedRing d : op.getDecomposedRings()) {
                        StringBuilder ds = new StringBuilder();
                        ds.append("orig=").append(fingerprintRing(d.getOriginalRing()));
                        ds.append(" subs=").append(fingerprintRings(d.getSubRings()));
                        ds.append(" newNodes=").append(d.getNewIntersectionNodes().size());
                        decomps.add(ds.toString());
                    }
                    decomps.sort(String::compareTo);
                    sb.append(" ").append(decomps);
                }
            }
            case EXTRACT_INNERS, EXTRACT_OUTERS, DISSOLVE -> {
                if (op.getRings() != null) {
                    sb.append(" rings=").append(fingerprintRings(op.getRings()));
                }
                if (!op.getReshapedOuters().isEmpty()) {
                    sb.append(" outers=").append(fingerprintRings(op.getReshapedOuters().values()
                        .stream().flatMap(List::stream).toList()));
                }
            }
            case TOUCHING_INNER_MERGE -> {
                if (op.getMergedWays() != null) {
                    // Fingerprint each merged way by its sorted node IDs
                    List<String> ways = new ArrayList<>();
                    for (List<Node> wayNodes : op.getMergedWays()) {
                        ways.add(fingerprintNodeList(wayNodes));
                    }
                    ways.sort(String::compareTo);
                    sb.append(" mergedWays=").append(ways);
                }
            }
            case SPLIT_RELATION -> {
                if (op.getComponents() != null) {
                    List<String> comps = new ArrayList<>();
                    for (ComponentResult c : op.getComponents()) {
                        comps.add(c != null ? c.fingerprint() : "null");
                    }
                    comps.sort(String::compareTo);
                    sb.append(" components=").append(comps);
                }
            }
            case DEDUPLICATE_WAYS -> {
                if (op.getDuplicateReplacements() != null) {
                    List<String> repls = new ArrayList<>();
                    for (DuplicateWayReplacement r : op.getDuplicateReplacements()) {
                        repls.add(r.getDuplicate().getUniqueId() + "->" + r.getSurvivor().getUniqueId());
                    }
                    repls.sort(String::compareTo);
                    sb.append(" replacements=").append(repls);
                }
            }
        }
        return sb.toString();
    }

    /**
     * Fingerprint a list of rings. Each ring is fingerprinted individually,
     * then the list is sorted for order-independence.
     */
    private static String fingerprintRings(List<WayChainBuilder.Ring> rings) {
        List<String> fps = new ArrayList<>();
        for (WayChainBuilder.Ring ring : rings) {
            fps.add(fingerprintRing(ring));
        }
        fps.sort(String::compareTo);
        return fps.toString();
    }

    /**
     * Fingerprint a single ring by its sorted source way IDs and node count.
     */
    private static String fingerprintRing(WayChainBuilder.Ring ring) {
        TreeSet<Long> wayIds = new TreeSet<>();
        for (Way w : ring.getSourceWays()) {
            wayIds.add(w.getUniqueId());
        }
        return "{ways=" + wayIds + " nodes=" + ring.getNodes().size() + "}";
    }

    /**
     * Fingerprint a node list by its ordered node IDs (order matters for geometry).
     */
    private static String fingerprintNodeList(List<Node> nodes) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < nodes.size(); i++) {
            if (i > 0) sb.append(",");
            sb.append(nodes.get(i).getUniqueId());
        }
        sb.append("]");
        return sb.toString();
    }
}
