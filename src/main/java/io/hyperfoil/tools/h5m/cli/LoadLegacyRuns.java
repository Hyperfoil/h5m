package io.hyperfoil.tools.h5m.cli;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.h5m.svc.ValueService;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalPropertiesReader;
import io.hyperfoil.tools.h5m.api.Folder;
import io.hyperfoil.tools.h5m.api.svc.ProcessingServiceInterface;
import io.hyperfoil.tools.h5m.svc.FolderService;
import io.hyperfoil.tools.h5m.svc.UploadPayloadCodec;
import io.hyperfoil.tools.h5m.svc.WorkService;
import jakarta.inject.Inject;

import org.aesh.command.Command;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;
import org.aesh.readline.prompt.Prompt;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

@CommandDefinition(name = "load-runs", description = "Import run data from a legacy Horreum PostgreSQL database and process through the node graph", generateHelp = true)
public class LoadLegacyRuns implements Command<H5mCommandInvocation> {

    @Inject
    FolderService folderService;

    @Inject
    ValueService valueService;

    @Inject
    ProcessingServiceInterface processingService;

    @Inject
    WorkService workService;

    @Option(name = "username", acceptNameWithoutDashes = true, description = "legacy db username", defaultValue = "quarkus")
    String username;

    @Option(name = "password", acceptNameWithoutDashes = true, description = "legacy db password", defaultValue = "quarkus")
    String password;

    @Option(name = "url", acceptNameWithoutDashes = true, description = "legacy connection url", defaultValue = "jdbc:postgresql://0.0.0.0:")
    String url;

    @Option(name = "testId", acceptNameWithoutDashes = true, description = "test ID(s) to load (e.g. '148', '339,148', or '339:200,148:400'). Loads all if unspecified")
    String testId;

    @Option(name = "limit", acceptNameWithoutDashes = true, description = "max runs to load per test", defaultValue = "-1")
    int limit;

    @Option(name = "offset", acceptNameWithoutDashes = true, description = "how many runs to skip", defaultValue = "-1")
    int offset;

    @Option(name = "batch", acceptNameWithoutDashes = true, description = "max runs to batch at once", defaultValue = "-1")
    int batch;

    @Option(name = "fetchers", acceptNameWithoutDashes = true, description = "parallel legacy DB fetch connections (ignored when pause is set)", defaultValue = "4")
    int fetchers;

    @Option(name = "pause", acceptNameWithoutDashes = true, description = "pause for user input after every batch", hasValue = false, defaultValue = "false")
    boolean pause;

    record TestSpec(long testId, int limit) {}

    /**
     * Parse the {@code testId} CLI option into ordered {@link TestSpec} entries.
     * Supports single IDs ({@code "148"}), comma-separated lists ({@code "339,148"}),
     * and optional per-test limits ({@code "339:200,148:400"}). Empty/null or {@code "-1"}
     * returns an empty list meaning "load all legacy tests".
     */
    static List<TestSpec> parseTestSpecs(String testIdSpec, int defaultLimit) {
        if (testIdSpec == null || testIdSpec.isBlank()) {
            return List.of();
        }
        String trimmed = testIdSpec.trim();
        if ("-1".equals(trimmed)) {
            return List.of();
        }
        String[] parts = trimmed.split(",");
        List<TestSpec> specs = new ArrayList<>(parts.length);
        for (String raw : parts) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            int colon = token.indexOf(':');
            long id;
            int specLimit = defaultLimit;
            if (colon >= 0) {
                if (token.indexOf(':', colon + 1) >= 0) {
                    throw new IllegalArgumentException("Invalid testId spec: '" + token + "' (expected id or id:limit)");
                }
                id = Long.parseLong(token.substring(0, colon).trim());
                specLimit = Integer.parseInt(token.substring(colon + 1).trim());
            } else {
                id = Long.parseLong(token);
            }
            if (id < 0) {
                throw new IllegalArgumentException("Invalid testId: " + id);
            }
            specs.add(new TestSpec(id, specLimit));
        }
        return specs;
    }

    @Override
    public CommandResult execute(H5mCommandInvocation invocation) throws InterruptedException {
        try {
            return doExecute(invocation);
        } catch (Exception e) {
            invocation.println("Error: " + e.getMessage());
            return CommandResult.FAILURE;
        }
    }

    private CommandResult doExecute(H5mCommandInvocation invocation) throws Exception {
        List<TestSpec> requestedSpecs = parseTestSpecs(testId, limit);
        int fetcherCount = pause ? 1 : Math.max(1, fetchers);

        Map<String, String> props = new HashMap<>();
        props.put(AgroalPropertiesReader.MAX_SIZE, String.valueOf(fetcherCount));
        props.put(AgroalPropertiesReader.MIN_SIZE, "1");
        props.put(AgroalPropertiesReader.INITIAL_SIZE, "1");
        props.put(AgroalPropertiesReader.MAX_LIFETIME_S, "57");
        props.put(AgroalPropertiesReader.ACQUISITION_TIMEOUT_S, "54");
        props.put(AgroalPropertiesReader.PRINCIPAL, username);
        props.put(AgroalPropertiesReader.CREDENTIAL, password);
        props.put(AgroalPropertiesReader.PROVIDER_CLASS_NAME, "org.postgresql.Driver");
        props.put(AgroalPropertiesReader.JDBC_URL, url);
        AgroalDataSource ds = AgroalDataSource.from(new AgroalPropertiesReader()
                .readProperties(props)
                .get());

        try {
            record TestEntry(long id, String name, int limit) {}
            List<TestEntry> tests = new ArrayList<>();
            try (Connection connection = ds.getConnection()) {
                if (!requestedSpecs.isEmpty()) {
                    try (PreparedStatement statement = connection.prepareStatement("select name from test where id = ?")) {
                        for (TestSpec spec : requestedSpecs) {
                            statement.setLong(1, spec.testId());
                            try (ResultSet rs = statement.executeQuery()) {
                                if (rs.next()) {
                                    tests.add(new TestEntry(spec.testId(), rs.getString("name"), spec.limit()));
                                } else {
                                    invocation.println("Legacy test not found: id=" + spec.testId());
                                }
                            }
                        }
                    }
                } else {
                    try (Statement statement = connection.createStatement();
                         ResultSet rs = statement.executeQuery("select id,name from test order by id asc")) {
                        while (rs.next()) {
                            tests.add(new TestEntry(rs.getLong(1), rs.getString(2), limit));
                        }
                    }
                }
            }
            invocation.println("loaded " + tests.size() + " legacy tests");

            long allStartNanos = System.nanoTime();
            int totalLoadedRuns = 0;
            for (TestEntry entry : tests) {
                long currentTestId = entry.id();
                String name = entry.name();
                int testLimit = entry.limit();
                Folder folder = folderService.find(name);
                if (folder == null) {
                    invocation.println("Failed to find Folder for test " + name + " id=" + currentTestId);
                    continue;
                }

                long testStartNanos = System.nanoTime();
                if (pause) {
                    totalLoadedRuns += loadTestInteractive(ds, invocation, currentTestId, name, folder, testLimit);
                } else {
                    totalLoadedRuns += loadTestParallel(ds, invocation, currentTestId, name, folder, testLimit, fetcherCount, testStartNanos);
                }
            }
            if (tests.size() > 1) {
                double allSec = (System.nanoTime() - allStartNanos) / 1_000_000_000.0;
                invocation.println(String.format("loaded total %d runs across %d tests in %.1fs",
                        totalLoadedRuns, tests.size(), allSec));
            }
        } finally {
            ds.close();
        }
        return CommandResult.SUCCESS;
    }

    private int loadTestInteractive(AgroalDataSource ds, H5mCommandInvocation invocation,
                                    long currentTestId, String name, Folder folder, int testLimit) throws Exception {
        long testStartNanos = System.nanoTime();
        try (Connection connection = ds.getConnection()) {
            printTestLoadHeader(connection, invocation, currentTestId, name, testLimit);
            String runQuery = buildRunQuery("select id,data from run where testid = ? and trashed = false order by id asc", testLimit, offset);
            connection.setAutoCommit(false);
            try (PreparedStatement ps = connection.prepareStatement(runQuery)) {
                ps.setFetchSize(batch > 0 ? Math.max(5, batch) : 5);
                bindRunQueryParams(ps, currentTestId, testLimit, offset);
                int count = 0;
                int batchCount = 0;
                Deque<Long> inFlight = new ArrayDeque<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        if (Thread.interrupted()) throw new InterruptedException("Import interrupted");
                        Long id = rs.getLong(1);
                        invocation.println(name + " " + id);
                        // Parse into a flat JqDocument tape and wrap lazily — avoids
                        // eager per-node Java object allocation for untouched subtrees
                        // and enables direct tape-to-bytes serialization on persist.
                        byte[] bytes = rs.getBytes("data");
                        JqValue data = JqValues.parseDocument(bytes).toLazyJqValue();
                        UploadPayloadCodec.PreparedPayload prepared = UploadPayloadCodec.compress(bytes);
                        inFlight.addLast(valueService.createRootValue(folder.id(), data, prepared));
                        count++;
                        batchCount++;
                        if (batch > 0 && batchCount >= batch) {
                            long batchStart = System.currentTimeMillis();
                            invocation.println("waiting for batch of " + batchCount + " to complete");
                            while (!inFlight.isEmpty()) {
                                processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                            }
                            invocation.println(String.format("batch complete in %.1fs", (System.currentTimeMillis() - batchStart) / 1000.0));
                            invocation.getShell().readLine(new Prompt("Press Enter to continue..."));
                            batchCount = 0;
                        }
                    }
                }
                if (!inFlight.isEmpty()) {
                    long finalStart = System.currentTimeMillis();
                    invocation.println("waiting for final " + inFlight.size() + " uploads to complete");
                    while (!inFlight.isEmpty()) {
                        processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                    }
                    invocation.println(String.format("final batch complete in %.1fs", (System.currentTimeMillis() - finalStart) / 1000.0));
                }
                invocation.println(String.format("loaded %d runs in %.1fs",
                        count, (System.nanoTime() - testStartNanos) / 1_000_000_000.0));
                return count;
            } finally {
                connection.setAutoCommit(true);
            }
        }
    }

    private int loadTestParallel(AgroalDataSource ds, H5mCommandInvocation invocation,
                                 long currentTestId, String name, Folder folder, int testLimit,
                                 int fetcherCount, long testStartNanos) throws Exception {
        long[] runIds;
        try (Connection connection = ds.getConnection()) {
            printTestLoadHeader(connection, invocation, currentTestId, name, testLimit);
            runIds = queryRunIds(connection, currentTestId, testLimit, offset);
        }
        if (runIds.length == 0) {
            invocation.println("loaded 0 runs in 0.0s");
            return 0;
        }

        int activeFetchers = Math.min(fetcherCount, runIds.length);
        // Keep enough slots ahead of main so all fetcher connections stay busy
        // while bounding peak in-flight multi-MB payloads in heap.
        int prefetchWindow = Math.max(activeFetchers + 2, batch > 0 ? Math.min(batch + 2, 8) : 6);
        int[] loadedCount = new int[1];
        int[] completedReport = new int[1];
        long[] windowStartRef = new long[] { System.currentTimeMillis() };
        long[] persistNanos = new long[1];
        long[] awaitNanos = new long[1];
        long[] mainWaitNanos = new long[1];
        AtomicLong compressNanos = new AtomicLong();
        Deque<Long> inFlight = new ArrayDeque<>();
        Set<PreparedStatement> activeStatements = ConcurrentHashMap.newKeySet();

        StageStats stats = processParallelIdsGeneric(
                runIds,
                activeFetchers,
                prefetchWindow,
                () -> {
                    Connection conn = ds.getConnection();
                    try {
                        PreparedStatement ps = conn.prepareStatement("select data from run where id = ?");
                        activeStatements.add(ps);
                        return new RunFetcher() {
                            @Override
                            public byte[] fetch(long runId) throws Exception {
                                ps.setLong(1, runId);
                                try (ResultSet rs = ps.executeQuery()) {
                                    return rs.next() ? rs.getBytes(1) : null;
                                }
                            }

                            @Override
                            public void close() throws Exception {
                                activeStatements.remove(ps);
                                try {
                                    ps.close();
                                } finally {
                                    conn.close();
                                }
                            }
                        };
                    } catch (Throwable t) {
                        try {
                            conn.close();
                        } catch (Throwable suppressed) {
                            t.addSuppressed(suppressed);
                        }
                        throw t;
                    }
                },
                () -> {
                    for (PreparedStatement ps : activeStatements) {
                        try {
                            ps.cancel();
                        } catch (Exception ignored) {
                        }
                    }
                },
                bytes -> {
                    JqValue data = JqValues.parseDocument(bytes).toLazyJqValue();
                    long tComp = System.nanoTime();
                    UploadPayloadCodec.PreparedPayload payload = UploadPayloadCodec.compress(bytes);
                    compressNanos.addAndGet(System.nanoTime() - tComp);
                    return new PreparedRun(data, payload);
                },
                (id, preparedSupplier) -> {
                    if (Thread.interrupted()) throw new InterruptedException("Import interrupted");
                    invocation.println(name + " " + id);
                    if (batch > 0 && inFlight.size() >= batch) {
                        long t0 = System.nanoTime();
                        processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                        awaitNanos[0] += System.nanoTime() - t0;
                        completedReport[0]++;
                        if (completedReport[0] >= batch) {
                            long now = System.currentTimeMillis();
                            invocation.println(String.format("batch complete in %.1fs", (now - windowStartRef[0]) / 1000.0));
                            windowStartRef[0] = now;
                            completedReport[0] = 0;
                        }
                    }
                    long tWait = System.nanoTime();
                    PreparedRun prepared = preparedSupplier.get();
                    mainWaitNanos[0] += System.nanoTime() - tWait;
                    if (prepared == null) {
                        return;
                    }
                    long tPersist = System.nanoTime();
                    long rootId = valueService.createRootValue(folder.id(), prepared.data(), prepared.payload());
                    persistNanos[0] += System.nanoTime() - tPersist;
                    inFlight.addLast(rootId);
                    loadedCount[0]++;
                });

        int count = loadedCount[0];
        int completedSinceReport = completedReport[0];
        long windowStart = windowStartRef[0];
        if (!inFlight.isEmpty()) {
            long finalStart = System.currentTimeMillis();
            invocation.println("waiting for final " + inFlight.size() + " uploads to complete");
            while (!inFlight.isEmpty()) {
                long t0 = System.nanoTime();
                processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                awaitNanos[0] += System.nanoTime() - t0;
                completedSinceReport++;
                if (batch > 0 && completedSinceReport >= batch) {
                    long now = System.currentTimeMillis();
                    invocation.println(String.format("batch complete in %.1fs", (now - windowStart) / 1000.0));
                    windowStart = now;
                    completedSinceReport = 0;
                }
            }
            invocation.println(String.format("final batch complete in %.1fs", (System.currentTimeMillis() - finalStart) / 1000.0));
        }

        double totalSec = (System.nanoTime() - testStartNanos) / 1_000_000_000.0;
        double waitSec = mainWaitNanos[0] / 1_000_000_000.0;
        double persistSec = persistNanos[0] / 1_000_000_000.0;
        double awaitSec = awaitNanos[0] / 1_000_000_000.0;
        double fetchSec = stats.fetchNanos() / 1_000_000_000.0;
        double compressSec = compressNanos.get() / 1_000_000_000.0;
        double parseSec = Math.max(0.0, (stats.parseNanos() - compressNanos.get()) / 1_000_000_000.0);
        invocation.println(String.format(
                "loaded %d runs in %.1fs (mainWait=%.1fs persist=%.1fs await=%.1fs | workers fetch=%.1fs parse=%.1fs compress=%.1fs, fetchers=%d)",
                count, totalSec, waitSec, persistSec, awaitSec, fetchSec, parseSec, compressSec, activeFetchers));
        return count;
    }

    private static void printTestLoadHeader(Connection connection, H5mCommandInvocation invocation,
                                            long currentTestId, String name, int testLimit) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement("select count(id) from run where testid = ? and trashed = false")) {
            ps.setLong(1, currentTestId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long totalRuns = rs.getLong(1);
                    long toLoad = testLimit > 0 ? Math.min(totalRuns, testLimit) : totalRuns;
                    invocation.println("loading " + toLoad + " of " + totalRuns + " uploads to " + name);
                }
            }
        }
    }

    private static long[] queryRunIds(Connection connection, long currentTestId, int testLimit, int runOffset) throws Exception {
        String idQuery = buildRunQuery("select id from run where testid = ? and trashed = false order by id asc", testLimit, runOffset);
        long[] ids = new long[testLimit > 0 ? Math.min(testLimit, 4096) : 256];
        int size = 0;
        try (PreparedStatement ps = connection.prepareStatement(idQuery)) {
            ps.setFetchSize(1000);
            bindRunQueryParams(ps, currentTestId, testLimit, runOffset);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (size == ids.length) {
                        ids = Arrays.copyOf(ids, ids.length * 2);
                    }
                    ids[size++] = rs.getLong(1);
                }
            }
        }
        return size == ids.length ? ids : Arrays.copyOf(ids, size);
    }

    private static String buildRunQuery(String baseQuery, int testLimit, int runOffset) {
        StringBuilder sb = new StringBuilder(baseQuery);
        if (testLimit > 0) {
            sb.append(" limit ?");
        }
        if (runOffset > 0) {
            sb.append(" offset ?");
        }
        return sb.toString();
    }

    private static void bindRunQueryParams(PreparedStatement ps, long currentTestId, int testLimit, int runOffset) throws Exception {
        ps.setLong(1, currentTestId);
        int idx = 2;
        if (testLimit > 0) {
            ps.setInt(idx++, testLimit);
        }
        if (runOffset > 0) {
            ps.setInt(idx, runOffset);
        }
    }

    interface RunFetcher extends AutoCloseable {
        /** Fetch raw JSON bytes for {@code runId}, or {@code null} if no longer present. */
        byte[] fetch(long runId) throws Exception;
    }

    @FunctionalInterface
    interface RunFetcherFactory {
        RunFetcher open() throws Exception;
    }

    record StageStats(long fetchNanos, long parseNanos) {}

    @FunctionalInterface
    interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    record PreparedRun(JqValue data, UploadPayloadCodec.PreparedPayload payload) {}

    @FunctionalInterface
    interface ParsedRunConsumer {
        void accept(long id, CheckedSupplier<JqValue> parsed) throws Exception;
    }

    @FunctionalInterface
    interface GenericRunConsumer<T> {
        void accept(long id, CheckedSupplier<T> parsed) throws Exception;
    }

    static StageStats processParallelIds(long[] runIds,
                                         int fetcherCount,
                                         int prefetchWindow,
                                         RunFetcherFactory fetcherFactory,
                                         Runnable cancelActive,
                                         Function<byte[], JqValue> parser,
                                         ParsedRunConsumer consumer) throws Exception {
        return processParallelIdsGeneric(
                runIds, fetcherCount, prefetchWindow, fetcherFactory, cancelActive, parser, consumer::accept);
    }

    /**
     * Fetches and parses {@code runIds} concurrently across {@code fetcherCount}
     * worker threads (each owning one {@link RunFetcher} connection) bounded by
     * {@code prefetchWindow}, while delivering parsed results to {@code consumer}
     * on the calling thread in strict {@code runIds} index order.
     */
    static <T> StageStats processParallelIdsGeneric(long[] runIds,
                                                    int fetcherCount,
                                                    int prefetchWindow,
                                                    RunFetcherFactory fetcherFactory,
                                                    Runnable cancelActive,
                                                    Function<byte[], T> parser,
                                                    GenericRunConsumer<T> consumer) throws Exception {
        if (fetcherCount < 1) {
            throw new IllegalArgumentException("fetcherCount must be >= 1");
        }
        if (prefetchWindow < 1) {
            throw new IllegalArgumentException("prefetchWindow must be >= 1");
        }
        if (runIds.length == 0) {
            return new StageStats(0L, 0L);
        }

        int workersCount = Math.min(fetcherCount, runIds.length);
        Semaphore permits = new Semaphore(prefetchWindow);
        AtomicInteger nextIndex = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<Throwable> workerError = new AtomicReference<>();
        AtomicInteger remainingWorkers = new AtomicInteger(workersCount);
        AtomicLong fetchNanos = new AtomicLong();
        AtomicLong parseNanos = new AtomicLong();
        ConcurrentHashMap<Integer, CompletableFuture<T>> slots = new ConcurrentHashMap<>();

        List<Thread> workers = new ArrayList<>(workersCount);
        for (int w = 0; w < workersCount; w++) {
            final int workerId = w;
            Thread t = new Thread(() -> {
                try (RunFetcher fetcher = fetcherFactory.open()) {
                    while (!cancelled.get()) {
                        permits.acquire();
                        int idx = nextIndex.getAndIncrement();
                        if (idx >= runIds.length || cancelled.get()) {
                            permits.release();
                            break;
                        }
                        CompletableFuture<T> slot = slots.computeIfAbsent(idx, _ -> new CompletableFuture<>());
                        try {
                            long tFetch = System.nanoTime();
                            byte[] bytes = fetcher.fetch(runIds[idx]);
                            fetchNanos.addAndGet(System.nanoTime() - tFetch);
                            if (cancelled.get()) {
                                slot.completeExceptionally(new CancellationException("Import cancelled"));
                                break;
                            }
                            T parsed = null;
                            if (bytes != null) {
                                long tParse = System.nanoTime();
                                parsed = parser.apply(bytes);
                                parseNanos.addAndGet(System.nanoTime() - tParse);
                            }
                            slot.complete(parsed);
                        } catch (Throwable ex) {
                            if (!cancelled.get()) {
                                workerError.compareAndSet(null, ex);
                                cancelled.set(true);
                            }
                            slot.completeExceptionally(ex);
                            failAllSlots(slots, ex);
                            break;
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Throwable ex) {
                    if (!cancelled.get()) {
                        workerError.compareAndSet(null, ex);
                        cancelled.set(true);
                    }
                    failAllSlots(slots, ex);
                } finally {
                    if (remainingWorkers.decrementAndGet() == 0) {
                        Throwable err = workerError.get();
                        if (err != null) {
                            failAllSlots(slots, err);
                        } else if (cancelled.get()) {
                            failAllSlots(slots, new CancellationException("Import cancelled"));
                        }
                    }
                }
            }, "h5m-legacy-fetch-" + workerId);
            t.setDaemon(true);
            workers.add(t);
            t.start();
        }

        boolean completedNormally = false;
        try {
            for (int idx = 0; idx < runIds.length; idx++) {
                CompletableFuture<T> slot = slots.computeIfAbsent(idx, _ -> new CompletableFuture<>());
                // Re-check workerError AFTER publishing slot in `slots` so a concurrent
                // worker failure cannot slip between failAllSlots() and slot insertion.
                rethrowIfFailed(workerError.get());
                final int currentIdx = idx;
                AtomicBoolean consumed = new AtomicBoolean();
                try {
                    consumer.accept(runIds[idx], () -> {
                        try {
                            return awaitFuture(slot);
                        } finally {
                            if (consumed.compareAndSet(false, true)) {
                                slots.remove(currentIdx);
                                permits.release();
                            }
                        }
                    });
                } finally {
                    if (consumed.compareAndSet(false, true)) {
                        slots.remove(currentIdx);
                        permits.release();
                    }
                }
            }
            rethrowIfFailed(workerError.get());
            completedNormally = true;
            return new StageStats(fetchNanos.get(), parseNanos.get());
        } finally {
            cancelled.set(true);
            if (!completedNormally && cancelActive != null) {
                try {
                    cancelActive.run();
                } catch (Exception ignored) {
                }
            }
            for (Thread t : workers) {
                t.interrupt();
            }
            for (Thread t : workers) {
                joinUninterruptibly(t);
            }
            slots.clear();
        }
    }

    private static <T> void failAllSlots(ConcurrentHashMap<Integer, CompletableFuture<T>> slots, Throwable err) {
        for (CompletableFuture<T> f : slots.values()) {
            f.completeExceptionally(err);
        }
    }

    private static <T> T awaitFuture(Future<T> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception ex) {
                throw ex;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(cause);
        }
    }

    private static void rethrowIfFailed(Throwable error) throws Exception {
        if (error == null) {
            return;
        }
        if (error instanceof Exception ex) {
            throw ex;
        }
        if (error instanceof Error err) {
            throw err;
        }
        throw new RuntimeException(error);
    }

    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        try {
            while (thread.isAlive()) {
                try {
                    thread.join();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
