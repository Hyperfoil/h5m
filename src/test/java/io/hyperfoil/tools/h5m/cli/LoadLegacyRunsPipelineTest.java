package io.hyperfoil.tools.h5m.cli;

import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.*;

public class LoadLegacyRunsPipelineTest {

    @Test
    public void parseTestSpecs_single_multi_per_test_limits_and_all() {
        assertEquals(List.of(), LoadLegacyRuns.parseTestSpecs(null, 100));
        assertEquals(List.of(), LoadLegacyRuns.parseTestSpecs("  ", 100));
        assertEquals(List.of(), LoadLegacyRuns.parseTestSpecs("-1", 100));

        assertEquals(
                List.of(new LoadLegacyRuns.TestSpec(148L, 400)),
                LoadLegacyRuns.parseTestSpecs("148", 400));

        assertEquals(
                List.of(
                        new LoadLegacyRuns.TestSpec(339L, 200),
                        new LoadLegacyRuns.TestSpec(148L, 200)),
                LoadLegacyRuns.parseTestSpecs("339, 148", 200));

        assertEquals(
                List.of(
                        new LoadLegacyRuns.TestSpec(339L, 150),
                        new LoadLegacyRuns.TestSpec(148L, 400),
                        new LoadLegacyRuns.TestSpec(113L, -1)),
                LoadLegacyRuns.parseTestSpecs("339:150, 148:400, 113", -1));

        assertThrows(IllegalArgumentException.class, () -> LoadLegacyRuns.parseTestSpecs("148:10:20", -1));
        assertThrows(IllegalArgumentException.class, () -> LoadLegacyRuns.parseTestSpecs("-5", -1));
    }

    @Test
    public void parallel_fetchers_preserve_strict_order_with_out_of_order_completion() throws Exception {
        long[] ids = LongStream.rangeClosed(1, 24).toArray();
        List<Long> consumedIds = new ArrayList<>();
        List<Long> parsedIds = new ArrayList<>();
        AtomicInteger openFetchers = new AtomicInteger();
        AtomicInteger maxConcurrentFetchers = new AtomicInteger();
        AtomicInteger closedFetchers = new AtomicInteger();

        LoadLegacyRuns.StageStats stats = LoadLegacyRuns.processParallelIds(
                ids,
                4,
                6,
                () -> {
                    int now = openFetchers.incrementAndGet();
                    maxConcurrentFetchers.accumulateAndGet(now, Math::max);
                    return new LoadLegacyRuns.RunFetcher() {
                        @Override
                        public byte[] fetch(long runId) throws Exception {
                            // Slow down earlier/odd runs so parallel workers finish out of order
                            if ((runId & 1L) == 1L) {
                                Thread.sleep(6);
                            }
                            return ("{\"id\":" + runId + "}").getBytes(StandardCharsets.UTF_8);
                        }

                        @Override
                        public void close() {
                            openFetchers.decrementAndGet();
                            closedFetchers.incrementAndGet();
                        }
                    };
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> {
                    consumedIds.add(id);
                    JqValue val = parsedSupplier.get();
                    assertNotNull(val);
                    parsedIds.add(((JqNumber) ((JqObject) val).get("id")).longValue());
                });

        assertEquals(24, consumedIds.size());
        for (int i = 0; i < 24; i++) {
            assertEquals(i + 1L, consumedIds.get(i));
            assertEquals(i + 1L, parsedIds.get(i));
        }
        assertEquals(0, openFetchers.get(), "All fetcher connections must be closed");
        assertEquals(4, closedFetchers.get());
        assertTrue(maxConcurrentFetchers.get() >= 2, "Expected parallel fetcher concurrency");
        assertTrue(stats.fetchNanos() > 0);
        assertTrue(stats.parseNanos() > 0);
    }

    @Test
    public void bounds_prefetch_window_ahead_of_consumer() throws Exception {
        long[] ids = LongStream.rangeClosed(1, 16).toArray();
        int prefetchWindow = 3;
        AtomicInteger fetched = new AtomicInteger();
        AtomicInteger consumed = new AtomicInteger();
        AtomicInteger maxAhead = new AtomicInteger();
        CountDownLatch firstConsumed = new CountDownLatch(1);

        LoadLegacyRuns.processParallelIds(
                ids,
                4,
                prefetchWindow,
                () -> new LoadLegacyRuns.RunFetcher() {
                    @Override
                    public byte[] fetch(long runId) {
                        int f = fetched.incrementAndGet();
                        int ahead = f - consumed.get();
                        maxAhead.accumulateAndGet(ahead, Math::max);
                        return ("{\"id\":" + runId + "}").getBytes(StandardCharsets.UTF_8);
                    }

                    @Override
                    public void close() {
                    }
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> {
                    if (id == 1) {
                        Thread.sleep(30);
                        firstConsumed.countDown();
                    }
                    parsedSupplier.get();
                    consumed.incrementAndGet();
                });

        assertTrue(firstConsumed.await(5, TimeUnit.SECONDS));
        assertEquals(16, consumed.get());
        assertTrue(maxAhead.get() <= prefetchWindow + 1,
                "Expected prefetch to stay bounded by window, but maxAhead was " + maxAhead.get());
    }

    @Test
    public void skips_missing_rows_gracefully() throws Exception {
        long[] ids = new long[] { 10L, 20L, 30L };
        List<Long> nonNullIds = new ArrayList<>();

        LoadLegacyRuns.processParallelIds(
                ids,
                2,
                4,
                () -> new LoadLegacyRuns.RunFetcher() {
                    @Override
                    public byte[] fetch(long runId) {
                        return runId == 20L ? null : ("{\"id\":" + runId + "}").getBytes(StandardCharsets.UTF_8);
                    }

                    @Override
                    public void close() {
                    }
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> {
                    JqValue val = parsedSupplier.get();
                    if (val != null) {
                        nonNullIds.add(id);
                    }
                });

        assertEquals(List.of(10L, 30L), nonNullIds);
    }

    @Test
    public void propagates_fetcher_sql_exception_and_closes_all_connections() {
        long[] ids = LongStream.rangeClosed(1, 20).toArray();
        AtomicInteger openFetchers = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();

        SQLException thrown = assertThrows(SQLException.class, () -> LoadLegacyRuns.processParallelIds(
                ids,
                3,
                4,
                () -> {
                    openFetchers.incrementAndGet();
                    return new LoadLegacyRuns.RunFetcher() {
                        @Override
                        public byte[] fetch(long runId) throws Exception {
                            if (runId == 2L) {
                                throw new SQLException("simulated Horreum drop");
                            }
                            return ("{\"id\":" + runId + "}").getBytes(StandardCharsets.UTF_8);
                        }

                        @Override
                        public void close() {
                            openFetchers.decrementAndGet();
                        }
                    };
                },
                () -> cancelled.set(true),
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> {
                    Thread.sleep(10);
                    parsedSupplier.get();
                }));

        assertEquals("simulated Horreum drop", thrown.getMessage());
        assertEquals(0, openFetchers.get(), "All fetcher connections must close on error");
        assertTrue(cancelled.get());
    }

    @Test
    public void propagates_parse_exception_and_cancels_active_fetchers() {
        long[] ids = LongStream.rangeClosed(1, 50).toArray();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicInteger openFetchers = new AtomicInteger();

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> LoadLegacyRuns.processParallelIds(
                ids,
                3,
                4,
                () -> {
                    openFetchers.incrementAndGet();
                    return new LoadLegacyRuns.RunFetcher() {
                        @Override
                        public byte[] fetch(long runId) {
                            return (runId == 2L ? "{bad json" : "{\"id\":" + runId + "}")
                                    .getBytes(StandardCharsets.UTF_8);
                        }

                        @Override
                        public void close() {
                            openFetchers.decrementAndGet();
                        }
                    };
                },
                () -> cancelled.set(true),
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> parsedSupplier.get()));

        assertNotNull(thrown);
        assertEquals(0, openFetchers.get());
        assertTrue(cancelled.get());
    }

    @Test
    public void consumer_failure_unblocks_waiting_workers_and_closes_connections() {
        long[] ids = LongStream.rangeClosed(1, 40).toArray();
        AtomicInteger openFetchers = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> LoadLegacyRuns.processParallelIds(
                ids,
                3,
                3,
                () -> {
                    openFetchers.incrementAndGet();
                    return new LoadLegacyRuns.RunFetcher() {
                        @Override
                        public byte[] fetch(long runId) {
                            return ("{\"id\":" + runId + "}").getBytes(StandardCharsets.UTF_8);
                        }

                        @Override
                        public void close() {
                            openFetchers.decrementAndGet();
                        }
                    };
                },
                () -> cancelled.set(true),
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> {
                    if (id == 1L) {
                        Thread.sleep(30);
                        throw new IllegalStateException("consumer failed");
                    }
                    parsedSupplier.get();
                }));

        assertEquals("consumer failed", thrown.getMessage());
        assertEquals(0, openFetchers.get());
        assertTrue(cancelled.get());
    }

    @Test
    public void handles_empty_run_list() throws Exception {
        AtomicInteger opened = new AtomicInteger();
        LoadLegacyRuns.StageStats stats = LoadLegacyRuns.processParallelIds(
                new long[0],
                4,
                6,
                () -> {
                    opened.incrementAndGet();
                    throw new AssertionError("Should not open fetchers for empty run list");
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                (id, parsedSupplier) -> fail("Should not consume any runs"));

        assertEquals(0, opened.get());
        assertEquals(0L, stats.fetchNanos());
        assertEquals(0L, stats.parseNanos());
    }
}
