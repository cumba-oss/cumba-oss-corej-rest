package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.MetadataStoreWriter;
import net.cumba.cdisc.metadata.store.standards.StandardsMetadata;
import net.cumba.cdisc.metadata.store.standards.StandardsRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Verifies {@link RunLogDebugCapture} actually captures engine {@code System.Logger} DEBUG output
 * (the engine logs via {@code System.Logger}) into a per-run sink, including from spawned threads.
 */
@SpringBootTest
class RunLogDebugCaptureTest
{

    @TempDir
    private static Path base;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> base.resolve("sessions").toString());
        registry.add("corej.reports.dir", () -> base.resolve("reports").toString());
    }

    @Autowired
    private RunLogDebugCapture capture;

    @Test
    void capturesEngineDebugAndInfo()
    {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try
        {
            System.Logger log = System.getLogger("net.cumba.corej.core.TestLogger");
            log.log(System.Logger.Level.DEBUG, "engine debug line");
            log.log(System.Logger.Level.INFO, "engine info line");
        }
        finally
        {
            capture.end();
        }

        assertThat(lines).anyMatch(l -> l.contains("engine debug line"));
        // The appender is now the single, complete channel: INFO is captured here too.
        assertThat(lines).anyMatch(l -> l.startsWith("INFO") && l.contains("engine info line"));
    }


    /**
     * Review R2 MED-1: since PLAN-metadata-store-split a run executes the metadata store's and the
     * study readers' code outside the engine's logger tree, and their lines belong in the run log
     * too — here the store's real ADaM degrade line, which {@code StandardsMetadata.bind} logs at
     * INFO for a declared product the store lacks (the run then SKIPs the library-dependent rules,
     * and the run log is where the user learns why).
     */
    @Test
    void capturesTheMetadataStoresAdamDegradeLine(@TempDir Path aDir) throws IOException
    {
        Path file = aDir.resolve("empty-store.zip");
        new MetadataStoreWriter().productCatalogue(List.of()).publishedCtPackages(List.of())
                .write(file);
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try (MetadataStore store = MetadataStore.open(file))
        {
            assertThat(
                    StandardsMetadata.bind(store,
                            StandardsRequest.adam("adamig", "1-3",
                                    List.of("standards/adam/adamig-1-3"), List.of(), List.of())))
                                            .isEmpty();
        }
        finally
        {
            capture.end();
        }
        assertThat(lines).anyMatch(l -> l.startsWith("INFO")
                && l.contains("Metadata store cannot serve the declared ADaM products"));
    }


    /**
     * Every logger tree a run executes is tapped, at DEBUG too: the engine's, the metadata store's
     * ({@code cumba-cdisc}) and the study readers' ({@code cumba-datatable}).
     */
    @Test
    void capturesDebugFromEveryTreeARunExecutes()
    {
        List<String> trees = List.of("net.cumba.corej.core", "net.cumba.cdisc.metadata.store",
                "net.cumba.datatable.study");
        assertThat(RunLogDebugCapture.TAPPED_LOGGERS).containsExactlyElementsOf(trees);
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try
        {
            for (String tree : trees)
            {
                System.getLogger(tree + ".standards.Probe").log(System.Logger.Level.DEBUG,
                        "debug line of " + tree);
            }
        }
        finally
        {
            capture.end();
        }
        for (String tree : trees)
        {
            assertThat(lines).filteredOn(l -> l.equals("DEBUG debug line of " + tree)).as(tree)
                    .hasSize(1);
        }
    }


    @Test
    void capturesFromPropagatedWorkerThread() throws InterruptedException
    {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try
        {
            // A plain ThreadLocal no longer inherits the sink, so the worker picks it up via the
            // contextPropagator() task decorator (wrapped on the submitting thread).
            Runnable raw = () -> System.getLogger("net.cumba.corej.core.Worker")
                    .log(System.Logger.Level.DEBUG, "worker debug line");
            Runnable wrapped = capture.contextPropagator().apply(raw);
            Thread worker = new Thread(wrapped);
            worker.start();
            worker.join();
        }
        finally
        {
            capture.end();
        }

        assertThat(lines).anyMatch(l -> l.contains("worker debug line"));
    }


    @Test
    void capturesNothingWhenNoSinkActive()
    {
        // A sink that was active and has ended: nothing logged afterwards on this thread may
        // reach it (no NPE, no capture) — at DEBUG, or at INFO, which the appender still sees
        // once the engine logger is back at its configured level.
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        capture.end();

        System.Logger log = System.getLogger("net.cumba.corej.core.Idle");
        log.log(System.Logger.Level.DEBUG, "ignored debug line");
        log.log(System.Logger.Level.INFO, "ignored info line");

        assertThat(lines).isEmpty();
    }


    @Test
    void capturesEngineErrorEvenWithoutThrowable()
    {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try
        {
            // This appender is the only capture channel, so ERROR lines land here too.
            System.getLogger("net.cumba.corej.core.ErrTest").log(System.Logger.Level.ERROR,
                    "engine error line");
        }
        finally
        {
            capture.end();
        }
        assertThat(lines).anyMatch(l -> l.startsWith("ERROR") && l.contains("engine error line"));
    }


    @Test
    void rendersThrowableStackTraceFrames()
    {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try
        {
            Throwable t = new IllegalStateException("kaboom-marker");
            System.getLogger("net.cumba.corej.core.TraceTest").log(System.Logger.Level.ERROR,
                    "rule failed", t);
        }
        finally
        {
            capture.end();
        }
        // The message line is present and the rendered trace yields the exception class + an
        // 'at ' frame.
        assertThat(lines).anyMatch(l -> l.contains("rule failed"));
        assertThat(lines)
                .anyMatch(l -> l.contains("IllegalStateException") && l.contains("kaboom-marker"));
        assertThat(lines).anyMatch(l -> l.contains("\tat ") || l.contains(" at "));
    }


    @Test
    void capturesWarnAndInfoExactlyOnce()
    {
        List<String> lines = Collections.synchronizedList(new ArrayList<>());
        capture.begin(lines::add);
        try
        {
            System.Logger log = System.getLogger("net.cumba.corej.core.NoDup");
            log.log(System.Logger.Level.WARNING, "engine warn line");
            log.log(System.Logger.Level.INFO, "engine info line");
        }
        finally
        {
            capture.end();
        }
        // WARN/INFO message lines are now captured by the appender (the only channel) — and each
        // event produces exactly one message line, not a duplicate.
        assertThat(lines).filteredOn(l -> l.contains("engine warn line")).singleElement()
                .satisfies(l -> assertThat(l).startsWith("WARN"));
        assertThat(lines).filteredOn(l -> l.contains("engine info line")).singleElement()
                .satisfies(l -> assertThat(l).startsWith("INFO"));
    }


    /**
     * Two simulated runs share a single reused thread pool. With
     * {@link RunLogDebugCapture#contextPropagator()} re-binding each submitting run's sink onto the
     * worker for the task's duration, each run's sink must see only its own line — no cross-run
     * leakage even though the same pooled threads serve both runs.
     */
    // ⚠ The try-with-resources close() below awaits pool termination with no bound; a worker stuck
    // on a monitor ignores shutdownNow()'s interrupt. This bound turns that hang into a red.
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void contextPropagatorIsolatesConcurrentRunsOnAReusedPool() throws Exception
    {
        List<String> linesA = Collections.synchronizedList(new ArrayList<>());
        List<String> linesB = Collections.synchronizedList(new ArrayList<>());
        var propagator = capture.contextPropagator();
        java.util.concurrent.CountDownLatch ready = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        // close() (after the shutdownNow below) waits for the pool's threads to be gone.
        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors
                .newFixedThreadPool(2))
        {
            try
            {
                // Run A binds sink A on this thread, wraps + submits its task, then unbinds.
                capture.begin(linesA::add);
                Runnable taskA = propagator.apply(() -> emitOn("RunA", "line A", ready, go));
                capture.end();
                // Run B binds sink B, wraps + submits, unbinds.
                capture.begin(linesB::add);
                Runnable taskB = propagator.apply(() -> emitOn("RunB", "line B", ready, go));
                capture.end();

                var fa = pool.submit(taskA);
                var fb = pool.submit(taskB);
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown(); // release both at once so they genuinely interleave on the pool
                fa.get(5, TimeUnit.SECONDS);
                fb.get(5, TimeUnit.SECONDS);
            }
            finally
            {
                pool.shutdownNow();
            }
        }
        assertThat(linesA).anyMatch(l -> l.contains("line A"));
        assertThat(linesA).noneMatch(l -> l.contains("line B"));
        assertThat(linesB).anyMatch(l -> l.contains("line B"));
        assertThat(linesB).noneMatch(l -> l.contains("line A"));
    }


    private static void emitOn(String loggerLeaf, String message,
            java.util.concurrent.CountDownLatch ready, java.util.concurrent.CountDownLatch go)
    {
        ready.countDown();
        try
        {
            if (!go.await(5, TimeUnit.SECONDS))
            {
                throw new IllegalStateException("not released in time");
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        System.getLogger("net.cumba.corej.core." + loggerLeaf).log(System.Logger.Level.INFO,
                message);
    }
}
