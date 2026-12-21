package io.hyperfoil.tools.h5m.svc;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.h5m.api.svc.WorkServiceInterface;
import io.hyperfoil.tools.h5m.entity.FolderEntity;
import io.hyperfoil.tools.h5m.entity.NodeEntity;
import io.hyperfoil.tools.h5m.entity.ValueEntity;
import io.hyperfoil.tools.h5m.entity.work.Work;
import io.hyperfoil.tools.h5m.queue.WorkQueue;
import io.hyperfoil.tools.h5m.queue.WorkQueueExecutor;
import io.hyperfoil.tools.yaup.HashedLists;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ExecutorServiceMetrics;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import io.hyperfoil.tools.h5m.api.Change;
import io.hyperfoil.tools.h5m.event.ChangeEvent;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PessimisticLockException;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.Transactional;
import jakarta.transaction.TransactionManager;
import io.hyperfoil.tools.h5m.provided.DatabaseEngine;
import io.quarkus.logging.Log;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.hibernate.Session;


import java.time.Duration;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import java.util.concurrent.locks.LockSupport;
import java.util.stream.Collectors;

@ApplicationScoped
public class WorkService implements WorkServiceInterface {

    private static final int RETRY_LIMIT = 5;
    private static final long RETRY_BASE_MS = 5;

    private static boolean isPessimisticLock(Throwable t) {
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (cause instanceof PessimisticLockException) return true;
        }
        return false;
    }

    private static void backoffSleep(int attempt) {
        // exponential backoff to spread out SQLite writer contention
        // in each attempt the value increases: from RETRY_BASE_MS to RETRY_BASE_MS * 2, 4, 8, 16 ... -> (5-9, 5-19, 5-39, 5-79 ... ms)
        // enough to spread the load without being too aggressive
        long jitter = ThreadLocalRandom.current().nextLong(RETRY_BASE_MS, RETRY_BASE_MS * (1L << attempt));
        Log.infof("Database busy (retry %d/%d), retrying in %dms", attempt, RETRY_LIMIT - 1, jitter);
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(jitter));
    }

    /**
     * Runs an action in a new transaction, independent of the caller's
     * transactional context. On SQLite, transparently retries on
     * {@link jakarta.persistence.PessimisticLockException} (SQLITE_BUSY /
     * SQLITE_BUSY_SNAPSHOT) up to {@link #RETRY_LIMIT} times with
     * exponential backoff and jitter to handle single-writer contention.
     * <p>
     * The action is wrapped to capture the original exception before Quarkus
     * transaction management can lose it during rollback (e.g., if rollback
     * itself hits SQLITE_BUSY, the original PessimisticLockException is
     * replaced by a QuarkusTransactionException wrapping SystemException).
     */
    <T> T callInNewTransaction(Callable<T> action) {
        if (!db.isSQLite()) {
            return QuarkusTransaction.requiringNew().call(action);
        }
        for (int attempt = 1; ; attempt++) {
            AtomicReference<Throwable> actionFailure = new AtomicReference<>();
            try {
                return QuarkusTransaction.requiringNew().call(() -> {
                    try {
                        return action.call();
                    } catch (Throwable t) {
                        actionFailure.set(t);
                        throw t;
                    }
                });
            } catch (Throwable t) {
                Throwable rootCause = actionFailure.get();
                if (attempt >= RETRY_LIMIT || !isPessimisticLock(rootCause != null ? rootCause : t)) {
                    throw t;
                }
                backoffSleep(attempt);
            }
        }
    }

    void runInNewTransaction(Runnable action) {
        callInNewTransaction(() -> { action.run(); return null; });
    }

    @Inject
    EntityManager em;

    @Inject
    TransactionManager tm;

    @Inject
    NodeService nodeService;

    @Inject
    ValueService valueService;

    @Inject
    MeterRegistry registry;

    @Inject
    Event<ChangeEvent> changeEvent;

    @Inject
    DatabaseEngine db;

    @Inject
    ProcessingService processingService;

    @ConfigProperty(name = "h5m.worker.core", defaultValue = "1")
    int corePoolSize;

    @ConfigProperty(name = "h5m.worker.maxPoolSize", defaultValue = "50")
    int maxPoolSize;

    @ConfigProperty(name = "h5m.worker.keepalive", defaultValue = "PT60S")
    Duration keepAlive;

    private WorkQueueExecutor workExecutor;

    /**
     * Eagerly initializes the NodeEntity.sources chains for all active nodes
     * in the given Work item. This forces Hibernate to load the lazy source
     * collections while the session is still open, so that
     * NodeEntity.dependsOn() can traverse them in afterCompletion (outside
     * the session) without throwing LazyInitializationException.
     */
    private void initializeSources(Work work) {
        if (work.getActiveNodes() == null) return;
        for (NodeEntity node : work.getActiveNodes()) {
            initializeSourceChain(node, new HashSet<>());
        }
    }

    private void initializeSourceChain(NodeEntity node, Set<Long> visited) {
        if (node.sources == null || node.sources.isEmpty()) return;
        // Touch the collection to force Hibernate to initialize the lazy proxy
        int size = node.sources.size();
        for (int i = 0; i < size; i++) {
            NodeEntity source = node.sources.get(i);
            if (source.id != null && visited.add(source.id)) {
                initializeSourceChain(source, visited);
            }
        }
    }

    @Transactional
    void onStart(@Observes @Priority(1) StartupEvent ev) {
        workExecutor = new WorkQueueExecutor(corePoolSize, maxPoolSize, keepAlive.toSeconds(), TimeUnit.SECONDS, new WorkQueue());
        workExecutor.allowCoreThreadTimeOut(false);
        workExecutor.prestartAllCoreThreads();
        new ExecutorServiceMetrics(workExecutor, "h5mWorkExecutor", null).bindTo(registry);
    }

    @PreDestroy
    void shutdown() {
        if (workExecutor != null) {
            workExecutor.shutdown();
        }
    }

    /**
     * Deduplicates works against the queue, pre-computes ancestor node IDs
     * while the Hibernate session is open, increments trackers, and increments
     * the queue's deferred counter. Must be followed by either
     * {@link #enqueuePrepared(List)} (after commit) or
     * {@link #rollbackPrepared(List)} (on failure/rollback).
     */
    List<Work> prepareWorks(List<Work> works) {
        WorkQueue workQueue = workExecutor.getWorkQueue();
        List<Work> newWorks = new ArrayList<>();
        for (Work work : works) {
            if (workQueue.hasWork(work) || newWorks.contains(work)) {
                continue;
            }
            newWorks.add(work);
        }
        if (newWorks.isEmpty()) {
            return List.of();
        }
        List<Work> toQueue = List.copyOf(newWorks);
        for (Work work : toQueue) {
            // Pre-compute ancestor node IDs while the Hibernate session is
            // open. WorkQueue.sort() → dependsOn() runs in afterCompletion
            // (outside the session) and needs these for O(1) dependency checks.
            work.precomputeAncestors();
            // Increment trackers for each work item (before afterCompletion decrement)
            processingService.incrementTrackers(work);
        }
        workQueue.incrementDeferred(toQueue.size());
        return toQueue;
    }

    /**
     * Enqueues work items previously prepared via {@link #prepareWorks(List)}
     * and decrements the deferred counter. Call strictly after the producing
     * transaction has committed (including Hibernate's afterCompletion 2LC updates).
     */
    void enqueuePrepared(List<Work> toQueue) {
        if (toQueue.isEmpty()) {
            return;
        }
        WorkQueue workQueue = workExecutor.getWorkQueue();
        Log.debugf("enqueuePrepared: queueing %d Work items", toQueue.size());
        Collection<Work> accepted = workQueue.addWorks(toQueue);
        // Decrement trackers for rejected duplicates — they were
        // counted in the increment but will never be executed
        for (Work work : toQueue) {
            if (!accepted.contains(work)) {
                processingService.decrementTrackers(work);
            }
        }
        workQueue.decrementDeferred(toQueue.size());
    }

    /**
     * Undoes tracker and deferred increments for work items prepared via
     * {@link #prepareWorks(List)} when the transaction fails or rolls back.
     */
    void rollbackPrepared(List<Work> toQueue) {
        if (toQueue.isEmpty()) {
            return;
        }
        WorkQueue workQueue = workExecutor.getWorkQueue();
        for (Work work : toQueue) {
            processingService.decrementTrackers(work);
        }
        workQueue.decrementDeferred(toQueue.size());
    }

    /**
     * Enqueues work items whose ancestor node IDs were already pre-computed
     * inside a committed transaction, without touching any Hibernate session.
     */
    void enqueuePrecomputed(List<Work> works) {
        WorkQueue workQueue = workExecutor.getWorkQueue();
        List<Work> newWorks = new ArrayList<>();
        for (Work work : works) {
            if (workQueue.hasWork(work) || newWorks.contains(work)) {
                continue;
            }
            newWorks.add(work);
        }
        if (newWorks.isEmpty()) {
            return;
        }
        List<Work> toQueue = List.copyOf(newWorks);
        for (Work work : toQueue) {
            processingService.incrementTrackers(work);
        }
        Collection<Work> accepted = workQueue.addWorks(toQueue);
        for (Work work : toQueue) {
            if (!accepted.contains(work)) {
                processingService.decrementTrackers(work);
            }
        }
    }

    /**
     * Creates work items and queues them for execution.
     * Work items are NOT persisted to the DB — they exist only in memory.
     * Queue insertion is deferred until the current transaction commits
     * to ensure source values are visible to worker threads.
     */
    @Transactional
    public void create(List<Work> works) {
        List<Work> toQueue = prepareWorks(works);
        if (!toQueue.isEmpty()) {
            try {
                tm.getTransaction().registerSynchronization(new Synchronization() {
                    @Override
                    public void beforeCompletion() {}

                    @Override
                    public void afterCompletion(int status) {
                        if (status == Status.STATUS_COMMITTED) {
                            Log.debugf("afterCompletion: queueing %d Work items", toQueue.size());
                            enqueuePrepared(toQueue);
                        } else {
                            Log.warnf("Transaction rolled back (status=%d), %d Work items not queued",
                                    status, toQueue.size());
                            // Decrement trackers for rolled-back work
                            rollbackPrepared(toQueue);
                        }
                    }
                });
            } catch (Exception e) {
                rollbackPrepared(toQueue);
                throw new IllegalStateException(
                        "Failed to register transaction synchronization; refusing to queue before commit", e);
            }
        }
    }

    public WorkQueue getQueue(){return workExecutor.getWorkQueue();}

    @Override
    public boolean isIdle() {
        return workExecutor.getWorkQueue().isIdle();
    }

    @Override
    public boolean terminate(long timeout, TimeUnit unit) throws InterruptedException {
        workExecutor.shutdown();
        return workExecutor.awaitTermination(timeout, unit);
    }

    private record UpdatedInFlightValue(long valueId, JqValue data, boolean ephemeral) {}

    private static final class CommittedUploadDelta {
        ValueService.UploadContext uploadCtx;
        final List<ValueService.InFlightValue> newValues = new ArrayList<>();
        final List<UpdatedInFlightValue> updatedValues = new ArrayList<>();
        final List<Long> deletedValueIds = new ArrayList<>();
        final Set<Long> invalidatedSeriesNodeIds = new HashSet<>();
        boolean invalidated = false;

        boolean hasChanges() {
            return !newValues.isEmpty() || !updatedValues.isEmpty()
                    || !deletedValueIds.isEmpty() || !invalidatedSeriesNodeIds.isEmpty() || invalidated;
        }
    }

    public void execute(Work w){
        WorkQueue workQueue = workExecutor.getWorkQueue();
        boolean requeued = false;
        boolean cascadeHandled = false;
        List<Work> cascadeToQueue = new ArrayList<>();
        CommittedUploadDelta delta = new CommittedUploadDelta();
        try {
            // Run DB work in a dedicated transaction so that cascade enqueueing,
            // workQueue.decrement(), and tracker completion (which triggers
            // ephemeral cleanup + selective 2LC eviction) execute strictly AFTER
            // the transaction commits and Hibernate's own afterCompletion has
            // finished updating the 2LC. Registering JTA synchronizations inside
            // @Transactional runs in Narayana's LIFO afterCompletion order, i.e.,
            // BEFORE Hibernate's EntityInsertAction.doAfterTransactionCompletion().
            long workStartCommitCounter = valueService.currentSeriesCommitCounter();
            valueService.beginWorkSeriesScope(workStartCommitCounter);
            try {
                QuarkusTransaction.requiringNew().call(() -> {
                    executeInTransaction(w, cascadeToQueue, delta);
                    return null;
                });
            } finally {
                valueService.endWorkSeriesScope();
            }
            // Publish newly committed values / ephemeral data into the in-flight upload
            // index and update/invalidate the RD series cache strictly AFTER commit
            // and BEFORE enqueueing cascade work.
            if (delta.hasChanges()) {
                if (!delta.newValues.isEmpty()) {
                    valueService.recordInFlightValues(delta.uploadCtx, delta.newValues);
                    valueService.onUploadValuesCommitted(delta.uploadCtx, delta.newValues);
                }
                for (UpdatedInFlightValue upd : delta.updatedValues) {
                    valueService.updateInFlightValueData(delta.uploadCtx, upd.valueId(), upd.data(), upd.ephemeral());
                }
                for (Long delId : delta.deletedValueIds) {
                    valueService.removeInFlightEphemeralData(delId);
                }
                if (delta.invalidated) {
                    valueService.invalidateInFlightUpload(delta.uploadCtx);
                }
                if (!delta.invalidatedSeriesNodeIds.isEmpty()) {
                    valueService.invalidateSeriesForNodes(delta.invalidatedSeriesNodeIds);
                }
            }
            if (!cascadeToQueue.isEmpty()) {
                enqueuePrepared(cascadeToQueue);
                cascadeHandled = true;
            }
        } catch (Exception e) {
            if (!cascadeHandled && !cascadeToQueue.isEmpty()) {
                rollbackPrepared(cascadeToQueue);
                cascadeHandled = true;
            }
            Log.debugf(e, "WorkRunner caught: %s\n work=%s", e.getMessage(), w);
            w.incrementRetryCount();
            if(db.isSQLite() && w.getRetryCount() < RETRY_LIMIT){
                backoffSleep(w.getRetryCount());
                workQueue.add(w);
                // Skip decrement in finally — work is re-queued and will be
                // decremented when the retry completes
                requeued = true;
            } else {
                // Fail trackers so CompletableFutures complete exceptionally
                processingService.failTrackers(w, e);
            }
        } finally {
            if (!cascadeHandled && !cascadeToQueue.isEmpty()) {
                rollbackPrepared(cascadeToQueue);
            }
            if(!requeued && w.getActiveNodes() != null && !w.getActiveNodes().isEmpty()){
                workQueue.decrement(w);
                processingService.decrementTrackers(w);
                w.releaseReferences();
            }
        }
    }

    private void executeInTransaction(Work w, List<Work> cascadeToQueue, CommittedUploadDelta delta) throws Exception {
        // Batch-load source values via findMultiple() to hit the Hibernate 2LC.
        // Previously used a JPQL LEFT JOIN FETCH workaround for Hibernate 7's
        // HHH-20773 (2LC not caching @Basic(LAZY) data on entities with associations),
        // which bypassed 2LC on read and overwrote cached entries with UNFETCHED_PROPERTY.
        // Hibernate 8 fixes HHH-20773, so findMultiple() serves both ValueEntity (including
        // lazy data) and its READ_ONLY-cached sources collection directly from 2LC.
        // Note: Entity Graph (fetchgraph/loadgraph) was tested but causes
        // a 3x regression despite generating identical SQL — the overhead
        // is in Hibernate's entity initialization, not in query generation.
        List<ValueEntity> sourceValues;
        List<Long> sourceIds = w.getSourceValueIds();
        ValueService.UploadContext uploadCtx = (sourceIds != null && sourceIds.size() == 1)
                ? valueService.getInFlightUpload(sourceIds.getFirst())
                : null;
        delta.uploadCtx = uploadCtx;
        if (sourceIds == null || sourceIds.isEmpty()) {
            sourceValues = List.of();
        } else if (uploadCtx != null) {
            // Use a detached lightweight root snapshot instead of attaching a managed
            // ValueEntity graph into this Session (avoids cascadeOnFlush traversal).
            sourceValues = List.of(valueService.createDetachedRootEntity(uploadCtx));
        } else {
            sourceValues = em.unwrap(Session.class)
                    .findMultiple(ValueEntity.class, sourceIds)
                    .stream()
                    .filter(Objects::nonNull)
                    .toList();
        }

        // Reload active nodes in this transaction's persistence context —
        // calculateValues() accesses node.sources which is lazy
        Set<NodeEntity> activeNodes = new HashSet<>();
        for (NodeEntity an : w.getActiveNodes()) {
            NodeEntity managed = em.find(NodeEntity.class, an.id);
            if (managed != null) {
                activeNodes.add(managed);
            }
        }
        if(activeNodes.isEmpty() || sourceValues.isEmpty()){
            // Nothing to process — still need to decrement trackers if finally won't
            if (w.getActiveNodes() == null || w.getActiveNodes().isEmpty()) {
                processingService.decrementTrackers(w);
            }
            return;
        }

        //looping over values works for Jq / Js nodes but what about cross test comparison
        //calculateValue should probably accept all sourceValues and leave it to the node function to decide
        List<ValueEntity> calculated = new ArrayList<>();
        for(NodeEntity node : activeNodes){
            List<ValueEntity> thisIteration = nodeService.calculateValues(node, sourceValues);
            calculated.addAll(thisIteration);
        }
        if (calculated.isEmpty()) {
            // Node produced no values (e.g., JQ expression didn't match the data).
            // Skip the dedup loop and cascade — no DB queries needed.
            return;
        }
        List<ValueEntity> newOrUpdated = new ArrayList<>();
        List<ValueEntity> toPersist = new ArrayList<>();
        for(ValueEntity v : sourceValues) {
            for(NodeEntity activeNode : activeNodes){
                Map<String, ValueEntity> descendants = valueService.getDescendantValueByPath(v, activeNode);
                if(descendants.isEmpty()){
                    toPersist.addAll(calculated);
                }else {
                    for (Iterator<ValueEntity> iter = calculated.iterator(); iter.hasNext(); ) {
                        ValueEntity newValue = iter.next();
                        String path = valueService.computePath(uploadCtx, newValue);
                        if (descendants.containsKey(path)) {
                            ValueEntity existingValue = descendants.get(path);
                            JqValue existingData = valueService.resolveData(existingValue);
                            if (existingValue.getId().equals(newValue.getId())) {
                                //if it's the same value we don't have to work with it
                            } else if (Objects.equals(newValue.data, existingData)) {
                                if (newValue.id != null) {
                                    valueService.delete(newValue);
                                }
                                iter.remove();
                            } else {
                                boolean isEphemeral = uploadCtx != null && uploadCtx.isEphemeralNode(existingValue.node.id);
                                if (isEphemeral) {
                                    // Keep ephemeral data in-memory only (DB column stays NULL)
                                    delta.updatedValues.add(new UpdatedInFlightValue(existingValue.getId(), newValue.data, true));
                                } else {
                                    //update the existing value's data via native SQL
                                    //(@Immutable entities can't be updated through Hibernate)
                                    em.createNativeQuery("UPDATE value SET data = :data WHERE id = :id")
                                            .setParameter("data", JqValues.serializeToBytes(newValue.data))
                                            .setParameter("id", existingValue.getId())
                                            .executeUpdate();
                                    // Evict from 2LC since cached value is now stale
                                    em.getEntityManagerFactory().getCache().evict(ValueEntity.class, existingValue.getId());
                                    if (uploadCtx != null) {
                                        delta.updatedValues.add(new UpdatedInFlightValue(existingValue.getId(), newValue.data, false));
                                    }
                                }
                                if (existingValue.node != null && existingValue.node.getId() != null) {
                                    delta.invalidatedSeriesNodeIds.add(existingValue.node.getId());
                                }
                                newOrUpdated.add(existingValue);
                            }
                            descendants.remove(path);//remove it so we know what is left over
                        } else {
                            toPersist.add(newValue);
                        }
                    }
                }
                if(!descendants.isEmpty()){//values that need to be deleted
                    for (ValueEntity toDelete : descendants.values()) {
                        if (toDelete.node != null && toDelete.node.getId() != null) {
                            delta.invalidatedSeriesNodeIds.add(toDelete.node.getId());
                        }
                        valueService.delete(toDelete);
                        delta.deletedValueIds.add(toDelete.id);
                    }
                    if (uploadCtx != null) {
                        delta.invalidated = true;
                    }
                }
            }
        }
        if (!toPersist.isEmpty()) {
            if (uploadCtx != null) {
                int count = toPersist.size();
                JqValue[] realData = new JqValue[count];
                long[][] srcIdsArr = new long[count][];
                long[] nodeIdsArr = new long[count];
                boolean[] ephArr = new boolean[count];
                for (int i = 0; i < count; i++) {
                    ValueEntity v = toPersist.get(i);
                    realData[i] = v.data;
                    nodeIdsArr[i] = v.node.getId();
                    boolean isEph = uploadCtx.isEphemeralNode(nodeIdsArr[i]);
                    ephArr[i] = isEph;
                    if (v.sources != null && !v.sources.isEmpty()) {
                        long[] sIds = new long[v.sources.size()];
                        for (int j = 0; j < sIds.length; j++) {
                            sIds[j] = v.sources.get(j).getId();
                        }
                        srcIdsArr[i] = sIds;
                    } else {
                        srcIdsArr[i] = new long[0];
                    }
                    if (isEph) {
                        // Persist ephemeral intermediate row with data = NULL (preserving
                        // id, node_id, idx, and value_edge); realData stays in UploadContext
                        // + inFlightEphemeralData until completeIngestion() clears it.
                        v.data = null;
                    }
                }
                valueService.createAllForWork(toPersist);
                for (int i = 0; i < count; i++) {
                    ValueEntity v = toPersist.get(i);
                    delta.newValues.add(new ValueService.InFlightValue(
                            v.id, v.idx, nodeIdsArr[i], realData[i], srcIdsArr[i], ephArr[i]));
                }
            } else {
                for (ValueEntity v : toPersist) {
                    if (v.node != null && v.node.getId() != null) {
                        delta.invalidatedSeriesNodeIds.add(v.node.getId());
                    }
                }
                valueService.createAllForWork(toPersist);
            }
        }
        newOrUpdated.addAll(calculated);
        if(!newOrUpdated.isEmpty()){
            Set<NodeEntity> createdValues = newOrUpdated.stream().map(v->v.node).collect(Collectors.toSet());
            List<Work> allCascadeWork = w.isCascade() ? new ArrayList<>() : List.of();
            for(NodeEntity node : createdValues){
                if(node.isDetection()){
                    // Build enriched Change records from the detection values
                    // already in memory — no additional DB lookups needed
                    List<Change> changes = newOrUpdated.stream()
                            .filter(v -> v.node.equals(node))
                            .map(v -> new Change(
                                    v.getId(),
                                    node.getId(),
                                    node.name,
                                    node.type(),
                                    v.data,
                                    v.data != null ? v.data.getField("fingerprint") : null
                            ))
                            .toList();
                    FolderEntity folder = sourceValues.stream()
                            .map(v -> v.folder)
                            .filter(Objects::nonNull)
                            .findFirst()
                            .orElse(null);
                    long folderId = folder != null ? folder.id : -1L;
                    String folderName = folder != null ? folder.name : "unknown";
                    // Derive rootValueId from sourceValueIds — for upload work,
                    // the first ID is the root value (upload ID)
                    long rootValueId = w.getSourceValueIds().isEmpty() ? -1L : w.getSourceValueIds().getFirst();
                    changeEvent.fire(new ChangeEvent(folderId, folderName, changes, w.isDispatch(), rootValueId));
                }
                // Cascade work inherits source value IDs and dispatch flag, so
                // tracker association is derived automatically via findTrackers()
                if(w.isCascade()) {
                    List<Long> sourceValueIds = sourceValues.stream().map(ValueEntity::getId).toList();
                    for (NodeEntity dependent : nodeService.getDependentNodes(node)) {
                        Work cascaded = new Work(dependent, dependent.sources, sourceValueIds);
                        cascaded.setDispatch(w.isDispatch());
                        allCascadeWork.add(cascaded);
                    }
                }
            }
            if (!allCascadeWork.isEmpty()) {
                cascadeToQueue.addAll(prepareWorks(allCascadeWork));
            }
        }

        // Release entities from the persistence context to prevent memory
        // accumulation during bulk imports.  All new/updated values have
        // already been flushed to the DB, cascade Work items carry entity
        // IDs and will reload via em.find() in their own transactions, and
        // the change-detected events have already been fired.
        em.flush();
        em.clear();
    }

}
