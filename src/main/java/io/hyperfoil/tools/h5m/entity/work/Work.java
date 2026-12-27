package io.hyperfoil.tools.h5m.entity.work;

import io.hyperfoil.tools.h5m.entity.NodeEntity;
import io.hyperfoil.tools.h5m.entity.node.EDivisive;
import io.hyperfoil.tools.h5m.entity.node.RelativeDifference;
import io.hyperfoil.tools.h5m.entity.node.StdDevAnomaly;
import io.hyperfoil.tools.h5m.svc.WorkService;
import jakarta.enterprise.inject.spi.CDI;

import java.util.*;
import java.util.stream.Collectors;


//cross test comparison could use sourceNodes and not have an activeNode?
//custom post nodegroup actions could have sourceNodes without activeNode
public class Work implements Runnable, Comparable<Work>{

    private List<Long> sourceValueIds;//IDs of source values — full entities are loaded in WorkService.execute()

    private List<NodeEntity> sourceNodes; //what is going to use a list of sources that are not already listed for the activeNode?

    private int retryCount;

    private Set<NodeEntity> activeNodes;

    // Cached node ID when activeNodes has a single element (the common case),
    // avoiding HashSet.iterator() allocations during WorkQueue dependsOn() scans.
    private Long singleActiveNodeId;

    // Cached set of all transitive ancestor node IDs for activeNodes.
    // Populated by precomputeAncestors() while the Hibernate session is open,
    // then used by dependsOn() for O(1) lookups during WorkQueue sorting
    // (which runs in afterCompletion, outside the session).
    private Set<Long> ancestorNodeIds;

    /*
     * If the work should be performed after work for any dependent Nodes regardless of Values
     */
    private boolean cumulative = false;

    /*
     * Whether external notifications should be dispatched for detection results.
     * Set to false for recalculations and bulk imports.
     */
    private boolean dispatch = true;

    /*
     * If the work should queue activeNode child values if it creates new values
     */
    private boolean cascade = true;

    public Work(){
        retryCount = 0;
    }
    public Work(NodeEntity activeNode,List<NodeEntity> sourceNodes,List<Long> sourceValueIds){
        this(Set.of(activeNode),sourceNodes,sourceValueIds);
    }
    public Work(Set<NodeEntity> activeNodes,List<NodeEntity> sourceNodes,List<Long> sourceValueIds){
        this();
        this.activeNodes = new HashSet<>(activeNodes); //so that it will be mutable
        this.singleActiveNodeId = extractSingleActiveNodeId(this.activeNodes);
        if(activeNodes.stream().anyMatch(node -> node instanceof StdDevAnomaly || node instanceof EDivisive)){
            this.cumulative = true;
        }
        this.sourceValueIds = sourceValueIds == null ? Collections.emptyList() : new ArrayList<>(sourceValueIds);
        this.sourceNodes = sourceNodes == null ? Collections.emptyList() : new ArrayList<>(sourceNodes);
    }

    private static Long extractSingleActiveNodeId(Set<NodeEntity> nodes) {
        if (nodes != null && nodes.size() == 1) {
            NodeEntity only = nodes.iterator().next();
            return only != null ? only.id : null;
        }
        return null;
    }

    public Set<NodeEntity> getActiveNodes() {
        return activeNodes;
    }

    public void setActiveNodes(Set<NodeEntity> activeNodes) {
        this.activeNodes = activeNodes;
        this.singleActiveNodeId = extractSingleActiveNodeId(activeNodes);
        this.ancestorNodeIds = null; // invalidate cache — new active nodes need fresh ancestors
        if(activeNodes.stream().anyMatch(node -> node instanceof StdDevAnomaly || node instanceof EDivisive)){
            this.cumulative = true;
        }else{
            this.cumulative = false;
        }
    }
    public List<Long> getSourceValueIds(){return sourceValueIds;}

    public Set<Long> getAncestorNodeIds() {
        return ancestorNodeIds;
    }

    public void setPrecomputedAncestors(Set<Long> ancestorIds) {
        this.singleActiveNodeId = extractSingleActiveNodeId(activeNodes);
        this.ancestorNodeIds = ancestorIds;
    }

    /**
     * Pre-computes the transitive ancestor node IDs for all active nodes.
     * Must be called while the Hibernate session is open (sources are lazy).
     * After this, dependsOn() uses O(1) Set.contains() instead of traversing
     * the NodeEntity.sources graph.
     */
    public void precomputeAncestors() {
        if (activeNodes == null || activeNodes.isEmpty()) return;
        this.singleActiveNodeId = extractSingleActiveNodeId(activeNodes);
        ancestorNodeIds = new HashSet<>();
        Queue<NodeEntity> queue = new ArrayDeque<>();
        for (NodeEntity activeNode : activeNodes) {
            if (activeNode.sources != null) {
                queue.addAll(activeNode.sources);
            }
        }
        while (!queue.isEmpty()) {
            NodeEntity node = queue.poll();
            if (node.id != null && ancestorNodeIds.add(node.id)) {
                if (node.sources != null) {
                    queue.addAll(node.sources);
                }
            }
        }
    }

    //work A depends on work B if A.activeNode depends on B.activeNode
    public boolean dependsOn(Work work){

        if(work == null || work.activeNodes == null || work.activeNodes.isEmpty()){
            return false;
        }
        if (this.activeNodes == null || this.activeNodes.isEmpty()) {
            return false;
        }
        // Check value-scope overlap first: with multiple concurrent uploads in flight,
        // most WorkQueue pairs belong to different uploads and short-circuit here
        // without iterating activeNodes or probing ancestorNodeIds.
        if (!cumulative && !sourceValueIds.isEmpty()) {
            int thisSize = sourceValueIds.size();
            int otherSize = work.sourceValueIds.size();
            if (otherSize == 0) {
                return false;
            }
            if (thisSize == 1 && otherSize == 1) {
                if (!sourceValueIds.get(0).equals(work.sourceValueIds.get(0))) {
                    return false;
                }
            } else {
                boolean overlap = false;
                for (int i = 0; i < thisSize; i++) {
                    if (work.sourceValueIds.contains(sourceValueIds.get(i))) {
                        overlap = true;
                        break;
                    }
                }
                if (!overlap) {
                    return false;
                }
            }
        }
        // Fast path: use pre-computed ancestor IDs if available
        if (ancestorNodeIds != null) {
            if (ancestorNodeIds.isEmpty()) {
                return false;
            }
            Long singleOtherId = work.singleActiveNodeId;
            if (singleOtherId != null && work.activeNodes.size() == 1) {
                return ancestorNodeIds.contains(singleOtherId);
            }
            for (NodeEntity otherNode : work.activeNodes) {
                if (otherNode.id != null && ancestorNodeIds.contains(otherNode.id)) {
                    return true;
                }
            }
            return false;
        }
        // Fallback: traverse the source graph (requires active Hibernate session)
        for (NodeEntity thisNode : this.activeNodes) {
            for (NodeEntity otherNode : work.activeNodes) {
                if (thisNode.dependsOn(otherNode)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * filters works for any Work that are in the dependsOn path for this
     * @param works
     * @return
     */
    public List<Work> getAncestorWorks(List<Work> works){
        List<Work> rtrn = new ArrayList<>();
        for (Work w : works) {
            if (this.dependsOn(w)) {
                rtrn.add(w);
            }
        }
        return rtrn;
    }


    @Override
    public boolean equals(Object o){
        if (this == o) {
            return true;
        }
        if(o instanceof Work work){
            if (this.activeNodes == null || work.activeNodes == null
                    || this.sourceNodes == null || work.sourceNodes == null) {
                return false;
            }
            if (this.activeNodes.size() != work.activeNodes.size()) {
                return false;
            }
            if (this.activeNodes.size() == 1 && this.singleActiveNodeId != null && work.singleActiveNodeId != null) {
                if (!this.singleActiveNodeId.equals(work.singleActiveNodeId)) {
                    return false;
                }
            } else if (!this.activeNodes.equals(work.activeNodes)) {
                return false;
            }
            if (!cumulative) {
                if (this.sourceValueIds == null || work.sourceValueIds == null) {
                    return false;
                }
                int valSize = this.sourceValueIds.size();
                if (valSize != work.sourceValueIds.size()) {
                    return false;
                }
                for (int i = 0; i < valSize; i++) {
                    if (!sourceValueIds.get(i).equals(work.sourceValueIds.get(i))) {
                        return false;
                    }
                }
            }
            int srcSize = this.sourceNodes.size();
            if (srcSize != work.sourceNodes.size()) {
                return false;
            }
            for (int i = 0; i < srcSize; i++) {
                if (!sourceNodes.get(i).equals(work.sourceNodes.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }
    @Override
    public int hashCode(){
        if (activeNodes == null) {
            return 0;
        }
        int h = 1;
        if (activeNodes.size() == 1 && singleActiveNodeId != null) {
            h = 31 * h + (31 + Long.hashCode(singleActiveNodeId));
        } else {
            h = 31 * h + activeNodes.hashCode();
        }
        if (sourceNodes != null) {
            for (int i = 0, size = sourceNodes.size(); i < size; i++) {
                NodeEntity sn = sourceNodes.get(i);
                h = 31 * h + (sn != null ? sn.hashCode() : 0);
            }
        }
        if (!cumulative && sourceValueIds != null) {
            for (int i = 0, size = sourceValueIds.size(); i < size; i++) {
                Long id = sourceValueIds.get(i);
                h = 31 * h + (id != null ? id.hashCode() : 0);
            }
        }
        return h;
    }

    @Override
    public int compareTo(Work o) {
        if(this.dependsOn(o)){
            return 1;
        } else if (o.dependsOn(this)){
            return -1;
        } else {
            return 0;
        }
    }

    @Override public void run() {
        CDI.current().select(WorkService.class).get().executeFromWorker(this);
    }

    public void releaseReferences() {
        sourceValueIds = null;
        sourceNodes = null;
        activeNodes = null;
        ancestorNodeIds = null;
    }

    @Override
    public String toString() {
        return "Work<activeNodes="+activeNodes+
                " sourceNodes="+(sourceNodes == null ? "null" : sourceNodes.stream().map(n->""+n.getId()).collect(Collectors.joining(",")))+
                " sourceValueIds="+(sourceValueIds == null ? "null" : sourceValueIds.stream().map(String::valueOf).collect(Collectors.joining(",")))+
                " retry="+retryCount+
                " hashCode="+hashCode()+" >";
    }

    public boolean isCascade() { return cascade; }
    public void setCascade(boolean cascade) { this.cascade = cascade; }

    public boolean isDispatch() { return dispatch; }
    public void setDispatch(boolean dispatch) { this.dispatch = dispatch; }

    public boolean isCumulative() { return cumulative; }
    public void setCumulative(boolean cumulative) { this.cumulative = cumulative; }


    public int getRetryCount() { return retryCount; }
    public void incrementRetryCount(){ this.retryCount++; }
}
