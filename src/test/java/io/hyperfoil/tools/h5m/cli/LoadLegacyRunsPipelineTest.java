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

import static org.junit.jupiter.api.Assertions.*;

public class LoadLegacyRunsPipelineTest {

    @Test
    public void preserves_strict_order_with_out_of_order_parse_completion() throws Exception {
        int total = 20;
        List<Long> consumedIds = new ArrayList<>();
        List<Long> parsedIds = new ArrayList<>();

        LoadLegacyRuns.processPipelined(
                sink -> {
                    for (long id = 1; id <= total; id++) {
                        byte[] json = ("{\"id\":" + id + "}").getBytes(StandardCharsets.UTF_8);
                        if (!sink.emit(id, json)) {
                            break;
                        }
                    }
                },
                null,
                bytes -> {
                    JqValue val = JqValues.parseDocument(bytes).toLazyJqValue();
                    long id = ((JqNumber) ((JqObject) val).get("id")).longValue();
                    // Delay odd ids longer than even ids so background tasks finish out of order
                    if ((id & 1L) == 1L) {
                        try {
                            Thread.sleep(5);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return val;
                },
                4,
                2,
                (id, parsedSupplier) -> {
                    consumedIds.add(id);
                    JqValue val = parsedSupplier.get();
                    parsedIds.add(((JqNumber) ((JqObject) val).get("id")).longValue());
                });

        assertEquals(total, consumedIds.size());
        for (int i = 0; i < total; i++) {
            assertEquals(i + 1L, consumedIds.get(i));
            assertEquals(i + 1L, parsedIds.get(i));
        }
    }

    @Test
    public void bounds_prefetch_ahead_of_consumer() throws Exception {
        int prefetchDepth = 2;
        AtomicInteger produced = new AtomicInteger();
        AtomicInteger maxAhead = new AtomicInteger();
        AtomicInteger consumed = new AtomicInteger();
        CountDownLatch firstConsumed = new CountDownLatch(1);

        LoadLegacyRuns.processPipelined(
                sink -> {
                    for (long id = 1; id <= 12; id++) {
                        byte[] json = ("{\"id\":" + id + "}").getBytes(StandardCharsets.UTF_8);
                        if (!sink.emit(id, json)) {
                            break;
                        }
                        int p = produced.incrementAndGet();
                        int ahead = p - consumed.get();
                        maxAhead.accumulateAndGet(ahead, Math::max);
                    }
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                prefetchDepth,
                2,
                (id, parsedSupplier) -> {
                    if (id == 1) {
                        // Give producer time to fill the bounded queue and block on put()
                        Thread.sleep(30);
                        firstConsumed.countDown();
                    }
                    parsedSupplier.get();
                    consumed.incrementAndGet();
                });

        assertTrue(firstConsumed.await(5, TimeUnit.SECONDS));
        assertEquals(12, consumed.get());
        // Producer can be at most prefetchDepth items ahead (plus 1 in-flight item just taken)
        assertTrue(maxAhead.get() <= prefetchDepth + 1,
                "Expected producer to stay bounded, but maxAhead was " + maxAhead.get());
    }

    @Test
    public void propagates_producer_exception_without_deadlock() {
        SQLException thrown = assertThrows(SQLException.class, () -> LoadLegacyRuns.processPipelined(
                sink -> {
                    sink.emit(1L, "{\"id\":1}".getBytes(StandardCharsets.UTF_8));
                    throw new SQLException("simulated legacy db drop");
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                4,
                2,
                (id, parsedSupplier) -> {
                    Thread.sleep(20);
                    parsedSupplier.get();
                }));
        assertEquals("simulated legacy db drop", thrown.getMessage());
    }

    @Test
    public void propagates_parse_exception_and_cancels_producer() {
        AtomicBoolean cancelledSource = new AtomicBoolean();
        RuntimeException thrown = assertThrows(RuntimeException.class, () -> LoadLegacyRuns.processPipelined(
                sink -> {
                    for (long id = 1; id <= 100; id++) {
                        byte[] payload = (id == 2 ? "{bad json" : "{\"id\":" + id + "}")
                                .getBytes(StandardCharsets.UTF_8);
                        if (!sink.emit(id, payload)) {
                            break;
                        }
                    }
                },
                () -> cancelledSource.set(true),
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                2,
                2,
                (id, parsedSupplier) -> parsedSupplier.get()));
        assertNotNull(thrown);
        assertTrue(cancelledSource.get(), "Expected cancelSource to be invoked when aborting mid-stream");
    }

    @Test
    public void consumer_failure_unblocks_full_queue_producer() {
        AtomicBoolean cancelledSource = new AtomicBoolean();
        AtomicBoolean producerExited = new AtomicBoolean();
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> LoadLegacyRuns.processPipelined(
                sink -> {
                    try {
                        for (long id = 1; id <= 50; id++) {
                            if (!sink.emit(id, ("{\"id\":" + id + "}").getBytes(StandardCharsets.UTF_8))) {
                                break;
                            }
                        }
                    } finally {
                        producerExited.set(true);
                    }
                },
                () -> cancelledSource.set(true),
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                2,
                2,
                (id, parsedSupplier) -> {
                    if (id == 1) {
                        // Let producer fill queue and block on put()
                        Thread.sleep(30);
                        throw new IllegalStateException("consumer failed");
                    }
                    parsedSupplier.get();
                }));
        assertEquals("consumer failed", thrown.getMessage());
        assertTrue(producerExited.get(), "Producer thread must exit before processPipelined returns");
        assertTrue(cancelledSource.get(), "Expected cancelSource to be invoked");
    }

    @Test
    public void handles_empty_stream() throws Exception {
        AtomicInteger consumed = new AtomicInteger();
        LoadLegacyRuns.processPipelined(
                sink -> {
                    // no rows
                },
                null,
                bytes -> JqValues.parseDocument(bytes).toLazyJqValue(),
                4,
                2,
                (id, parsedSupplier) -> consumed.incrementAndGet());
        assertEquals(0, consumed.get());
    }
}
