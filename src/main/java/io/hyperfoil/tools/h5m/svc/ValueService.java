package io.hyperfoil.tools.h5m.svc;

import io.hyperfoil.tools.jjq.value.JqNull;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.h5m.api.NodeType;
import io.hyperfoil.tools.h5m.api.Value;
import io.hyperfoil.tools.h5m.api.svc.ValueServiceInterface;
import io.hyperfoil.tools.h5m.entity.FolderEntity;
import io.hyperfoil.tools.h5m.entity.NodeEntity;
import io.hyperfoil.tools.h5m.entity.ProcessingEntity;
import io.hyperfoil.tools.h5m.entity.UploadPayloadEntity;
import io.hyperfoil.tools.h5m.entity.ValueEntity;
import io.hyperfoil.tools.h5m.entity.mapper.ApiMapper;
import io.hyperfoil.tools.h5m.entity.work.Work;
import io.hyperfoil.tools.h5m.entity.mapper.CycleAvoidingContext;
import io.hyperfoil.tools.h5m.entity.node.*;
import io.hyperfoil.tools.h5m.queue.KahnDagSort;
import io.hyperfoil.tools.yaup.HashedLists;
import io.quarkus.logging.Log;
import jakarta.enterprise.context.ApplicationScoped;
import io.hyperfoil.tools.h5m.event.ChangeEvent;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.FlushModeType;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionManager;
import jakarta.transaction.Transactional;
import io.hyperfoil.tools.h5m.provided.DatabaseEngine;
import jakarta.ws.rs.NotFoundException;
import org.hibernate.Hibernate;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.query.NativeQuery;

import java.io.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

@ApplicationScoped
public class ValueService implements ValueServiceInterface {

    @Inject
    EntityManager em;

    @Inject
    TransactionManager tm;

    @Inject
    ApiMapper apiMapper;

    @Inject
    DatabaseEngine db;
    @Inject
    NodeService nodeService;
    @Inject
    ProcessingService processingService;
    @Inject
    WorkService workService;

    // ---- Detection value cache ----
    // In-memory cache of detection values keyed by root value ID (upload ID).
    // Populated by the ChangeEvent observer as detection nodes produce values.
    // Used by getDetectionDescendants() as a fast path before falling back to DB query.
    private static final long DETECTION_CACHE_RETENTION_MS = 10 * 60 * 1000; // 10 minutes
    private static final int DETECTION_CACHE_MAX_ENTRIES = 1000;

    private record DetectionCacheEntry(List<Value> values, long createdAt) {}
    private final ConcurrentHashMap<Long, DetectionCacheEntry> detectionCache = new ConcurrentHashMap<>();

    /**
     * Observes change detection events and caches the detection values
     * by root value ID for fast retrieval via the REST API.
     */
    void onChangeDetected(@Observes ChangeEvent event) {
        if (event.rootValueId() < 0) return;
        long rootId = event.rootValueId();
        CycleAvoidingContext ctx = new CycleAvoidingContext();
        List<Value> values = event.changes().stream()
                .map(c -> {
                    ValueEntity ve = em.find(ValueEntity.class, c.valueId());
                    return ve != null ? apiMapper.toValue(ve, ctx) : null;
                })
                .filter(Objects::nonNull)
                .toList();
        // Merge with existing cache entry (multiple detection nodes may fire for one upload)
        detectionCache.merge(rootId,
                new DetectionCacheEntry(values, System.currentTimeMillis()),
                (existing, incoming) -> {
                    List<Value> merged = new ArrayList<>(existing.values());
                    merged.addAll(incoming.values());
                    return new DetectionCacheEntry(merged, System.currentTimeMillis());
                });
        evictStaleDetectionCache();
    }

    /**
     * Clears the in-memory detection value cache. Called by test infrastructure
     * after database truncation to prevent stale cache entries from being served
     * when value IDs are reused.
     */
    public void clearDetectionCache() {
        detectionCache.clear();
    }

    private void evictStaleDetectionCache() {
        if (detectionCache.size() > DETECTION_CACHE_MAX_ENTRIES) {
            long now = System.currentTimeMillis();
            detectionCache.entrySet().removeIf(e ->
                    now - e.getValue().createdAt() > DETECTION_CACHE_RETENTION_MS);
        }
    }

    @Override
    @Transactional
    public void purgeValues(){
        em.createNativeQuery("delete from upload_payload").executeUpdate();
        em.createNativeQuery("delete from Value").executeUpdate();
        invalidateAllSeriesOnCommit();
    }

    // ---- Write-through RD series cache (unified for Call 1 range & Call 2 detection queries) ----
    // Caches all committed domain-ordered series for (rangeNode, domainNode, fpNode, groupNode)
    // across all fingerprints in one raw-BYTEA load, then updates incrementally post-commit from
    // UploadContext as new uploads commit — turning O(N) historical graph traversals per upload
    // (including brand-new fingerprints appearing late in a run) into O(log N + W) TreeMap slices.
    private static final int SERIES_CACHE_MAX_TOTAL_POINTS = 500_000;

    private record SeriesEntryId(long groupId, long domainId, long rangeId) {}

    private static final class CachedSeries {
        final TreeMap<JqValue, List<GroupRangeValue>> byDomain = new TreeMap<>();
        final Set<SeriesEntryId> seenEntries = new HashSet<>();

        synchronized boolean addIfAbsent(JqValue domain, GroupRangeValue value) {
            if (domain == null || value == null) {
                return false;
            }
            SeriesEntryId id = new SeriesEntryId(value.groupId(), value.domainId(), value.rangeId());
            if (!seenEntries.add(id)) {
                return false;
            }
            byDomain.computeIfAbsent(domain, _ -> new ArrayList<>(1)).add(value);
            return true;
        }

        synchronized int size() {
            return seenEntries.size();
        }

        HashedLists<JqValue, GroupRangeValue> slice(JqValue domainValue, int before, int after) {
            HashedLists<JqValue, GroupRangeValue> result = new HashedLists<>();
            int beforeLimit = Math.max(0, before + 1);
            int afterLimit = Math.max(0, after);
            synchronized (this) {
                if (byDomain.isEmpty()) {
                    return result;
                }
                if (beforeLimit > 0) {
                    List<Map.Entry<JqValue, List<GroupRangeValue>>> beforeEntries =
                            new ArrayList<>(Math.min(beforeLimit, byDomain.size()));
                    for (Map.Entry<JqValue, List<GroupRangeValue>> entry :
                            byDomain.headMap(domainValue, true).descendingMap().entrySet()) {
                        beforeEntries.add(entry);
                        if (beforeEntries.size() >= beforeLimit) {
                            break;
                        }
                    }
                    for (int i = beforeEntries.size() - 1; i >= 0; i--) {
                        Map.Entry<JqValue, List<GroupRangeValue>> entry = beforeEntries.get(i);
                        JqValue dom = entry.getKey();
                        for (GroupRangeValue grv : entry.getValue()) {
                            result.put(dom, grv);
                        }
                    }
                }
                if (afterLimit > 0) {
                    int count = 0;
                    for (Map.Entry<JqValue, List<GroupRangeValue>> entry :
                            byDomain.tailMap(domainValue, false).entrySet()) {
                        JqValue dom = entry.getKey();
                        for (GroupRangeValue grv : entry.getValue()) {
                            result.put(dom, grv);
                        }
                        if (++count >= afterLimit) {
                            break;
                        }
                    }
                }
            }
            return result;
        }

        HashedLists<JqValue, GroupRangeValue> sliceRange(JqValue minDomainValue, JqValue maxDomainValue) {
            HashedLists<JqValue, GroupRangeValue> result = new HashedLists<>();
            if (minDomainValue == null || maxDomainValue == null || minDomainValue.compareTo(maxDomainValue) > 0) {
                return result;
            }
            synchronized (this) {
                if (byDomain.isEmpty()) {
                    return result;
                }
                for (Map.Entry<JqValue, List<GroupRangeValue>> entry :
                        byDomain.subMap(minDomainValue, true, maxDomainValue, true).entrySet()) {
                    JqValue dom = entry.getKey();
                    for (GroupRangeValue grv : entry.getValue()) {
                        result.put(dom, grv);
                    }
                }
            }
            return result;
        }
    }

    private static final int NODE_HAS_VALUE_CACHE_MAX_ENTRIES = 16384;
    private static final int DETECTION_GROUP_CACHE_MAX_ENTRIES = 2048;
    private static final int NO_DOMAIN_FP_GROUP_CACHE_MAX_ENTRIES = 1024;
    private static final int NO_DOMAIN_FP_CACHE_MAX_TOTAL_POINTS = 500_000;
    private static final long SINGLE_FLIGHT_WAIT_SECONDS = 10L;

    private record NoDomainFpGroupKey(long rangeNodeId, long groupNodeId, long fingerprintNodeId) {}

    private record OrderedValueEntry(LocalDateTime createdAt, long id, Long rootId, JqValue data)
            implements Comparable<OrderedValueEntry> {
        @Override
        public int compareTo(OrderedValueEntry o) {
            int cmp;
            if (this.createdAt == null && o.createdAt == null) {
                cmp = 0;
            } else if (this.createdAt == null) {
                cmp = -1;
            } else if (o.createdAt == null) {
                cmp = 1;
            } else {
                cmp = this.createdAt.compareTo(o.createdAt);
            }
            return cmp != 0 ? cmp : Long.compare(this.id, o.id);
        }
    }

    private static final class CachedNoDomainFpSeries {
        final TreeSet<OrderedValueEntry> ordered = new TreeSet<>();
        final Set<Long> seenIds = new HashSet<>();

        synchronized boolean addIfAbsent(LocalDateTime createdAt, long valueId, Long rootId, JqValue data) {
            if (!seenIds.add(valueId)) {
                return false;
            }
            ordered.add(new OrderedValueEntry(createdAt, valueId, rootId, data));
            return true;
        }

        synchronized int size() {
            return seenIds.size();
        }

        synchronized List<OrderedValueEntry> sliceEntries(int limit, int offset, boolean preceedingValues) {
            if (ordered.isEmpty()) {
                return List.of();
            }
            int skip = Math.max(0, offset);
            if (skip >= ordered.size()) {
                return List.of();
            }
            int max = limit > 0 ? limit : ordered.size() - skip;
            Iterable<OrderedValueEntry> iter = preceedingValues ? ordered.descendingSet() : ordered;
            List<OrderedValueEntry> result = new ArrayList<>(Math.min(max, ordered.size() - skip));
            int skipped = 0;
            for (OrderedValueEntry ref : iter) {
                if (skipped < skip) {
                    skipped++;
                    continue;
                }
                result.add(ref);
                if (result.size() >= max) {
                    break;
                }
            }
            if (preceedingValues) {
                Collections.reverse(result);
            }
            return result;
        }
    }

    private static final class CachedNoDomainFpGroup {
        final ConcurrentHashMap<JqValue, CachedNoDomainFpSeries> byFingerprint = new ConcurrentHashMap<>();
        final AtomicInteger pointCount = new AtomicInteger(0);

        boolean addIfAbsent(JqValue fingerprint, LocalDateTime createdAt, long valueId, Long rootId, JqValue data) {
            if (fingerprint == null) {
                return false;
            }
            boolean added = byFingerprint.computeIfAbsent(fingerprint, _ -> new CachedNoDomainFpSeries())
                    .addIfAbsent(createdAt, valueId, rootId, data);
            if (added) {
                pointCount.incrementAndGet();
            }
            return added;
        }

        int size() {
            return pointCount.get();
        }

        List<OrderedValueEntry> sliceEntries(JqValue fingerprint, int limit, int offset, boolean preceedingValues) {
            CachedNoDomainFpSeries series = byFingerprint.get(fingerprint);
            return series != null ? series.sliceEntries(limit, offset, preceedingValues) : List.of();
        }
    }

    private record NoDomainFpAddition(JqValue fingerprint, LocalDateTime createdAt, long valueId, Long rootId, JqValue data) {}

    private static final class PendingNoDomainFpGroupLoad {
        final CompletableFuture<CachedNoDomainFpGroup> future = new CompletableFuture<>();
        final List<NoDomainFpAddition> bufferedAdditions = new ArrayList<>();
        CachedNoDomainFpGroup installedTarget;

        void bufferOrApply(JqValue fingerprint, LocalDateTime createdAt, long valueId, Long rootId, JqValue data) {
            synchronized (this) {
                if (installedTarget != null) {
                    installedTarget.addIfAbsent(fingerprint, createdAt, valueId, rootId, data);
                } else {
                    bufferedAdditions.add(new NoDomainFpAddition(fingerprint, createdAt, valueId, rootId, data));
                }
            }
        }

        int applyBufferedAndBind(CachedNoDomainFpGroup target, boolean bindTarget) {
            int added = 0;
            synchronized (this) {
                for (NoDomainFpAddition a : bufferedAdditions) {
                    if (target.addIfAbsent(a.fingerprint(), a.createdAt(), a.valueId(), a.rootId(), a.data())) {
                        added++;
                    }
                }
                bufferedAdditions.clear();
                if (bindTarget) {
                    installedTarget = target;
                }
            }
            return added;
        }
    }

    private record DetectionSeriesGroupKey(
            long rangeNodeId, long domainNodeId, long fingerprintNodeId, long groupNodeId) {}

    private static final class CachedDetectionGroup {
        final ConcurrentHashMap<JqValue, CachedSeries> byFingerprint = new ConcurrentHashMap<>();
        final AtomicInteger pointCount = new AtomicInteger(0);

        boolean addIfAbsent(JqValue fingerprint, JqValue domain, GroupRangeValue value) {
            if (fingerprint == null || domain == null || value == null) {
                return false;
            }
            boolean added = byFingerprint.computeIfAbsent(fingerprint, _ -> new CachedSeries())
                    .addIfAbsent(domain, value);
            if (added) {
                pointCount.incrementAndGet();
            }
            return added;
        }

        int size() {
            return pointCount.get();
        }

        HashedLists<JqValue, GroupRangeValue> slice(JqValue fingerprint, JqValue domainValue, int before, int after) {
            CachedSeries series = byFingerprint.get(fingerprint);
            return series != null ? series.slice(domainValue, before, after) : new HashedLists<>();
        }

        HashedLists<JqValue, GroupRangeValue> sliceRange(JqValue fingerprint, JqValue minDomain, JqValue maxDomain) {
            CachedSeries series = byFingerprint.get(fingerprint);
            return series != null ? series.sliceRange(minDomain, maxDomain) : new HashedLists<>();
        }
    }

    private record DetectionAddition(JqValue fingerprint, JqValue domain, GroupRangeValue value) {}

    private static final class PendingDetectionGroupLoad {
        final CompletableFuture<CachedDetectionGroup> future = new CompletableFuture<>();
        final List<DetectionAddition> bufferedAdditions = new ArrayList<>();
        CachedDetectionGroup installedTarget;

        void bufferOrApply(JqValue fingerprint, JqValue domain, GroupRangeValue value) {
            synchronized (this) {
                if (installedTarget != null) {
                    installedTarget.addIfAbsent(fingerprint, domain, value);
                } else {
                    bufferedAdditions.add(new DetectionAddition(fingerprint, domain, value));
                }
            }
        }

        void applyBufferedAndBind(CachedDetectionGroup target, boolean bindTarget) {
            synchronized (this) {
                for (DetectionAddition a : bufferedAdditions) {
                    target.addIfAbsent(a.fingerprint(), a.domain(), a.value());
                }
                bufferedAdditions.clear();
                if (bindTarget) {
                    installedTarget = target;
                }
            }
        }
    }

    private record WorkExecutionScope(long startCommitCounter, UploadContext uploadCtx) {}

    private final ConcurrentHashMap<Long, Boolean> nodeHasAnyValueCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<DetectionSeriesGroupKey, CachedDetectionGroup> detectionGroupCache = new ConcurrentHashMap<>();
    private final Map<Long, Set<DetectionSeriesGroupKey>> detectionGroupKeysByNodeId = new HashMap<>();
    private final LinkedHashSet<DetectionSeriesGroupKey> detectionGroupInsertionOrder = new LinkedHashSet<>();
    private final Map<DetectionSeriesGroupKey, PendingDetectionGroupLoad> pendingDetectionGroupLoads = new HashMap<>();
    private final Map<Long, Set<DetectionSeriesGroupKey>> pendingDetectionGroupKeysByNodeId = new HashMap<>();
    private final ConcurrentHashMap<NoDomainFpGroupKey, CachedNoDomainFpGroup> noDomainFpGroupCache = new ConcurrentHashMap<>();
    private final Map<Long, Set<NoDomainFpGroupKey>> noDomainFpGroupKeysByNodeId = new HashMap<>();
    private final LinkedHashSet<NoDomainFpGroupKey> noDomainFpGroupInsertionOrder = new LinkedHashSet<>();
    private final Map<NoDomainFpGroupKey, PendingNoDomainFpGroupLoad> pendingNoDomainFpGroupLoads = new HashMap<>();
    private final Map<Long, Set<NoDomainFpGroupKey>> pendingNoDomainFpGroupKeysByNodeId = new HashMap<>();
    // Bumped ONLY on destructive mutations (delete/update/recalc/historical cross-upload),
    // never on append-only upload commits (which buffer into Pending*Load instead).
    private final Map<Long, Long> seriesNodeInvalidationVersions = new HashMap<>();
    private final Object seriesInstallLock = new Object();
    private final AtomicInteger activeSeriesLoads = new AtomicInteger(0);
    private final AtomicLong globalSeriesInvalidationEpoch = new AtomicLong(0);
    private final AtomicLong globalSeriesCommitCounter = new AtomicLong(0);
    private int totalCachedSeriesPoints = 0;
    private int totalCachedNoDomainFpPoints = 0;
    private final ThreadLocal<WorkExecutionScope> workExecutionScope = new ThreadLocal<>();

    public long currentSeriesCommitCounter() {
        return globalSeriesCommitCounter.get();
    }

    public void beginWorkSeriesScope(long startCommitCounter) {
        beginWorkSeriesScope(startCommitCounter, null);
    }

    public void beginWorkSeriesScope(long startCommitCounter, UploadContext uploadCtx) {
        workExecutionScope.set(new WorkExecutionScope(startCommitCounter, uploadCtx));
    }

    public void endWorkSeriesScope() {
        workExecutionScope.remove();
    }

    public boolean isSeriesCacheEligible() {
        return workExecutionScope.get() != null;
    }

    private long nodeInvalidationVersionLocked(long nodeId) {
        return seriesNodeInvalidationVersions.getOrDefault(nodeId, 0L);
    }

    private void bumpNodeInvalidationVersionLocked(long nodeId) {
        seriesNodeInvalidationVersions.merge(nodeId, 1L, Long::sum);
    }

    private void linkDetectionGroupKeyLocked(DetectionSeriesGroupKey key) {
        detectionGroupKeysByNodeId.computeIfAbsent(key.rangeNodeId, _ -> new HashSet<>()).add(key);
        detectionGroupKeysByNodeId.computeIfAbsent(key.domainNodeId, _ -> new HashSet<>()).add(key);
        detectionGroupKeysByNodeId.computeIfAbsent(key.fingerprintNodeId, _ -> new HashSet<>()).add(key);
        detectionGroupKeysByNodeId.computeIfAbsent(key.groupNodeId, _ -> new HashSet<>()).add(key);
    }

    private void unlinkDetectionGroupKeyLocked(DetectionSeriesGroupKey key) {
        unlinkKeyFromMapLocked(detectionGroupKeysByNodeId, key.rangeNodeId, key);
        unlinkKeyFromMapLocked(detectionGroupKeysByNodeId, key.domainNodeId, key);
        unlinkKeyFromMapLocked(detectionGroupKeysByNodeId, key.fingerprintNodeId, key);
        unlinkKeyFromMapLocked(detectionGroupKeysByNodeId, key.groupNodeId, key);
    }

    private void linkPendingDetectionGroupKeyLocked(DetectionSeriesGroupKey key) {
        pendingDetectionGroupKeysByNodeId.computeIfAbsent(key.rangeNodeId, _ -> new HashSet<>()).add(key);
        pendingDetectionGroupKeysByNodeId.computeIfAbsent(key.domainNodeId, _ -> new HashSet<>()).add(key);
        pendingDetectionGroupKeysByNodeId.computeIfAbsent(key.fingerprintNodeId, _ -> new HashSet<>()).add(key);
        pendingDetectionGroupKeysByNodeId.computeIfAbsent(key.groupNodeId, _ -> new HashSet<>()).add(key);
    }

    private void unlinkPendingDetectionGroupKeyLocked(DetectionSeriesGroupKey key) {
        unlinkKeyFromMapLocked(pendingDetectionGroupKeysByNodeId, key.rangeNodeId, key);
        unlinkKeyFromMapLocked(pendingDetectionGroupKeysByNodeId, key.domainNodeId, key);
        unlinkKeyFromMapLocked(pendingDetectionGroupKeysByNodeId, key.fingerprintNodeId, key);
        unlinkKeyFromMapLocked(pendingDetectionGroupKeysByNodeId, key.groupNodeId, key);
    }

    private void linkNoDomainFpGroupKeyLocked(NoDomainFpGroupKey key) {
        noDomainFpGroupKeysByNodeId.computeIfAbsent(key.rangeNodeId, _ -> new HashSet<>()).add(key);
        noDomainFpGroupKeysByNodeId.computeIfAbsent(key.groupNodeId, _ -> new HashSet<>()).add(key);
        noDomainFpGroupKeysByNodeId.computeIfAbsent(key.fingerprintNodeId, _ -> new HashSet<>()).add(key);
    }

    private void unlinkNoDomainFpGroupKeyLocked(NoDomainFpGroupKey key) {
        unlinkKeyFromMapLocked(noDomainFpGroupKeysByNodeId, key.rangeNodeId, key);
        unlinkKeyFromMapLocked(noDomainFpGroupKeysByNodeId, key.groupNodeId, key);
        unlinkKeyFromMapLocked(noDomainFpGroupKeysByNodeId, key.fingerprintNodeId, key);
    }

    private void linkPendingNoDomainFpGroupKeyLocked(NoDomainFpGroupKey key) {
        pendingNoDomainFpGroupKeysByNodeId.computeIfAbsent(key.rangeNodeId, _ -> new HashSet<>()).add(key);
        pendingNoDomainFpGroupKeysByNodeId.computeIfAbsent(key.groupNodeId, _ -> new HashSet<>()).add(key);
        pendingNoDomainFpGroupKeysByNodeId.computeIfAbsent(key.fingerprintNodeId, _ -> new HashSet<>()).add(key);
    }

    private void unlinkPendingNoDomainFpGroupKeyLocked(NoDomainFpGroupKey key) {
        unlinkKeyFromMapLocked(pendingNoDomainFpGroupKeysByNodeId, key.rangeNodeId, key);
        unlinkKeyFromMapLocked(pendingNoDomainFpGroupKeysByNodeId, key.groupNodeId, key);
        unlinkKeyFromMapLocked(pendingNoDomainFpGroupKeysByNodeId, key.fingerprintNodeId, key);
    }

    private void removeNoDomainFpGroupKeyLocked(NoDomainFpGroupKey key) {
        CachedNoDomainFpGroup removed = noDomainFpGroupCache.remove(key);
        noDomainFpGroupInsertionOrder.remove(key);
        if (removed != null) {
            totalCachedNoDomainFpPoints = Math.max(0, totalCachedNoDomainFpPoints - removed.size());
        }
        unlinkNoDomainFpGroupKeyLocked(key);
    }

    private void evictNoDomainFpGroupsIfOverLimitLocked(NoDomainFpGroupKey protectKey) {
        while ((noDomainFpGroupCache.size() > NO_DOMAIN_FP_GROUP_CACHE_MAX_ENTRIES
                || totalCachedNoDomainFpPoints > NO_DOMAIN_FP_CACHE_MAX_TOTAL_POINTS)
                && !noDomainFpGroupInsertionOrder.isEmpty()) {
            Iterator<NoDomainFpGroupKey> it = noDomainFpGroupInsertionOrder.iterator();
            NoDomainFpGroupKey candidate = it.next();
            if (candidate.equals(protectKey)) {
                if (!it.hasNext()) {
                    break;
                }
                candidate = it.next();
            }
            removeNoDomainFpGroupKeyLocked(candidate);
        }
    }

    private static <K> void unlinkKeyFromMapLocked(Map<Long, Set<K>> map, long nodeId, K key) {
        Set<K> keys = map.get(nodeId);
        if (keys != null) {
            keys.remove(key);
            if (keys.isEmpty()) {
                map.remove(nodeId);
            }
        }
    }

    private void removeDetectionGroupKeyLocked(DetectionSeriesGroupKey key) {
        CachedDetectionGroup removed = detectionGroupCache.remove(key);
        detectionGroupInsertionOrder.remove(key);
        if (removed != null) {
            totalCachedSeriesPoints = Math.max(0, totalCachedSeriesPoints - removed.size());
        }
        unlinkDetectionGroupKeyLocked(key);
    }

    private void detachPendingForNodeLocked(long nodeId) {
        Set<DetectionSeriesGroupKey> pendingGroups = pendingDetectionGroupKeysByNodeId.remove(nodeId);
        if (pendingGroups != null) {
            for (DetectionSeriesGroupKey key : List.copyOf(pendingGroups)) {
                pendingDetectionGroupLoads.remove(key);
                unlinkPendingDetectionGroupKeyLocked(key);
            }
        }
        Set<NoDomainFpGroupKey> pendingNoDomain = pendingNoDomainFpGroupKeysByNodeId.remove(nodeId);
        if (pendingNoDomain != null) {
            for (NoDomainFpGroupKey key : List.copyOf(pendingNoDomain)) {
                pendingNoDomainFpGroupLoads.remove(key);
                unlinkPendingNoDomainFpGroupKeyLocked(key);
            }
        }
    }

    private void evictDetectionGroupsIfOverLimitLocked(DetectionSeriesGroupKey protectKey) {
        while ((detectionGroupCache.size() > DETECTION_GROUP_CACHE_MAX_ENTRIES
                || totalCachedSeriesPoints > SERIES_CACHE_MAX_TOTAL_POINTS)
                && !detectionGroupInsertionOrder.isEmpty()) {
            Iterator<DetectionSeriesGroupKey> it = detectionGroupInsertionOrder.iterator();
            DetectionSeriesGroupKey candidate = it.next();
            if (candidate.equals(protectKey)) {
                if (!it.hasNext()) {
                    break;
                }
                candidate = it.next();
            }
            removeDetectionGroupKeyLocked(candidate);
        }
    }

    public void clearSeriesCache() {
        globalSeriesCommitCounter.incrementAndGet();
        synchronized (seriesInstallLock) {
            globalSeriesInvalidationEpoch.incrementAndGet();
            nodeHasAnyValueCache.clear();
            detectionGroupCache.clear();
            detectionGroupKeysByNodeId.clear();
            detectionGroupInsertionOrder.clear();
            pendingDetectionGroupLoads.clear();
            pendingDetectionGroupKeysByNodeId.clear();
            noDomainFpGroupCache.clear();
            noDomainFpGroupKeysByNodeId.clear();
            noDomainFpGroupInsertionOrder.clear();
            pendingNoDomainFpGroupLoads.clear();
            pendingNoDomainFpGroupKeysByNodeId.clear();
            seriesNodeInvalidationVersions.clear();
            totalCachedSeriesPoints = 0;
            totalCachedNoDomainFpPoints = 0;
        }
    }

    public void invalidateSeriesForNode(long nodeId) {
        globalSeriesCommitCounter.incrementAndGet();
        synchronized (seriesInstallLock) {
            bumpNodeInvalidationVersionLocked(nodeId);
            nodeHasAnyValueCache.remove(nodeId);
            Set<DetectionSeriesGroupKey> groupKeys = detectionGroupKeysByNodeId.remove(nodeId);
            if (groupKeys != null) {
                for (DetectionSeriesGroupKey key : List.copyOf(groupKeys)) {
                    removeDetectionGroupKeyLocked(key);
                }
            }
            Set<NoDomainFpGroupKey> noDomainKeys = noDomainFpGroupKeysByNodeId.remove(nodeId);
            if (noDomainKeys != null) {
                for (NoDomainFpGroupKey key : List.copyOf(noDomainKeys)) {
                    removeNoDomainFpGroupKeyLocked(key);
                }
            }
            detachPendingForNodeLocked(nodeId);
        }
    }

    public void invalidateSeriesForNodes(Collection<Long> nodeIds) {
        if (nodeIds == null || nodeIds.isEmpty()) {
            return;
        }
        globalSeriesCommitCounter.incrementAndGet();
        synchronized (seriesInstallLock) {
            for (Long nodeId : nodeIds) {
                if (nodeId == null) continue;
                bumpNodeInvalidationVersionLocked(nodeId);
                nodeHasAnyValueCache.remove(nodeId);
                Set<DetectionSeriesGroupKey> groupKeys = detectionGroupKeysByNodeId.remove(nodeId);
                if (groupKeys != null) {
                    for (DetectionSeriesGroupKey key : List.copyOf(groupKeys)) {
                        removeDetectionGroupKeyLocked(key);
                    }
                }
                Set<NoDomainFpGroupKey> noDomainKeys = noDomainFpGroupKeysByNodeId.remove(nodeId);
                if (noDomainKeys != null) {
                    for (NoDomainFpGroupKey key : List.copyOf(noDomainKeys)) {
                        removeNoDomainFpGroupKeyLocked(key);
                    }
                }
                detachPendingForNodeLocked(nodeId);
            }
        }
    }

    private void invalidateAllSeriesOnCommit() {
        clearSeriesCache();
        registerPostCommitSeriesInvalidation(null, null, true);
    }

    private void invalidateSeriesNodeOnCommit(Long nodeId) {
        if (nodeId == null) {
            invalidateAllSeriesOnCommit();
            return;
        }
        invalidateSeriesForNode(nodeId);
        registerPostCommitSeriesInvalidation(nodeId, null, false);
    }

    private void invalidateSeriesNodesOnCommit(Collection<Long> nodeIds) {
        if (nodeIds == null || nodeIds.isEmpty()) {
            return;
        }
        Set<Long> snapshot = new HashSet<>(nodeIds);
        invalidateSeriesForNodes(snapshot);
        registerPostCommitSeriesInvalidation(null, snapshot, false);
    }

    private void registerPostCommitSeriesInvalidation(Long singleNodeId, Set<Long> multipleNodeIds, boolean clearAll) {
        try {
            if (tm != null && tm.getStatus() == Status.STATUS_ACTIVE) {
                tm.getTransaction().registerSynchronization(new Synchronization() {
                    @Override
                    public void beforeCompletion() {}

                    @Override
                    public void afterCompletion(int status) {
                        if (clearAll) {
                            clearSeriesCache();
                        } else if (singleNodeId != null) {
                            invalidateSeriesForNode(singleNodeId);
                        } else if (multipleNodeIds != null) {
                            invalidateSeriesForNodes(multipleNodeIds);
                        }
                    }
                });
            }
        } catch (Exception ignored) {
            // Immediate invalidation already ran above.
        }
    }

    private List<InFlightValue> findGroupAncestors(UploadContext ctx, InFlightValue start, long groupNodeId) {
        if (start.nodeId == groupNodeId) {
            return List.of(start);
        }
        if (start.sourceIds.length == 0) {
            return List.of();
        }
        List<InFlightValue> groups = null;
        ArrayDeque<Long> queue = new ArrayDeque<>(4);
        Set<Long> visited = new HashSet<>();
        for (long pid : start.sourceIds) {
            if (visited.add(pid)) {
                queue.add(pid);
            }
        }
        while (!queue.isEmpty()) {
            long vid = queue.poll();
            InFlightValue iv = ctx.byValueId.get(vid);
            if (iv == null) continue;
            if (iv.nodeId == groupNodeId) {
                if (groups == null) {
                    groups = new ArrayList<>(2);
                }
                groups.add(iv);
            } else {
                for (long pid : iv.sourceIds) {
                    if (visited.add(pid)) {
                        queue.add(pid);
                    }
                }
            }
        }
        return groups != null ? groups : List.of();
    }

    private List<Map.Entry<DetectionSeriesGroupKey, CachedDetectionGroup>> collectAffectedDetectionGroupsLocked(
            long nodeId, List<Map.Entry<DetectionSeriesGroupKey, CachedDetectionGroup>> acc,
            Set<DetectionSeriesGroupKey> seenKeys) {
        Set<DetectionSeriesGroupKey> keys = detectionGroupKeysByNodeId.get(nodeId);
        if (keys == null || keys.isEmpty()) {
            return acc;
        }
        for (DetectionSeriesGroupKey key : keys) {
            if (seenKeys != null && !seenKeys.add(key)) {
                continue;
            }
            CachedDetectionGroup group = detectionGroupCache.get(key);
            if (group != null) {
                if (acc == null) {
                    acc = new ArrayList<>(keys.size());
                }
                acc.add(Map.entry(key, group));
            }
        }
        return acc;
    }

    private List<Map.Entry<DetectionSeriesGroupKey, PendingDetectionGroupLoad>> collectAffectedPendingDetectionGroupsLocked(
            long nodeId, List<Map.Entry<DetectionSeriesGroupKey, PendingDetectionGroupLoad>> acc,
            Set<DetectionSeriesGroupKey> seenKeys) {
        Set<DetectionSeriesGroupKey> keys = pendingDetectionGroupKeysByNodeId.get(nodeId);
        if (keys == null || keys.isEmpty()) {
            return acc;
        }
        for (DetectionSeriesGroupKey key : keys) {
            if (seenKeys != null && !seenKeys.add(key)) {
                continue;
            }
            PendingDetectionGroupLoad pending = pendingDetectionGroupLoads.get(key);
            if (pending != null) {
                if (acc == null) {
                    acc = new ArrayList<>(keys.size());
                }
                acc.add(Map.entry(key, pending));
            }
        }
        return acc;
    }

    private List<Map.Entry<NoDomainFpGroupKey, CachedNoDomainFpGroup>> collectAffectedNoDomainFpGroupsLocked(
            long nodeId, List<Map.Entry<NoDomainFpGroupKey, CachedNoDomainFpGroup>> acc,
            Set<NoDomainFpGroupKey> seenKeys) {
        Set<NoDomainFpGroupKey> keys = noDomainFpGroupKeysByNodeId.get(nodeId);
        if (keys == null || keys.isEmpty()) {
            return acc;
        }
        for (NoDomainFpGroupKey key : keys) {
            if (seenKeys != null && !seenKeys.add(key)) {
                continue;
            }
            CachedNoDomainFpGroup group = noDomainFpGroupCache.get(key);
            if (group != null) {
                if (acc == null) {
                    acc = new ArrayList<>(keys.size());
                }
                acc.add(Map.entry(key, group));
            }
        }
        return acc;
    }

    private List<Map.Entry<NoDomainFpGroupKey, PendingNoDomainFpGroupLoad>> collectAffectedPendingNoDomainFpGroupsLocked(
            long nodeId, List<Map.Entry<NoDomainFpGroupKey, PendingNoDomainFpGroupLoad>> acc,
            Set<NoDomainFpGroupKey> seenKeys) {
        Set<NoDomainFpGroupKey> keys = pendingNoDomainFpGroupKeysByNodeId.get(nodeId);
        if (keys == null || keys.isEmpty()) {
            return acc;
        }
        for (NoDomainFpGroupKey key : keys) {
            if (seenKeys != null && !seenKeys.add(key)) {
                continue;
            }
            PendingNoDomainFpGroupLoad pending = pendingNoDomainFpGroupLoads.get(key);
            if (pending != null) {
                if (acc == null) {
                    acc = new ArrayList<>(keys.size());
                }
                acc.add(Map.entry(key, pending));
            }
        }
        return acc;
    }

    private static List<InFlightValue> collectGroupNodeValues(
            UploadContext ctx, InFlightValue groupVal, long targetNodeId) {
        if (targetNodeId == groupVal.nodeId) {
            return groupVal.data != null ? List.of(groupVal) : List.of();
        }
        List<Long> rootChildren = ctx.childrenByParentId.get(groupVal.id);
        if (rootChildren == null || rootChildren.isEmpty()) {
            return List.of();
        }
        List<InFlightValue> found = null;
        ArrayDeque<Long> queue = new ArrayDeque<>(rootChildren.size());
        Set<Long> visited = new HashSet<>();
        for (Long cid : rootChildren) {
            if (visited.add(cid)) {
                queue.add(cid);
            }
        }
        while (!queue.isEmpty()) {
            long vid = queue.poll();
            InFlightValue iv = ctx.byValueId.get(vid);
            if (iv == null) continue;
            if (iv.nodeId == targetNodeId && iv.data != null) {
                if (found == null) {
                    found = new ArrayList<>(2);
                }
                found.add(iv);
            }
            List<Long> children = ctx.childrenByParentId.get(vid);
            if (children != null) {
                for (Long cid : children) {
                    if (visited.add(cid)) {
                        queue.add(cid);
                    }
                }
            }
        }
        return found != null ? found : List.of();
    }

    private int applyNoDomainFpGroupFromUploadContext(
            UploadContext ctx, NoDomainFpGroupKey key,
            CachedNoDomainFpGroup group, PendingNoDomainFpGroupLoad pending,
            List<SiblingParentValue> siblingValues) {
        int added = 0;
        if (ctx.hasValuesForNode(key.groupNodeId)
                && ctx.hasValuesForNode(key.rangeNodeId)
                && ctx.hasValuesForNode(key.fingerprintNodeId)) {
            List<InFlightValue> rangeVals = ctx.getValuesForNode(key.rangeNodeId);
            Map<Long, List<InFlightValue>> rangesByGroupId = new HashMap<>(Math.max(4, rangeVals.size() * 2));
            for (InFlightValue rv : rangeVals) {
                for (InFlightValue groupVal : findGroupAncestors(ctx, rv, key.groupNodeId)) {
                    rangesByGroupId.computeIfAbsent(groupVal.id, _ -> new ArrayList<>(1)).add(rv);
                }
            }
            for (Map.Entry<Long, List<InFlightValue>> grpEntry : rangesByGroupId.entrySet()) {
                InFlightValue groupVal = ctx.byValueId.get(grpEntry.getKey());
                if (groupVal == null) continue;
                List<InFlightValue> fpVals = collectGroupNodeValues(ctx, groupVal, key.fingerprintNodeId);
                if (fpVals.isEmpty()) {
                    continue;
                }
                for (InFlightValue fv : fpVals) {
                    for (InFlightValue rv : grpEntry.getValue()) {
                        if (group != null) {
                            if (group.addIfAbsent(fv.data, rv.createdAt, rv.id, rv.rootId, rv.data)) {
                                added++;
                            }
                        } else if (pending != null) {
                            pending.bufferOrApply(fv.data, rv.createdAt, rv.id, rv.rootId, rv.data);
                        }
                    }
                }
            }
        }
        if (siblingValues != null) {
            for (SiblingParentValue sv : siblingValues) {
                if (sv.value().nodeId != key.rangeNodeId) continue;
                InFlightValue parentIv = sv.ownerCtx().byValueId.get(sv.parentId());
                if (parentIv == null) continue;
                List<InFlightValue> groups = parentIv.nodeId == key.groupNodeId
                        ? List.of(parentIv)
                        : findGroupAncestors(sv.ownerCtx(), parentIv, key.groupNodeId);
                for (InFlightValue groupVal : groups) {
                    List<InFlightValue> fpVals = collectGroupNodeValues(sv.ownerCtx(), groupVal, key.fingerprintNodeId);
                    if (fpVals.isEmpty()) continue;
                    for (InFlightValue fv : fpVals) {
                        if (group != null) {
                            if (group.addIfAbsent(fv.data, sv.value().createdAt, sv.value().id, sv.value().rootId, sv.value().data)) {
                                added++;
                            }
                        } else if (pending != null) {
                            pending.bufferOrApply(fv.data, sv.value().createdAt, sv.value().id, sv.value().rootId, sv.value().data);
                        }
                    }
                }
            }
        }
        return added;
    }

    private record SiblingParentValue(InFlightValue value, UploadContext ownerCtx, long parentId) {}

    private record GroupFpDomain(List<InFlightValue> fpVals, List<InFlightValue> domainVals) {}

    private static GroupFpDomain collectGroupFpAndDomain(
            UploadContext ctx, InFlightValue groupVal, long fpNodeId, long domainNodeId) {
        List<InFlightValue> fpVals = null;
        if (fpNodeId == groupVal.nodeId && groupVal.data != null) {
            fpVals = List.of(groupVal);
        }
        List<InFlightValue> domainVals = null;
        if (domainNodeId == groupVal.nodeId && groupVal.data != null) {
            domainVals = List.of(groupVal);
        }
        boolean needFpWalk = fpNodeId != groupVal.nodeId;
        boolean needDomWalk = domainNodeId != groupVal.nodeId;
        if (needFpWalk || needDomWalk) {
            List<Long> rootChildren = ctx.childrenByParentId.get(groupVal.id);
            if (rootChildren != null && !rootChildren.isEmpty()) {
                ArrayDeque<Long> queue = new ArrayDeque<>(rootChildren.size());
                Set<Long> visited = new HashSet<>();
                for (Long cid : rootChildren) {
                    if (visited.add(cid)) {
                        queue.add(cid);
                    }
                }
                while (!queue.isEmpty()) {
                    long vid = queue.poll();
                    InFlightValue iv = ctx.byValueId.get(vid);
                    if (iv == null) continue;
                    if (needFpWalk && iv.nodeId == fpNodeId && iv.data != null) {
                        if (fpVals == null) {
                            fpVals = new ArrayList<>(2);
                        }
                        fpVals.add(iv);
                    }
                    if (needDomWalk && iv.nodeId == domainNodeId && iv.data != null) {
                        if (domainVals == null) {
                            domainVals = new ArrayList<>(2);
                        }
                        domainVals.add(iv);
                    }
                    List<Long> children = ctx.childrenByParentId.get(vid);
                    if (children != null) {
                        for (Long cid : children) {
                            if (visited.add(cid)) {
                                queue.add(cid);
                            }
                        }
                    }
                }
            }
        }
        return new GroupFpDomain(
                fpVals != null ? fpVals : List.of(),
                domainVals != null ? domainVals : List.of());
    }

    private int applyDetectionGroupFromUploadContext(
            UploadContext ctx, DetectionSeriesGroupKey key,
            CachedDetectionGroup group, PendingDetectionGroupLoad pending,
            List<SiblingParentValue> siblingValues) {
        int added = 0;
        if (ctx.hasValuesForNode(key.groupNodeId)
                && ctx.hasValuesForNode(key.rangeNodeId)
                && ctx.hasValuesForNode(key.domainNodeId)
                && ctx.hasValuesForNode(key.fingerprintNodeId)) {
            List<InFlightValue> rangeVals = ctx.getValuesForNode(key.rangeNodeId);
            Map<Long, List<InFlightValue>> rangesByGroupId = new HashMap<>(Math.max(4, rangeVals.size() * 2));
            for (InFlightValue rv : rangeVals) {
                for (InFlightValue groupVal : findGroupAncestors(ctx, rv, key.groupNodeId)) {
                    rangesByGroupId.computeIfAbsent(groupVal.id, _ -> new ArrayList<>(1)).add(rv);
                }
            }
            for (Map.Entry<Long, List<InFlightValue>> grpEntry : rangesByGroupId.entrySet()) {
                InFlightValue groupVal = ctx.byValueId.get(grpEntry.getKey());
                if (groupVal == null) continue;
                GroupFpDomain gfd = collectGroupFpAndDomain(ctx, groupVal, key.fingerprintNodeId, key.domainNodeId);
                if (gfd.fpVals().isEmpty() || gfd.domainVals().isEmpty()) {
                    continue;
                }
                for (InFlightValue fv : gfd.fpVals()) {
                    for (InFlightValue dv : gfd.domainVals()) {
                        for (InFlightValue rv : grpEntry.getValue()) {
                            JqValue rangeData = rv.data != null ? rv.data : JqNull.NULL;
                            GroupRangeValue grv = new GroupRangeValue(groupVal.id, dv.id, rv.id, rangeData);
                            if (group != null) {
                                if (group.addIfAbsent(fv.data, dv.data, grv)) {
                                    added++;
                                }
                            } else if (pending != null) {
                                pending.bufferOrApply(fv.data, dv.data, grv);
                            }
                        }
                    }
                }
            }
        }
        if (siblingValues != null) {
            for (SiblingParentValue sv : siblingValues) {
                if (sv.value().nodeId != key.rangeNodeId) continue;
                InFlightValue parentIv = sv.ownerCtx().byValueId.get(sv.parentId());
                if (parentIv == null) continue;
                List<InFlightValue> groups = parentIv.nodeId == key.groupNodeId
                        ? List.of(parentIv)
                        : findGroupAncestors(sv.ownerCtx(), parentIv, key.groupNodeId);
                for (InFlightValue groupVal : groups) {
                    GroupFpDomain gfd = collectGroupFpAndDomain(
                            sv.ownerCtx(), groupVal, key.fingerprintNodeId, key.domainNodeId);
                    if (gfd.fpVals().isEmpty() || gfd.domainVals().isEmpty()) continue;
                    JqValue rangeData = sv.value().data != null ? sv.value().data : JqNull.NULL;
                    for (InFlightValue fv : gfd.fpVals()) {
                        for (InFlightValue dv : gfd.domainVals()) {
                            GroupRangeValue grv = new GroupRangeValue(groupVal.id, dv.id, sv.value().id, rangeData);
                            if (group != null) {
                                if (group.addIfAbsent(fv.data, dv.data, grv)) {
                                    added++;
                                }
                            } else if (pending != null) {
                                pending.bufferOrApply(fv.data, dv.data, grv);
                            }
                        }
                    }
                }
            }
        }
        return added;
    }

    /**
     * Incrementally updates cached RD series and in-flight series loads strictly AFTER
     * a Work transaction commits and {@link #recordInFlightValues(UploadContext, List)}
     * has updated {@code ctx}.
     */
    public void onUploadValuesCommitted(UploadContext ctx, List<InFlightValue> newValues) {
        if (ctx == null || ctx.invalidated || newValues == null || newValues.isEmpty()) {
            return;
        }
        globalSeriesCommitCounter.incrementAndGet();
        long firstNodeId = newValues.getFirst().nodeId;
        Set<Long> extraNodeIds = null;
        for (int i = 1, size = newValues.size(); i < size; i++) {
            long nid = newValues.get(i).nodeId;
            if (nid != firstNodeId) {
                if (extraNodeIds == null) {
                    extraNodeIds = new HashSet<>(4);
                    extraNodeIds.add(firstNodeId);
                }
                extraNodeIds.add(nid);
            }
        }
        if (detectionGroupCache.isEmpty() && noDomainFpGroupCache.isEmpty()
                && activeSeriesLoads.get() == 0 && nodeHasAnyValueCache.isEmpty()) {
            return;
        }
        // Check cross-upload parents (e.g., an RD detection attached to another upload's
        // groupValue). If the parent belongs to a sibling in-flight upload (common with
        // batch > 1), resolve and write through from that UploadContext; only invalidate
        // if the parent belongs to an already-completed historical upload.
        Set<Long> historicalCrossUploadNodeIds = null;
        List<SiblingParentValue> siblingValues = null;
        for (int i = 0, size = newValues.size(); i < size; i++) {
            InFlightValue iv = newValues.get(i);
            if (iv.sourceIds != null) {
                for (long pid : iv.sourceIds) {
                    if (!ctx.byValueId.containsKey(pid)) {
                        UploadContext ownerCtx = uploadByValueId.get(pid);
                        if (ownerCtx != null && !ownerCtx.invalidated && ownerCtx.byValueId.containsKey(pid)) {
                            if (siblingValues == null) {
                                siblingValues = new ArrayList<>(2);
                            }
                            siblingValues.add(new SiblingParentValue(iv, ownerCtx, pid));
                        } else {
                            if (historicalCrossUploadNodeIds == null) {
                                historicalCrossUploadNodeIds = new HashSet<>(2);
                            }
                            historicalCrossUploadNodeIds.add(iv.nodeId);
                            break;
                        }
                    }
                }
            }
        }
        if (historicalCrossUploadNodeIds != null) {
            invalidateSeriesForNodes(historicalCrossUploadNodeIds);
        }
        List<Map.Entry<DetectionSeriesGroupKey, CachedDetectionGroup>> affectedGroups = null;
        List<Map.Entry<DetectionSeriesGroupKey, PendingDetectionGroupLoad>> affectedPendingGroups = null;
        List<Map.Entry<NoDomainFpGroupKey, CachedNoDomainFpGroup>> affectedNoDomain = null;
        List<Map.Entry<NoDomainFpGroupKey, PendingNoDomainFpGroupLoad>> affectedPendingNoDomain = null;
        synchronized (seriesInstallLock) {
            if (extraNodeIds == null) {
                if (nodeHasAnyValueCache.size() < NODE_HAS_VALUE_CACHE_MAX_ENTRIES
                        || nodeHasAnyValueCache.containsKey(firstNodeId)) {
                    nodeHasAnyValueCache.put(firstNodeId, Boolean.TRUE);
                }
                affectedGroups = collectAffectedDetectionGroupsLocked(firstNodeId, null, null);
                affectedPendingGroups = collectAffectedPendingDetectionGroupsLocked(firstNodeId, null, null);
                affectedNoDomain = collectAffectedNoDomainFpGroupsLocked(firstNodeId, null, null);
                affectedPendingNoDomain = collectAffectedPendingNoDomainFpGroupsLocked(firstNodeId, null, null);
            } else {
                Set<DetectionSeriesGroupKey> seenGroups = new HashSet<>();
                Set<DetectionSeriesGroupKey> seenPendingGroups = new HashSet<>();
                Set<NoDomainFpGroupKey> seenNoDomain = new HashSet<>();
                Set<NoDomainFpGroupKey> seenPendingNoDomain = new HashSet<>();
                for (Long nid : extraNodeIds) {
                    if (nodeHasAnyValueCache.size() < NODE_HAS_VALUE_CACHE_MAX_ENTRIES
                            || nodeHasAnyValueCache.containsKey(nid)) {
                        nodeHasAnyValueCache.put(nid, Boolean.TRUE);
                    }
                    affectedGroups = collectAffectedDetectionGroupsLocked(nid, affectedGroups, seenGroups);
                    affectedPendingGroups = collectAffectedPendingDetectionGroupsLocked(nid, affectedPendingGroups, seenPendingGroups);
                    affectedNoDomain = collectAffectedNoDomainFpGroupsLocked(nid, affectedNoDomain, seenNoDomain);
                    affectedPendingNoDomain = collectAffectedPendingNoDomainFpGroupsLocked(nid, affectedPendingNoDomain, seenPendingNoDomain);
                }
            }
        }
        if (affectedGroups == null && affectedPendingGroups == null
                && affectedNoDomain == null && affectedPendingNoDomain == null) {
            return;
        }

        List<Map.Entry<DetectionSeriesGroupKey, Integer>> addedPerGroup = null;
        if (affectedGroups != null) {
            for (Map.Entry<DetectionSeriesGroupKey, CachedDetectionGroup> entry : affectedGroups) {
                int added = applyDetectionGroupFromUploadContext(
                        ctx, entry.getKey(), entry.getValue(), null, siblingValues);
                if (added > 0) {
                    if (addedPerGroup == null) {
                        addedPerGroup = new ArrayList<>(2);
                    }
                    addedPerGroup.add(Map.entry(entry.getKey(), added));
                }
            }
        }
        if (affectedPendingGroups != null) {
            for (Map.Entry<DetectionSeriesGroupKey, PendingDetectionGroupLoad> entry : affectedPendingGroups) {
                applyDetectionGroupFromUploadContext(
                        ctx, entry.getKey(), null, entry.getValue(), siblingValues);
            }
        }
        List<Map.Entry<NoDomainFpGroupKey, Integer>> addedPerNoDomain = null;
        if (affectedNoDomain != null) {
            for (Map.Entry<NoDomainFpGroupKey, CachedNoDomainFpGroup> entry : affectedNoDomain) {
                int added = applyNoDomainFpGroupFromUploadContext(
                        ctx, entry.getKey(), entry.getValue(), null, siblingValues);
                if (added > 0) {
                    if (addedPerNoDomain == null) {
                        addedPerNoDomain = new ArrayList<>(2);
                    }
                    addedPerNoDomain.add(Map.entry(entry.getKey(), added));
                }
            }
        }
        if (affectedPendingNoDomain != null) {
            for (Map.Entry<NoDomainFpGroupKey, PendingNoDomainFpGroupLoad> entry : affectedPendingNoDomain) {
                applyNoDomainFpGroupFromUploadContext(
                        ctx, entry.getKey(), null, entry.getValue(), siblingValues);
            }
        }

        if (addedPerGroup != null || addedPerNoDomain != null) {
            synchronized (seriesInstallLock) {
                if (addedPerGroup != null) {
                    DetectionSeriesGroupKey lastKey = null;
                    for (Map.Entry<DetectionSeriesGroupKey, Integer> e : addedPerGroup) {
                        if (detectionGroupCache.containsKey(e.getKey())) {
                            totalCachedSeriesPoints += e.getValue();
                            lastKey = e.getKey();
                        }
                    }
                    evictDetectionGroupsIfOverLimitLocked(lastKey);
                }
                if (addedPerNoDomain != null) {
                    NoDomainFpGroupKey lastKey = null;
                    for (Map.Entry<NoDomainFpGroupKey, Integer> e : addedPerNoDomain) {
                        if (noDomainFpGroupCache.containsKey(e.getKey())) {
                            totalCachedNoDomainFpPoints += e.getValue();
                            lastKey = e.getKey();
                        }
                    }
                    evictNoDomainFpGroupsIfOverLimitLocked(lastKey);
                }
            }
        }
    }

    // ---- In-flight upload index & transient ephemeral data store ----
    // Scoped to active uploads (registered after createRootValue commits, cleared in
    // ProcessingService.createForIngestion's finally block). Eliminates redundant
    // per-Work recursive CTEs, skips DB persistence of ephemeral intermediate data
    // (which would be nullified at upload completion anyway), and avoids attaching
    // managed ancestor ValueEntity graphs into Hibernate Sessions on flush.
    public static final class InFlightValue {
        public final long id;
        public final int idx;
        public final long nodeId;
        public final Long rootId;
        public final LocalDateTime createdAt;
        public final JqValue data;
        public final long[] sourceIds;
        public final boolean ephemeral;
        final String path;

        public InFlightValue(long id, int idx, long nodeId, Long rootId, LocalDateTime createdAt,
                             JqValue data, long[] sourceIds, boolean ephemeral) {
            this(id, idx, nodeId, rootId, createdAt, data, sourceIds, ephemeral, null);
        }

        private InFlightValue(long id, int idx, long nodeId, Long rootId, LocalDateTime createdAt,
                              JqValue data, long[] sourceIds, boolean ephemeral, String path) {
            this.id = id;
            this.idx = idx;
            this.nodeId = nodeId;
            this.rootId = rootId;
            this.createdAt = createdAt;
            this.data = data;
            this.sourceIds = sourceIds != null ? sourceIds : new long[0];
            this.ephemeral = ephemeral;
            this.path = path;
        }

        InFlightValue withPath(String computedPath) {
            return new InFlightValue(id, idx, nodeId, rootId, createdAt, data, sourceIds, ephemeral, computedPath);
        }

        InFlightValue withData(JqValue updatedData) {
            return new InFlightValue(id, idx, nodeId, rootId, createdAt, updatedData, sourceIds, ephemeral, path);
        }
    }

    /**
     * Immutable per-upload snapshot of the folder's node DAG (loaded once in
     * {@link #createRootValue(long, JqValue)}). Eliminates per-Work
     * {@code getDependentNodes} HQL lookups, {@code Work.precomputeAncestors}
     * Hibernate collection walks, and {@code computeAllowed*NodeIds} graph walks.
     * Invalidated immediately if any node definition changes mid-upload.
     */
    public static final class UploadNodeGraph {
        private record AllowedNodeKey(long rootNodeId, List<Long> targetNodeIds) {}

        final Map<Long, NodeEntity> stubById;
        final Map<Long, List<NodeEntity>> dependentStubsByNodeId;
        final Map<Long, List<NodeEntity>> sourceStubsByNodeId;
        final Map<Long, List<Long>> parentIdsByNodeId;
        final Map<Long, Set<Long>> ancestorNodeIdsByNodeId;
        final ConcurrentHashMap<AllowedNodeKey, Optional<Set<Long>>> allowedNodeCache = new ConcurrentHashMap<>();

        UploadNodeGraph(Map<Long, NodeEntity> stubById,
                        Map<Long, List<NodeEntity>> dependentStubsByNodeId,
                        Map<Long, List<NodeEntity>> sourceStubsByNodeId,
                        Map<Long, List<Long>> parentIdsByNodeId,
                        Map<Long, Set<Long>> ancestorNodeIdsByNodeId) {
            this.stubById = stubById;
            this.dependentStubsByNodeId = dependentStubsByNodeId;
            this.sourceStubsByNodeId = sourceStubsByNodeId;
            this.parentIdsByNodeId = parentIdsByNodeId;
            this.ancestorNodeIdsByNodeId = ancestorNodeIdsByNodeId;
        }

        public List<NodeEntity> getDependentStubs(long nodeId) {
            return dependentStubsByNodeId.getOrDefault(nodeId, List.of());
        }

        public List<NodeEntity> getSourceStubs(long nodeId) {
            return sourceStubsByNodeId.getOrDefault(nodeId, List.of());
        }

        public Set<Long> getAncestorNodeIds(long nodeId) {
            return ancestorNodeIdsByNodeId.getOrDefault(nodeId, Collections.emptySet());
        }

        boolean containsNode(Long nodeId) {
            return nodeId != null && stubById.containsKey(nodeId);
        }

        boolean containsAllNodes(Collection<Long> nodeIds) {
            for (Long id : nodeIds) {
                if (id == null || !stubById.containsKey(id)) {
                    return false;
                }
            }
            return true;
        }

        Set<Long> computeAllowedNodeIds(long rootNodeId, Collection<Long> targetNodeIds) {
            List<Long> targets = targetNodeIds instanceof List<Long> l ? l : List.copyOf(targetNodeIds);
            AllowedNodeKey key = new AllowedNodeKey(rootNodeId, targets);
            Optional<Set<Long>> cached = allowedNodeCache.get(key);
            if (cached != null) {
                return cached.orElse(null);
            }
            Set<Long> computed = computeAllowedUncached(rootNodeId, targets);
            Set<Long> frozen = computed != null ? Collections.unmodifiableSet(computed) : null;
            if (allowedNodeCache.size() < 4096) {
                allowedNodeCache.put(key, frozen != null ? Optional.of(frozen) : Optional.empty());
            }
            return frozen;
        }

        private Set<Long> computeAllowedUncached(long rootNodeId, List<Long> targets) {
            Set<Long> allowed = new HashSet<>();
            for (Long targetId : targets) {
                if (targetId == null || targetId == rootNodeId) {
                    return null;
                }
                List<Long> directParents = parentIdsByNodeId.get(targetId);
                if (directParents == null || directParents.isEmpty()) {
                    return null;
                }
                boolean reachedRoot = false;
                Set<Long> visited = new HashSet<>();
                ArrayDeque<Long> stack = new ArrayDeque<>();
                stack.push(targetId);
                while (!stack.isEmpty()) {
                    long curId = stack.pop();
                    if (curId == rootNodeId) {
                        reachedRoot = true;
                        continue;
                    }
                    if (visited.add(curId)) {
                        allowed.add(curId);
                        List<Long> parents = parentIdsByNodeId.get(curId);
                        if (parents != null) {
                            for (Long pid : parents) {
                                stack.push(pid);
                            }
                        }
                    }
                }
                if (!reachedRoot) {
                    return null;
                }
            }
            return allowed;
        }
    }

    private static NodeEntity createDetachedNodeStub(NodeEntity node) {
        NodeEntity stub = switch (node.type()) {
            case EDIVISIVE -> new EDivisive();
            case FINGERPRINT -> new FingerprintNode();
            case FIXED_THRESHOLD -> new FixedThreshold();
            case JQ -> new JqNode();
            case JS -> new JsNode();
            case JSONATA -> new JsonataNode();
            case RELATIVE_DIFFERENCE -> new RelativeDifference();
            case ROOT -> new RootNode();
            case STDDEV_ANOMALY -> new StdDevAnomaly();
            case SPLIT -> new SplitNode();
            case USER_INPUT -> new UserInputNode();
        };
        stub.id = node.id;
        stub.name = node.name;
        stub.operation = node.operation;
        stub.sources = List.of();
        return stub;
    }

    @SuppressWarnings("unchecked")
    private UploadNodeGraph buildUploadNodeGraph(FolderEntity folder) {
        Map<Long, NodeEntity> stubById = new HashMap<>();
        if (folder.group.root != null && folder.group.root.id != null) {
            stubById.put(folder.group.root.id, createDetachedNodeStub(folder.group.root));
        }
        if (folder.group.sources != null) {
            for (NodeEntity n : folder.group.sources) {
                if (n != null && n.id != null) {
                    stubById.put(n.id, createDetachedNodeStub(n));
                }
            }
        }
        if (stubById.isEmpty()) {
            return null;
        }
        List<Object[]> edges = em.createNativeQuery("""
                SELECT ne.parent_id, ne.child_id
                FROM node_edge ne
                WHERE ne.child_id IN (:nodeIds) OR ne.parent_id IN (:nodeIds)
                ORDER BY ne.child_id, ne.idx
                """)
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("nodeIds", stubById.keySet())
                .getResultList();

        Map<Long, List<Long>> parentIdsByNodeId = new HashMap<>();
        Map<Long, List<NodeEntity>> sourceStubsByNodeId = new HashMap<>();
        Map<Long, LinkedHashSet<Long>> dependentIdsByNodeId = new HashMap<>();
        for (Object[] row : edges) {
            long parentId = ((Number) row[0]).longValue();
            long childId = ((Number) row[1]).longValue();
            NodeEntity parentStub = stubById.get(parentId);
            if (parentStub == null) {
                NodeEntity loaded = em.find(NodeEntity.class, parentId);
                if (loaded == null) return null;
                parentStub = createDetachedNodeStub(loaded);
                stubById.put(parentId, parentStub);
            }
            NodeEntity childStub = stubById.get(childId);
            if (childStub == null) {
                NodeEntity loaded = em.find(NodeEntity.class, childId);
                if (loaded == null) return null;
                childStub = createDetachedNodeStub(loaded);
                stubById.put(childId, childStub);
            }
            parentIdsByNodeId.computeIfAbsent(childId, _ -> new ArrayList<>(2)).add(parentId);
            sourceStubsByNodeId.computeIfAbsent(childId, _ -> new ArrayList<>(2)).add(parentStub);
            dependentIdsByNodeId.computeIfAbsent(parentId, _ -> new LinkedHashSet<>()).add(childId);
        }

        Map<Long, List<NodeEntity>> dependentStubsByNodeId = new HashMap<>(dependentIdsByNodeId.size() * 2);
        for (Map.Entry<Long, LinkedHashSet<Long>> e : dependentIdsByNodeId.entrySet()) {
            List<NodeEntity> deps = new ArrayList<>(e.getValue().size());
            for (Long depId : e.getValue()) {
                deps.add(stubById.get(depId));
            }
            dependentStubsByNodeId.put(e.getKey(), Collections.unmodifiableList(deps));
        }

        Map<Long, List<Long>> frozenParentIds = new HashMap<>(parentIdsByNodeId.size() * 2);
        for (Map.Entry<Long, List<Long>> e : parentIdsByNodeId.entrySet()) {
            frozenParentIds.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
        }
        Map<Long, List<NodeEntity>> frozenSourceStubs = new HashMap<>(sourceStubsByNodeId.size() * 2);
        for (Map.Entry<Long, List<NodeEntity>> e : sourceStubsByNodeId.entrySet()) {
            frozenSourceStubs.put(e.getKey(), Collections.unmodifiableList(e.getValue()));
        }

        Map<Long, Set<Long>> ancestorsByNodeId = new HashMap<>(stubById.size() * 2);
        for (Long nodeId : stubById.keySet()) {
            List<Long> directParents = frozenParentIds.get(nodeId);
            if (directParents == null || directParents.isEmpty()) {
                ancestorsByNodeId.put(nodeId, Collections.emptySet());
                continue;
            }
            Set<Long> ancestors = new HashSet<>();
            ArrayDeque<Long> queue = new ArrayDeque<>(directParents);
            while (!queue.isEmpty()) {
                Long pid = queue.poll();
                if (ancestors.add(pid)) {
                    List<Long> grandParents = frozenParentIds.get(pid);
                    if (grandParents != null) {
                        queue.addAll(grandParents);
                    }
                }
            }
            ancestorsByNodeId.put(nodeId, Collections.unmodifiableSet(ancestors));
        }

        return new UploadNodeGraph(
                Collections.unmodifiableMap(stubById),
                Collections.unmodifiableMap(dependentStubsByNodeId),
                Collections.unmodifiableMap(frozenSourceStubs),
                Collections.unmodifiableMap(frozenParentIds),
                Collections.unmodifiableMap(ancestorsByNodeId));
    }

    public static final class UploadContext {
        public final long rootValueId;
        public final long rootNodeId;
        public final long folderId;
        public final String folderName;
        public final JqValue rootData;
        final Set<Long> ephemeralNodeIds;
        final Set<Long> evictableNodeIds;
        public volatile UploadNodeGraph nodeGraph;
        volatile boolean ephemeralFlagsStale = false;
        final ConcurrentHashMap<Long, List<InFlightValue>> byNodeId = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, InFlightValue> byValueId = new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, List<Long>> childrenByParentId = new ConcurrentHashMap<>();
        final Set<Long> ephemeralValueIds = ConcurrentHashMap.newKeySet();
        volatile boolean invalidated = false;

        UploadContext(long rootValueId, long rootNodeId, long folderId, String folderName,
                      LocalDateTime rootCreatedAt, JqValue rootData,
                      Set<Long> ephemeralNodeIds, Set<Long> evictableNodeIds,
                      UploadNodeGraph nodeGraph) {
            this.rootValueId = rootValueId;
            this.rootNodeId = rootNodeId;
            this.folderId = folderId;
            this.folderName = folderName;
            this.rootData = rootData;
            this.ephemeralNodeIds = ephemeralNodeIds;
            this.evictableNodeIds = evictableNodeIds;
            this.nodeGraph = nodeGraph;
            String rootPath = rootNodeId + "=0,";
            InFlightValue rootVal = new InFlightValue(
                    rootValueId, 0, rootNodeId, null, rootCreatedAt, rootData, new long[0], false, rootPath);
            byValueId.put(rootValueId, rootVal);
            byNodeId.put(rootNodeId, List.of(rootVal));
        }

        public boolean isEphemeralNode(long nodeId) {
            return ephemeralNodeIds.contains(nodeId);
        }

        boolean isEvictableNode(long nodeId) {
            return evictableNodeIds.contains(nodeId);
        }

        public boolean hasValuesForNode(long nodeId) {
            List<InFlightValue> list = byNodeId.get(nodeId);
            return list != null && !list.isEmpty();
        }

        List<InFlightValue> getValuesForNode(long nodeId) {
            return byNodeId.getOrDefault(nodeId, List.of());
        }

        String pathOf(long valueId) {
            InFlightValue iv = byValueId.get(valueId);
            return iv != null ? iv.path : null;
        }

        synchronized void recordValues(List<InFlightValue> values,
                                       ConcurrentHashMap<Long, UploadContext> uploadByValueId,
                                       ConcurrentHashMap<Long, JqValue> inFlightEphemeralData) {
            if (values == null || values.isEmpty()) {
                return;
            }
            Map<Long, List<InFlightValue>> groupedByNode = new HashMap<>();
            Map<Long, List<Long>> newChildrenByParent = new HashMap<>();
            for (InFlightValue raw : values) {
                String computedPath = computeInFlightPath(raw);
                InFlightValue iv = raw.withPath(computedPath);
                byValueId.put(iv.id, iv);
                uploadByValueId.put(iv.id, this);
                groupedByNode.computeIfAbsent(iv.nodeId, _ -> new ArrayList<>()).add(iv);
                for (long parentId : iv.sourceIds) {
                    newChildrenByParent.computeIfAbsent(parentId, _ -> new ArrayList<>()).add(iv.id);
                }
                if (iv.ephemeral && iv.data != null) {
                    inFlightEphemeralData.put(iv.id, iv.data);
                    ephemeralValueIds.add(iv.id);
                }
            }
            for (Map.Entry<Long, List<InFlightValue>> entry : groupedByNode.entrySet()) {
                long nid = entry.getKey();
                List<InFlightValue> existing = byNodeId.get(nid);
                List<InFlightValue> merged = existing == null
                        ? new ArrayList<>(entry.getValue())
                        : new ArrayList<>(existing.size() + entry.getValue().size());
                if (existing != null) {
                    merged.addAll(existing);
                    merged.addAll(entry.getValue());
                }
                merged.sort(Comparator.comparingInt((InFlightValue a) -> a.idx).thenComparingLong(a -> a.id));
                byNodeId.put(nid, Collections.unmodifiableList(merged));
            }
            for (Map.Entry<Long, List<Long>> entry : newChildrenByParent.entrySet()) {
                long pid = entry.getKey();
                List<Long> existing = childrenByParentId.get(pid);
                List<Long> merged = existing == null
                        ? new ArrayList<>(entry.getValue())
                        : new ArrayList<>(existing.size() + entry.getValue().size());
                if (existing != null) {
                    merged.addAll(existing);
                    merged.addAll(entry.getValue());
                }
                childrenByParentId.put(pid, Collections.unmodifiableList(merged));
            }
        }

        private String computeInFlightPath(InFlightValue iv) {
            StringBuilder sb = new StringBuilder();
            sb.append(iv.nodeId).append('=').append(iv.idx).append(',');
            for (int i = 0; i < iv.sourceIds.length; i++) {
                if (i > 0) sb.append(',');
                InFlightValue parent = byValueId.get(iv.sourceIds[i]);
                if (parent != null && parent.path != null) {
                    sb.append(parent.path);
                } else {
                    return null;
                }
            }
            return sb.toString();
        }

        synchronized void updateValueData(long valueId, JqValue newData, boolean ephemeral,
                                          ConcurrentHashMap<Long, JqValue> inFlightEphemeralData) {
            if (ephemeral) {
                if (newData != null) {
                    inFlightEphemeralData.put(valueId, newData);
                    ephemeralValueIds.add(valueId);
                } else {
                    inFlightEphemeralData.remove(valueId);
                }
            }
            InFlightValue old = byValueId.get(valueId);
            if (old != null) {
                InFlightValue updated = old.withData(newData);
                byValueId.put(valueId, updated);
                List<InFlightValue> existing = byNodeId.get(old.nodeId);
                if (existing != null) {
                    List<InFlightValue> replaced = new ArrayList<>(existing.size());
                    for (InFlightValue iv : existing) {
                        replaced.add(iv.id == valueId ? updated : iv);
                    }
                    byNodeId.put(old.nodeId, Collections.unmodifiableList(replaced));
                }
            }
        }

        synchronized void invalidate() {
            invalidated = true;
            ephemeralFlagsStale = true;
        }
    }

    private final ConcurrentHashMap<Long, UploadContext> inFlightUploads = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, UploadContext> uploadByValueId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, JqValue> inFlightEphemeralData = new ConcurrentHashMap<>();

    public UploadContext getInFlightUpload(long rootValueId) {
        return inFlightUploads.get(rootValueId);
    }

    private UploadContext getActiveInFlightUpload(Long rootValueId) {
        if (rootValueId == null) return null;
        UploadContext ctx = inFlightUploads.get(rootValueId);
        return (ctx != null && !ctx.invalidated) ? ctx : null;
    }

    private UploadContext getActiveUploadForValues(Collection<ValueEntity> values) {
        if (values == null || values.isEmpty() || uploadByValueId.isEmpty()) {
            return null;
        }
        UploadContext common = null;
        for (ValueEntity v : values) {
            if (v == null || v.id == null) continue;
            UploadContext ctx = uploadByValueId.get(v.id);
            if (ctx == null || ctx.invalidated) {
                return null;
            }
            if (common == null) {
                common = ctx;
            } else if (common != ctx) {
                return null;
            }
        }
        return common;
    }

    public void recordInFlightValues(UploadContext ctx, List<InFlightValue> values) {
        if (ctx != null && values != null && !values.isEmpty()) {
            ctx.recordValues(values, uploadByValueId, inFlightEphemeralData);
        }
    }

    public void updateInFlightValueData(UploadContext ctx, long valueId, JqValue newData, boolean ephemeral) {
        if (ctx != null) {
            ctx.updateValueData(valueId, newData, ephemeral, inFlightEphemeralData);
        } else if (ephemeral) {
            if (newData != null) {
                inFlightEphemeralData.put(valueId, newData);
            } else {
                inFlightEphemeralData.remove(valueId);
            }
        }
    }

    public void removeInFlightEphemeralData(long valueId) {
        inFlightEphemeralData.remove(valueId);
    }

    public void invalidateInFlightUpload(UploadContext ctx) {
        if (ctx != null) {
            ctx.invalidate();
        }
    }

    private static boolean isRootEntity(ValueEntity value) {
        return value != null && value.node != null && value.node.type() == NodeType.ROOT;
    }

    private boolean isRootNodeId(long nodeId) {
        WorkExecutionScope scope = workExecutionScope.get();
        if (scope != null && scope.uploadCtx() != null) {
            UploadNodeGraph graph = scope.uploadCtx().nodeGraph;
            if (graph != null) {
                NodeEntity stub = graph.stubById.get(nodeId);
                if (stub != null) {
                    return stub.type() == NodeType.ROOT;
                }
            }
        }
        NodeEntity node = em.find(NodeEntity.class, nodeId);
        return node != null && node.type() == NodeType.ROOT;
    }

    private boolean isDetectionNodeId(long nodeId) {
        WorkExecutionScope scope = workExecutionScope.get();
        if (scope != null && scope.uploadCtx() != null) {
            UploadNodeGraph graph = scope.uploadCtx().nodeGraph;
            if (graph != null) {
                NodeEntity stub = graph.stubById.get(nodeId);
                if (stub != null) {
                    return stub.isDetection();
                }
            }
        }
        NodeEntity node = em.find(NodeEntity.class, nodeId);
        return node != null && node.isDetection();
    }

    private boolean isRootValueId(long valueId) {
        if (inFlightUploads.containsKey(valueId)) {
            return true;
        }
        ValueEntity v = em.find(ValueEntity.class, valueId);
        return v != null && isRootEntity(v);
    }

    private boolean isRootValue(ValueEntity value) {
        if (value == null || value.rootId != null) {
            return false;
        }
        if (value.node != null) {
            return value.node.type() == NodeType.ROOT;
        }
        return value.id != null && isRootValueId(value.id);
    }

    /**
     * Resolves the denormalized {@code root_id} to store on a newly derived
     * {@link ValueEntity} from its first source entity, before detached sources
     * are replaced with uninitialized JPA reference proxies.
     */
    Long resolveRootIdForSource(ValueEntity src) {
        if (src == null) {
            return null;
        }
        if (src.rootId != null) {
            return src.rootId;
        }
        if (src.id != null) {
            UploadContext owner = uploadByValueId.get(src.id);
            if (owner != null) {
                return owner.rootValueId;
            }
        }
        if (isRootEntity(src)) {
            return src.id;
        }
        if (src.id != null) {
            ValueEntity managed = em.find(ValueEntity.class, src.id);
            if (managed != null) {
                if (managed.rootId != null) {
                    return managed.rootId;
                }
                if (isRootEntity(managed)) {
                    return managed.id;
                }
            }
        }
        return null;
    }

    private JqValue loadUploadPayload(long valueId) {
        UploadPayloadEntity payload = UploadPayloadEntity.findById(valueId);
        return payload != null ? UploadPayloadCodec.decompressToJqValue(payload) : null;
    }

    private Map<Long, JqValue> loadUploadPayloads(Collection<Long> valueIds) {
        if (valueIds == null || valueIds.isEmpty()) {
            return Collections.emptyMap();
        }
        List<UploadPayloadEntity> rows = em.createQuery(
                "SELECT p FROM upload_payload p WHERE p.valueId IN :ids", UploadPayloadEntity.class)
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("ids", valueIds)
                .getResultList();
        if (rows.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Long, JqValue> result = new HashMap<>(rows.size() * 2);
        for (UploadPayloadEntity row : rows) {
            JqValue decoded = UploadPayloadCodec.decompressToJqValue(row);
            if (decoded != null) {
                result.put(row.valueId, decoded);
            }
        }
        return result;
    }

    /**
     * Hydrates root {@link ValueEntity} instances whose raw payload is stored in
     * {@code upload_payload} (e.g., during recalculation or crash recovery when no
     * active {@link UploadContext} exists). Returns detached copies for hydrated
     * roots so managed {@code @Immutable} Hibernate entities are never mutated.
     */
    List<ValueEntity> hydrateRootPayloads(List<ValueEntity> values) {
        if (values == null || values.isEmpty()) {
            return values;
        }
        List<Long> missingRootIds = null;
        for (int i = 0, size = values.size(); i < size; i++) {
            ValueEntity v = values.get(i);
            if (v != null && v.id != null && v.data == null && isRootEntity(v)) {
                if (missingRootIds == null) {
                    missingRootIds = new ArrayList<>(2);
                }
                missingRootIds.add(v.id);
            }
        }
        if (missingRootIds == null) {
            return values;
        }
        Map<Long, JqValue> resolved = new HashMap<>(missingRootIds.size() * 2);
        List<Long> dbLookupIds = null;
        for (Long id : missingRootIds) {
            UploadContext ctx = inFlightUploads.get(id);
            if (ctx != null && ctx.rootData != null) {
                resolved.put(id, ctx.rootData);
            } else {
                if (dbLookupIds == null) {
                    dbLookupIds = new ArrayList<>(missingRootIds.size());
                }
                dbLookupIds.add(id);
            }
        }
        if (dbLookupIds != null) {
            resolved.putAll(loadUploadPayloads(dbLookupIds));
        }
        if (resolved.isEmpty()) {
            return values;
        }
        List<ValueEntity> result = new ArrayList<>(values.size());
        for (int i = 0, size = values.size(); i < size; i++) {
            ValueEntity v = values.get(i);
            JqValue payload = (v != null && v.id != null && v.data == null) ? resolved.get(v.id) : null;
            if (payload != null) {
                ValueEntity copy = new ValueEntity();
                copy.id = v.id;
                copy.idx = v.idx;
                copy.node = v.node;
                copy.folder = v.folder;
                copy.rootId = v.rootId;
                copy.data = payload;
                result.add(copy);
            } else {
                result.add(v);
            }
        }
        return result;
    }

    public JqValue resolveData(ValueEntity value) {
        if (value == null) return null;
        if (value.data != null) return value.data;
        if (value.id != null) {
            if (!inFlightEphemeralData.isEmpty()) {
                JqValue ephemeral = inFlightEphemeralData.get(value.id);
                if (ephemeral != null) {
                    return ephemeral;
                }
            }
            UploadContext ctx = inFlightUploads.get(value.id);
            if (ctx != null && ctx.rootData != null) {
                return ctx.rootData;
            }
            if (isRootEntity(value)) {
                return loadUploadPayload(value.id);
            }
        }
        return null;
    }

    public String computePath(UploadContext ctx, ValueEntity value) {
        if (ctx == null || value.sources == null || value.sources.isEmpty()) {
            return value.getPath();
        }
        StringBuilder sb = new StringBuilder();
        sb.append(value.node.getId()).append('=').append(value.idx).append(',');
        for (int i = 0, size = value.sources.size(); i < size; i++) {
            if (i > 0) sb.append(',');
            ValueEntity src = value.sources.get(i);
            String srcPath = src.id != null ? ctx.pathOf(src.id) : null;
            if (srcPath != null) {
                sb.append(srcPath);
            } else {
                sb.append(src.getPath());
            }
        }
        return sb.toString();
    }

    public ValueEntity createDetachedRootEntity(UploadContext ctx) {
        ValueEntity v = new ValueEntity();
        v.id = ctx.rootValueId;
        v.idx = 0;
        v.node = em.find(NodeEntity.class, ctx.rootNodeId);
        FolderEntity folderStub = new FolderEntity();
        folderStub.id = ctx.folderId;
        folderStub.name = ctx.folderName;
        v.folder = folderStub;
        v.data = ctx.rootData;
        return v;
    }

    private ValueEntity createDetachedValueEntity(InFlightValue iv, NodeEntity node) {
        ValueEntity v = new ValueEntity();
        v.id = iv.id;
        v.idx = iv.idx;
        v.node = node;
        v.rootId = iv.rootId;
        v.data = iv.data;
        return v;
    }

    private List<ValueEntity> hydrateFallbackEntities(List<ValueEntity> entities) {
        if (inFlightEphemeralData.isEmpty() || entities.isEmpty()) {
            return entities;
        }
        List<ValueEntity> result = null;
        for (int i = 0, size = entities.size(); i < size; i++) {
            ValueEntity v = entities.get(i);
            if (v != null && v.id != null && v.data == null) {
                JqValue ephemeral = inFlightEphemeralData.get(v.id);
                if (ephemeral != null) {
                    if (result == null) {
                        result = new ArrayList<>(entities);
                    }
                    ValueEntity copy = new ValueEntity();
                    copy.id = v.id;
                    copy.idx = v.idx;
                    copy.node = v.node;
                    copy.folder = v.folder;
                    copy.rootId = v.rootId;
                    copy.data = ephemeral;
                    result.set(i, copy);
                }
            }
        }
        return result != null ? result : entities;
    }

    private Value toValueWithEphemeral(ValueEntity entity, CycleAvoidingContext ctx) {
        Value dto = apiMapper.toValue(entity, ctx);
        if (dto != null && dto.data() == null && dto.id() != null) {
            if (!inFlightEphemeralData.isEmpty()) {
                JqValue ephemeral = inFlightEphemeralData.get(dto.id());
                if (ephemeral != null) {
                    return new Value(dto.id(), ephemeral, dto.node(), dto.folder());
                }
            }
            UploadContext uploadCtx = inFlightUploads.get(dto.id());
            if (uploadCtx != null && uploadCtx.rootData != null) {
                return new Value(dto.id(), uploadCtx.rootData, dto.node(), dto.folder());
            }
            if (isRootEntity(entity)) {
                JqValue payload = loadUploadPayload(dto.id());
                if (payload != null) {
                    return new Value(dto.id(), payload, dto.node(), dto.folder());
                }
            }
        }
        return dto;
    }

    private List<Value> toValuesWithEphemeralAndPayloads(List<ValueEntity> entities, CycleAvoidingContext ctx) {
        if (entities == null || entities.isEmpty()) {
            return List.of();
        }
        List<Long> missingRootIds = null;
        for (int i = 0, size = entities.size(); i < size; i++) {
            ValueEntity e = entities.get(i);
            if (e != null && e.id != null && e.data == null
                    && !inFlightEphemeralData.containsKey(e.id)
                    && !inFlightUploads.containsKey(e.id)
                    && isRootEntity(e)) {
                if (missingRootIds == null) {
                    missingRootIds = new ArrayList<>(4);
                }
                missingRootIds.add(e.id);
            }
        }
        Map<Long, JqValue> rootPayloads = missingRootIds != null
                ? loadUploadPayloads(missingRootIds)
                : Collections.emptyMap();
        List<Value> result = new ArrayList<>(entities.size());
        for (int i = 0, size = entities.size(); i < size; i++) {
            ValueEntity e = entities.get(i);
            Value dto = apiMapper.toValue(e, ctx);
            if (dto != null && dto.data() == null && dto.id() != null) {
                JqValue resolved = !inFlightEphemeralData.isEmpty() ? inFlightEphemeralData.get(dto.id()) : null;
                if (resolved == null) {
                    UploadContext uploadCtx = inFlightUploads.get(dto.id());
                    if (uploadCtx != null) {
                        resolved = uploadCtx.rootData;
                    }
                }
                if (resolved == null && !rootPayloads.isEmpty()) {
                    resolved = rootPayloads.get(dto.id());
                }
                if (resolved != null) {
                    dto = new Value(dto.id(), resolved, dto.node(), dto.folder());
                }
            }
            result.add(dto);
        }
        return result;
    }

    public void clearInFlightUpload(long rootValueId) {
        UploadContext ctx = inFlightUploads.remove(rootValueId);
        if (ctx != null) {
            for (Long vid : ctx.byValueId.keySet()) {
                uploadByValueId.remove(vid, ctx);
            }
            for (Long vid : ctx.ephemeralValueIds) {
                inFlightEphemeralData.remove(vid);
            }
        }
    }

    private static final int FOLDER_UPLOAD_CACHE_MAX = 1024;

    private record TopLevelWorkTemplate(
            NodeEntity activeNodeStub,
            List<NodeEntity> sourceNodeStubs,
            Set<Long> ancestorNodeIds) {}

    private record FolderUploadMetadata(
            long folderId,
            String folderName,
            long groupId,
            long rootNodeId,
            List<TopLevelWorkTemplate> topLevelWorks,
            Set<Long> ephemeralNodeIds,
            Set<Long> evictableNodeIds,
            UploadNodeGraph nodeGraph) {

        List<Work> createWorks(long rootValueId) {
            if (topLevelWorks.isEmpty()) {
                return List.of();
            }
            List<Long> rootIds = List.of(rootValueId);
            List<Work> works = new ArrayList<>(topLevelWorks.size());
            for (int i = 0, size = topLevelWorks.size(); i < size; i++) {
                TopLevelWorkTemplate tpl = topLevelWorks.get(i);
                Work w = new Work(tpl.activeNodeStub(), tpl.sourceNodeStubs(), rootIds);
                w.setPrecomputedAncestors(tpl.ancestorNodeIds());
                works.add(w);
            }
            return works;
        }
    }

    private final ConcurrentHashMap<Long, FolderUploadMetadata> folderUploadCache = new ConcurrentHashMap<>();
    private final AtomicLong folderUploadCacheEpoch = new AtomicLong(0);
    private final Object folderUploadCacheLock = new Object();

    private void clearFolderUploadCacheNow() {
        synchronized (folderUploadCacheLock) {
            folderUploadCache.clear();
            folderUploadCacheEpoch.incrementAndGet();
        }
    }

    private void removeFolderUploadCacheNow(long folderId) {
        synchronized (folderUploadCacheLock) {
            folderUploadCache.remove(folderId);
            folderUploadCacheEpoch.incrementAndGet();
        }
    }

    private void registerPostCommitFolderMetadataInvalidation(Long folderId) {
        try {
            if (tm != null && tm.getStatus() == Status.STATUS_ACTIVE) {
                tm.getTransaction().registerSynchronization(new Synchronization() {
                    @Override
                    public void beforeCompletion() {}

                    @Override
                    public void afterCompletion(int status) {
                        if (status == Status.STATUS_COMMITTED) {
                            if (folderId == null) {
                                clearFolderUploadCacheNow();
                            } else {
                                removeFolderUploadCacheNow(folderId);
                            }
                        }
                    }
                });
            }
        } catch (Exception e) {
            Log.debugf(e, "Failed to register post-commit folder metadata cache invalidation");
        }
    }

    public void invalidateFolderUploadMetadata(long folderId) {
        removeFolderUploadCacheNow(folderId);
        registerPostCommitFolderMetadataInvalidation(folderId);
    }

    public boolean isFolderUploadMetadataCached(long folderId) {
        return folderUploadCache.containsKey(folderId);
    }

    public void invalidateInFlightNodeGraphs() {
        clearFolderUploadCacheNow();
        registerPostCommitFolderMetadataInvalidation(null);
        for (UploadContext ctx : inFlightUploads.values()) {
            ctx.nodeGraph = null;
            ctx.ephemeralFlagsStale = true;
        }
    }

    /**
     * Returns true when every ephemeral value created for this in-flight upload was
     * already persisted with {@code data = NULL} and no node graph or ephemeral-mode
     * changes occurred mid-upload, allowing {@code completeIngestion()} to skip the
     * redundant {@link #nullifyEphemeralData(long)} recursive CTE UPDATE.
     */
    public boolean canSkipEphemeralNullification(long rootValueId) {
        UploadContext ctx = getActiveInFlightUpload(rootValueId);
        return ctx != null && !ctx.ephemeralFlagsStale;
    }

    public void clearInFlightUploads() {
        inFlightUploads.clear();
        uploadByValueId.clear();
        inFlightEphemeralData.clear();
        clearFolderUploadCacheNow();
    }

    private record RootCreation(long rootValueId, long rootNodeId, long folderId, String folderName,
                                LocalDateTime rootCreatedAt, List<Work> works,
                                Set<Long> ephemeralNodeIds, Set<Long> evictableNodeIds,
                                UploadNodeGraph nodeGraph, FolderUploadMetadata cacheableMetadata) {}

    private record FastRootInsert(long rootValueId, LocalDateTime createdAt) {}

    @SuppressWarnings("unchecked")
    private List<Object[]> queryUploadNodeFlags(long groupId) {
        return em.createNativeQuery("""
            SELECT n.id,
                   CASE WHEN (n.ephemeral = 'DISCARD'
                              OR (n.ephemeral = 'AUTO' AND EXISTS (
                                  SELECT 1 FROM node_edge ne
                                  JOIN node child ON child.id = ne.child_id
                                  WHERE ne.parent_id = n.id
                                    AND child.type NOT IN ANALYSIS_NODES
                              )))
                         AND n.type NOT IN ROOT_OR_ANALYSIS_NODES
                         AND NOT EXISTS (
                             SELECT 1 FROM node_edge ne2
                             JOIN node det ON det.id = ne2.child_id
                             WHERE ne2.parent_id = n.id
                               AND (det.type = 'fp' OR (det.type IN DETECTION_NODES AND (ne2.idx IS NULL OR ne2.idx <> 1)))
                         )
                        THEN 1 ELSE 0 END,
                   CASE WHEN n.type NOT IN ANALYSIS_NODES
                         AND NOT EXISTS (
                             SELECT 1 FROM node_edge ne3
                             JOIN node det3 ON det3.id = ne3.child_id
                             WHERE ne3.parent_id = n.id
                               AND (det3.type = 'fp' OR (det3.type IN DETECTION_NODES AND (ne3.idx IS NULL OR ne3.idx <> 1)))
                         )
                        THEN 1 ELSE 0 END
            FROM node n
            WHERE n.group_id = :groupId
            """.replaceAll("ROOT_OR_ANALYSIS_NODES", NodeService.ROOT_OR_ANALYSIS_NODES)
               .replaceAll("ANALYSIS_NODES", NodeService.ANALYSIS_NODES)
               .replaceAll("DETECTION_NODES", NodeService.DETECTION_NODES))
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("groupId", groupId)
                .getResultList();
    }

    @Override
    public long createRootValue(long folderId, JqValue data) {
        return createRootValue(folderId, data, null);
    }

    /**
     * Persists a root upload value whose raw JSON payload is stored Zstd-compressed
     * in {@code upload_payload} (keeping {@code value.data = NULL} for root rows).
     * Callers that already hold the raw UTF-8 JSON bytes (e.g., REST upload handlers
     * or parallel legacy fetcher workers) can pass a pre-compressed {@link UploadPayloadCodec.PreparedPayload}
     * to avoid re-serializing and to keep compression off the DB transaction thread.
     */
    public long createRootValue(long folderId, JqValue data, UploadPayloadCodec.PreparedPayload preparedPayload) {
        UploadPayloadCodec.PreparedPayload payload = preparedPayload != null
                ? preparedPayload
                : UploadPayloadCodec.compress(data);
        long lookupEpoch = folderUploadCacheEpoch.get();
        FolderUploadMetadata cached = folderUploadCache.get(folderId);
        if (cached != null) {
            FastRootInsert inserted;
            try {
                inserted = workService.callInNewTransaction(() -> {
                    FolderEntity folderRef = em.getReference(FolderEntity.class, folderId);
                    NodeEntity rootRef = em.getReference(NodeEntity.class, cached.rootNodeId());
                    ValueEntity newValue = new ValueEntity(folderRef, rootRef, null);
                    em.persist(newValue);
                    if (payload != null) {
                        em.persist(new UploadPayloadEntity(
                                newValue.id, payload.codec(), payload.uncompressedSize(), payload.payload()));
                    }

                    ProcessingEntity tracking = new ProcessingEntity(folderId, null, newValue.id);
                    if (cached.topLevelWorks().isEmpty()) {
                        tracking.completed = true;
                    }
                    tracking.persist();
                    return new FastRootInsert(newValue.id, newValue.getCreatedAt());
                });
            } catch (RuntimeException e) {
                synchronized (folderUploadCacheLock) {
                    if (folderUploadCache.remove(folderId, cached)) {
                        folderUploadCacheEpoch.incrementAndGet();
                    }
                }
                throw e;
            }
            long rootValueId = inserted.rootValueId();
            if (!cached.topLevelWorks().isEmpty()) {
                boolean graphFresh = folderUploadCacheEpoch.get() == lookupEpoch;
                UploadContext ctx = new UploadContext(
                        rootValueId, cached.rootNodeId(), cached.folderId(), cached.folderName(),
                        inserted.createdAt(), data, cached.ephemeralNodeIds(), cached.evictableNodeIds(),
                        graphFresh ? cached.nodeGraph() : null);
                if (!graphFresh) {
                    ctx.ephemeralFlagsStale = true;
                }
                inFlightUploads.put(rootValueId, ctx);
                uploadByValueId.put(rootValueId, ctx);
                InFlightValue rootVal = ctx.byValueId.get(rootValueId);
                if (rootVal != null) {
                    onUploadValuesCommitted(ctx, List.of(rootVal));
                }
                processingService.createForIngestion(cached.rootNodeId(), rootValueId, cached.folderName());
                workService.enqueuePrecomputed(cached.createWorks(rootValueId));
            } else {
                invalidateSeriesForNode(cached.rootNodeId());
            }
            return rootValueId;
        }

        long missEpoch = folderUploadCacheEpoch.get();
        RootCreation created = workService.callInNewTransaction(() -> {
            FolderEntity folder = em.createQuery(
                    "SELECT f FROM folder f JOIN FETCH f.group g LEFT JOIN FETCH g.sources LEFT JOIN FETCH g.root WHERE f.id = :id",
                    FolderEntity.class
            ).setParameter("id", folderId).getSingleResult();
            ValueEntity newValue = persistOrMerge(new ValueEntity(folder, folder.group.root, null));
            if (payload != null) {
                em.persist(new UploadPayloadEntity(
                        newValue.id, payload.codec(), payload.uncompressedSize(), payload.payload()));
            }

            ProcessingEntity tracking = new ProcessingEntity(folder.id, null, newValue.id);
            tracking.persist();

            List<NodeEntity> topLevelNodes = folder.group.getTopLevelNodes();
            List<Work> works;
            List<TopLevelWorkTemplate> templates = null;

            Set<Long> ephemeralNodeIds = Collections.emptySet();
            Set<Long> evictableNodeIds = Collections.emptySet();
            UploadNodeGraph nodeGraph = null;
            if (topLevelNodes.isEmpty()) {
                works = List.of();
                templates = List.of();
                tracking.completed = true;
            } else {
                nodeGraph = buildUploadNodeGraph(folder);
                boolean canBuildTemplates = nodeGraph != null;
                List<TopLevelWorkTemplate> builtTemplates = canBuildTemplates ? new ArrayList<>(topLevelNodes.size()) : null;
                works = new ArrayList<>(topLevelNodes.size());
                List<Long> rootIds = List.of(newValue.id);
                for (NodeEntity node : topLevelNodes) {
                    if (canBuildTemplates && node.id != null && nodeGraph.containsNode(node.id)) {
                        List<NodeEntity> sourceStubs = nodeGraph.getSourceStubs(node.id);
                        if (!sourceStubs.isEmpty()) {
                            NodeEntity activeStub = nodeGraph.stubById.get(node.id);
                            Set<Long> ancestors = nodeGraph.getAncestorNodeIds(node.id);
                            builtTemplates.add(new TopLevelWorkTemplate(activeStub, sourceStubs, ancestors));
                            Work w = new Work(activeStub, sourceStubs, rootIds);
                            w.setPrecomputedAncestors(ancestors);
                            works.add(w);
                            continue;
                        }
                    }
                    canBuildTemplates = false;
                    Work w = new Work(node, new ArrayList<>(node.sources), rootIds);
                    if (nodeGraph != null && node.id != null && nodeGraph.containsNode(node.id)) {
                        w.setPrecomputedAncestors(nodeGraph.getAncestorNodeIds(node.id));
                    } else {
                        w.precomputeAncestors();
                    }
                    works.add(w);
                }
                if (canBuildTemplates) {
                    templates = Collections.unmodifiableList(builtTemplates);
                }

                List<Object[]> nodeFlags = queryUploadNodeFlags(folder.group.id);
                Set<Long> eph = new HashSet<>();
                Set<Long> evict = new HashSet<>();
                for (Object[] row : nodeFlags) {
                    long nid = ((Number) row[0]).longValue();
                    if (((Number) row[1]).intValue() != 0) eph.add(nid);
                    if (((Number) row[2]).intValue() != 0) evict.add(nid);
                }
                ephemeralNodeIds = Collections.unmodifiableSet(eph);
                evictableNodeIds = Collections.unmodifiableSet(evict);
            }
            FolderUploadMetadata cacheable = templates != null
                    ? new FolderUploadMetadata(
                            folder.id, folder.name, folder.group.id, folder.group.root.id,
                            templates, ephemeralNodeIds, evictableNodeIds, nodeGraph)
                    : null;
            return new RootCreation(newValue.id, folder.group.root.id, folder.id, folder.name,
                    newValue.getCreatedAt(), works, ephemeralNodeIds, evictableNodeIds, nodeGraph, cacheable);
        });
        if (created.cacheableMetadata() != null) {
            synchronized (folderUploadCacheLock) {
                if (folderUploadCacheEpoch.get() == missEpoch) {
                    if (folderUploadCache.size() >= FOLDER_UPLOAD_CACHE_MAX
                            && !folderUploadCache.containsKey(folderId)) {
                        folderUploadCache.clear();
                    }
                    folderUploadCache.put(folderId, created.cacheableMetadata());
                }
            }
        }
        if (!created.works().isEmpty()) {
            // Register in-flight upload context and tracker strictly AFTER
            // callInNewTransaction commits, before worker threads wake up.
            boolean graphFresh = folderUploadCacheEpoch.get() == missEpoch;
            UploadContext ctx = new UploadContext(
                    created.rootValueId(), created.rootNodeId(), created.folderId(), created.folderName(),
                    created.rootCreatedAt(), data, created.ephemeralNodeIds(), created.evictableNodeIds(),
                    graphFresh ? created.nodeGraph() : null);
            if (!graphFresh) {
                ctx.ephemeralFlagsStale = true;
            }
            inFlightUploads.put(created.rootValueId(), ctx);
            uploadByValueId.put(created.rootValueId(), ctx);
            InFlightValue rootVal = ctx.byValueId.get(created.rootValueId());
            if (rootVal != null) {
                onUploadValuesCommitted(ctx, List.of(rootVal));
            }
            processingService.createForIngestion(created.rootNodeId(), created.rootValueId(), created.folderName());
            workService.enqueuePrecomputed(created.works());
        } else {
            invalidateSeriesForNode(created.rootNodeId());
        }
        return created.rootValueId();
    }

    /**
     * Persists a transient ValueEntity using em.persist() (re-attaching any
     * detached node/folder/source references via em.getReference() first).
     * Using em.persist() instead of em.merge() for new ValueEntity instances
     * avoids Hibernate 8's post-insert UPDATE + 2LC eviction on merged entities
     * with @ManyToMany sources, keeping both the entity and its lazy data
     * cached in the 2LC (HHH-20773).
     */
    private ValueEntity persistOrMerge(ValueEntity value) {
        if (value.isPersistent()) {
            return value;
        }
        if (value.id == null) {
            if (value.node != null && value.node.id != null && !em.contains(value.node)) {
                value.node = em.getReference(NodeEntity.class, value.node.id);
            }
            if (value.folder != null && value.folder.id != null && !em.contains(value.folder)) {
                value.folder = em.getReference(FolderEntity.class, value.folder.id);
            }
            if (value.sources != null && !value.sources.isEmpty()) {
                // Ensure any transient sources receive IDs before deriving rootId, and
                // derive rootId before replacing detached sources with uninitialized proxies.
                if (value.rootId == null) {
                    for (int i = 0, size = value.sources.size(); i < size; i++) {
                        ValueEntity s = value.sources.get(i);
                        if (s != null && s.id == null) {
                            persistOrMerge(s);
                        }
                    }
                    for (int i = 0, size = value.sources.size(); i < size; i++) {
                        Long resolved = resolveRootIdForSource(value.sources.get(i));
                        if (resolved != null) {
                            value.rootId = resolved;
                            break;
                        }
                    }
                }
                boolean needsReattach = false;
                for (int i = 0, size = value.sources.size(); i < size; i++) {
                    ValueEntity s = value.sources.get(i);
                    if (s != null && s.id != null && !em.contains(s)) {
                        needsReattach = true;
                        break;
                    }
                }
                if (needsReattach) {
                    List<ValueEntity> managedSources = new ArrayList<>(value.sources.size());
                    for (int i = 0, size = value.sources.size(); i < size; i++) {
                        ValueEntity s = value.sources.get(i);
                        if (s != null && s.id != null && !em.contains(s)) {
                            managedSources.add(em.getReference(ValueEntity.class, s.id));
                        } else {
                            managedSources.add(s);
                        }
                    }
                    value.sources = managedSources;
                }
            }
            em.persist(value);
            return value;
        }
        return em.merge(value);
    }

    @Transactional
    public ValueEntity create(ValueEntity value){
        ValueEntity persisted = persistOrMerge(value);
        invalidateSeriesNodeOnCommit(persisted != null && persisted.node != null ? persisted.node.getId() : null);
        return persisted;
    }

    @Transactional
    public List<ValueEntity> createAll(List<ValueEntity> values){
        List<ValueEntity> result = createAllForWork(values);
        if (!values.isEmpty()) {
            Set<Long> nodeIds = new HashSet<>(4);
            for (ValueEntity v : values) {
                if (v != null && v.node != null && v.node.getId() != null) {
                    nodeIds.add(v.node.getId());
                }
            }
            invalidateSeriesNodesOnCommit(nodeIds);
        }
        return result;
    }

    /**
     * Persists values inside {@link WorkService} where post-commit RD series cache
     * write-through or invalidation is coordinated strictly after transaction commit.
     */
    @Transactional
    List<ValueEntity> createAllForWork(List<ValueEntity> values){
        List<ValueEntity> result = new ArrayList<>(values.size());
        for (ValueEntity value : values) {
            result.add(persistOrMerge(value));
        }
        for (int i = 0; i < values.size(); i++) {
            values.get(i).id = result.get(i).id;
        }
        return result;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public List<ValueEntity> getDependentValues(ValueEntity v){
        // Query IDs only, then load via findMultiple() to hit 2LC
        List<Number> ids = em.createNativeQuery(
                "SELECT DISTINCT child_id FROM value_edge WHERE parent_id = :parentId")
                .setParameter("parentId", v.id).getResultList();
        List<Long> longIds = ids.stream().map(Number::longValue).toList();
        return em.unwrap(Session.class).findMultiple(ValueEntity.class, longIds);
    }

    @Transactional
    public long getParentCount(ValueEntity value){
        return EdgeQueries.getParentCount(em, "value_edge", value.id);
    }

    @Transactional
    public Map<Long, Long> getParentCounts(List<Long> childIds){
        return EdgeQueries.getParentCounts(em, "value_edge", childIds);
    }

    @Transactional
    public void delete(ValueEntity value){
        ValueEntity managed = value.id != null ? ValueEntity.findById(value.id) : null;
        if(managed != null){
            Long nodeId = managed.node != null ? managed.node.getId() : null;
            List<ValueEntity> dependents = getDependentValues(managed);
            for(ValueEntity dependent : dependents){
                long parentCount = EdgeQueries.getParentCount(em, "value_edge", dependent.id);
                if(parentCount <= 1){
                    delete(dependent);
                }
            }
            deleteValueAndEdges(managed.id);
            invalidateSeriesNodeOnCommit(nodeId);
        }
    }

    @Transactional
    public void deleteForFolder(long folderId) {
        // Bulk delete both folder-owned rows (roots + detections) and all derived rows
        // referencing them via root_id (whose folder_id is NULL).
        em.createNativeQuery("""
                DELETE FROM value_edge
                WHERE child_id IN (
                    SELECT id FROM value WHERE folder_id = :fid
                       OR root_id IN (SELECT id FROM value WHERE folder_id = :fid)
                ) OR parent_id IN (
                    SELECT id FROM value WHERE folder_id = :fid
                       OR root_id IN (SELECT id FROM value WHERE folder_id = :fid)
                )
                """).setParameter("fid", folderId).executeUpdate();
        em.createNativeQuery("DELETE FROM upload_payload WHERE value_id IN (SELECT id FROM value WHERE folder_id = :fid)")
                .setParameter("fid", folderId).executeUpdate();
        em.createNativeQuery("DELETE FROM value WHERE root_id IN (SELECT id FROM value WHERE folder_id = :fid)")
                .setParameter("fid", folderId).executeUpdate();
        em.createNativeQuery("DELETE FROM value WHERE folder_id = :fid")
                .setParameter("fid", folderId).executeUpdate();
        invalidateAllSeriesOnCommit();
    }


    @Transactional
    public ValueEntity byId(Long id){
        return ValueEntity.findById(id);
    }
    @Transactional
    public Value get(Long id){
        CycleAvoidingContext ctx = new CycleAvoidingContext();
        return toValueWithEphemeral(byId(id), ctx);
    }

    /**
     * Returns the JSON data for a value, eagerly loaded within a transaction.
     * Use this for REST endpoints to avoid LazyInitializationException.
     */
    @Transactional
    public JqValue getValueData(Long id) {
        if (id != null) {
            if (!inFlightEphemeralData.isEmpty()) {
                JqValue ephemeral = inFlightEphemeralData.get(id);
                if (ephemeral != null) {
                    return ephemeral;
                }
            }
            UploadContext uploadCtx = inFlightUploads.get(id);
            if (uploadCtx != null && uploadCtx.rootData != null) {
                return uploadCtx.rootData;
            }
        }
        ValueEntity value = ValueEntity.findById(id);
        if (value == null) return null;
        // Access data within the transaction to initialize the lazy proxy
        if (value.data != null) {
            return value.data;
        }
        return isRootEntity(value) ? loadUploadPayload(id) : null;
    }

    @Transactional
    public ValueEntity byPath(String path){
        return ValueEntity.find("path",path).firstResult();
    }

    /**
     * returns the values that depend on the root value as a source somewhere up the hierarchy.
     * @param root
     * @return
     */
    @SuppressWarnings("unchecked")
    public List<ValueEntity> getDescendantValues(ValueEntity root){
        // Query IDs only, then load via findMultiple() to hit 2LC
        List<Number> ids;
        if (isRootValue(root)) {
            ids = em.createNativeQuery("SELECT v.id FROM value v WHERE v.root_id = :rootId")
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("rootId", root.id)
                    .getResultList();
        } else {
            ids = em.createNativeQuery(
                    """
                    WITH RECURSIVE sourceRecursive (v_id) AS (
                        SELECT ve.child_id from value_edge ve where ve.parent_id = :rootId
                        UNION
                        SELECT ve.child_id from value_edge ve JOIN sourceRecursive sr
                        ON ve.parent_id = sr.v_id
                    )
                    SELECT v.id FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id
                    """
            ).setFlushMode(FlushModeType.COMMIT)
             .setParameter("rootId", root.id).getResultList();
        }
        List<Long> longIds = ids.stream().map(Number::longValue).toList();
        return em.unwrap(Session.class).findMultiple(ValueEntity.class, longIds);
    }


    public List<ValueEntity> getDirectDescendantValues(ValueEntity root, NodeEntity node){
        List<ValueEntity> rtrn = new ArrayList<>();
        rtrn.addAll(em.createNativeQuery(
        """
           SELECT * from Value v RIGHT JOIN value_edge ve ON ve.child_id = v.id WHERE v.node_id = :nodeId AND ve.parent_id = :rootId
           """
        ).setParameter("rootId", root.id).setParameter("nodeId",node.id).getResultList());
        return rtrn;
    }

    /*
     * Finds the values for an ancestor or relative node Source where a relative created the expected fingerprint value
     */
    @Transactional
    public List<ValueEntity> findMatchingFingerprint(NodeEntity source, ValueEntity fingerprint){
        source = NodeEntity.findById(source.id);
        return findMatchingFingerprint(source,source.group.root,fingerprint,null,null,-1,-1,true);
    }
    //this is to support getting the necessary values for change detection across all values
    @Transactional
    public List<ValueEntity> findMatchingFingerprint(NodeEntity source, ValueEntity fingerprint, NodeEntity sort){
        return findMatchingFingerprint(source,source.group.root,fingerprint,sort,null,-1,-1,true);
    }
    public List<ValueEntity> findMatchingFingerprint(NodeEntity source, NodeEntity groupBy, ValueEntity fingerprint, NodeEntity sort){
        return findMatchingFingerprint(source,groupBy,fingerprint,sort,null,-1,-1,true);
    }

    //TODO I want a way to specify a required ancestor value for the resulting values
    @Transactional
    public List<ValueEntity> findMatchingFingerprint(NodeEntity rangeNode, NodeEntity groupBy, ValueEntity fingerprint, NodeEntity domainNode, ValueEntity domainValue,int limit,int offset,boolean preceedingValues){
        return findMatchingFingerprint(rangeNode,groupBy,fingerprint,domainNode,domainValue,null,limit,offset,preceedingValues);
    }
    public record ValuePair(ValueEntity domain,ValueEntity range){}
    public record GroupRangeValue(long groupId,long domainId,long rangeId, JqValue rangeValue){}


    private boolean queryHasAnyValueForNode(long nodeId) {
        List<?> found = em.createNativeQuery("SELECT 1 FROM value WHERE node_id = :nodeId LIMIT 1")
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("nodeId", nodeId)
                .getResultList();
        return !found.isEmpty();
    }

    public boolean hasAnyValueForNode(long nodeId) {
        WorkExecutionScope scope = workExecutionScope.get();
        if (scope == null) {
            return queryHasAnyValueForNode(nodeId);
        }
        Boolean cached = nodeHasAnyValueCache.get(nodeId);
        if (cached != null) {
            return cached;
        }
        long invEpochBefore;
        long nodeInvBefore;
        synchronized (seriesInstallLock) {
            cached = nodeHasAnyValueCache.get(nodeId);
            if (cached != null) {
                return cached;
            }
            activeSeriesLoads.incrementAndGet();
            invEpochBefore = globalSeriesInvalidationEpoch.get();
            nodeInvBefore = nodeInvalidationVersionLocked(nodeId);
        }
        boolean exists;
        try {
            exists = queryHasAnyValueForNode(nodeId);
        } finally {
            activeSeriesLoads.decrementAndGet();
        }
        boolean canInstall = !db.isSQLite() || globalSeriesCommitCounter.get() == scope.startCommitCounter();
        if (canInstall) {
            synchronized (seriesInstallLock) {
                if (globalSeriesInvalidationEpoch.get() == invEpochBefore
                        && nodeInvalidationVersionLocked(nodeId) == nodeInvBefore
                        && (exists || !Boolean.TRUE.equals(nodeHasAnyValueCache.get(nodeId)))) {
                    if (nodeHasAnyValueCache.size() >= NODE_HAS_VALUE_CACHE_MAX_ENTRIES) {
                        nodeHasAnyValueCache.clear();
                    }
                    nodeHasAnyValueCache.put(nodeId, exists);
                }
            }
        }
        return exists;
    }

    /**
     * Fast existence check: returns true if any value in {@code parents} has at
     * least one descendant (or is itself) from {@code targetNode}. Avoids entity
     * hydration and uses DAG-pruned CTE traversal when targetNode traces back to
     * the parent node in the node graph.
     */
    public boolean hasDescendantValue(Collection<ValueEntity> parents, NodeEntity targetNode) {
        if (parents == null || parents.isEmpty() || targetNode == null || targetNode.id == null) {
            return false;
        }
        List<Long> parentIds = new ArrayList<>(parents.size());
        Long commonParentNodeId = null;
        boolean sameParentNode = true;
        boolean allRoots = true;
        for (ValueEntity p : parents) {
            if (p == null || p.id == null) continue;
            if (p.node != null && targetNode.id.equals(p.node.getId())) {
                return true;
            }
            parentIds.add(p.id);
            if (allRoots && !isRootValue(p)) {
                allRoots = false;
            }
            Long pNodeId = p.node != null ? p.node.getId() : null;
            if (commonParentNodeId == null) {
                commonParentNodeId = pNodeId;
            } else if (!commonParentNodeId.equals(pNodeId)) {
                sameParentNode = false;
            }
        }
        if (parentIds.isEmpty()) {
            return false;
        }
        UploadContext inFlight = getActiveUploadForValues(parents);
        if (inFlight != null) {
            if (!inFlight.hasValuesForNode(targetNode.id)) {
                return false;
            }
            long targetId = targetNode.id;
            ArrayDeque<Long> queue = new ArrayDeque<>();
            Set<Long> visited = new HashSet<>();
            for (Long pid : parentIds) {
                List<Long> children = inFlight.childrenByParentId.get(pid);
                if (children != null) {
                    for (Long cid : children) {
                        if (visited.add(cid)) {
                            queue.add(cid);
                        }
                    }
                }
            }
            while (!queue.isEmpty()) {
                long vid = queue.poll();
                InFlightValue iv = inFlight.byValueId.get(vid);
                if (iv != null && iv.nodeId == targetId) {
                    return true;
                }
                List<Long> children = inFlight.childrenByParentId.get(vid);
                if (children != null) {
                    for (Long cid : children) {
                        if (visited.add(cid)) {
                            queue.add(cid);
                        }
                    }
                }
            }
            return false;
        }
        if (allRoots) {
            List<?> found = em.createNativeQuery(
                    "SELECT 1 FROM value v WHERE v.root_id IN (:parentIds) AND v.node_id = :nodeId LIMIT 1")
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("parentIds", parentIds)
                    .setParameter("nodeId", targetNode.id)
                    .getResultList();
            return !found.isEmpty();
        }
        Set<Long> allowedNodeIds = sameParentNode ? computeAllowedNodeIds(commonParentNodeId, List.of(targetNode.id)) : null;
        List<?> found;
        if (allowedNodeIds != null) {
            found = em.createNativeQuery("""
                    WITH RECURSIVE sourceRecursive (v_id) AS (
                        SELECT ve.child_id FROM value_edge ve
                        JOIN value v ON v.id = ve.child_id
                        WHERE ve.parent_id IN (:parentIds) AND v.node_id IN (:allowedNodeIds)
                        UNION
                        SELECT ve.child_id FROM value_edge ve
                        JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                        JOIN value v ON v.id = ve.child_id
                        WHERE v.node_id IN (:allowedNodeIds)
                    )
                    SELECT 1 FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id = :nodeId LIMIT 1
                    """)
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("parentIds", parentIds)
                    .setParameter("allowedNodeIds", allowedNodeIds)
                    .setParameter("nodeId", targetNode.id)
                    .getResultList();
        } else {
            found = em.createNativeQuery("""
                    WITH RECURSIVE sourceRecursive (v_id) AS (
                        SELECT ve.child_id FROM value_edge ve WHERE ve.parent_id IN (:parentIds)
                        UNION
                        SELECT ve.child_id FROM value_edge ve JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                    )
                    SELECT 1 FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id = :nodeId LIMIT 1
                    """)
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("parentIds", parentIds)
                    .setParameter("nodeId", targetNode.id)
                    .getResultList();
        }
        return !found.isEmpty();
    }

    /**
     * Batch-fetch descendant values for multiple parent values and multiple target
     * nodes in a single recursive CTE query + single 2LC-backed findMultiple() call.
     * Returns a map of parentValueId -> (targetNodeId -> List<ValueEntity>).
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<Long, Map<Long, List<ValueEntity>>> getDescendantsByParentAndNodes(
            Collection<ValueEntity> parents, Collection<NodeEntity> targetNodes) {
        if (parents == null || parents.isEmpty() || targetNodes == null || targetNodes.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Long> parentIds = new ArrayList<>(parents.size());
        Long commonParentNodeId = null;
        boolean sameParentNode = true;
        boolean allRoots = true;
        for (ValueEntity p : parents) {
            if (p == null || p.id == null) continue;
            parentIds.add(p.id);
            if (allRoots && !isRootValue(p)) {
                allRoots = false;
            }
            Long pNodeId = p.node != null ? p.node.getId() : null;
            if (commonParentNodeId == null) {
                commonParentNodeId = pNodeId;
            } else if (!commonParentNodeId.equals(pNodeId)) {
                sameParentNode = false;
            }
        }
        List<Long> targetNodeIds = new ArrayList<>(targetNodes.size());
        for (NodeEntity n : targetNodes) {
            if (n != null && n.getId() != null) {
                targetNodeIds.add(n.getId());
            }
        }
        if (parentIds.isEmpty() || targetNodeIds.isEmpty()) {
            return Collections.emptyMap();
        }
        UploadContext inFlight = getActiveUploadForValues(parents);
        if (inFlight != null) {
            Map<Long, NodeEntity> targetNodeMap = new HashMap<>(targetNodeIds.size() * 2);
            boolean anyTargetPresent = false;
            for (NodeEntity n : targetNodes) {
                if (n != null && n.getId() != null) {
                    targetNodeMap.put(n.getId(), n);
                    if (inFlight.hasValuesForNode(n.getId())) {
                        anyTargetPresent = true;
                    }
                }
            }
            if (!anyTargetPresent) {
                return Collections.emptyMap();
            }
            Map<Long, Map<Long, List<ValueEntity>>> result = new HashMap<>();
            for (Long parentId : parentIds) {
                List<Long> rootChildren = inFlight.childrenByParentId.get(parentId);
                if (rootChildren == null || rootChildren.isEmpty()) {
                    continue;
                }
                ArrayDeque<Long> queue = new ArrayDeque<>(rootChildren.size());
                Set<Long> visited = new HashSet<>();
                for (Long cid : rootChildren) {
                    if (visited.add(cid)) {
                        queue.add(cid);
                    }
                }
                Map<Long, List<InFlightValue>> matchedByNode = null;
                while (!queue.isEmpty()) {
                    long vid = queue.poll();
                    InFlightValue iv = inFlight.byValueId.get(vid);
                    if (iv != null && targetNodeMap.containsKey(iv.nodeId)) {
                        if (matchedByNode == null) {
                            matchedByNode = new HashMap<>();
                        }
                        matchedByNode.computeIfAbsent(iv.nodeId, _ -> new ArrayList<>()).add(iv);
                    }
                    List<Long> children = inFlight.childrenByParentId.get(vid);
                    if (children != null) {
                        for (Long cid : children) {
                            if (visited.add(cid)) {
                                queue.add(cid);
                            }
                        }
                    }
                }
                if (matchedByNode != null) {
                    Map<Long, List<ValueEntity>> byNode = new HashMap<>(matchedByNode.size() * 2);
                    for (Map.Entry<Long, List<InFlightValue>> entry : matchedByNode.entrySet()) {
                        List<InFlightValue> list = entry.getValue();
                        if (list.size() > 1) {
                            list.sort(Comparator.comparingInt((InFlightValue a) -> a.idx).thenComparingLong(a -> a.id));
                        }
                        NodeEntity targetNode = targetNodeMap.get(entry.getKey());
                        List<ValueEntity> entities = new ArrayList<>(list.size());
                        for (InFlightValue iv : list) {
                            entities.add(createDetachedValueEntity(iv, targetNode));
                        }
                        byNode.put(entry.getKey(), entities);
                    }
                    result.put(parentId, byNode);
                }
            }
            return result;
        }
        List<Object[]> rows;
        if (allRoots) {
            rows = em.createNativeQuery("""
                    SELECT v.root_id, v.id, v.node_id FROM value v
                    WHERE v.root_id IN (:parentIds) AND v.node_id IN (:targetNodeIds)
                    ORDER BY v.idx ASC, v.id ASC
                    """)
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("parentIds", parentIds)
                    .setParameter("targetNodeIds", targetNodeIds)
                    .getResultList();
        } else {
            Set<Long> allowedNodeIds = sameParentNode ? computeAllowedNodeIds(commonParentNodeId, targetNodeIds) : null;
            if (allowedNodeIds != null) {
                rows = em.createNativeQuery("""
                        WITH RECURSIVE sourceRecursive (root_vid, v_id) AS (
                            SELECT ve.parent_id, ve.child_id FROM value_edge ve
                            JOIN value v ON v.id = ve.child_id
                            WHERE ve.parent_id IN (:parentIds) AND v.node_id IN (:allowedNodeIds)
                            UNION
                            SELECT sr.root_vid, ve.child_id FROM value_edge ve
                            JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                            JOIN value v ON v.id = ve.child_id
                            WHERE v.node_id IN (:allowedNodeIds)
                        )
                        SELECT sr.root_vid, v.id, v.node_id FROM value v
                        JOIN sourceRecursive sr ON v.id = sr.v_id
                        WHERE v.node_id IN (:targetNodeIds)
                        ORDER BY v.idx ASC, v.id ASC
                        """)
                        .setFlushMode(FlushModeType.COMMIT)
                        .setParameter("parentIds", parentIds)
                        .setParameter("allowedNodeIds", allowedNodeIds)
                        .setParameter("targetNodeIds", targetNodeIds)
                        .getResultList();
            } else {
                rows = em.createNativeQuery("""
                        WITH RECURSIVE sourceRecursive (root_vid, v_id) AS (
                            SELECT ve.parent_id, ve.child_id FROM value_edge ve
                            WHERE ve.parent_id IN (:parentIds)
                            UNION
                            SELECT sr.root_vid, ve.child_id FROM value_edge ve
                            JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                        )
                        SELECT sr.root_vid, v.id, v.node_id FROM value v
                        JOIN sourceRecursive sr ON v.id = sr.v_id
                        WHERE v.node_id IN (:targetNodeIds)
                        ORDER BY v.idx ASC, v.id ASC
                        """)
                        .setFlushMode(FlushModeType.COMMIT)
                        .setParameter("parentIds", parentIds)
                        .setParameter("targetNodeIds", targetNodeIds)
                        .getResultList();
            }
        }
        if (rows.isEmpty()) {
            return Collections.emptyMap();
        }
        Set<Long> distinctIds = new LinkedHashSet<>(rows.size());
        for (Object[] row : rows) {
            distinctIds.add(((Number) row[1]).longValue());
        }
        Map<Long, ValueEntity> byId = new HashMap<>(distinctIds.size() * 2);
        for (ValueEntity ve : hydrateFallbackEntities(em.unwrap(Session.class).findMultiple(ValueEntity.class, new ArrayList<>(distinctIds)))) {
            if (ve != null) {
                byId.put(ve.id, ve);
            }
        }
        Map<Long, Map<Long, List<ValueEntity>>> result = new HashMap<>();
        for (Object[] row : rows) {
            long parentId = ((Number) row[0]).longValue();
            long valueId = ((Number) row[1]).longValue();
            long nodeId = ((Number) row[2]).longValue();
            ValueEntity ve = byId.get(valueId);
            if (ve != null) {
                result.computeIfAbsent(parentId, k -> new HashMap<>())
                        .computeIfAbsent(nodeId, k -> new ArrayList<>())
                        .add(ve);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    public HashedLists<JqValue,GroupRangeValue> getRangeValueForDistinctDomainValues(long rangeNodeId, long domainNodeId, JqValue minDomainValue,JqValue maxDomainValue, long fingerprintId, JqValue fingerprintValue, long groupNodeId){
        HashedLists<JqValue,GroupRangeValue> rtrn = new HashedLists<>();

        byte[] fpBytes = JqValues.serializeToBytes(fingerprintValue);
        if (isRootNodeId(groupNodeId)) {
            boolean rangeIsRoot = rangeNodeId == groupNodeId;
            boolean domainIsRoot = domainNodeId == groupNodeId;
            boolean fpIsRoot = fingerprintId == groupNodeId;
            String vdRoot = domainIsRoot ? "vd.id" : "vd.root_id";
            String vrRoot = rangeIsRoot ? "vr.id" : "vr.root_id";
            String vfRoot = fpIsRoot ? "vf.id" : "vf.root_id";
            String vdNotNull = domainIsRoot ? "" : " and vd.root_id is not null";
            String sql = (switch (db.kind()) {
                case POSTGRESQL -> """
                    with matched_roots(gid, did, ddata) as materialized (
                      select VD_ROOT as gid, vd.id as did, vd.data as ddata
                      from value vd
                      where vd.node_id = :domainNodeId VD_NOT_NULL
                        and convert_from(vd.data, 'UTF-8')::jsonb >= convert_from(:minValue, 'UTF-8')::jsonb
                        and convert_from(vd.data, 'UTF-8')::jsonb <= convert_from(:maxValue, 'UTF-8')::jsonb
                        and exists (
                          select 1 from value vf
                          where vf.node_id = :fingerprintId
                            and vf.data = :fingerprintValue
                            and VF_ROOT = VD_ROOT
                        )
                    )
                    select convert_from(mg.ddata, 'UTF-8')::jsonb as ddata,
                           jsonb_agg(jsonb_build_object('gid', mg.gid, 'did', mg.did, 'rid', vr.id, 'r', convert_from(vr.data, 'UTF-8')::jsonb))
                    from matched_roots mg
                    join value vr on VR_ROOT = mg.gid and vr.node_id = :rangeNodeId
                    group by 1
                    """;
                case SQLITE -> """
                    with matched_roots(gid, did, ddata) as materialized (
                      select VD_ROOT as gid, vd.id as did, vd.data as ddata
                      from value vd
                      where vd.node_id = :domainNodeId VD_NOT_NULL
                        and json_extract(cast(vd.data as text), '$') >= json_extract(cast(:minValue as text), '$')
                        and json_extract(cast(vd.data as text), '$') <= json_extract(cast(:maxValue as text), '$')
                        and exists (
                          select 1 from value vf
                          where vf.node_id = :fingerprintId
                            and vf.data = :fingerprintValue
                            and VF_ROOT = VD_ROOT
                        )
                    )
                    select case when json_type(json(cast(mg.ddata as text))) in ('integer','real') then json(cast(mg.ddata as text))+0 else json(cast(mg.ddata as text)) end as ddata,
                           json_group_array(jsonb_object('gid', mg.gid, 'did', mg.did, 'rid', vr.id, 'r', json(cast(vr.data as text))))
                    from matched_roots mg
                    join value vr on VR_ROOT = mg.gid and vr.node_id = :rangeNodeId
                    group by 1
                    """;
            })
                    .replace("VD_ROOT", vdRoot)
                    .replace("VR_ROOT", vrRoot)
                    .replace("VF_ROOT", vfRoot)
                    .replace("VD_NOT_NULL", vdNotNull);
            var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
            query
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("rangeNodeId", rangeNodeId)
                    .setParameter("domainNodeId", domainNodeId)
                    .setParameter("minValue", JqValues.serializeToBytes(minDomainValue))
                    .setParameter("maxValue", JqValues.serializeToBytes(maxDomainValue))
                    .setParameter("fingerprintId", fingerprintId)
                    .setParameter("fingerprintValue", fpBytes);
            query.getResultStream().forEach(ary -> {
                JqValue key = JqValues.parse(ary[0].toString());
                JqValue datum = JqValues.parse(ary[1].toString());
                datum.asList().forEach(entry -> {
                    long groupId = entry.getField("gid").longValue();
                    long domainId = entry.getField("did").longValue();
                    long rangeId = entry.getField("rid").longValue();
                    JqValue value = entry.getField("r");
                    rtrn.put(key, new GroupRangeValue(groupId, domainId, rangeId, value));
                });
            });
            return rtrn;
        }

        // Start from rangeNodeId (e.g. existing detection values — typically a handful
        // of rows) and walk up to groupNodeId, then narrow by [minValue, maxValue] on
        // domainNodeId BEFORE verifying fingerprintId. This avoids walking up thousands
        // of historical matching fingerprints across multi-schema combiner trees just to
        // find a few detections in the active window.
        Set<Long> allowedRangeAncNodeIds = computeAllowedAncestorNodeIds(groupNodeId, rangeNodeId);
        Set<Long> allowedDomainDescNodeIds = computeAllowedDescendantNodeIds(groupNodeId, domainNodeId);
        Set<Long> allowedFpDescNodeIds = computeAllowedDescendantNodeIds(groupNodeId, fingerprintId);

        String rangeAncFilter = allowedRangeAncNodeIds != null ? " and v.node_id in (:allowedRangeAncNodeIds)" : "";
        String domainDescWhere = domainNodeId == groupNodeId
                ? "where 1 = 0"
                : (allowedDomainDescNodeIds != null ? "where v.node_id in (:allowedDomainDescNodeIds)" : "");
        String fpDescWhere = fingerprintId == groupNodeId
                ? "where 1 = 0"
                : (allowedFpDescNodeIds != null ? "where v.node_id in (:allowedFpDescNodeIds)" : "");

        String sql = ("""
            with recursive range_ancestors(vid, nid, rid) as (
              select v.id, v.node_id, v.id
              from value v where v.node_id = :rangeNodeId
              union
              select v.id, v.node_id, a.rid
              from value v join value_edge ve on v.id = ve.parent_id join range_ancestors a on a.vid = ve.child_id
              where a.nid <> :groupNodeId RANGE_ANC_FILTER
            ),
            group_ranges(gid, gnid, rid) as materialized (
              select vid, nid, rid from range_ancestors where nid = :groupNodeId
            ),
            domain_desc(vid, nid, gid, gnid) as (
              select gid, gnid, gid, gnid from group_ranges
              union
              select v.id, v.node_id, d.gid, d.gnid
              from value v join value_edge ve on v.id = ve.child_id join domain_desc d on d.vid = ve.parent_id
              DOMAIN_DESC_WHERE
            ),
            domain_values(gid, gnid, did, ddata) as materialized (
              select d.gid, d.gnid, d.vid, vd.data
              from domain_desc d
              join value vd on vd.id = d.vid and vd.node_id = :domainNodeId
              where d.nid = :domainNodeId
            ),
            matched_groups(gid, gnid, did, ddata) as materialized (
              select gid, gnid, did, ddata
              from domain_values
              where /*START_WHERE*/ convert_from(ddata,'UTF-8')::jsonb >= convert_from(:minValue, 'UTF-8')::jsonb
                and convert_from(ddata,'UTF-8')::jsonb <= convert_from(:maxValue, 'UTF-8')::jsonb /*END_WHERE*/
            ),
            fp_desc(vid, nid, gid) as (
              select gid, gnid, gid from matched_groups
              union
              select v.id, v.node_id, f.gid
              from value v join value_edge ve on v.id = ve.child_id join fp_desc f on f.vid = ve.parent_id
              FP_DESC_WHERE
            )
            select /*START_SORTABLE_DATA*/ convert_from(mg.ddata,'UTF-8')::jsonb /*END_SORTABLE_DATA*/ as ddata,
                   jsonb_agg(jsonb_build_object('gid',mg.gid,'did',mg.did,'rid',gr.rid,'r',/*START_RANGE_DATA*/ convert_from(vr.data,'UTF-8')::jsonb /*END_RANGE_DATA*/))
              from matched_groups mg
              join group_ranges gr on gr.gid = mg.gid
              join value vr on vr.id = gr.rid and vr.node_id = :rangeNodeId
            where exists (
              select 1 from fp_desc f join value vf on vf.id = f.vid and vf.node_id = :fingerprintId
              where f.gid = mg.gid and f.nid = :fingerprintId and vf.data = :fingerprintValue
            )
            group by 1
            """)
                .replace("RANGE_ANC_FILTER", rangeAncFilter)
                .replace("DOMAIN_DESC_WHERE", domainDescWhere)
                .replace("FP_DESC_WHERE", fpDescWhere);
        if(db.isSQLite()){
            sql = sql.replace("convert_from(","json(cast(").replace(", 'UTF-8')::jsonb"," as text))").replace(",'UTF-8')::jsonb"," as text))");
            sql = sql.replace("jsonb_agg","json_group_array");
            sql = sql.replace("jsonb_build_object","jsonb_object");
            sql = sql.replace("jsonb_typeof","json_type");
            String sqliteSortable = " case when json_type(json(cast(mg.ddata as text))) in ('integer','real') then json(cast(mg.ddata as text))+0 else json(cast(mg.ddata as text)) end ";
            int startIdx = sql.indexOf("START_SORTABLE_DATA*/ ")+"START_SORTABLE_DATA*/ ".length();
            int endIdx = sql.indexOf("/*END_SORTABLE_DATA");
            sql = sql.substring(0,startIdx)+sqliteSortable+sql.substring(endIdx);
            int wStart = sql.indexOf("START_WHERE*/ ")+"START_WHERE*/ ".length();
            int wEnd = sql.indexOf("/*END_WHERE");
            sql = sql.substring(0,wStart)
                    +" json_extract(cast(ddata as text), '$') >= json_extract(cast(:minValue as text), '$') and json_extract(cast(ddata as text), '$') <= json_extract(cast(:maxValue as text), '$') "
                    +sql.substring(wEnd);
            int rStartIdx = sql.indexOf("START_RANGE_DATA*/ ")+"START_RANGE_DATA*/ ".length();
            int rEndIdx = sql.indexOf("/*END_RANGE_DATA");
            sql = sql.substring(0,rStartIdx)+" json(cast(vr.data as text)) "+sql.substring(rEndIdx);
        }
        var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
        query
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rangeNodeId", rangeNodeId)
                .setParameter("domainNodeId", domainNodeId)
                .setParameter("minValue", JqValues.serializeToBytes(minDomainValue))
                .setParameter("maxValue", JqValues.serializeToBytes(maxDomainValue))
                .setParameter("fingerprintId", fingerprintId)
                .setParameter("fingerprintValue", fpBytes)
                .setParameter("groupNodeId", groupNodeId)
                ;
        if (allowedRangeAncNodeIds != null) {
            query.setParameter("allowedRangeAncNodeIds", allowedRangeAncNodeIds);
        }
        if (domainNodeId != groupNodeId && allowedDomainDescNodeIds != null) {
            query.setParameter("allowedDomainDescNodeIds", allowedDomainDescNodeIds);
        }
        if (fingerprintId != groupNodeId && allowedFpDescNodeIds != null) {
            query.setParameter("allowedFpDescNodeIds", allowedFpDescNodeIds);
        }

        query.getResultStream().forEach(ary->{
            JqValue key = JqValues.parse(ary[0].toString());
            JqValue datum = JqValues.parse(ary[1].toString());
            datum.asList().forEach(entry->{
                long groupId = entry.getField("gid").longValue();
                //List<Long> domainIds = entry.getField("domainId").asList().stream().mapToLong(JqValue::longValue).boxed().toList();
                long domainId = entry.getField("did").longValue();
                //List<Long> rangeIds = entry.getField("rangeId").asList().stream().mapToLong(JqValue::longValue).boxed().toList();
                long rangeId = entry.getField("rid").longValue();
                JqValue value = entry.getField("r");
                rtrn.put(key,new GroupRangeValue(groupId,domainId,rangeId,value));
            });
        });
        return  rtrn;
    }
    /**
     * Cache-backed variant of {@link #getRangeValueForDistinctDomainValues(long, long, JqValue, long, JqValue, long, int, int)}
     * for {@link WorkService}-managed change detection. Uses an in-memory write-through
     * domain-ordered series cache when eligible, falling back to live SQL otherwise.
     */
    public HashedLists<JqValue, GroupRangeValue> getRangeValueForDistinctDomainValuesCached(
            long rangeNodeId, long domainNodeId, JqValue domainValue,
            long fingerprintId, JqValue fingerprintValue, long groupNodeId,
            int before, int after) {
        WorkExecutionScope scope = workExecutionScope.get();
        if (scope == null || domainValue == null || fingerprintValue == null) {
            return getRangeValueForDistinctDomainValues(
                    rangeNodeId, domainNodeId, domainValue, fingerprintId, fingerprintValue, groupNodeId, before, after);
        }
        DetectionSeriesGroupKey key = new DetectionSeriesGroupKey(
                rangeNodeId, domainNodeId, fingerprintId, groupNodeId);
        return getOrLoadDetectionGroup(key, scope.startCommitCounter())
                .slice(fingerprintValue, domainValue, before, after);
    }

    /**
     * Cache-backed variant of {@link #getRangeValueForDistinctDomainValues(long, long, JqValue, JqValue, long, JqValue, long)}
     * for {@link WorkService}-managed change detection (e.g., checking existing detections
     * within a domain window). Loads all fingerprints for {@code (rangeNodeId, domainNodeId,
     * fingerprintId, groupNodeId)} in a single query with single-flight deduplication and
     * incremental post-commit write-through, avoiding per-fingerprint cold-miss queries.
     */
    public HashedLists<JqValue, GroupRangeValue> getRangeValueForDistinctDomainValuesCached(
            long rangeNodeId, long domainNodeId, JqValue minDomainValue, JqValue maxDomainValue,
            long fingerprintId, JqValue fingerprintValue, long groupNodeId) {
        WorkExecutionScope scope = workExecutionScope.get();
        if (scope == null || minDomainValue == null || maxDomainValue == null || fingerprintValue == null) {
            return getRangeValueForDistinctDomainValues(
                    rangeNodeId, domainNodeId, minDomainValue, maxDomainValue, fingerprintId, fingerprintValue, groupNodeId);
        }
        DetectionSeriesGroupKey key = new DetectionSeriesGroupKey(
                rangeNodeId, domainNodeId, fingerprintId, groupNodeId);
        return getOrLoadDetectionGroup(key, scope.startCommitCounter())
                .sliceRange(fingerprintValue, minDomainValue, maxDomainValue);
    }

    private CachedDetectionGroup getOrLoadDetectionGroup(DetectionSeriesGroupKey key, long scopeStartCommit) {
        CachedDetectionGroup cached = detectionGroupCache.get(key);
        if (cached != null) {
            return cached;
        }

        PendingDetectionGroupLoad existingPending;
        PendingDetectionGroupLoad ownPending = null;
        long invalidationEpochBefore = 0;
        long rInvBefore = 0;
        long dInvBefore = 0;
        long fInvBefore = 0;
        long gInvBefore = 0;
        synchronized (seriesInstallLock) {
            cached = detectionGroupCache.get(key);
            if (cached != null) {
                return cached;
            }
            existingPending = pendingDetectionGroupLoads.get(key);
            if (existingPending == null) {
                ownPending = new PendingDetectionGroupLoad();
                pendingDetectionGroupLoads.put(key, ownPending);
                linkPendingDetectionGroupKeyLocked(key);
                activeSeriesLoads.incrementAndGet();
                invalidationEpochBefore = globalSeriesInvalidationEpoch.get();
                rInvBefore = nodeInvalidationVersionLocked(key.rangeNodeId);
                dInvBefore = nodeInvalidationVersionLocked(key.domainNodeId);
                fInvBefore = nodeInvalidationVersionLocked(key.fingerprintNodeId);
                gInvBefore = nodeInvalidationVersionLocked(key.groupNodeId);
            }
        }

        if (existingPending != null) {
            try {
                return existingPending.future.get(SINGLE_FLIGHT_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                CachedDetectionGroup retry = detectionGroupCache.get(key);
                if (retry != null) {
                    return retry;
                }
                return loadAllFingerprintsSeriesFromDb(key);
            }
        }

        CachedDetectionGroup loaded = null;
        Throwable failure = null;
        try {
            if (!hasAnyValueForNode(key.rangeNodeId)) {
                loaded = new CachedDetectionGroup();
            } else {
                loaded = loadAllFingerprintsSeriesFromDb(key);
            }
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            activeSeriesLoads.decrementAndGet();
            if (loaded != null) {
                boolean canInstall = !db.isSQLite() || globalSeriesCommitCounter.get() == scopeStartCommit;
                synchronized (seriesInstallLock) {
                    if (pendingDetectionGroupLoads.get(key) == ownPending) {
                        pendingDetectionGroupLoads.remove(key);
                        unlinkPendingDetectionGroupKeyLocked(key);
                    }
                    boolean installed = false;
                    if (canInstall
                            && globalSeriesInvalidationEpoch.get() == invalidationEpochBefore
                            && nodeInvalidationVersionLocked(key.rangeNodeId) == rInvBefore
                            && nodeInvalidationVersionLocked(key.domainNodeId) == dInvBefore
                            && nodeInvalidationVersionLocked(key.fingerprintNodeId) == fInvBefore
                            && nodeInvalidationVersionLocked(key.groupNodeId) == gInvBefore
                            && !detectionGroupCache.containsKey(key)) {
                        ownPending.applyBufferedAndBind(loaded, true);
                        detectionGroupCache.put(key, loaded);
                        detectionGroupInsertionOrder.add(key);
                        linkDetectionGroupKeyLocked(key);
                        totalCachedSeriesPoints += loaded.size();
                        evictDetectionGroupsIfOverLimitLocked(key);
                        installed = true;
                    }
                    if (!installed) {
                        ownPending.applyBufferedAndBind(loaded, false);
                    }
                }
                ownPending.future.complete(loaded);
            } else {
                synchronized (seriesInstallLock) {
                    if (pendingDetectionGroupLoads.get(key) == ownPending) {
                        pendingDetectionGroupLoads.remove(key);
                        unlinkPendingDetectionGroupKeyLocked(key);
                    }
                }
                ownPending.future.completeExceptionally(failure != null ? failure : new IllegalStateException("Detection group load failed"));
            }
        }
        return loaded;
    }

    private static JqValue parseRawValueColumn(Object raw) {
        if (raw == null) {
            return JqNull.NULL;
        }
        if (raw instanceof byte[] bytes) {
            return JqValues.parse(bytes);
        }
        return JqValues.parse(raw.toString());
    }

    private static LocalDateTime parseTimestampColumn(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof LocalDateTime ldt) {
            return ldt;
        }
        if (raw instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (raw instanceof Instant inst) {
            return LocalDateTime.ofInstant(inst, ZoneId.systemDefault());
        }
        if (raw instanceof Number num) {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(num.longValue()), ZoneId.systemDefault());
        }
        String s = raw.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        try {
            return java.sql.Timestamp.valueOf(s).toLocalDateTime();
        } catch (IllegalArgumentException e) {
            try {
                return LocalDateTime.parse(s);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    private CachedNoDomainFpGroup getOrLoadNoDomainFpGroup(
            NoDomainFpGroupKey key, NodeEntity groupBy, NodeEntity rangeNode, NodeEntity fpNode,
            long scopeStartCommit) {
        CachedNoDomainFpGroup cached = noDomainFpGroupCache.get(key);
        if (cached != null) {
            return cached;
        }

        PendingNoDomainFpGroupLoad existingPending;
        PendingNoDomainFpGroupLoad ownPending = null;
        long invalidationEpochBefore = 0;
        long rInvBefore = 0;
        long gInvBefore = 0;
        long fInvBefore = 0;
        synchronized (seriesInstallLock) {
            cached = noDomainFpGroupCache.get(key);
            if (cached != null) {
                return cached;
            }
            existingPending = pendingNoDomainFpGroupLoads.get(key);
            if (existingPending == null) {
                ownPending = new PendingNoDomainFpGroupLoad();
                pendingNoDomainFpGroupLoads.put(key, ownPending);
                linkPendingNoDomainFpGroupKeyLocked(key);
                activeSeriesLoads.incrementAndGet();
                invalidationEpochBefore = globalSeriesInvalidationEpoch.get();
                rInvBefore = nodeInvalidationVersionLocked(key.rangeNodeId);
                gInvBefore = nodeInvalidationVersionLocked(key.groupNodeId);
                fInvBefore = nodeInvalidationVersionLocked(key.fingerprintNodeId);
            }
        }

        if (existingPending != null) {
            try {
                return existingPending.future.get(SINGLE_FLIGHT_WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                CachedNoDomainFpGroup retry = noDomainFpGroupCache.get(key);
                if (retry != null) {
                    return retry;
                }
                return loadNoDomainFpGroupFromDb(key, groupBy, rangeNode, fpNode);
            }
        }

        CachedNoDomainFpGroup loaded = null;
        Throwable failure = null;
        try {
            if (!hasAnyValueForNode(key.rangeNodeId)) {
                loaded = new CachedNoDomainFpGroup();
            } else {
                loaded = loadNoDomainFpGroupFromDb(key, groupBy, rangeNode, fpNode);
            }
        } catch (Throwable t) {
            failure = t;
            throw t;
        } finally {
            activeSeriesLoads.decrementAndGet();
            if (loaded != null) {
                boolean canInstall = !db.isSQLite() || globalSeriesCommitCounter.get() == scopeStartCommit;
                synchronized (seriesInstallLock) {
                    if (pendingNoDomainFpGroupLoads.get(key) == ownPending) {
                        pendingNoDomainFpGroupLoads.remove(key);
                        unlinkPendingNoDomainFpGroupKeyLocked(key);
                    }
                    boolean installed = false;
                    if (canInstall
                            && globalSeriesInvalidationEpoch.get() == invalidationEpochBefore
                            && nodeInvalidationVersionLocked(key.rangeNodeId) == rInvBefore
                            && nodeInvalidationVersionLocked(key.groupNodeId) == gInvBefore
                            && nodeInvalidationVersionLocked(key.fingerprintNodeId) == fInvBefore
                            && !noDomainFpGroupCache.containsKey(key)) {
                        ownPending.applyBufferedAndBind(loaded, true);
                        noDomainFpGroupCache.put(key, loaded);
                        noDomainFpGroupInsertionOrder.add(key);
                        linkNoDomainFpGroupKeyLocked(key);
                        totalCachedNoDomainFpPoints += loaded.size();
                        evictNoDomainFpGroupsIfOverLimitLocked(key);
                        installed = true;
                    }
                    if (!installed) {
                        ownPending.applyBufferedAndBind(loaded, false);
                    }
                }
                ownPending.future.complete(loaded);
            } else {
                synchronized (seriesInstallLock) {
                    if (pendingNoDomainFpGroupLoads.get(key) == ownPending) {
                        pendingNoDomainFpGroupLoads.remove(key);
                        unlinkPendingNoDomainFpGroupKeyLocked(key);
                    }
                }
                ownPending.future.completeExceptionally(failure != null ? failure : new IllegalStateException("No-domain fingerprint group load failed"));
            }
        }
        return loaded;
    }

    @SuppressWarnings("unchecked")
    private CachedNoDomainFpGroup loadNoDomainFpGroupFromDb(
            NoDomainFpGroupKey key, NodeEntity groupBy, NodeEntity rangeNode, NodeEntity fpNode) {
        CachedNoDomainFpGroup group = new CachedNoDomainFpGroup();
        // SQLite JDBC does not implement ResultSet.getBlob() for raw BYTEA/BLOB columns in
        // native Object[] queries; cast to TEXT on SQLite while keeping raw BYTEA on PostgreSQL.
        String vfDataExpr = db.isSQLite() ? "CAST(vf.data AS TEXT)" : "vf.data";
        String vrDataExpr = db.isSQLite() ? "CAST(vr.data AS TEXT)" : "vr.data";
        if (groupBy.type() == NodeType.ROOT) {
            boolean rangeIsRoot = rangeNode.type() == NodeType.ROOT || key.rangeNodeId == key.groupNodeId;
            boolean fpIsRoot = fpNode.type() == NodeType.ROOT || key.fingerprintNodeId == key.groupNodeId;
            String vrRoot = rangeIsRoot ? "vr.id" : "vr.root_id";
            String vfRoot = fpIsRoot ? "vf.id" : "vf.root_id";
            String vrNotNull = rangeIsRoot ? "" : " and vr.root_id is not null";
            String sql = ("""
                    select VF_DATA, vr.created_at, vr.id, vr.root_id, VR_DATA
                    from value vr
                    join value vf on VF_ROOT = VR_ROOT and vf.node_id = :fingerprintId
                    where vr.node_id = :rangeNodeId VR_NOT_NULL
                      and vf.data is not null
                    """)
                    .replace("VF_DATA", vfDataExpr)
                    .replace("VR_DATA", vrDataExpr)
                    .replace("VR_ROOT", vrRoot)
                    .replace("VF_ROOT", vfRoot)
                    .replace("VR_NOT_NULL", vrNotNull);
            var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
            query
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("rangeNodeId", key.rangeNodeId)
                    .setParameter("fingerprintId", key.fingerprintNodeId);
            query.getResultStream().forEach(row -> {
                if (row[0] == null) return;
                JqValue fpVal = parseRawValueColumn(row[0]);
                LocalDateTime createdAt = parseTimestampColumn(row[1]);
                long rid = ((Number) row[2]).longValue();
                Long rootId = row[3] != null ? ((Number) row[3]).longValue() : null;
                JqValue rangeData = row[4] != null ? parseRawValueColumn(row[4]) : null;
                group.addIfAbsent(fpVal, createdAt, rid, rootId, rangeData);
            });
            return group;
        }

        boolean directDetectionParent = isDetectionNodeId(key.rangeNodeId);
        Set<Long> allowedRangeAncNodeIds = directDetectionParent ? null : computeAllowedAncestorNodeIds(key.groupNodeId, key.rangeNodeId);
        Set<Long> allowedFpDescNodeIds = computeAllowedDescendantNodeIds(key.groupNodeId, key.fingerprintNodeId);
        String rangeAncFilter = allowedRangeAncNodeIds != null ? " and v.node_id in (:allowedRangeAncNodeIds)" : "";
        String fpDescWhere = key.fingerprintNodeId == key.groupNodeId
                ? "where 1 = 0"
                : (allowedFpDescNodeIds != null ? "where v.node_id in (:allowedFpDescNodeIds)" : "");
        String groupRangesCte = directDetectionParent
                ? """
                with recursive group_ranges(gid, gnid, rid, rcreated) as materialized (
                  select g.id, g.node_id, v.id, v.created_at
                  from value v
                  join value_edge ve on ve.child_id = v.id
                  join value g on g.id = ve.parent_id
                  where v.node_id = :rangeNodeId and g.node_id = :groupNodeId
                ),
                """
                : ("""
                with recursive range_ancestors(vid, nid, rid, rcreated) as (
                  select v.id, v.node_id, v.id, v.created_at
                  from value v where v.node_id = :rangeNodeId
                  union
                  select v.id, v.node_id, a.rid, a.rcreated
                  from value v join value_edge ve on v.id = ve.parent_id join range_ancestors a on a.vid = ve.child_id
                  where a.nid <> :groupNodeId RANGE_ANC_FILTER
                ),
                group_ranges(gid, gnid, rid, rcreated) as materialized (
                  select vid, nid, rid, rcreated from range_ancestors where nid = :groupNodeId
                ),
                """).replace("RANGE_ANC_FILTER", rangeAncFilter);
        String sql = (groupRangesCte + """
                fp_desc(vid, nid, gid) as (
                  select gid, gnid, gid from group_ranges
                  union
                  select v.id, v.node_id, f.gid
                  from value v join value_edge ve on v.id = ve.child_id join fp_desc f on f.vid = ve.parent_id
                  FP_DESC_WHERE
                )
                select VF_DATA, gr.rcreated, gr.rid, vr.root_id, VR_DATA
                from group_ranges gr
                join fp_desc f on f.gid = gr.gid and f.nid = :fingerprintId
                join value vf on vf.id = f.vid and vf.node_id = :fingerprintId
                join value vr on vr.id = gr.rid and vr.node_id = :rangeNodeId
                where vf.data is not null
                """)
                .replace("VF_DATA", vfDataExpr)
                .replace("VR_DATA", vrDataExpr)
                .replace("FP_DESC_WHERE", fpDescWhere);
        var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
        query
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rangeNodeId", key.rangeNodeId)
                .setParameter("fingerprintId", key.fingerprintNodeId)
                .setParameter("groupNodeId", key.groupNodeId);
        if (allowedRangeAncNodeIds != null) {
            query.setParameter("allowedRangeAncNodeIds", allowedRangeAncNodeIds);
        }
        if (key.fingerprintNodeId != key.groupNodeId && allowedFpDescNodeIds != null) {
            query.setParameter("allowedFpDescNodeIds", allowedFpDescNodeIds);
        }
        query.getResultStream().forEach(row -> {
            if (row[0] == null) return;
            JqValue fpVal = parseRawValueColumn(row[0]);
            LocalDateTime createdAt = parseTimestampColumn(row[1]);
            long rid = ((Number) row[2]).longValue();
            Long rootId = row[3] != null ? ((Number) row[3]).longValue() : null;
            JqValue rangeData = row[4] != null ? parseRawValueColumn(row[4]) : null;
            group.addIfAbsent(fpVal, createdAt, rid, rootId, rangeData);
        });
        return group;
    }

    @SuppressWarnings("unchecked")
    private CachedDetectionGroup loadAllFingerprintsSeriesFromDb(DetectionSeriesGroupKey key) {
        // SQLite JDBC does not implement ResultSet.getBlob() for raw BYTEA/BLOB columns in
        // native Object[] queries; cast to TEXT on SQLite while keeping raw BYTEA on PostgreSQL.
        String vfDataExpr = db.isSQLite() ? "CAST(vf.data AS TEXT)" : "vf.data";
        String vdDataExpr = db.isSQLite() ? "CAST(vd.data AS TEXT)" : "vd.data";
        String vrDataExpr = db.isSQLite() ? "CAST(vr.data AS TEXT)" : "vr.data";
        if (isRootNodeId(key.groupNodeId)) {
            boolean rangeIsRoot = key.rangeNodeId == key.groupNodeId;
            boolean domainIsRoot = key.domainNodeId == key.groupNodeId;
            boolean fpIsRoot = key.fingerprintNodeId == key.groupNodeId;
            String vrRoot = rangeIsRoot ? "vr.id" : "vr.root_id";
            String vdRoot = domainIsRoot ? "vd.id" : "vd.root_id";
            String vfRoot = fpIsRoot ? "vf.id" : "vf.root_id";
            String vrNotNull = rangeIsRoot ? "" : " and vr.root_id is not null";
            String sql = ("""
                select VF_DATA as fp_data,
                       VD_DATA as dom_data,
                       VR_ROOT as gid,
                       vd.id as did,
                       vr.id as rid,
                       VR_DATA as range_data
                from value vr
                join value vd on VD_ROOT = VR_ROOT and vd.node_id = :domainNodeId
                join value vf on VF_ROOT = VR_ROOT and vf.node_id = :fingerprintId
                where vr.node_id = :rangeNodeId VR_NOT_NULL
                  and vf.data is not null and vd.data is not null
                """)
                    .replace("VF_DATA", vfDataExpr)
                    .replace("VD_DATA", vdDataExpr)
                    .replace("VR_DATA", vrDataExpr)
                    .replace("VR_ROOT", vrRoot)
                    .replace("VD_ROOT", vdRoot)
                    .replace("VF_ROOT", vfRoot)
                    .replace("VR_NOT_NULL", vrNotNull);
            var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
            query
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("rangeNodeId", key.rangeNodeId)
                    .setParameter("domainNodeId", key.domainNodeId)
                    .setParameter("fingerprintId", key.fingerprintNodeId);
            CachedDetectionGroup group = new CachedDetectionGroup();
            query.getResultStream().forEach(row -> {
                if (row[0] == null || row[1] == null) {
                    return;
                }
                JqValue fpVal = parseRawValueColumn(row[0]);
                JqValue domVal = parseRawValueColumn(row[1]);
                long gid = ((Number) row[2]).longValue();
                long did = ((Number) row[3]).longValue();
                long rid = ((Number) row[4]).longValue();
                JqValue rangeVal = parseRawValueColumn(row[5]);
                group.addIfAbsent(fpVal, domVal, new GroupRangeValue(gid, did, rid, rangeVal));
            });
            return group;
        }
        boolean directDetectionParent = isDetectionNodeId(key.rangeNodeId);
        Set<Long> allowedRangeAncNodeIds = directDetectionParent ? null : computeAllowedAncestorNodeIds(key.groupNodeId, key.rangeNodeId);
        Set<Long> allowedFpDescNodeIds = computeAllowedDescendantNodeIds(key.groupNodeId, key.fingerprintNodeId);
        Set<Long> allowedDomainDescNodeIds = computeAllowedDescendantNodeIds(key.groupNodeId, key.domainNodeId);

        String rangeAncFilter = allowedRangeAncNodeIds != null ? " and v.node_id in (:allowedRangeAncNodeIds)" : "";
        String fpDescWhere = key.fingerprintNodeId == key.groupNodeId
                ? "where 1 = 0"
                : (allowedFpDescNodeIds != null ? "where v.node_id in (:allowedFpDescNodeIds)" : "");
        String domainDescWhere = key.domainNodeId == key.groupNodeId
                ? "where 1 = 0"
                : (allowedDomainDescNodeIds != null ? "where v.node_id in (:allowedDomainDescNodeIds)" : "");

        // Detection values (rd/ft/ed/sd) store their groupBy value as a direct value_edge parent,
        // avoiding a 16-node-ID recursive range_ancestors walk across the full value table.
        String groupRangesCte = directDetectionParent
                ? """
            with recursive group_ranges(gid, gnid, rid) as materialized (
              select g.id, g.node_id, v.id
              from value v
              join value_edge ve on ve.child_id = v.id
              join value g on g.id = ve.parent_id
              where v.node_id = :rangeNodeId and g.node_id = :groupNodeId
            ),
            """
                : ("""
            with recursive range_ancestors(vid, nid, rid) as (
              select v.id, v.node_id, v.id
              from value v where v.node_id = :rangeNodeId
              union
              select v.id, v.node_id, a.rid
              from value v join value_edge ve on v.id = ve.parent_id join range_ancestors a on a.vid = ve.child_id
              where a.nid <> :groupNodeId RANGE_ANC_FILTER
            ),
            group_ranges(gid, gnid, rid) as materialized (
              select vid, nid, rid from range_ancestors where nid = :groupNodeId
            ),
            """).replace("RANGE_ANC_FILTER", rangeAncFilter);

        String sql = (groupRangesCte + """
            fp_desc(vid, nid, gid) as (
              select gid, gnid, gid from group_ranges
              union
              select v.id, v.node_id, f.gid
              from value v join value_edge ve on v.id = ve.child_id join fp_desc f on f.vid = ve.parent_id
              FP_DESC_WHERE
            ),
            domain_desc(vid, nid, gid) as (
              select gid, gnid, gid from group_ranges
              union
              select v.id, v.node_id, d.gid
              from value v join value_edge ve on v.id = ve.child_id join domain_desc d on d.vid = ve.parent_id
              DOMAIN_DESC_WHERE
            )
            select VF_DATA as fp_data,
                   VD_DATA as dom_data,
                   gr.gid,
                   d.vid as did,
                   gr.rid,
                   VR_DATA as range_data
            from group_ranges gr
            join fp_desc f on f.gid = gr.gid and f.nid = :fingerprintId
            join value vf on vf.id = f.vid and vf.node_id = :fingerprintId
            join domain_desc d on d.gid = gr.gid and d.nid = :domainNodeId
            join value vd on vd.id = d.vid and vd.node_id = :domainNodeId
            join value vr on vr.id = gr.rid and vr.node_id = :rangeNodeId
            where vf.data is not null and vd.data is not null
            """)
                .replace("VF_DATA", vfDataExpr)
                .replace("VD_DATA", vdDataExpr)
                .replace("VR_DATA", vrDataExpr)
                .replace("FP_DESC_WHERE", fpDescWhere)
                .replace("DOMAIN_DESC_WHERE", domainDescWhere);

        var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
        query
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rangeNodeId", key.rangeNodeId)
                .setParameter("domainNodeId", key.domainNodeId)
                .setParameter("fingerprintId", key.fingerprintNodeId)
                .setParameter("groupNodeId", key.groupNodeId);
        if (allowedRangeAncNodeIds != null) {
            query.setParameter("allowedRangeAncNodeIds", allowedRangeAncNodeIds);
        }
        if (key.fingerprintNodeId != key.groupNodeId && allowedFpDescNodeIds != null) {
            query.setParameter("allowedFpDescNodeIds", allowedFpDescNodeIds);
        }
        if (key.domainNodeId != key.groupNodeId && allowedDomainDescNodeIds != null) {
            query.setParameter("allowedDomainDescNodeIds", allowedDomainDescNodeIds);
        }

        CachedDetectionGroup group = new CachedDetectionGroup();
        query.getResultStream().forEach(row -> {
            if (row[0] == null || row[1] == null) {
                return;
            }
            JqValue fpVal = parseRawValueColumn(row[0]);
            JqValue domVal = parseRawValueColumn(row[1]);
            long gid = ((Number) row[2]).longValue();
            long did = ((Number) row[3]).longValue();
            long rid = ((Number) row[4]).longValue();
            JqValue rangeVal = parseRawValueColumn(row[5]);
            group.addIfAbsent(fpVal, domVal, new GroupRangeValue(gid, did, rid, rangeVal));
        });
        return group;
    }

    private record DomainSeriesQueryPlan(
            String cteSql,
            boolean rootDirect,
            boolean rangeFirst,
            Set<Long> allowedRangeAncNodeIds,
            Set<Long> allowedFpDescNodeIds,
            Set<Long> allowedDomainDescNodeIds,
            Set<Long> allowedFpAncNodeIds,
            Set<Long> allowedDescNodeIds
    ) {}

    private DomainSeriesQueryPlan buildDomainGroupedSeriesPlan(
            long rangeNodeId, long domainNodeId, long fingerprintId, long groupNodeId) {
        return buildDomainGroupedSeriesPlan(rangeNodeId, domainNodeId, fingerprintId, groupNodeId, false);
    }

    private DomainSeriesQueryPlan buildDomainGroupedSeriesPlan(
            long rangeNodeId, long domainNodeId, long fingerprintId, long groupNodeId, boolean preferRangeFirst) {
        if (isRootNodeId(groupNodeId)) {
            boolean rangeIsRoot = rangeNodeId == groupNodeId;
            boolean domainIsRoot = domainNodeId == groupNodeId;
            boolean fpIsRoot = fingerprintId == groupNodeId;
            String vrRoot = rangeIsRoot ? "vr.id" : "vr.root_id";
            String vdRoot = domainIsRoot ? "vd.id" : "vd.root_id";
            String vfRoot = fpIsRoot ? "vf.id" : "vf.root_id";
            String vfNotNull = fpIsRoot ? "" : " and vf.root_id is not null";
            String cteSql = ("""
                with matched_roots(gid) as materialized (
                  select distinct VF_ROOT
                  from value vf
                  where vf.node_id = :fingerprintId and vf.data = :fingerprintValue VF_NOT_NULL
                ),
                domain_grouped(domain, data) as materialized (
                  select /*START_SORTABLE_DATA*/ convert_from(vd.data,'UTF-8')::jsonb /*END_SORTABLE_DATA*/ as domain,
                         jsonb_agg(jsonb_build_object('gid', mr.gid, 'did', vd.id, 'rid', vr.id, 'r', /*START_RANGE_DATA*/ convert_from(vr.data,'UTF-8')::jsonb /*END_RANGE_DATA*/))
                  from matched_roots mr
                  join value vd on VD_ROOT = mr.gid and vd.node_id = :domainNodeId
                  join value vr on VR_ROOT = mr.gid and vr.node_id = :rangeNodeId
                  where vd.data is not null
                  group by 1
                )
                """)
                    .replace("VR_ROOT", vrRoot)
                    .replace("VD_ROOT", vdRoot)
                    .replace("VF_ROOT", vfRoot)
                    .replace("VF_NOT_NULL", vfNotNull);
            return new DomainSeriesQueryPlan(cteSql, true, false, null, null, null, null, null);
        }
        Set<Long> allowedFpAncNodeIds = computeAllowedAncestorNodeIds(groupNodeId, fingerprintId);
        Set<Long> allowedRangeAncNodeIds = computeAllowedAncestorNodeIds(groupNodeId, rangeNodeId);
        // When the range node has strictly fewer ancestor node types to groupNodeId than the
        // fingerprint node (e.g. multi-schema combiner trees above fingerprint where each run's
        // datasets all share a run-level fingerprint while each RD range node only exists on a
        // subset of datasets), or when preferRangeFirst is set for sparse detection nodes,
        // start from rangeNodeId -> groupNodeId before verifying fingerprint.
        if (allowedRangeAncNodeIds != null
                && (preferRangeFirst
                        || (allowedFpAncNodeIds != null && allowedRangeAncNodeIds.size() < allowedFpAncNodeIds.size()))) {
            Set<Long> allowedFpDescNodeIds = computeAllowedDescendantNodeIds(groupNodeId, fingerprintId);
            Set<Long> allowedDomainDescNodeIds = computeAllowedDescendantNodeIds(groupNodeId, domainNodeId);
            String rangeAncFilter = " and v.node_id in (:allowedRangeAncNodeIds)";
            String fpDescWhere = fingerprintId == groupNodeId
                    ? "where 1 = 0"
                    : (allowedFpDescNodeIds != null ? "where v.node_id in (:allowedFpDescNodeIds)" : "");
            String domainDescWhere = domainNodeId == groupNodeId
                    ? "where 1 = 0"
                    : (allowedDomainDescNodeIds != null ? "where v.node_id in (:allowedDomainDescNodeIds)" : "");
            String cteSql = ("""
                with recursive range_ancestors(vid, nid, rid) as (
                  select v.id, v.node_id, v.id
                  from value v where v.node_id = :rangeNodeId
                  union
                  select v.id, v.node_id, a.rid
                  from value v join value_edge ve on v.id = ve.parent_id join range_ancestors a on a.vid = ve.child_id
                  where a.nid <> :groupNodeId RANGE_ANC_FILTER
                ),
                group_ranges(gid, gnid, rid) as materialized (
                  select vid, nid, rid from range_ancestors where nid = :groupNodeId
                ),
                fp_desc(vid, nid, gid) as (
                  select gid, gnid, gid from group_ranges
                  union
                  select v.id, v.node_id, f.gid
                  from value v join value_edge ve on v.id = ve.child_id join fp_desc f on f.vid = ve.parent_id
                  FP_DESC_WHERE
                ),
                matched_groups(gid, gnid) as materialized (
                  select distinct gr.gid, gr.gnid
                  from group_ranges gr
                  where exists (
                    select 1 from fp_desc f join value vf on vf.id = f.vid and vf.node_id = :fingerprintId
                    where f.gid = gr.gid and f.nid = :fingerprintId and vf.data = :fingerprintValue
                  )
                ),
                domain_desc(vid, nid, gid) as (
                  select gid, gnid, gid from matched_groups
                  union
                  select v.id, v.node_id, d.gid
                  from value v join value_edge ve on v.id = ve.child_id join domain_desc d on d.vid = ve.parent_id
                  DOMAIN_DESC_WHERE
                ),
                domain_grouped(domain, data) as materialized (
                  select /*START_SORTABLE_DATA*/ convert_from(vd.data,'UTF-8')::jsonb /*END_SORTABLE_DATA*/ as domain,
                         jsonb_agg(jsonb_build_object('gid',d.gid,'did',d.vid,'rid',gr.rid,'r',/*START_RANGE_DATA*/ convert_from(vr.data,'UTF-8')::jsonb /*END_RANGE_DATA*/))
                  from domain_desc d
                  join group_ranges gr on gr.gid = d.gid
                  join value vd on vd.id = d.vid and vd.node_id = :domainNodeId
                  join value vr on vr.id = gr.rid and vr.node_id = :rangeNodeId
                  where d.nid = :domainNodeId and vd.data is not null
                  group by 1
                )
                """)
                    .replace("RANGE_ANC_FILTER", rangeAncFilter)
                    .replace("FP_DESC_WHERE", fpDescWhere)
                    .replace("DOMAIN_DESC_WHERE", domainDescWhere);
            return new DomainSeriesQueryPlan(cteSql, false, true,
                    allowedRangeAncNodeIds, allowedFpDescNodeIds, allowedDomainDescNodeIds, null, null);
        }

        Set<Long> allowedDescNodeIds = computeAllowedDescendantNodeIds(groupNodeId, domainNodeId, rangeNodeId);
        String ancFilter = allowedFpAncNodeIds != null ? " and v.node_id in (:allowedAncNodeIds)" : "";
        String descWhere = allowedDescNodeIds != null
                ? "where v.node_id in (:allowedDescNodeIds)"
                : "where r.nid <> :domainNodeId -- not sure about this where clause, might need to remove it";
        String cteSql = ("""
            with recursive fingerprint_ancestors(vid,nid) as (
            select v.id as vid, v.node_id as nid
            from value v where v.node_id = :fingerprintId and v.data = :fingerprintValue
            union
            select v.id as vid, v.node_id as nid
            from value v join value_edge ve on v.id = ve.parent_id join fingerprint_ancestors a on a.vid = ve.child_id
            where a.nid <> :groupNodeId ANC_FILTER
            ),
            descendant(vid,nid,gid) as (
              select fa.vid,fa.nid,fa.vid from fingerprint_ancestors fa where fa.nid = :groupNodeId
              union
              select v.id,v.node_id,r.gid
              from value v join value_edge ve on v.id = ve.child_id join descendant r on r.vid = ve.parent_id
              DESC_WHERE
            ),
            domain_grouped (domain,data) as materialized (
             select /*START_SORTABLE_DATA*/ convert_from(vd.data,'UTF-8')::jsonb /*END_SORTABLE_DATA*/ as domain,
                    jsonb_agg(jsonb_build_object('gid',d.gid,'did',d.vid,'rid',r.vid,'r',/*START_RANGE_DATA*/ convert_from(vr.data,'UTF-8')::jsonb /*END_RANGE_DATA*/))
             from descendant d
             join descendant r on d.gid = r.gid and d.nid = :domainNodeId and r.nid = :rangeNodeId
             join value vd on vd.id = d.vid and vd.node_id = :domainNodeId
             join value vr on vr.id = r.vid and vr.node_id = :rangeNodeId
             where vd.data is not null
             group by 1
            )
            """).replace("ANC_FILTER", ancFilter).replace("DESC_WHERE", descWhere);
        return new DomainSeriesQueryPlan(cteSql, false, false,
                null, null, null, allowedFpAncNodeIds, allowedDescNodeIds);
    }

    private String adaptDomainSeriesSqlForSqlite(String sql) {
        sql = sql.replace("where domain > convert_from(:domainValue,'UTF-8')::jsonb",
                "where json_extract(domain, '$') > json_extract(cast(:domainValue as text), '$')");
        sql = sql.replace("where domain <= convert_from(:domainValue,'UTF-8')::jsonb",
                "where json_extract(domain, '$') <= json_extract(cast(:domainValue as text), '$')");
        sql = sql.replace("convert_from(","json(cast(").replace(", 'UTF-8')::jsonb"," as text))").replace(",'UTF-8')::jsonb"," as text))");
        sql = sql.replace("jsonb_agg","json_group_array");
        sql = sql.replace("jsonb_build_object","jsonb_object");
        sql = sql.replace("jsonb_typeof","json_type");
        int startIdx = sql.indexOf("START_SORTABLE_DATA*/ ")+"START_SORTABLE_DATA*/ ".length();
        int endIdx = sql.indexOf("/*END_SORTABLE_DATA");
        sql = sql.substring(0,startIdx)+" case when json_type(json(cast(vd.data as text))) in ('integer','real') then json(cast(vd.data as text))+0 else json(cast(vd.data as text)) end "+sql.substring(endIdx);
        int rStartIdx = sql.indexOf("START_RANGE_DATA*/ ")+"START_RANGE_DATA*/ ".length();
        int rEndIdx = sql.indexOf("/*END_RANGE_DATA");
        sql = sql.substring(0,rStartIdx)+" json(cast(vr.data as text)) "+sql.substring(rEndIdx);
        return sql;
    }

    private void bindDomainSeriesPlanParameters(
            NativeQuery<Object[]> query, DomainSeriesQueryPlan plan,
            long rangeNodeId, long domainNodeId, long fingerprintId, byte[] fpBytes, long groupNodeId) {
        query
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rangeNodeId", rangeNodeId)
                .setParameter("domainNodeId", domainNodeId)
                .setParameter("fingerprintId", fingerprintId)
                .setParameter("fingerprintValue", fpBytes);
        if (plan.rootDirect()) {
            return;
        }
        query.setParameter("groupNodeId", groupNodeId);
        if (plan.rangeFirst()) {
            query.setParameter("allowedRangeAncNodeIds", plan.allowedRangeAncNodeIds());
            if (fingerprintId != groupNodeId && plan.allowedFpDescNodeIds() != null) {
                query.setParameter("allowedFpDescNodeIds", plan.allowedFpDescNodeIds());
            }
            if (domainNodeId != groupNodeId && plan.allowedDomainDescNodeIds() != null) {
                query.setParameter("allowedDomainDescNodeIds", plan.allowedDomainDescNodeIds());
            }
        } else {
            if (plan.allowedFpAncNodeIds() != null) {
                query.setParameter("allowedAncNodeIds", plan.allowedFpAncNodeIds());
            }
            if (plan.allowedDescNodeIds() != null) {
                query.setParameter("allowedDescNodeIds", plan.allowedDescNodeIds());
            }
        }
    }

    /**
     * get the previous count domain valueIds closest to maxDomainValue and the associated range valueIds along with the groupBy valueId.
     * @param rangeNodeId
     * @param domainNodeId
     * @param domainValue
     * @param fingerprintId
     * @param fingerprintValue
     * @param groupNodeId
     * @param before
     * @param after
     * @return
     */
    @SuppressWarnings("unchecked")
    public HashedLists<JqValue,GroupRangeValue> getRangeValueForDistinctDomainValues(long rangeNodeId, long domainNodeId, JqValue domainValue, long fingerprintId, JqValue fingerprintValue, long groupNodeId, int before, int after){
        HashedLists<JqValue,GroupRangeValue> rtrn = new HashedLists<>();
        byte[] fpBytes = JqValues.serializeToBytes(fingerprintValue);
        DomainSeriesQueryPlan plan = buildDomainGroupedSeriesPlan(rangeNodeId, domainNodeId, fingerprintId, groupNodeId);
        String sql = plan.cteSql() + """
            ,
            after as (
            select domain,data from domain_grouped where domain > convert_from(:domainValue,'UTF-8')::jsonb order by domain asc limit :after
            ),
            before as (
            select domain,data from domain_grouped where domain <= convert_from(:domainValue,'UTF-8')::jsonb order by domain desc limit :before
            ) select * from before union all select * from after order by domain asc
            """;
        if(db.isSQLite()){
            sql = adaptDomainSeriesSqlForSqlite(sql);
        }
        var query = (NativeQuery<Object[]>) em.createNativeQuery(sql);
        bindDomainSeriesPlanParameters(query, plan, rangeNodeId, domainNodeId, fingerprintId, fpBytes, groupNodeId);
        query
                .setParameter("domainValue", JqValues.serializeToBytes(domainValue))
                .setParameter("before", before+1)
                .setParameter("after", after);

        query.getResultStream().forEach(ary->{
            JqValue key = JqValues.parse(ary[0].toString());
            JqValue datum = JqValues.parse(ary[1].toString());
            datum.asList().forEach(entry->{
                long groupId = entry.getField("gid").longValue();
                //List<Long> domainIds = entry.getField("domainId").asList().stream().mapToLong(JqValue::longValue).boxed().toList();
                long domainId = entry.getField("did").longValue();
                //List<Long> rangeIds = entry.getField("rangeId").asList().stream().mapToLong(JqValue::longValue).boxed().toList();
                long rangeId = entry.getField("rid").longValue();
                JqValue value = entry.getField("r");
                rtrn.put(key,new GroupRangeValue(groupId,domainId,rangeId,value));
            });
        });
        return rtrn;
    }
    /**
     * Finds all the values from rangeNode under groupBy where there is also a value under groupBy that matches fingerprint and optionally sorted by domainNode (also a descendant of groupBy) around a starting / ending value domainValue optionally with ancestorValue as an ancestor of the range values.
     *
     * @param rangeNode
     * @param groupBy
     * @param fingerprint
     * @param domainNode
     * @param domainValue
     * @param ancestorValue
     * @param limit
     * @param offset
     * @param preceedingValues
     * @return
     */
    @Transactional
    public List<ValueEntity> findMatchingFingerprint(NodeEntity rangeNode, NodeEntity groupBy, ValueEntity fingerprint, NodeEntity domainNode, ValueEntity domainValue, ValueEntity ancestorValue,int limit,int offset,boolean preceedingValues){

        assert rangeNode!=null && groupBy!=null && fingerprint!=null;
        // Fast path 1: write-through single-flight in-memory cache for Work-scoped
        // no-domain queries (handles both groupBy=root and groupBy=dataset without
        // repeated recursive CTEs or EAGER sources cascades on evicted ancestors).
        if (domainNode == null && domainValue == null && ancestorValue == null
                && fingerprint.data != null
                && rangeNode.id != null && groupBy.id != null
                && fingerprint.node != null && fingerprint.node.id != null) {
            WorkExecutionScope scope = workExecutionScope.get();
            if (scope != null) {
                NoDomainFpGroupKey key = new NoDomainFpGroupKey(rangeNode.id, groupBy.id, fingerprint.node.id);
                List<OrderedValueEntry> entries = getOrLoadNoDomainFpGroup(
                        key, groupBy, rangeNode, fingerprint.node, scope.startCommitCounter())
                        .sliceEntries(fingerprint.data, limit, offset, preceedingValues);
                if (entries.isEmpty()) {
                    return List.of();
                }
                List<ValueEntity> rtrn = new ArrayList<>(entries.size());
                for (OrderedValueEntry e : entries) {
                    ValueEntity v = new ValueEntity();
                    v.id = e.id();
                    v.node = rangeNode;
                    v.rootId = e.rootId();
                    v.data = e.data();
                    rtrn.add(v);
                }
                return rtrn;
            }
        }

        byte[] fpBytes = JqValues.serializeToBytes(fingerprint.data);
        boolean ancestorIsRoot = ancestorValue != null && isRootValue(ancestorValue);
        boolean fpIsRoot = fingerprint.node != null && (fingerprint.node.type() == NodeType.ROOT || fingerprint.node.id.equals(groupBy.id));
        // Fast path 2: when groupBy is RootNode, eliminate ancestor/sorter/descendant
        // recursive CTEs via direct indexed joins on value.root_id.
        if (groupBy.type() == NodeType.ROOT && (ancestorValue == null || (ancestorIsRoot && !fpIsRoot))) {
            boolean rangeIsRoot = rangeNode.type() == NodeType.ROOT || rangeNode.id.equals(groupBy.id);
            String vrRoot = rangeIsRoot ? "vr.id" : "vr.root_id";
            String vfRoot = fpIsRoot ? "vf.id" : "vf.root_id";
            String vrNotNull = rangeIsRoot ? "" : " and vr.root_id is not null";
            String ancFilterSql = ancestorIsRoot ? " and " + vrRoot + " = :ancestorValueId" : "";
            String sql;
            if (domainValue != null || domainNode != null) {
                NodeEntity sortNode = domainValue != null ? domainValue.node : domainNode;
                boolean sortIsRoot = sortNode.type() == NodeType.ROOT || sortNode.id.equals(groupBy.id);
                String vsRoot = sortIsRoot ? "vs.id" : "vs.root_id";
                String vsNotNull = sortIsRoot ? "" : " and vs.root_id is not null";
                String domainValueComp = switch (db.kind()) {
                    case SQLITE -> " and json_extract(CAST(vs.data AS TEXT), '$') GTLT json_extract(CAST(:domain AS TEXT), '$')";
                    case POSTGRESQL -> " and convert_from(vs.data, 'UTF-8')::jsonb GTLT convert_from(:domain, 'UTF-8')::jsonb";
                };
                String dataToSortable = switch (db.kind()) {
                    case POSTGRESQL -> "convert_from(vs.data, 'UTF-8')::jsonb";
                    case SQLITE -> "json_extract(CAST(vs.data AS TEXT), '$')";
                };
                sql = ("""
                        with sorter(root_id, sortable) as (
                            select distinct VS_ROOT, DATA_TO_SORTABLE
                            from value vs
                            where vs.node_id = :sortId VS_NOT_NULL DOMAIN_VALUE_COMP
                        )
                        select vr.id
                        from value vr
                        join sorter s on s.root_id = VR_ROOT
                        where vr.node_id = :sourceId VR_NOT_NULL ANC_ROOT_FILTER
                          and exists (
                              select 1 from value vf
                              where vf.node_id = :nodeId
                                and vf.data = :fingerprint
                                and VF_ROOT = VR_ROOT
                          )
                        order by s.sortable ORDER_DIRECTION, vr.created_at ORDER_DIRECTION, vr.id ORDER_DIRECTION
                        """)
                        .replace("VS_ROOT", vsRoot)
                        .replace("VS_NOT_NULL", vsNotNull)
                        .replace("DATA_TO_SORTABLE", dataToSortable)
                        .replace("DOMAIN_VALUE_COMP", domainValue != null ? domainValueComp : "")
                        .replace("VR_ROOT", vrRoot)
                        .replace("VR_NOT_NULL", vrNotNull)
                        .replace("VF_ROOT", vfRoot)
                        .replace("ANC_ROOT_FILTER", ancFilterSql);
            } else {
                sql = ("""
                        select vr.id
                        from value vr
                        where vr.node_id = :sourceId VR_NOT_NULL ANC_ROOT_FILTER
                          and exists (
                              select 1 from value vf
                              where vf.node_id = :nodeId
                                and vf.data = :fingerprint
                                and VF_ROOT = VR_ROOT
                          )
                        order by vr.created_at ORDER_DIRECTION, vr.id ORDER_DIRECTION
                        """)
                        .replace("VR_ROOT", vrRoot)
                        .replace("VR_NOT_NULL", vrNotNull)
                        .replace("VF_ROOT", vfRoot)
                        .replace("ANC_ROOT_FILTER", ancFilterSql);
            }
            sql = sql
                    .replace("GTLT", preceedingValues ? "<=" : ">=")
                    .replace("ORDER_DIRECTION", preceedingValues ? "desc" : "asc");
            if (offset > 0) {
                sql += " offset :offset";
            }
            if (limit > 0) {
                sql += " limit :limit";
            }
            @SuppressWarnings("unchecked")
            var query = (NativeQuery<Number>) em.createNativeQuery(sql);
            query
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("nodeId", fingerprint.node.id)
                    .setParameter("fingerprint", fpBytes)
                    .setParameter("sourceId", rangeNode.id);
            if (ancestorIsRoot) {
                query.setParameter("ancestorValueId", ancestorValue.id);
            }
            if (domainValue != null) {
                query
                        .setParameter("sortId", domainValue.node.id)
                        .setParameter("domain", JqValues.serializeToBytes(domainValue.data));
            } else if (domainNode != null) {
                query.setParameter("sortId", domainNode.id);
            }
            if (offset > 0) {
                query.setParameter("offset", offset);
            }
            if (limit > 0) {
                query.setParameter("limit", limit);
            }
            List<Long> orderedIds = query.getResultList().stream()
                    .map(Number::longValue).toList();
            if (orderedIds.isEmpty()) {
                return List.of();
            }
            Session session = em.unwrap(Session.class);
            Map<Long, ValueEntity> byId = new HashMap<>(orderedIds.size() * 2);
            for (ValueEntity ve : session.findMultiple(ValueEntity.class, orderedIds)) {
                if (ve != null) {
                    byId.put(ve.getId(), ve);
                }
            }
            List<ValueEntity> rtrn = new ArrayList<>(orderedIds.size());
            for (Long id : orderedIds) {
                ValueEntity ve = byId.get(id);
                if (ve != null) rtrn.add(ve);
            }
            if (preceedingValues) {
                rtrn = rtrn.reversed();
            }
            return rtrn;
        }

        Set<Long> allowedAncNodeIds = computeAllowedAncestorNodeIds(groupBy.id, fingerprint.node.id);
        Set<Long> allowedDescNodeIds = computeAllowedDescendantNodeIds(groupBy.id, rangeNode.id);
        Long sortNodeId = domainValue != null ? domainValue.node.id : (domainNode != null ? domainNode.id : null);
        Set<Long> allowedSortAncNodeIds = sortNodeId != null ? computeAllowedAncestorNodeIds(groupBy.id, sortNodeId) : null;

        String ancFilter = allowedAncNodeIds != null ? " and v.node_id in (:allowedAncNodeIds)" : "";
        String sortAncFilter = allowedSortAncNodeIds != null ? " and v.node_id in (:allowedSortAncNodeIds)" : "";
        String descWhere = allowedDescNodeIds != null ? " where v.node_id in (:allowedDescNodeIds)" : "";

        boolean needAncestorCte = ancestorValue != null && !ancestorIsRoot;
        String sql = "";
        if(needAncestorCte){
            sql +=
                """
                with recursive valueDescendants(vid) as (
                    select ve.child_id as vid from value_edge ve where ve.parent_id = :ancestorValueId
                    union
                    select ve.child_id as vid from value_edge ve join valueDescendants vd on vd.vid = ve.parent_id
                ),
                """;
        }
        String valueAncestorCriteria = ancestorValue == null
                ? ""
                : (ancestorIsRoot
                        ? " and v.root_id = :ancestorValueId"
                        : " and exists ( select 1 from valueDescendants where vid = v.id)");
        // BYTEA equality — fingerprints are built deterministically by the same
        // code path, so byte-level equality matches semantic equality
        sql = sql +
                    """
                    ANCESTOR_PREFIX ancestor(vid, nid) as (
                        select v.id as vid, v.node_id as nid
                            from value v where v.node_id = :nodeId and v.data = :fingerprint VALUE_ANCESTOR_CRITERIA
                        union
                        select v.id as vid, v.node_id as nid
                            from value v join value_edge ve on v.id = ve.parent_id join ancestor a on a.vid = ve.child_id
                            where a.nid <> :groupById ANC_FILTER
                    ),
                    """;
        sql = sql
                .replace("ANCESTOR_PREFIX", needAncestorCte ? "" : "with recursive")
                .replace("VALUE_ANCESTOR_CRITERIA", valueAncestorCriteria)
                .replace("ANC_FILTER", ancFilter);

        if(domainValue!=null || domainNode!=null) { //we have a sortable domain value
            // Domain comparison and sorting need JSON-aware semantics.
            // PostgreSQL: convert BYTEA back to jsonb for native JSON comparison.
            // SQLite: use json_extract to preserve numeric types — plain CAST to TEXT
            // would compare lexicographically ("10" < "2") instead of numerically (2 < 10).
            String domainValueComp = switch (db.kind()){
                case SQLITE-> "and json_extract(CAST(v.data AS TEXT), '$') GTLT json_extract(CAST(:domain AS TEXT), '$')";
                case POSTGRESQL-> "and convert_from(v.data, 'UTF-8')::jsonb GTLT convert_from(:domain, 'UTF-8')::jsonb";
            };
            // Convert BYTEA data to a sortable type for domain ordering.
            // BYTEA sorts lexicographically which is meaningless for JSON values.
            // SQLite: json_extract preserves native JSON types (integer, real, text)
            // so ORDER BY uses numeric comparison for numbers.
            String dataToSortable = switch (db.kind()) {
                case POSTGRESQL -> "convert_from(v.data, 'UTF-8')::jsonb";
                case SQLITE     -> "json_extract(CAST(v.data AS TEXT), '$')";
            };
            sql += ("""
                        sorter(vid,nid,sortable) as (
                            select v.id as vid, v.node_id as nid, DATA_TO_SORTABLE as sortable
                                from value v where v.node_id = :sortId DOMAIN_VALUE_COMP
                            union
                            select v.id as vid, v.node_id as nid, s.sortable as sortable
                                from value v join value_edge ve on v.id = ve.parent_id join sorter s on s.vid = ve.child_id
                                where s.nid <> :groupById SORT_ANC_FILTER
                        ),
                        descendant(vid,sortable) as (
                           select v.id as vid, s.sortable as sortable
                             from value v join sorter s on v.id = s.vid join ancestor a on v.id = a.vid
                             where v.node_id = :groupById --limit descendants to values from the grouping node
                           union
                           select v.id as vid, d.sortable as sortable
                                 from value v join value_edge ve on v.id = ve.child_id join descendant d on d.vid = ve.parent_id DESC_WHERE
                        )
                        select v.id from value v join descendant d on v.id=d.vid
                            where v.node_id=:sourceId order by sortable ORDER_DIRECTION, created_at ORDER_DIRECTION, v.id ORDER_DIRECTION
                        """)
                    .replace("DATA_TO_SORTABLE", dataToSortable)
                    .replace("SORT_ANC_FILTER", sortAncFilter)
                    .replace("DESC_WHERE", descWhere);
            sql = sql.replace("DOMAIN_VALUE_COMP",domainValue != null ? domainValueComp : "");
        }else{
            // sorting by created_at and id (which follows insertion order) to break ties and keep the window deterministic
            // created_at is only microsecond precision and every value of an upload is persisted in one transaction, so ties are common
            // No domain sorting — order by created_at. Both dialects share the same SQL.
            sql+= ("""
                        descendant(vid) as (
                           select v.id as vid
                             from value v join ancestor a on v.id = a.vid
                             where v.node_id = :groupById --limit descendants to values from the grouping node
                           union
                           select v.id as vid
                                 from value v join value_edge ve on v.id = ve.child_id join descendant d on d.vid = ve.parent_id DESC_WHERE
                        )
                        select v.id from value v join descendant d on v.id=d.vid
                            where v.node_id=:sourceId order by created_at ORDER_DIRECTION, v.id ORDER_DIRECTION
                        """).replace("DESC_WHERE", descWhere);
        }
        sql = sql
                .replace("GTLT", preceedingValues ? "<=" : ">=")
                .replace("ORDER_DIRECTION", preceedingValues ? "desc" : "asc");
        if(offset > 0){
            sql+=" offset :offset";
        }
        if(limit > 0){
            sql+=" limit :limit";
        }
        // Query IDs only (skip data column transfer), then load entities via
        // findMultiple() which hits the 2LC. This avoids re-fetching the full
        // JSONB/BYTEA data for values already cached from prior processing.
        @SuppressWarnings("unchecked")
        var query = (NativeQuery<Number>) em.createNativeQuery(sql);
        query
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("nodeId", fingerprint.node.id)
                .setParameter("fingerprint", fpBytes)
                .setParameter("sourceId", rangeNode.id)
                .setParameter("groupById",groupBy.id);
        if (allowedAncNodeIds != null) {
            query.setParameter("allowedAncNodeIds", allowedAncNodeIds);
        }
        if (allowedSortAncNodeIds != null) {
            query.setParameter("allowedSortAncNodeIds", allowedSortAncNodeIds);
        }
        if (allowedDescNodeIds != null) {
            query.setParameter("allowedDescNodeIds", allowedDescNodeIds);
        }
        if(ancestorValue!=null){
            query.setParameter("ancestorValueId",ancestorValue.id);
        }
        if(domainValue!=null){
            query
                .setParameter("sortId",domainValue.node.id)
                .setParameter("domain",JqValues.serializeToBytes(domainValue.data));
        }else if (domainNode!=null){
            query.setParameter("sortId",domainNode.id);
        }
        if(offset > 0){
            query.setParameter("offset",offset);
        }
        if(limit > 0){
            query.setParameter("limit",limit);
        }
        List<Long> orderedIds = query.getResultList().stream()
                .map(Number::longValue).toList();
        if (orderedIds.isEmpty()) {
            return List.of();
        }
        // Load entities from 2LC (cache hit) or DB (cache miss, batched)
        Session session = em.unwrap(Session.class);
        Map<Long, ValueEntity> byId = new HashMap<>();
        for (ValueEntity ve : session.findMultiple(ValueEntity.class, orderedIds)) {
            byId.put(ve.getId(), ve);
        }
        // Preserve the SQL ordering (findMultiple does not guarantee order)
        List<ValueEntity> rtrn = new ArrayList<>(orderedIds.size());
        for (Long id : orderedIds) {
            ValueEntity ve = byId.get(id);
            if (ve != null) rtrn.add(ve);
        }
        if(preceedingValues){
            rtrn = rtrn.reversed();
        }
        return rtrn;
    }

    @SuppressWarnings("unchecked")
    public List<ValueEntity> getAncestor(ValueEntity value, NodeEntity node){
        if (value == null || value.id == null || node == null || node.id == null) {
            return List.of();
        }
        if (value.node != null && node.id.equals(value.node.getId())) {
            ValueEntity managed = em.find(ValueEntity.class, value.id);
            return managed != null ? List.of(managed) : List.of(value);
        }
        if (node.type() == NodeType.ROOT && value.rootId != null) {
            ValueEntity rootVal = em.find(ValueEntity.class, value.rootId);
            if (rootVal != null && rootVal.node != null && node.id.equals(rootVal.node.getId())) {
                return List.of(rootVal);
            }
            return List.of();
        }
        // Fast path for in-flight values: walk in-memory UploadContext edges if all
        // ancestors stay inside the upload context (avoids recursive CTE during Work).
        UploadContext ctx = uploadByValueId.get(value.id);
        if (ctx != null && !ctx.invalidated) {
            InFlightValue start = ctx.byValueId.get(value.id);
            if (start != null) {
                if (start.nodeId == node.id) {
                    ValueEntity managed = em.find(ValueEntity.class, start.id);
                    return managed != null ? List.of(managed) : List.of();
                }
                List<Long> matchedIds = null;
                boolean complete = true;
                ArrayDeque<Long> queue = new ArrayDeque<>(4);
                Set<Long> visited = new HashSet<>();
                for (long pid : start.sourceIds) {
                    if (visited.add(pid)) {
                        queue.add(pid);
                    }
                }
                while (!queue.isEmpty()) {
                    long vid = queue.poll();
                    InFlightValue iv = ctx.byValueId.get(vid);
                    if (iv == null) {
                        complete = false;
                        break;
                    }
                    if (iv.nodeId == node.id) {
                        if (matchedIds == null) {
                            matchedIds = new ArrayList<>(2);
                        }
                        matchedIds.add(iv.id);
                    } else {
                        for (long pid : iv.sourceIds) {
                            if (visited.add(pid)) {
                                queue.add(pid);
                            }
                        }
                    }
                }
                if (complete) {
                    if (matchedIds == null || matchedIds.isEmpty()) {
                        return List.of();
                    }
                    return em.unwrap(Session.class).findMultiple(ValueEntity.class, matchedIds);
                }
            }
        }
        // Query IDs only, then load via findMultiple() to hit 2LC
        List<Number> ids = em.createNativeQuery("""
            with recursive ancestor(vid) as (
                select v.id as vid 
                    from value v where v.id = :valueId
                union 
                select v.id as vid 
                    from value v join value_edge ve on v.id = ve.parent_id join ancestor a on a.vid = ve.child_id
            )
            select v.id from value v join ancestor a on v.id = a.vid where v.node_id = :nodeId
        """).setFlushMode(FlushModeType.COMMIT)
            .setParameter("nodeId", node.id).setParameter("valueId",value.id).getResultList();
        List<Long> longIds = ids.stream().map(Number::longValue).toList();
        return em.unwrap(Session.class).findMultiple(ValueEntity.class, longIds);
    }




    /**
     * Returns grouped values for a node, optionally filtered to specific node IDs.
     * One row per upload, with keys being node names.
     *
     * @param nodeId The root node ID to start the value DAG traversal from.
     * @param filterNodeIds Optional list of node IDs to include. If null, all nodes are included.
     * @return A list of JSON objects, one per upload.
     */
    @Override
    @Transactional
    public List<JqValue> getGroupedValues(Long nodeId, List<Long> filterNodeIds){
        return getGroupedValues(nodeId,null,filterNodeIds,null,null);
    }

    /**
     * Values of one node aligned by upload (root ID ascending), each row
     * carrying range and optional fingerprint values keyed by node name;
     * there is no domain field. Used for charts without --domain, and by any
     * consumer needing per-upload series.
     *
     * @param rangeNodeId       node ID for Y-axis values
     * @param folderId          folder ID (reserved for future scoping)
     * @param fingerprintNodeId optional fingerprint node ID (null to skip)
     * @return list of JSON objects with range and optional fingerprint values keyed by node name
     */
    @Transactional
    public List<JqValue> getAlignedValues(long rangeNodeId, long folderId, Long fingerprintNodeId) {
        String ancestorSql = chartAncestorSql();
        NodeEntity rangeNode = NodeEntity.findById(rangeNodeId);
        // Exposed via REST: a bogus node ID must 404, not NPE on rangeNode.name
        if (rangeNode == null) {
            throw new NotFoundException("Node not found: " + rangeNodeId);
        }
        Map<Long, JqValue> rangeByRoot = valuesByRoot(ancestorSql, rangeNodeId);

        Map<Long, JqValue> fpByRoot = Collections.emptyMap();
        NodeEntity fpNode = null;
        if (fingerprintNodeId != null && !rangeByRoot.isEmpty()) {
            fpNode = NodeEntity.findById(fingerprintNodeId);
            fpByRoot = valuesByRoot(ancestorSql, fingerprintNodeId);
        }

        // Upload order: root IDs ascend in ingestion order. Note root
        // createdAt is import time, not run time -- identity comes from the
        // root payload itself (timing.start, BUILD_ID, else sequence number).
        List<Long> orderedRoots = new ArrayList<>(rangeByRoot.keySet());
        Collections.sort(orderedRoots);
        Map<Long, ValueEntity> rootsById = new HashMap<>();
        List<Long> missingRootPayloadIds = null;
        for (ValueEntity root : em.unwrap(Session.class).findMultiple(ValueEntity.class, orderedRoots)) {
            if (root != null) {
                rootsById.put(root.getId(), root);
                if (root.data == null) {
                    if (missingRootPayloadIds == null) {
                        missingRootPayloadIds = new ArrayList<>(orderedRoots.size());
                    }
                    missingRootPayloadIds.add(root.getId());
                }
            }
        }
        Map<Long, JqValue> rootPayloads = missingRootPayloadIds != null
                ? loadUploadPayloads(missingRootPayloadIds)
                : Collections.emptyMap();

        List<JqValue> result = new ArrayList<>();
        for (int i = 0; i < orderedRoots.size(); i++) {
            Long rootId = orderedRoots.get(i);
            JqObject.Builder builder = JqObject.builder();
            builder.put(rangeNode.name, rangeByRoot.get(rootId));
            builder.put(ROOT_FIELD, JqNumber.of(rootId));
            ValueEntity root = rootsById.get(rootId);
            JqValue rootData = root != null && root.data != null ? root.data : rootPayloads.get(rootId);
            builder.put(UPLOADED_FIELD,
                    JqString.of(uploadLabel(rootData, i + 1)));
            if (fpNode != null) {
                JqValue fpVal = fpByRoot.get(rootId);
                if (fpVal != null) builder.put(fpNode.name, fpVal);
            }
            result.add(builder.build());
        }
        return result;
    }

    /** Row field carrying the short upload identity; see {@link #uploadLabel}. */
    public static final String UPLOADED_FIELD = "_uploaded";

    /**
     * Row field carrying the root (upload) value ID. Synthetic underscore
     * fields could theoretically collide with a user node of the same name;
     * in practice no chart logic reads user nodes by these names.
     */
    public static final String ROOT_FIELD = "_root";

    /**
     * Short human identity of an upload for X-axis tick labels: the original
     * run start date (yy-MM-dd) when the payload carries {@code timing.start},
     * else the build ID ({@code b151}), else the 1-based sequence number.
     * Pure function.
     */
    static String uploadLabel(JqValue rootData, int seq) {
        if (rootData != null) {
            JqValue timing = rootData.getField("timing");
            if (timing != null && !timing.isNull()) {
                JqValue start = timing.getField("start");
                if (start != null && !start.isNull()) {
                    String text = start.asText();
                    if (text != null && text.length() >= 10) {
                        return text.substring(2, 10);
                    }
                }
            }
            JqValue env = rootData.getField("env");
            if (env != null && !env.isNull()) {
                JqValue buildId = env.getField("BUILD_ID");
                if (buildId != null && !buildId.isNull() && buildId.asText() != null) {
                    return "b" + buildId.asText();
                }
            }
        }
        return "#" + seq;
    }

    private String chartAncestorSql() {
        // Direct indexed scan on value(node_id, root_id, id) using denormalized root_id.
        // Every non-root value with a RootNode ancestor stores its root value ID in root_id,
        // eliminating recursive value_edge walks for chart alignment.
        return switch (db.kind()) {
            case POSTGRESQL -> """
                SELECT DISTINCT ON (v.root_id) v.root_id, convert_from(v.data, 'UTF-8')::jsonb
                FROM value v
                WHERE v.node_id = :nodeId AND v.root_id IS NOT NULL
                ORDER BY v.root_id, v.id
                """;
            case SQLITE -> """
                SELECT v.root_id, CAST(v.data AS TEXT), MIN(v.id)
                FROM value v
                WHERE v.node_id = :nodeId AND v.root_id IS NOT NULL
                GROUP BY v.root_id
                """;
        };
    }

    /**
     * Values of one node keyed by root ID. Deduplicates -- the recursive CTE
     * can find multiple paths to the same root through shared edges (fan-out
     * in the DAG). When a node produced multiple values under one upload,
     * the earliest (smallest value ID) wins: PostgreSQL picks it via
     * {@code DISTINCT ON ... ORDER BY root_id, vid}, SQLite via the
     * documented single-min()-aggregate rule ({@code MIN(vid)} makes bare
     * columns come from the min row). Deterministic on both backends.
     */
    @SuppressWarnings("unchecked")
    private Map<Long, JqValue> valuesByRoot(String ancestorSql, long nodeId) {
        List<Object[]> rows = em.createNativeQuery(ancestorSql, Object[].class)
                .setParameter("nodeId", nodeId)
                .getResultList();
        Map<Long, JqValue> byRoot = new LinkedHashMap<>();
        for (Object[] row : rows) {
            long rootId = ((Number) row[0]).longValue();
            if (row[1] != null && !byRoot.containsKey(rootId)) {
                try { byRoot.put(rootId, JqValues.parse(row[1].toString())); }
                catch (Exception e) { /* skip unparseable */ }
            }
        }
        return byRoot;
    }

    /**
     * Lightweight query aligning values from two nodes by their shared root
     * ancestor, sorted by the domain node's value. Much faster than getGroupedValues
     * which traverses the entire value DAG (~30ms vs ~22s for 100 uploads).
     * <p>
     * Optionally includes fingerprint node values. Fingerprints are fetched in a
     * separate simple query keyed by root_id to avoid LATERAL recursive joins.
     *
     * @param rangeNodeId       node ID for Y-axis values
     * @param domainNodeId      node ID for X-axis values (used for sorting)
     * @param folderId          folder ID (reserved for future scoping)
     * @param fingerprintNodeId optional fingerprint node ID (null to skip)
     * @return list of JSON objects with range, domain, and optional fingerprint values keyed by node name
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public List<JqValue> getAlignedValues(long rangeNodeId, long domainNodeId, long folderId, Long fingerprintNodeId) {
        String ancestorSql = chartAncestorSql();
        NodeEntity rangeNode = NodeEntity.findById(rangeNodeId);
        NodeEntity domainNode = NodeEntity.findById(domainNodeId);
        // Exposed via REST: bogus node IDs must 404, not NPE on node names
        if (rangeNode == null) {
            throw new NotFoundException("Node not found: " + rangeNodeId);
        }
        if (domainNode == null) {
            throw new NotFoundException("Node not found: " + domainNodeId);
        }

        // Query 1: range values with their root IDs (~30ms)
        Map<Long, JqValue> rangeByRoot = valuesByRoot(ancestorSql, rangeNodeId);

        // Query 2: domain values with their root IDs (~30ms)
        List<Object[]> domainRows = em.createNativeQuery(ancestorSql, Object[].class)
                .setParameter("nodeId", domainNodeId)
                .getResultList();
        // Build domain map and sort keys by domain value
        // Deduplicate by root_id (same reason as range)
        record DomainEntry(long rootId, JqValue value, String sortKey) {}
        Map<Long, DomainEntry> domainByRoot = new LinkedHashMap<>();
        for (Object[] row : domainRows) {
            long rootId = ((Number) row[0]).longValue();
            if (row[1] != null && !domainByRoot.containsKey(rootId)) {
                try {
                    JqValue val = JqValues.parse(row[1].toString());
                    // asText() un-quotes string domains: the raw JSON text of
                    // "10" is "\"10\"", which never parses as a number.
                    String text = val.asText();
                    domainByRoot.put(rootId, new DomainEntry(rootId, val,
                            text != null ? text : val.toJsonString()));
                } catch (Exception e) { /* skip unparseable */ }
            }
        }
        List<DomainEntry> domainEntries = new ArrayList<>(domainByRoot.values());
        // Sort by domain value: numeric-aware — tryDouble() covers both JSON
        // numbers and numeric strings, so "9" < "10" either way. Text fallback
        // for timestamps and other non-numeric strings.
        domainEntries.sort((a, b) -> {
            Double da = a.value().tryDouble();
            Double db = b.value().tryDouble();
            if (da != null && db != null) return Double.compare(da, db);
            // jq cross-type order: numbers sort before all non-numbers, so
            // mixed domains (1 vs "ABC") order by rule, not ASCII accident
            // (text comparison would put "-inf" before every number).
            if (da != null) return -1;
            if (db != null) return 1;
            return a.sortKey().compareTo(b.sortKey());
        });

        // Step 2: Fingerprint values (optional, ~30ms)
        Map<Long, JqValue> fpByRoot = Collections.emptyMap();
        NodeEntity fpNode = null;
        if (fingerprintNodeId != null && !rangeByRoot.isEmpty()) {
            fpNode = NodeEntity.findById(fingerprintNodeId);
            fpByRoot = valuesByRoot(ancestorSql, fingerprintNodeId);
        }

        // Step 3: Join in Java by root_id, ordered by domain
        List<JqValue> result = new ArrayList<>();
        for (DomainEntry de : domainEntries) {
            JqValue rangeVal = rangeByRoot.get(de.rootId());
            if (rangeVal == null) continue; // no range value for this root

            JqObject.Builder builder = JqObject.builder();
            builder.put(rangeNode.name, rangeVal);
            builder.put(ROOT_FIELD, JqNumber.of(de.rootId()));
            builder.put(domainNode.name, de.value());
            if (fpNode != null) {
                JqValue fpVal = fpByRoot.get(de.rootId());
                if (fpVal != null) builder.put(fpNode.name, fpVal);
            }
            result.add(builder.build());
        }
        return result;
    }

    /**
     * Maps value IDs to their root (upload) value IDs in a single query by
     * walking up the value DAG to the first root-type ancestor. Used to place
     * change detection markers on chart rows. Values without a root ancestor
     * are absent from the result.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<Long, Long> rootIdsForValues(Collection<Long> valueIds) {
        if (valueIds == null || valueIds.isEmpty()) {
            return Map.of();
        }
        List<Object[]> rows = em.createNativeQuery("""
                SELECT v.id, COALESCE(v.root_id, CASE WHEN n.type = 'root' THEN v.id END)
                FROM value v
                JOIN node n ON n.id = v.node_id
                WHERE v.id IN (:ids)
                """)
                .setParameter("ids", List.copyOf(valueIds))
                .getResultList();
        Map<Long, Long> roots = new HashMap<>(rows.size() * 2);
        for (Object[] row : rows) {
            if (row[1] != null) {
                roots.put(((Number) row[0]).longValue(), ((Number) row[1]).longValue());
            }
        }
        return roots;
    }

    @Override
    @Transactional
    public List<JqValue> getGroupedValues(Long nodeId){
        return getGroupedValues(nodeId, null);
    }

    @Override
    @Transactional
    public List<JqValue> getGroupedValues(Long nodeId, List<Long> filterNodeIds, Map<Long,JqValue> fingerprints, Long sortByNodeId) {
        return getGroupedValues(nodeId,null,filterNodeIds,fingerprints,sortByNodeId);
    }

    /**
     *
     * @param nodeId ancestor node that sets scope of grouping
     * @param valueId limit grouping to values under this ancestor value
     * @param filterNodeIds only group values from the select nodes
     * @param fingerprints node id and values that must match to be included in grouping
     * @param sortByNodeId node for ordering the groupings
     * @return
     */
    @Override
    @Transactional
    public List<JqValue> getGroupedValues(Long nodeId, Long valueId, List<Long> filterNodeIds, Map<Long,JqValue> fingerprints, Long sortByNodeId) {
        String nodeFilter = filterNodeIds != null && !filterNodeIds.isEmpty() ? "v.node_id in (:nodeIds)" : "";
        String parentValueCte = valueId != null ? switch(db.kind()) {
            case SQLITE ->
                """
                ancestor_value as (
                    select v.id from value v
                        where v.id = :valueId
                        union
                        select ve.child_id as id from value_edge ve join ancestor_value av on av.id = ve.parent_id
                ),
                """;
            case POSTGRESQL ->
                """
                ancestor_value as (
                    select v.id from value v
                        where v.id = :valueId
                        union
                        select ve.child_id as id from value_edge ve join ancestor_value av on av.id = ve.parent_id
                ),
                """;
            default -> "";
        } : "";
        String parentValueFilter = valueId != null ? " and ve.child_id in (select av.id from ancestor_value av)" : "";

        // Defer reading and converting v.data out of the recursive tree CTE so
        // intermediate/unselected values are never parsed or deduplicated as JSONB.
        String sortCte = sortByNodeId != null ? switch (db.kind()) {
            case SQLITE ->
                    """
                    root_sort as (
                    select
                        t.root_id,
                        min(case when typeof(json_extract(CAST(v.data AS TEXT),'$')) in ('integer','real') then cast(CAST(v.data AS TEXT) as real) end) as sort_num,
                        min(CAST(v.data AS TEXT)) as sort_txt
                    from tree t join value v on v.id = t.id where v.node_id = :sortNodeId group by t.root_id),
                    """;
            case POSTGRESQL ->
                    """
                    root_sort as (
                    select
                        t.root_id,
                        min(case when jsonb_typeof(convert_from(v.data, 'UTF-8')::jsonb) = 'number' then ((convert_from(v.data, 'UTF-8')::jsonb)::text)::numeric end) as sort_num,
                        min((convert_from(v.data, 'UTF-8')::jsonb)::text) as sort_txt 
                    from tree t join value v on v.id = t.id where v.node_id = :sortNodeId group by t.root_id),
                    """;
        } : "";
        String sortJoin    = sortByNodeId != null ? "left join root_sort rs on b.root_id = rs.root_id" : "";
        String sortGroupBy = sortByNodeId != null ? ", rs.sort_num, rs.sort_txt" : "";
        String sortOrder   = sortByNodeId != null ? "order by rs.sort_num asc nulls last, rs.sort_txt asc" : "";
        String fingerPrintWhere = "";
        List<Long> fingerprintIds = fingerprints!=null ? new ArrayList<>(fingerprints.keySet()) : Collections.emptyList();
        if(!fingerprintIds.isEmpty()){
            for(int idx=0;idx<fingerprintIds.size();idx++){
                Long id = fingerprintIds.get(idx);
                JqValue fingerprint = fingerprints.get(id);
                if(!fingerPrintWhere.isEmpty()){
                    fingerPrintWhere+=" and ";
                }
                fingerPrintWhere+= " t.root_id in ( select ft.root_id from tree ft join value fv on fv.id = ft.id where fv.node_id = "+id+" and "+
                        switch(db.kind()){
                            case SQLITE -> "CAST(fv.data AS TEXT) = :data_"+idx;
                            case POSTGRESQL -> "convert_from(fv.data, 'UTF-8')::jsonb = cast( :data_"+idx+" as jsonb)";
                            default -> "";
                        }+") ";
            }
        }

        boolean directRootTree = valueId == null && nodeId != null && isRootNodeId(nodeId);
        String treeCte = directRootTree
                ? """
                with tree(id,root_id) as (
                    select v.id, v.root_id
                        from value v
                        where v.root_id in (select r.id from value r where r.node_id = :nodeId)
                ),
                """
                : """
                with recursive ANCESTOR_CTE tree(id,root_id) as (
                    select ve.child_id,ve.parent_id as root_id
                        from value_edge ve
                        where ve.parent_id in (select id from value where node_id = :nodeId) ANCESTOR_FILTER
                    union
                    select ve.child_id,t.root_id
                        from value_edge ve join tree t on ve.parent_id = t.id
                ),
                """;
        String filter = !nodeFilter.isEmpty() || !fingerPrintWhere.isEmpty() ? "where "+ nodeFilter + (!nodeFilter.isEmpty() && !fingerPrintWhere.isEmpty() ? " and " : "" ) + fingerPrintWhere : "";
        String queryStr = (treeCte + switch (db.kind()) {
            case SQLITE ->
                """
                SORT_CTE
                bynode as (
                    select v.node_id,t.root_id,json_group_array(json(CAST(v.data AS TEXT))) as data
                        from tree t join value v on v.id = t.id NODE_FILTER group by v.node_id,t.root_id order by v.idx
                )
                select json_group_object(n.name,json((case when json_array_length(b.data) > 1 then b.data else b.data->0 end))) as data
                    from bynode b join node n on b.node_id = n.id SORT_JOIN group by b.root_id SORT_GROUPBY SORT_ORDER;
                """;
            case POSTGRESQL ->
                """
                SORT_CTE
                bynode as (
                    select v.node_id,t.root_id,jsonb_agg(convert_from(v.data, 'UTF-8')::jsonb) as data
                        from tree t join value v on v.id = t.id NODE_FILTER group by v.node_id,t.root_id,v.idx order by v.idx
                )
                select jsonb_object_agg(n.name,to_jsonb((case when jsonb_array_length(b.data) > 1 then b.data else b.data->0 end))) as data
                    from bynode b join node n on b.node_id = n.id SORT_JOIN group by b.root_id SORT_GROUPBY SORT_ORDER;
                """;
            default -> "";
        }).replace("ANCESTOR_CTE",parentValueCte)
            .replace("ANCESTOR_FILTER",parentValueFilter)
            .replace("NODE_FILTER", filter).replace("SORT_CTE", sortCte)
            .replace("SORT_JOIN", sortJoin).replace("SORT_GROUPBY", sortGroupBy).replace("SORT_ORDER", sortOrder);

        var query = em.unwrap(Session.class).createNativeQuery(
                queryStr, String.class
        ).setParameter("nodeId", nodeId);
        if (valueId != null) query.setParameter("valueId", valueId);
        if (filterNodeIds != null && !filterNodeIds.isEmpty()) query.setParameter("nodeIds", filterNodeIds);
        if (sortByNodeId != null)  query.setParameter("sortNodeId", sortByNodeId);
        if(!fingerprintIds.isEmpty()){
            for(int idx=0;idx<fingerprintIds.size();idx++){
                Long id = fingerprintIds.get(idx);
                JqValue fingerprint = fingerprints.get(id);
                query.setParameter("data_"+idx,fingerprint.toString());
            }
        }
        return query.getResultList().stream().map(JqValues::parse).toList();
    }

    /**
     * get all value that have a value from node as an ancestor
     * @param nodeId
     * @return
     */
    @Transactional
    public List<Value> getNodeDescendantValues(Long nodeId){
        CycleAvoidingContext cycleContext = new CycleAvoidingContext();
        String sql = (nodeId != null && isRootNodeId(nodeId))
                ? "SELECT v.* FROM value v WHERE v.root_id IN (SELECT r.id FROM value r WHERE r.node_id = :nodeId)"
                : """
                WITH RECURSIVE sourceRecursive (v_id) AS (
                     SELECT ve.child_id from value_edge ve where ve.parent_id in (select v.id from value v where v.node_id = :nodeId)
                     UNION
                     SELECT ve.child_id from value_edge ve JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                )
                SELECT v.* FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id
                """;
        return em.unwrap(Session.class).createNativeQuery(sql, ValueEntity.class)
         .setFlushMode(FlushModeType.COMMIT)
         .setParameter("nodeId",nodeId).getResultStream().map(entity -> apiMapper.toValue(entity, cycleContext)).toList();
    }

    /**
     * Walks backward through targetNodes' NodeEntity.sources toward rootNodeId
     * (using 2LC-cached NodeEntity and NodeEntity.sources) to find the subset of
     * node IDs that can appear on paths strictly below rootNodeId to targetNodes.
     * Returns null if any target node cannot trace back to rootNodeId (e.g.,
     * synthetic graphs without matching node_edge definitions), signaling the
     * caller to fall back to an unpruned UNION CTE.
     */
    private Set<Long> computeAllowedNodeIds(ValueEntity root, Collection<Long> targetNodeIds) {
        if (root == null || targetNodeIds == null || targetNodeIds.isEmpty()) {
            return null;
        }
        Long rootNodeId = root.node != null ? root.node.getId() : null;
        if (rootNodeId == null && root.id != null) {
            ValueEntity managedRoot = em.find(ValueEntity.class, root.id);
            if (managedRoot != null && managedRoot.node != null) {
                rootNodeId = managedRoot.node.getId();
            }
        }
        return computeAllowedNodeIds(rootNodeId, targetNodeIds);
    }

    /**
     * Computes allowed node IDs for downward traversal from groupNodeId to any
     * target node != groupNodeId. Returns null if all targets equal groupNodeId
     * or if any target cannot trace back to groupNodeId in the node DAG.
     */
    private Set<Long> computeAllowedDescendantNodeIds(long groupNodeId, long... targetIds) {
        List<Long> nonGroupTargets = new ArrayList<>(targetIds.length);
        for (long targetId : targetIds) {
            if (targetId != groupNodeId) {
                nonGroupTargets.add(targetId);
            }
        }
        if (nonGroupTargets.isEmpty()) {
            return null;
        }
        return computeAllowedNodeIds(groupNodeId, nonGroupTargets);
    }

    /**
     * Computes allowed node IDs for upward traversal from startNodeId to groupNodeId
     * (inclusive of groupNodeId). Returns null if startNodeId == groupNodeId or
     * if startNodeId cannot trace back to groupNodeId in the node DAG.
     */
    private Set<Long> computeAllowedAncestorNodeIds(long groupNodeId, long startNodeId) {
        if (startNodeId == groupNodeId) {
            return null;
        }
        Set<Long> below = computeAllowedNodeIds(groupNodeId, List.of(startNodeId));
        if (below == null) {
            return null;
        }
        Set<Long> result = new HashSet<>(below.size() + 1);
        result.addAll(below);
        result.add(groupNodeId);
        return result;
    }

    private Set<Long> computeAllowedNodeIds(Long rootNodeId, Collection<Long> targetNodeIds) {
        if (rootNodeId == null || targetNodeIds == null || targetNodeIds.isEmpty()) {
            return null;
        }
        WorkExecutionScope scope = workExecutionScope.get();
        if (scope != null && scope.uploadCtx() != null) {
            UploadNodeGraph graph = scope.uploadCtx().nodeGraph;
            if (graph != null && graph.containsNode(rootNodeId) && graph.containsAllNodes(targetNodeIds)) {
                return graph.computeAllowedNodeIds(rootNodeId, targetNodeIds);
            }
        }
        Set<Long> allowed = new HashSet<>();
        for (Long targetId : targetNodeIds) {
            if (targetId == null || targetId.equals(rootNodeId)) {
                return null;
            }
            NodeEntity target = em.find(NodeEntity.class, targetId);
            if (target == null || target.sources == null || target.sources.isEmpty()) {
                return null;
            }
            boolean reachedRoot = false;
            Set<Long> visited = new HashSet<>();
            Deque<NodeEntity> stack = new ArrayDeque<>();
            stack.push(target);
            while (!stack.isEmpty()) {
                NodeEntity cur = stack.pop();
                if (cur == null || cur.getId() == null) continue;
                Long curId = cur.getId();
                if (curId.equals(rootNodeId)) {
                    reachedRoot = true;
                    continue;
                }
                if (visited.add(curId)) {
                    allowed.add(curId);
                    NodeEntity managed = Hibernate.isInitialized(cur) ? cur : em.find(NodeEntity.class, curId);
                    if (managed != null && managed.sources != null) {
                        for (NodeEntity src : managed.sources) {
                            stack.push(src);
                        }
                    }
                }
            }
            if (!reachedRoot) {
                return null;
            }
        }
        return allowed;
    }

    /**
     * returns the values that depend on the root value somewhere up the hierarchy and come from the specified node
     * @param root
     * @param node
     * @return
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public List<ValueEntity> getDescendantValues(ValueEntity root, NodeEntity node){
        if (root != null && root.id != null && node != null && node.id != null) {
            UploadContext rootCtx = getActiveInFlightUpload(root.id);
            if (rootCtx != null) {
                if (node.id.equals(rootCtx.rootNodeId)) {
                    return List.of();
                }
                List<InFlightValue> found = rootCtx.getValuesForNode(node.id);
                if (found.isEmpty()) {
                    return List.of();
                }
                List<ValueEntity> result = new ArrayList<>(found.size());
                for (InFlightValue iv : found) {
                    result.add(createDetachedValueEntity(iv, node));
                }
                return result;
            }
            UploadContext parentCtx = uploadByValueId.get(root.id);
            if (parentCtx != null && !parentCtx.invalidated) {
                if (!parentCtx.hasValuesForNode(node.id)) {
                    return List.of();
                }
                List<Long> rootChildren = parentCtx.childrenByParentId.get(root.id);
                if (rootChildren == null || rootChildren.isEmpty()) {
                    return List.of();
                }
                long targetNodeId = node.id;
                ArrayDeque<Long> queue = new ArrayDeque<>(rootChildren.size());
                Set<Long> visited = new HashSet<>();
                for (Long cid : rootChildren) {
                    if (visited.add(cid)) {
                        queue.add(cid);
                    }
                }
                List<InFlightValue> matched = new ArrayList<>();
                while (!queue.isEmpty()) {
                    long vid = queue.poll();
                    InFlightValue iv = parentCtx.byValueId.get(vid);
                    if (iv != null && iv.nodeId == targetNodeId) {
                        matched.add(iv);
                    }
                    List<Long> children = parentCtx.childrenByParentId.get(vid);
                    if (children != null) {
                        for (Long cid : children) {
                            if (visited.add(cid)) {
                                queue.add(cid);
                            }
                        }
                    }
                }
                if (matched.size() > 1) {
                    matched.sort(Comparator.comparingInt((InFlightValue a) -> a.idx).thenComparingLong(a -> a.id));
                }
                List<ValueEntity> result = new ArrayList<>(matched.size());
                for (InFlightValue iv : matched) {
                    result.add(createDetachedValueEntity(iv, node));
                }
                return result;
            }
        }
        return hydrateFallbackEntities(getDescendantValuesFromDb(root, node));
    }

    @SuppressWarnings("unchecked")
    private List<ValueEntity> getDescendantValuesFromDb(ValueEntity root, NodeEntity node) {
        // Query only IDs (skip JSONB data), then batch-load via findMultiple() to hit 2LC.
        // findMultiple() issues a single batched query for any cache misses.
        List<Number> ids;
        if (isRootValue(root)) {
            ids = em.createNativeQuery("SELECT v.id FROM value v WHERE v.root_id = :rootId AND v.node_id = :nodeId")
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("rootId", root.id)
                    .setParameter("nodeId", node.id)
                    .getResultList();
        } else {
            Set<Long> allowedNodeIds = computeAllowedNodeIds(root, List.of(node.id));
            if (allowedNodeIds != null) {
                // Pruned UNION CTE: only expands nodes on ancestor paths to target node
                ids = em.createNativeQuery(
                        """
                        WITH RECURSIVE sourceRecursive (v_id) AS (
                            SELECT ve.child_id FROM value_edge ve
                            JOIN value v ON v.id = ve.child_id
                            WHERE ve.parent_id = :rootId AND v.node_id IN (:allowedNodeIds)
                            UNION
                            SELECT ve.child_id FROM value_edge ve
                            JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                            JOIN value v ON v.id = ve.child_id
                            WHERE v.node_id IN (:allowedNodeIds)
                        )
                        SELECT v.id FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id = :nodeId
                        """
                ).setFlushMode(FlushModeType.COMMIT)
                 .setParameter("rootId", root.id)
                 .setParameter("nodeId", node.id)
                 .setParameter("allowedNodeIds", allowedNodeIds)
                 .getResultList();
            } else {
                ids = em.createNativeQuery(
                        """
                        WITH RECURSIVE sourceRecursive (v_id) AS (
                            SELECT ve.child_id from value_edge ve where ve.parent_id = :rootId
                            UNION
                            SELECT ve.child_id from value_edge ve JOIN sourceRecursive sr
                            ON ve.parent_id = sr.v_id
                        )
                        SELECT v.id FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id = :nodeId
                        """
                ).setFlushMode(FlushModeType.COMMIT)
                 .setParameter("rootId", root.id)
                 .setParameter("nodeId", node.id)
                 .getResultList();
            }
        }
        List<Long> longIds = ids.stream().map(Number::longValue).toList();
        return em.unwrap(Session.class).findMultiple(ValueEntity.class, longIds);
    }

    /**
     * returns the values that depend on the root value somewhere up the hierarchy and come from the specified nodeId(s)
     * @param rootValueId
     * @param nodeId
     * @return
     */
    @Transactional
    public List<Value> getDescendantValues(long rootValueId,List<Long> nodeId) {
        if(nodeId.isEmpty()){
            return getAllDescendants(rootValueId);
        }
        String sql = isRootValueId(rootValueId)
                ? "SELECT v.id FROM value v WHERE v.root_id = :rootId AND v.node_id IN :nodeId"
                : """
                    WITH RECURSIVE sourceRecursive (v_id) AS (
                    SELECT ve.child_id from value_edge ve where ve.parent_id = :rootId
                    UNION
                    SELECT ve.child_id from value_edge ve JOIN sourceRecursive sr
                    ON ve.parent_id = sr.v_id
                )
                SELECT v.id FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id in :nodeId
                """;
        List<Long> ids =  em.unwrap(Session.class).createNativeQuery(sql, Long.class)
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rootId", rootValueId).setParameter("nodeId",nodeId)
                .getResultStream().toList();
        CycleAvoidingContext ctx = new CycleAvoidingContext();
        return toValuesWithEphemeralAndPayloads(
                em.unwrap(Session.class).findMultiple(ValueEntity.class, ids), ctx);
    }
    /**
     * Returns detection node values that are descendants of the given root value.
     * Checks the in-memory detection cache first (populated by the
     * ChangeEvent observer), then falls back to a DB query.
     *
     * @param rootValueId the root value ID (upload ID)
     * @return detection values as DTOs, or empty list if none found
     */
    @Transactional
    public List<Value> getDetectionDescendants(long rootValueId) {
        // Fast path: check in-memory cache
        DetectionCacheEntry cached = detectionCache.get(rootValueId);
        if (cached != null) {
            long age = System.currentTimeMillis() - cached.createdAt();
            if (age <= DETECTION_CACHE_RETENTION_MS) {
                return cached.values();
            }
            detectionCache.remove(rootValueId);
        }
        // Slow path: query DB
        return loadDetectionDescendantsFromDb(rootValueId);
    }

    /**
     * Returns all descendant values of the given root value as DTOs.
     */
    @Transactional
    public List<Value> getAllDescendants(long rootValueId) {
        ValueEntity root = em.find(ValueEntity.class, rootValueId);
        if (root == null) return List.of();
        CycleAvoidingContext ctx = new CycleAvoidingContext();
        return toValuesWithEphemeralAndPayloads(getDescendantValues(root), ctx);
    }

    @SuppressWarnings("unchecked")
    private List<Value> loadDetectionDescendantsFromDb(long rootValueId) {
        String sql = isRootValueId(rootValueId)
                ? """
                SELECT v.id
                FROM value v
                JOIN node n ON v.node_id = n.id
                WHERE v.root_id = :rootId
                  AND n.type IN """ + NodeService.DETECTION_NODES
                : """
                WITH RECURSIVE descendants(vid) AS (
                    SELECT ve.child_id FROM value_edge ve WHERE ve.parent_id = :rootId
                    UNION
                    SELECT ve.child_id FROM value_edge ve JOIN descendants d ON ve.parent_id = d.vid
                )
                SELECT v.id
                FROM value v
                JOIN node n ON v.node_id = n.id
                JOIN descendants d ON v.id = d.vid
                WHERE n.type IN """ + NodeService.DETECTION_NODES;
        List<Number> ids = em.createNativeQuery(sql)
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rootId", rootValueId)
                .getResultList();
        List<Long> longIds = ids.stream().map(Number::longValue).toList();
        List<ValueEntity> entities = em.unwrap(Session.class).findMultiple(ValueEntity.class, longIds);
        CycleAvoidingContext ctx = new CycleAvoidingContext();
        return entities.stream().map(e -> apiMapper.toValue(e, ctx)).toList();
    }

    //get the values from node that descend from root with the associated value source path (nodeId and index for each source value)
    @Transactional
    public Map<String, ValueEntity> getDescendantValueByPath(ValueEntity root, NodeEntity node){
        if (root != null && root.id != null && node != null && node.id != null) {
            UploadContext inFlight = getActiveInFlightUpload(root.id);
            if (inFlight != null) {
                List<InFlightValue> existing = inFlight.getValuesForNode(node.id);
                if (existing.isEmpty() || node.id.equals(inFlight.rootNodeId)) {
                    return Collections.emptyMap();
                }
                List<Long> existingIds = new ArrayList<>(existing.size());
                for (InFlightValue iv : existing) {
                    existingIds.add(iv.id);
                }
                List<ValueEntity> managed = em.createQuery(
                        "SELECT DISTINCT v FROM value v LEFT JOIN FETCH v.sources WHERE v.id IN :ids",
                        ValueEntity.class
                ).setParameter("ids", existingIds).getResultList();
                return managed.stream().collect(Collectors.toMap(ValueEntity::getPath, v -> v));
            }
        }
        List<ValueEntity> found = getDescendantValuesFromDb(root,node);
        if (!found.isEmpty()) {
            // Re-fetch with sources eagerly loaded in a single query instead of N+1 lazy inits
            found = em.createQuery(
                    "SELECT DISTINCT v FROM value v LEFT JOIN FETCH v.sources WHERE v IN :values",
                    ValueEntity.class
            ).setParameter("values", found).getResultList();
        }
        return found.stream().collect(Collectors.toMap(ValueEntity::getPath,v->v));
    }

    /**
     * Batch-fetch descendant values for multiple nodes in a single recursive CTE query.
     * Replaces N separate getDescendantValues(root, node) calls with one query.
     *
     * Uses an ID-only native query (skips JSONB data column transfer) then loads
     * entities via em.find() which hits the Hibernate 2LC for cached values.
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<Long, List<ValueEntity>> getDescendantValuesByNodes(ValueEntity root, List<NodeEntity> nodes) {
        if (nodes == null || nodes.isEmpty()) {
            return Collections.emptyMap();
        }
        if (root != null && root.id != null) {
            UploadContext inFlight = getActiveInFlightUpload(root.id);
            if (inFlight != null) {
                Map<Long, List<ValueEntity>> result = new HashMap<>(nodes.size() * 2);
                for (int i = 0, size = nodes.size(); i < size; i++) {
                    NodeEntity node = nodes.get(i);
                    Long nodeId = node.getId();
                    if (nodeId == null || nodeId.equals(inFlight.rootNodeId)) {
                        continue;
                    }
                    List<InFlightValue> found = inFlight.getValuesForNode(nodeId);
                    if (!found.isEmpty()) {
                        List<ValueEntity> entities = new ArrayList<>(found.size());
                        for (InFlightValue iv : found) {
                            entities.add(createDetachedValueEntity(iv, node));
                        }
                        result.put(nodeId, entities);
                    }
                }
                return result;
            }
        }
        List<Long> nodeIds = new ArrayList<>(nodes.size());
        for (int i = 0, size = nodes.size(); i < size; i++) {
            nodeIds.add(nodes.get(i).getId());
        }
        // Query only IDs + node_id (skip JSONB data column transfer).
        // Batch-load entities via findMultiple() which hits the 2LC and issues
        // a single batched query for any cache misses.
        List<Object[]> rows;
        if (isRootValue(root)) {
            rows = em.createNativeQuery("""
                    SELECT v.id, v.node_id, v.idx FROM value v
                    WHERE v.root_id = :rootId AND v.node_id IN (:nodeIds)
                    ORDER BY v.idx asc
                    """)
                    .setFlushMode(FlushModeType.COMMIT)
                    .setParameter("rootId", root.id)
                    .setParameter("nodeIds", nodeIds)
                    .getResultList();
        } else {
            Set<Long> allowedNodeIds = computeAllowedNodeIds(root, nodeIds);
            if (allowedNodeIds != null) {
                rows = em.createNativeQuery("""
                        WITH RECURSIVE sourceRecursive (v_id) AS (
                            SELECT ve.child_id FROM value_edge ve
                            JOIN value v ON v.id = ve.child_id
                            WHERE ve.parent_id = :rootId AND v.node_id IN (:allowedNodeIds)
                            UNION
                            SELECT ve.child_id FROM value_edge ve
                            JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                            JOIN value v ON v.id = ve.child_id
                            WHERE v.node_id IN (:allowedNodeIds)
                        )
                        SELECT v.id, v.node_id, v.idx FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id IN (:nodeIds)
                        ORDER BY v.idx asc
                        """)
                        .setFlushMode(FlushModeType.COMMIT)
                        .setParameter("rootId", root.id)
                        .setParameter("nodeIds", nodeIds)
                        .setParameter("allowedNodeIds", allowedNodeIds)
                        .getResultList();
            } else {
                rows = em.createNativeQuery("""
                        WITH RECURSIVE sourceRecursive (v_id) AS (
                            SELECT ve.child_id from value_edge ve where ve.parent_id = :rootId
                            UNION
                            SELECT ve.child_id from value_edge ve JOIN sourceRecursive sr ON ve.parent_id = sr.v_id
                        )
                        SELECT v.id, v.node_id, v.idx FROM value v JOIN sourceRecursive sr ON v.id = sr.v_id WHERE v.node_id IN (:nodeIds)
                        ORDER BY v.idx asc
                        """)
                        .setFlushMode(FlushModeType.COMMIT)
                        .setParameter("rootId", root.id)
                        .setParameter("nodeIds", nodeIds)
                        .getResultList();
            }
        }
        // Collect all value IDs and their node mappings
        List<Long> valueIds = new ArrayList<>(rows.size());
        Map<Long, Long> valueToNode = new LinkedHashMap<>();
        for (Object[] row : rows) {
            long valueId = ((Number) row[0]).longValue();
            long nodeId = ((Number) row[1]).longValue();
            valueIds.add(valueId);
            valueToNode.put(valueId, nodeId);
        }
        // Batch-load all entities in one call
        List<ValueEntity> loaded = hydrateFallbackEntities(em.unwrap(Session.class).findMultiple(ValueEntity.class, valueIds));
        Map<Long, List<ValueEntity>> result = new HashMap<>();
        for (ValueEntity v : loaded) {
            if (v != null) {
                Long nodeId = valueToNode.get(v.id);
                result.computeIfAbsent(nodeId, k -> new ArrayList<>()).add(v);
            }
        }
        return result;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public List<ValueEntity> getValues(NodeEntity node){
        // Query IDs only, then load via findMultiple() to hit 2LC
        List<Number> ids = em.createNativeQuery("SELECT id FROM value WHERE node_id = :nodeId")
                .setParameter("nodeId", node.id).getResultList();
        List<Long> longIds = ids.stream().map(Number::longValue).toList();
        return em.unwrap(Session.class).findMultiple(ValueEntity.class, longIds);
    }

    @Override
    @Transactional
    public List<Value> getNodeValues(Long nodeId){
        CycleAvoidingContext cycleContext = new CycleAvoidingContext();
        List<ValueEntity> entities = ValueEntity.find("node.id", nodeId).list();
        return toValuesWithEphemeralAndPayloads(entities, cycleContext);
    }

    @Override
    @Transactional
    public long getNodeValueCount(Long nodeId) {
        return ValueEntity.count("node.id", nodeId);
    }

    @Override
    @Transactional
    public List<Value> getNodeValuesPage(Long nodeId, int limit) {
        CycleAvoidingContext cycleContext = new CycleAvoidingContext();
        // Fetch the most recent values (highest ids), then reverse for oldest-to-newest display
        List<ValueEntity> entities = ValueEntity.find("node.id = ?1 ORDER BY id DESC", nodeId)
                .page(0, limit)
                .list();
        return toValuesWithEphemeralAndPayloads(entities.reversed(), cycleContext);
    }

    @Override
    @Transactional
    public List<JqValue> getLabelValues(Long folderId, Long groupByNodeId, List<Long> nodeIds, Long sortByNodeId) {
        FolderEntity folder = FolderEntity.findById(folderId);
        if (folder == null) {
            throw new  NotFoundException("Folder not found: " + folderId);
        }
        Long rootNodeId=folder.group.root.id;
        List<Long> filterNodeIds = new ArrayList<>();
        if(nodeIds != null ){filterNodeIds.addAll(nodeIds);}
        if(groupByNodeId != null){
            filterNodeIds.add(groupByNodeId);
        }
        if(sortByNodeId != null){
            filterNodeIds.add(sortByNodeId);
        }
        return getGroupedValues(rootNodeId, null, filterNodeIds.isEmpty() ? null : filterNodeIds, null, sortByNodeId);

    }


    @Transactional
    public int deleteDescendantValues(ValueEntity root, NodeEntity node){
        List<ValueEntity> descendants = getDescendantValuesFromDb(root,node);
        Set<Long> deletionSet = new HashSet<>();
        deletionSet.add(root.id);
        descendants.forEach(d -> deletionSet.add(d.id));
        descendants = KahnDagSort.sort(descendants,v->v.getSources()).reversed();
        int deleted = 0;
        for(ValueEntity v : descendants){
            if(!hasExternalParent(v, deletionSet)){
                deleteValueAndEdges(v.id);
                deleted++;
            }
        }
        if (deleted > 0) {
            invalidateSeriesNodeOnCommit(node.id);
        }
        return deleted;
    }

    @Transactional
    public int purge(ValueEntity root){
        if(root.node instanceof RootNode){
            return 0;//don't want to support deleting uploads just yet
        }
        List<ValueEntity> descendants = getDescendantValues(root);
        Set<Long> purgeSet = new HashSet<>();
        Set<Long> affectedNodeIds = new HashSet<>();
        purgeSet.add(root.id);
        if (root.node != null && root.node.getId() != null) {
            affectedNodeIds.add(root.node.getId());
        }
        descendants.forEach(d -> {
            purgeSet.add(d.id);
            if (d.node != null && d.node.getId() != null) {
                affectedNodeIds.add(d.node.getId());
            }
        });
        descendants = KahnDagSort.sort(descendants,v->v.getSources()).reversed();
        int deleted = 0;
        for(ValueEntity d : descendants){
            if(!hasExternalParent(d, purgeSet)){
                deleteValueAndEdges(d.id);
                deleted++;
            }
        }
        deleteValueAndEdges(root.id);
        invalidateSeriesNodesOnCommit(affectedNodeIds);
        return 1 + deleted;
    }

    private void deleteValueAndEdges(long valueId) {
        EdgeQueries.deleteParentEdges(em, "value_edge", valueId);
        EdgeQueries.deleteChildEdges(em, "value_edge", valueId);
        em.createNativeQuery("DELETE FROM upload_payload WHERE value_id = :id")
                .setParameter("id", valueId).executeUpdate();
        em.createNativeQuery("DELETE FROM value WHERE id = :id")
                .setParameter("id", valueId).executeUpdate();
    }

    private boolean hasExternalParent(ValueEntity value, Set<Long> deletionSet){
        List<?> externalParents = em.createNativeQuery(
            "SELECT 1 FROM value_edge WHERE child_id = :childId AND parent_id NOT IN (:deletionSet)"
        ).setParameter("childId", value.id)
         .setParameter("deletionSet", deletionSet)
         .setMaxResults(1)
         .getResultList();
        return !externalParents.isEmpty();
    }

    //TODO getHash(ValueEntity value) to see if a new value is different than the persisted one
    public String getHash(ValueEntity value) throws NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("MD5");
        try(
            DigestOutputStream out = new DigestOutputStream(OutputStream.nullOutputStream(), md);
            ObjectOutputStream oo = new ObjectOutputStream(out);) {
            oo.writeObject(value.data);
        } catch (FileNotFoundException e) {
            return null;//TODO handle error for missing value
        } catch (IOException e) {
            return null;//TODO handle IO Error?
        }
        //String fx = "%0" + (md.getDigestLength()*2) + "x";
        //return String.format(fx, new BigInteger(1, md.digest()));
        return HexFormat.of().formatHex(md.digest());

    }

    private static final String VALUE_SOURCES_COLLECTION_ROLE = ValueEntity.class.getName() + ".sources";

    private void evictValueFromCache(org.hibernate.Cache hibernateCache, long valueId) {
        hibernateCache.evictEntityData(ValueEntity.class, valueId);
        hibernateCache.evictCollectionData(VALUE_SOURCES_COLLECTION_ROLE, valueId);
    }

    /**
     * Nulls out value.data for ephemeral nodes scoped to descendants of the
     * given root value. Called after upload processing completes to reclaim storage.
     *
     * Ephemeral cleanup happens in two places:
     * 1. At upload completion (this method) — nullifies intermediate values
     *    created during the upload, resolved inline based on current graph structure.
     * 2. At node creation (NodeService.nullifyEphemeralSources) — immediately
     *    nullifies existing historical data for source nodes that become intermediate
     *    when a child node is added.
     *
     * Handles both explicit DISCARD and AUTO nodes:
     * - DISCARD: always nullified (user explicitly wants data discarded)
     * - AUTO with non-detection children: nullified (intermediate node, system decides)
     * - AUTO without children (leaf): kept
     * - KEEP: never nullified (user explicitly wants data kept)
     *
     * Root and detection nodes are excluded as a safety net.
     * Value rows and edges are always preserved for ancestry queries.
     *
     * @return the number of values whose data was nulled
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public int nullifyEphemeralData(long rootValueId) {
        boolean rootDirect = isRootValueId(rootValueId);
        String filterClause = rootDirect ? "" : """
            WITH RECURSIVE descendants (v_id) AS (
                SELECT ve.child_id FROM value_edge ve WHERE ve.parent_id = :rootId
                UNION
                SELECT ve.child_id FROM value_edge ve JOIN descendants d ON ve.parent_id = d.v_id
            )
            """;
        String scopePredicate = rootDirect ? "WHERE root_id = :rootId" : "WHERE id IN (SELECT v_id FROM descendants)";
        String whereClause = (scopePredicate + """
              AND node_id IN (
                SELECT id FROM node WHERE
                   (ephemeral = 'DISCARD'
                    OR (ephemeral = 'AUTO' AND EXISTS (
                      SELECT 1 FROM node_edge ne
                      JOIN node child ON child.id = ne.child_id
                      WHERE ne.parent_id = node.id
                        AND child.type NOT IN ANALYSIS_NODES
                    )))
                  AND type NOT IN ROOT_OR_ANALYSIS_NODES
                  -- Protect nodes that are range, domain, or fingerprint sources of analysis nodes.
                  -- Detection groupBy sources (edge idx = 1, e.g. dataset) only contribute
                  -- value_edge ancestry and never have their data read by historical change
                  -- detection queries, so they can be ephemeral like other intermediate nodes.
                  AND NOT EXISTS (
                    SELECT 1 FROM node_edge ne2
                    JOIN node det ON det.id = ne2.child_id
                    WHERE ne2.parent_id = node.id
                      AND (det.type = 'fp' OR (det.type IN DETECTION_NODES AND (ne2.idx IS NULL OR ne2.idx <> 1)))
                  )
              )
              AND data IS NOT NULL
            """).replaceAll("ROOT_OR_ANALYSIS_NODES", NodeService.ROOT_OR_ANALYSIS_NODES)
               .replaceAll("ANALYSIS_NODES", NodeService.ANALYSIS_NODES)
               .replaceAll("DETECTION_NODES", NodeService.DETECTION_NODES);

        // Both PostgreSQL and SQLite (3.35+) support WITH ... UPDATE ... RETURNING id.
        // Using getResultList() instead of executeUpdate() avoids Hibernate's automatic
        // bulk-DML invalidation of the entire ValueEntity 2LC region.
        List<Number> ids = em.createNativeQuery(filterClause + "UPDATE value SET data = NULL " + whereClause + " RETURNING id")
                .setParameter("rootId", rootValueId)
                .getResultList();
        if (ids.isEmpty()) {
            return 0;
        }
        // Evict only the nullified ValueEntity IDs from 2LC so concurrent in-flight
        // uploads keep their cached entities (and lazy BYTEA data) intact.
        org.hibernate.Cache hibernateCache = em.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getCache();
        for (Number id : ids) {
            evictValueFromCache(hibernateCache, id.longValue());
        }
        return ids.size();
    }

    /**
     * Evicts a completed upload's root value and non-analysis descendant values
     * from the Hibernate second-level cache (both entity and {@code sources}
     * collection caches), without modifying database rows.
     *
     * <p>Analysis nodes ({@code fp}, {@code rd}, {@code ft}, {@code ed}, {@code sd})
     * and their range, domain, and fingerprint source nodes remain cached so
     * subsequent change-detection lookups stay warm. Detection {@code groupBy}
     * sources (edge {@code idx = 1}, typically the multi-MB {@code dataset} node)
     * and non-analysis leaf payloads are evicted so completed uploads do not pin
     * large {@code JqValue} trees in Old Gen.</p>
     *
     * @return the number of value IDs evicted (including {@code rootValueId})
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public int evictCompletedUploadCache(long rootValueId) {
        org.hibernate.Cache hibernateCache = em.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getCache();
        UploadContext inFlight = getActiveInFlightUpload(rootValueId);
        if (inFlight != null) {
            evictValueFromCache(hibernateCache, rootValueId);
            int evicted = 1;
            for (InFlightValue iv : inFlight.byValueId.values()) {
                if (iv.id != rootValueId && inFlight.isEvictableNode(iv.nodeId)) {
                    evictValueFromCache(hibernateCache, iv.id);
                    evicted++;
                }
            }
            return evicted;
        }
        String evictSql = (isRootValueId(rootValueId)
                ? """
            SELECT v.id
            FROM value v
            JOIN node n ON n.id = v.node_id
            WHERE v.root_id = :rootId
              AND n.type NOT IN ANALYSIS_NODES
              AND NOT EXISTS (
                SELECT 1 FROM node_edge ne
                JOIN node det ON det.id = ne.child_id
                WHERE ne.parent_id = n.id
                  AND (det.type = 'fp' OR (det.type IN DETECTION_NODES AND (ne.idx IS NULL OR ne.idx <> 1)))
              )
            """
                : """
            WITH RECURSIVE descendants (v_id) AS (
                SELECT ve.child_id FROM value_edge ve WHERE ve.parent_id = :rootId
                UNION
                SELECT ve.child_id FROM value_edge ve JOIN descendants d ON ve.parent_id = d.v_id
            )
            SELECT v.id
            FROM value v
            JOIN descendants d ON v.id = d.v_id
            JOIN node n ON n.id = v.node_id
            WHERE n.type NOT IN ANALYSIS_NODES
              AND NOT EXISTS (
                SELECT 1 FROM node_edge ne
                JOIN node det ON det.id = ne.child_id
                WHERE ne.parent_id = n.id
                  AND (det.type = 'fp' OR (det.type IN DETECTION_NODES AND (ne.idx IS NULL OR ne.idx <> 1)))
              )
            """).replaceAll("ANALYSIS_NODES", NodeService.ANALYSIS_NODES)
               .replaceAll("DETECTION_NODES", NodeService.DETECTION_NODES);
        List<Number> ids = em.createNativeQuery(evictSql)
                .setFlushMode(FlushModeType.COMMIT)
                .setParameter("rootId", rootValueId)
                .getResultList();

        evictValueFromCache(hibernateCache, rootValueId);
        for (Number id : ids) {
            evictValueFromCache(hibernateCache, id.longValue());
        }
        return 1 + ids.size();
    }

    /**
     * Marks nodes as auto-ephemeral based on graph structure.
     * Nodes with ephemeral=AUTO that have non-detection children
     * (i.e., intermediate nodes) are set to ephemeral=DISCARD.
     * Nodes with ephemeral=KEEP (user override) are not touched.
     * Root and detection nodes are never marked ephemeral.
     *
     * @param groupId the node group to evaluate
     * @return number of nodes marked as ephemeral
     */
    @Transactional
    public int markAutoEphemeral(long groupId) {
        int updated = em.createNativeQuery("""
            UPDATE node SET ephemeral = 'DISCARD'
            WHERE group_id = :groupId
              AND ephemeral = 'AUTO'
              AND type NOT IN ROOT_OR_ANALYSIS_NODES
              AND EXISTS (
                SELECT 1 FROM node_edge ne
                JOIN node child ON child.id = ne.child_id
                WHERE ne.parent_id = node.id
                  AND child.type NOT IN ANALYSIS_NODES
              )
            """.replaceAll("ROOT_OR_ANALYSIS_NODES",NodeService.ROOT_OR_ANALYSIS_NODES)
                        .replaceAll("ANALYSIS_NODES",NodeService.ANALYSIS_NODES))
            .setParameter("groupId", groupId)
            .executeUpdate();
        if (updated > 0) {
            invalidateInFlightNodeGraphs();
        }
        return updated;
    }

    /**
     * Nulls out all existing value data for a specific node.
     * Called when a user explicitly sets ephemeral to DISCARD on a node.
     *
     * @return the number of values whose data was nulled
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public int nullifyNodeData(long nodeId) {
        List<Number> ids = em.createNativeQuery("""
                UPDATE value SET data = NULL
                WHERE node_id = :nodeId AND data IS NOT NULL
                RETURNING id
                """)
                .setParameter("nodeId", nodeId)
                .getResultList();
        if (ids.isEmpty()) {
            return 0;
        }
        org.hibernate.Cache hibernateCache = em.getEntityManagerFactory()
                .unwrap(SessionFactory.class)
                .getCache();
        for (Number id : ids) {
            evictValueFromCache(hibernateCache, id.longValue());
        }
        invalidateSeriesNodeOnCommit(nodeId);
        return ids.size();
    }

}
