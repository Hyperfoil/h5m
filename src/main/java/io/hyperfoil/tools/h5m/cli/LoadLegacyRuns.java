package io.hyperfoil.tools.h5m.cli;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.hyperfoil.tools.h5m.svc.ValueService;
import io.agroal.api.AgroalDataSource;
import io.agroal.api.configuration.supplier.AgroalPropertiesReader;
import io.hyperfoil.tools.h5m.api.Folder;
import io.hyperfoil.tools.h5m.api.svc.ProcessingServiceInterface;
import io.hyperfoil.tools.h5m.svc.FolderService;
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
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

    @Option(name = "testId", acceptNameWithoutDashes = true, description = "specify which test to load. Loads all if unspecified")
    Long testId;

    @Option(name = "limit", acceptNameWithoutDashes = true, description = "max runs to load", defaultValue = "-1")
    int limit;

    @Option(name = "offset", acceptNameWithoutDashes = true, description = "how many runs to skip", defaultValue = "-1")
    int offset;

    @Option(name = "batch", acceptNameWithoutDashes = true, description = "max runs to batch at once", defaultValue = "-1")
    int batch;

    @Option(name = "pause", acceptNameWithoutDashes = true, description = "pause for user input after every batch", hasValue = false, defaultValue = "false")
    boolean pause;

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
        Map<String, String> props = new HashMap<>();
        props.put(AgroalPropertiesReader.MAX_SIZE, "1");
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

        Map<Long, String> tests = new HashMap<>();
        try (Connection connection = ds.getConnection()) {
            if (testId != null && testId > -1) {
                try (PreparedStatement statement = connection.prepareStatement("select name from test where id = ?")) {
                    statement.setLong(1, testId);
                    try (ResultSet rs = statement.executeQuery()) {
                        while (rs.next()) {
                            tests.put(testId, rs.getString("name"));
                        }
                    }
                }
            } else {
                try (Statement statement = connection.createStatement()) {
                    try (ResultSet rs = statement.executeQuery("select id,name from test")) {
                        while (rs.next()) {
                            tests.put(rs.getLong(1), rs.getString(2));
                        }
                    }
                }
            }
            invocation.println("loaded " + tests.size() + " legacy tests");
            for (Long testId : tests.keySet()) {
                String name = tests.get(testId);
                Folder folder = folderService.find(name);
                if (folder == null) {
                    invocation.println("Failed to find Folder for test " + name + " id=" + testId);
                    continue;
                }
                try (PreparedStatement ps = connection.prepareStatement("select count(id) from run where testid = ? and trashed = false")) {
                    ps.setLong(1, testId);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            long totalRuns = rs.getLong(1);
                            long toLoad = limit > 0 ? Math.min(totalRuns, limit) : totalRuns;
                            invocation.println("loading " + toLoad + " of " + totalRuns + " uploads to " + name);
                        }
                    }
                }
                String runQuery = limit > 0
                        ? "select id,data from run where testid = ? and trashed = false order by id asc limit ?"
                        : "select id,data from run where testid = ? and trashed = false order by id asc";
                if (offset > 0) {
                    runQuery += " offset ?";
                }
                connection.setAutoCommit(false);
                try (PreparedStatement ps = connection.prepareStatement(runQuery)) {
                    ps.setFetchSize(batch > 0 ? Math.max(5, batch) : 5);
                    ps.setLong(1, testId);
                    if (limit > 0) ps.setInt(2, limit);
                    if (offset > 0) {
                        if (limit > 0) {
                            ps.setInt(3, offset);
                        } else {
                            ps.setInt(2, offset);
                        }
                    }
                    int count = 0;
                    int batchCount = 0;
                    int completedSinceReport = 0;
                    long windowStart = System.currentTimeMillis();
                    Deque<Long> inFlight = new ArrayDeque<>();
                    if (pause) {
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
                                inFlight.addLast(valueService.createRootValue(folder.id(), data));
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
                    } else {
                        // Bounded 3-stage pipeline: dedicated JDBC fetcher overlaps legacy
                        // DB/TLS reads with background JqDocument parsing and ordered
                        // createRootValue persistence on this thread.
                        int prefetchDepth = batch > 0 ? Math.max(2, Math.min(batch, 4)) : 4;
                        int parseThreads = Math.min(2, Math.max(1, Runtime.getRuntime().availableProcessors() / 2));
                        int[] loadedCount = new int[1];
                        int[] completedReport = new int[1];
                        long[] windowStartRef = new long[] { windowStart };
                        RunProducer producer = sink -> {
                            try (ResultSet rs = ps.executeQuery()) {
                                while (rs.next()) {
                                    long id = rs.getLong(1);
                                    byte[] bytes = rs.getBytes("data");
                                    if (!sink.emit(id, bytes)) {
                                        break;
                                    }
                                }
                            }
                        };
                        Runnable cancelQuery = () -> {
                            try {
                                ps.cancel();
                            } catch (Exception ignored) {
                            }
                        };
                        processPipelined(
                                producer,
                                cancelQuery,
                                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                                prefetchDepth,
                                parseThreads,
                                (id, parsedSupplier) -> {
                                    if (Thread.interrupted()) throw new InterruptedException("Import interrupted");
                                    invocation.println(name + " " + id);
                                    if (batch > 0 && inFlight.size() >= batch) {
                                        // Sliding-window pipelining: wait only for the oldest
                                        // upload while background threads fetch/parse ahead.
                                        processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                                        completedReport[0]++;
                                        if (completedReport[0] >= batch) {
                                            long now = System.currentTimeMillis();
                                            invocation.println(String.format("batch complete in %.1fs", (now - windowStartRef[0]) / 1000.0));
                                            windowStartRef[0] = now;
                                            completedReport[0] = 0;
                                        }
                                    }
                                    JqValue data = parsedSupplier.get();
                                    inFlight.addLast(valueService.createRootValue(folder.id(), data));
                                    loadedCount[0]++;
                                });
                        count = loadedCount[0];
                        completedSinceReport = completedReport[0];
                        windowStart = windowStartRef[0];
                    }
                    // Wait for any remaining uploads
                    if (!inFlight.isEmpty()) {
                        long finalStart = System.currentTimeMillis();
                        invocation.println("waiting for final " + inFlight.size() + " uploads to complete");
                        while (!inFlight.isEmpty()) {
                            processingService.awaitIngestion(inFlight.removeFirst(), 10, TimeUnit.MINUTES);
                            completedSinceReport++;
                            if (batch > 0 && !pause && completedSinceReport >= batch) {
                                long now = System.currentTimeMillis();
                                invocation.println(String.format("batch complete in %.1fs", (now - windowStart) / 1000.0));
                                windowStart = now;
                                completedSinceReport = 0;
                            }
                        }
                        invocation.println(String.format("final batch complete in %.1fs", (System.currentTimeMillis() - finalStart) / 1000.0));
                    }
                    invocation.println("loaded " + count + " runs");
                } finally {
                    connection.setAutoCommit(true);
                }
            }
        } finally {
            ds.close();
        }
        return CommandResult.SUCCESS;
    }

    @FunctionalInterface
    interface RawRunSink {
        boolean emit(long id, byte[] bytes) throws InterruptedException;
    }

    @FunctionalInterface
    interface RunProducer {
        void produce(RawRunSink sink) throws Exception;
    }

    @FunctionalInterface
    interface CheckedSupplier<T> {
        T get() throws Exception;
    }

    @FunctionalInterface
    interface ParsedRunConsumer {
        void accept(long id, CheckedSupplier<JqValue> parsed) throws Exception;
    }

    private record PendingRun(long id, Future<JqValue> parsed) {}

    private static final PendingRun END_OF_STREAM = new PendingRun(-1L, null);

    /**
     * Runs a bounded 3-stage pipeline: a dedicated producer thread streams raw rows,
     * a fixed parse pool parses them into lazy {@link JqValue} instances concurrently,
     * and the calling thread consumes results in strict producer order.
     */
    static void processPipelined(RunProducer producer,
                                 Runnable cancelSource,
                                 Function<byte[], JqValue> parser,
                                 int prefetchDepth,
                                 int parseThreads,
                                 ParsedRunConsumer consumer) throws Exception {
        if (prefetchDepth < 1) {
            throw new IllegalArgumentException("prefetchDepth must be >= 1");
        }
        if (parseThreads < 1) {
            throw new IllegalArgumentException("parseThreads must be >= 1");
        }
        BlockingQueue<PendingRun> queue = new ArrayBlockingQueue<>(prefetchDepth);
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean fetchDone = new AtomicBoolean();
        AtomicReference<Throwable> fetchError = new AtomicReference<>();
        AtomicInteger parseThreadIdx = new AtomicInteger();
        ExecutorService parseExecutor = Executors.newFixedThreadPool(parseThreads, r -> {
            Thread t = new Thread(r, "h5m-legacy-parse-" + parseThreadIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        Thread fetchThread = new Thread(() -> {
            RawRunSink sink = (id, bytes) -> {
                if (cancelled.get()) {
                    return false;
                }
                Future<JqValue> parsed = parseExecutor.submit(() -> parser.apply(bytes));
                try {
                    queue.put(new PendingRun(id, parsed));
                } catch (InterruptedException e) {
                    parsed.cancel(true);
                    Thread.currentThread().interrupt();
                    return false;
                }
                return !cancelled.get();
            };
            try {
                producer.produce(sink);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                if (!cancelled.get()) {
                    fetchError.compareAndSet(null, t);
                }
            } finally {
                fetchDone.set(true);
                while (!cancelled.get()) {
                    try {
                        if (queue.offer(END_OF_STREAM, 50, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }, "h5m-legacy-fetch");
        fetchThread.setDaemon(true);
        fetchThread.start();
        try {
            while (true) {
                PendingRun next = queue.take();
                if (next == END_OF_STREAM) {
                    break;
                }
                rethrowIfFailed(fetchError.get());
                consumer.accept(next.id(), () -> awaitFuture(next.parsed()));
            }
            rethrowIfFailed(fetchError.get());
        } finally {
            cancelled.set(true);
            if (!fetchDone.get() && cancelSource != null) {
                try {
                    cancelSource.run();
                } catch (Exception ignored) {
                }
            }
            fetchThread.interrupt();
            drainAndCancel(queue);
            joinUninterruptibly(fetchThread);
            drainAndCancel(queue);
            parseExecutor.shutdownNow();
            boolean interrupted = false;
            try {
                parseExecutor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static JqValue awaitFuture(Future<JqValue> future) throws Exception {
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

    private static void drainAndCancel(BlockingQueue<PendingRun> queue) {
        PendingRun pending;
        while ((pending = queue.poll()) != null) {
            if (pending.parsed() != null) {
                pending.parsed().cancel(true);
            }
        }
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
