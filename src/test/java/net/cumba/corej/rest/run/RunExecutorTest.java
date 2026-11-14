package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.core.report.ReportAssembler;
import net.cumba.corej.core.report.ValidationReportBuilder;
import net.cumba.corej.core.run.CancelledException;
import net.cumba.corej.core.run.StudyValidationResult;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.report.ReportStore;
import net.cumba.corej.rest.session.SessionRegistry;
import net.cumba.datatable.report.ValidationReport;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Queue/cancellation mechanics of {@link RunExecutor}, exercised with a controllable fake runner.
 */
class RunExecutorTest
{

    private RunExecutor executor;

    @AfterEach
    void tearDown()
    {
        if (executor != null)
        {
            executor.shutdown();
        }
    }


    private static CorejProperties propsWithParallelism(int n)
    {
        CorejProperties props = new CorejProperties();
        props.getRuns().setMaxParallel(n);
        return props;
    }


    /**
     * A temp-dir-backed, initialised report store. The fake runners write real report artifacts
     * into it (a run that succeeds must leave a retrievable report) and the run registry persists
     * run records beside them; an initialised store keeps those writes clean.
     */
    private static ReportStore tempReportStore()
    {
        try
        {
            Path dir = Files.createTempDirectory("corej-exec-test");
            CorejProperties props = new CorejProperties();
            props.getReports().setDir(dir.toString());
            ReportStore store = new ReportStore(props);
            var init = ReportStore.class.getDeclaredMethod("init");
            init.setAccessible(true);
            init.invoke(store);
            return store;
        }
        catch (IOException | ReflectiveOperationException e)
        {
            throw new IllegalStateException(e);
        }
    }


    private static RunRegistry tempRunRegistry()
    {
        return new RunRegistry(tempReportStore(), new CorejProperties());
    }


    /**
     * A session registry stub: execution-log assembly looks up the run's session, but these tests
     * use a fake runner with no real session, so a mock (whose {@code get} returns null) is enough
     * — log persistence fails quietly and never affects the run status under test.
     */
    private static SessionRegistry unusedSessions()
    {
        return mock(SessionRegistry.class);
    }


    private static CheckRun newRun(String id)
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null,
                null);
        return new CheckRun(id, "s1", req);
    }

    /** Runner that blocks each run on a shared latch until the test releases it. */
    private static final class GatedRunner implements CheckRunner
    {

        private final CountDownLatch firstStarted = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final AtomicInteger started = new AtomicInteger();

        @Override
        public StudyValidationResult run(CheckRun run)
        {
            started.incrementAndGet();
            firstStarted.countDown();
            try
            {
                if (!release.await(5, TimeUnit.SECONDS))
                {
                    throw new IllegalStateException("runner not released in time");
                }
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                CancelledException cancelled = new CancelledException("study validation cancelled");
                cancelled.initCause(e);
                throw cancelled;
            }
            if (run.isCancelRequested())
            {
                throw new CancelledException("study validation cancelled");
            }
            return emptyResult();
        }


        void awaitFirstStarted() throws InterruptedException
        {
            assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
        }


        void releaseAll()
        {
            release.countDown();
        }
    }

    @Test
    void secondRunStaysPendingWhilePoolIsFull() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                tempReportStore(), unusedSessions(), new RunLogDebugCapture());

        CheckRun run1 = newRun("r1");
        CheckRun run2 = newRun("r2");
        executor.submit(run1);
        runner.awaitFirstStarted();

        executor.submit(run2);
        // Single worker is busy with run1, so run2 cannot have started.
        assertThat(run1.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run2.status()).isEqualTo(RunStatus.PENDING);

        runner.releaseAll();
        executor.awaitTerminal(run1, 5);
        executor.awaitTerminal(run2, 5);
        assertThat(run1.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run2.status()).isEqualTo(RunStatus.SUCCEEDED);
    }


    @Test
    void awaitTerminalTimesOutWhileRunning() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                tempReportStore(), unusedSessions(), new RunLogDebugCapture());

        CheckRun run = newRun("r1");
        executor.submit(run);
        runner.awaitFirstStarted();

        executor.awaitTerminal(run, 1);
        assertThat(run.status()).isEqualTo(RunStatus.RUNNING);

        runner.releaseAll();
        executor.awaitTerminal(run, 5);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
    }


    @Test
    void cancelQueuedRunIsPulledBeforeStart() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                tempReportStore(), unusedSessions(), new RunLogDebugCapture());

        CheckRun run1 = newRun("r1");
        CheckRun run2 = newRun("r2");
        executor.submit(run1);
        runner.awaitFirstStarted();
        executor.submit(run2); // queued behind the busy worker

        executor.requestCancel(run2);
        assertThat(run2.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run2.future()).isNotNull();
        assertThat(run2.future().isCancelled()).as("the queued task is pulled").isTrue();

        runner.releaseAll();
        executor.awaitTerminal(run1, 5);
        assertThat(run1.status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    /** Runner that always throws the given exception, to drive the failure path. */
    private static final class ThrowingRunner implements CheckRunner
    {

        private final RuntimeException toThrow;

        ThrowingRunner(RuntimeException toThrow)
        {
            this.toThrow = toThrow;
        }


        @Override
        public StudyValidationResult run(CheckRun run)
        {
            throw toThrow;
        }
    }

    @Test
    void runnerExceptionAppendsStackTraceToRunLogAndPersistedLog() throws Exception
    {
        // A shared store so the persisted RunLog (assembled with a null session) is readable.
        ReportStore store = tempReportStore();
        RunRegistry registry = new RunRegistry(store, new CorejProperties());
        ThrowingRunner runner = new ThrowingRunner(new IllegalStateException("boom-marker"));
        executor = new RunExecutor(propsWithParallelism(1), registry, runner, store,
                unusedSessions(), new RunLogDebugCapture());

        CheckRun run = newRun("rfail");
        executor.submit(run);
        executor.awaitTerminal(run, 5);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);

        // The live in-memory tail carries the rendered stack trace.
        assertThat(run.logLines())
                .anyMatch(l -> l.startsWith("ERROR ") && l.contains("IllegalStateException"));
        assertThat(run.logLines()).anyMatch(l -> l.startsWith("ERROR ") && l.contains("at "));

        // The persisted RunLog carries the same lines (assembled from run.logLines()).
        var persisted = store.loadLog(run.id());
        assertThat(persisted.logLines())
                .anyMatch(l -> l.startsWith("ERROR ") && l.contains("IllegalStateException"));
        assertThat(persisted.logLines()).anyMatch(l -> l.startsWith("ERROR ") && l.contains("at "));
    }


    /**
     * The smallest engine result a run can legitimately produce: no findings, no dataset summaries.
     * Deliberately NOT {@code null} — F-rest-01 defines a null engine result as a failed run, so a
     * fake that returns null no longer exercises the success path (see
     * {@link #aNullEngineResultFailsTheRunRatherThanSucceeding()}).
     */
    private static StudyValidationResult emptyResult()
    {
        ValidationReport report = new ValidationReportBuilder().build();
        ReportAssembler.Conformance conformance = ReportAssembler.Conformance.builder()
                .standard("sdtmig").version("3-4").build();
        return new StudyValidationResult(report, conformance, List.of(), List.of(), 0, 0.0,
                List.of(), Map.of(), Set.of());
    }

    /** Runner that returns whatever it is given, including {@code null}. */
    private static final class FixedRunner implements CheckRunner
    {

        private final @Nullable StudyValidationResult result;

        FixedRunner(@Nullable StudyValidationResult result)
        {
            this.result = result;
        }


        @Override
        @SuppressWarnings("NullAway")
        public StudyValidationResult run(CheckRun run)
        {
            return result;
        }
    }

    /**
     * F-rest-01. A null engine result skips every artifact persist, so marking the run SUCCEEDED
     * leaves a run that reports success while /report, /report-v2, /findings and /dataset-groups
     * all answer 409. It is a failed run and must read as one.
     */
    @Test
    void aNullEngineResultFailsTheRunRatherThanSucceeding()
    {
        ReportStore store = tempReportStore();
        executor = new RunExecutor(propsWithParallelism(1),
                new RunRegistry(store, new CorejProperties()), new FixedRunner(null), store,
                unusedSessions(), new RunLogDebugCapture());

        CheckRun run = newRun("rnull");
        executor.submit(run);
        executor.awaitTerminal(run, 5);

        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.failureMessage()).contains("no validation result");
        assertThat(run.failureKind()).isEqualTo(FailureKind.EXECUTION);
        assertThat(store.hasReport(run.id())).isFalse();
    }


    /**
     * REST L1 (review round 1): the old-format-store remedy depends on whether seeding is on.
     * Seeding OFF prescribes the switch and never {@code refresh=true} (an old store is rebuilt
     * without it); seeding ON names the start-up seeding failure instead of the switch again.
     */
    @Test
    void anOldFormatStoreFailureNamesTheRemedyThatFitsTheSeedingSwitch()
    {
        IOException failure = new IOException("The metadata store cannot be read.",
                new net.cumba.cdisc.metadata.store.StoreFormatException(Path.of("s.zip"), 1, 3));

        IOException newer = new IOException("The metadata store cannot be read.",
                new net.cumba.cdisc.metadata.store.StoreFormatException(Path.of("s.zip"), 99, 3));
        // Review round 2 (M-NEWER b): a NEWER-build store wants an upgrade or a deliberate
        // refresh - regardless of the seeding switch, and never the plain enable-seeding text.
        for (boolean seeding : new boolean[]
        {
                false, true
        })
        {
            assertThat(RunExecutor.failureMessage(newer, seeding)).contains("Upgrade this service")
                    .contains("corej.cache-seed.refresh=true")
                    .doesNotContain("Set corej.cache-seed.enabled=true")
                    .doesNotContain("did not replace this store");
        }

        String seedingOff = RunExecutor.failureMessage(failure, false);
        assertThat(seedingOff).startsWith("The metadata store cannot be read.")
                .contains("corej.cache-seed.enabled=true").doesNotContain("(with refresh=true)")
                .contains("without corej.cache-seed.refresh=true");

        String seedingOn = RunExecutor.failureMessage(failure, true);
        assertThat(seedingOn).contains("did not replace this store").contains("start-up log")
                .doesNotContain("Set corej.cache-seed.enabled=true");

        assertThat(RunExecutor.failureMessage(new IOException("plain"), true)).isEqualTo("plain");
    }


    /**
     * CQ10 (a) (PLAN-ct-packages-default-and-ts-source): the engine's CT abort tells the user to
     * fill the CT Packages field, so this surface appends its own spelling of it — since
     * PLAN-feature-rest-report-surface RS1 (C6) the request's {@code ctPackages} — for the Trial
     * Summary source and the define source alike, and leaves every other failure alone.
     */
    @Test
    void aCtAbortNamesTheRemedyThisSurfaceCanFollow()
    {
        String ts = "The Trial Summary (TS) states controlled-terminology package"
                + " 'sdtmct-2023-12-15' (TSVCDREF \"CDISC CT\", TSVCDVER \"2023-12-15\"), which is"
                + " not held by the metadata store at s.zip. Seed the store with it, or "
                + net.cumba.corej.core.run.CtPresence.CT_FIELD_HATCH
                + " - an explicit selection takes the Trial Summary out of play.";
        for (boolean seeding : new boolean[]
        {
                false, true
        })
        {
            assertThat(RunExecutor.failureMessage(
                    new net.cumba.corej.core.run.StudyValidationException(ts), seeding))
                            .startsWith(ts).endsWith(RunExecutor.CT_HATCH_REMEDY)
                            .contains("re-seed the server's metadata store")
                            // RS1 (C6): the service HAS the field now - the remedy names it
                            .contains("'ctPackages'").contains("GET /api/meta/run-options")
                            .doesNotContain("has no CT Packages field");
        }
        assertThat(RunExecutor.failureMessage(new net.cumba.corej.core.run.StudyValidationException(
                "Controlled-terminology package 'sdtmct-2020-01-01' was requested, but it is not"
                        + " held by the metadata store at s.zip."),
                true)).doesNotContain(RunExecutor.CT_HATCH_REMEDY);
    }


    /**
     * 5e last LOW (PLAN-ct-packages-default-and-ts-source): re-seeding helps a published package
     * the store lacks, never one no CDISC CT release carries ({@code CtPresence.UNKNOWN_RELEASE})
     * nor a malformed id ({@code CtPresence.MALFORMED_ID}) — such an abort gets the field remedy
     * without the re-seed advice.
     */
    @Test
    void aCtAbortForAnUnknownReleaseOmitsTheReSeedRemedy()
    {
        String hatch = net.cumba.corej.core.run.CtPresence.CT_FIELD_HATCH
                + " - an explicit selection takes the define's declaration out of play.";
        String unknown = "The Define-XML declares controlled-terminology package"
                + " 'sdtmct-2023-12-16' (def:Standards), which is not held by the metadata store at"
                + " s.zip; " + net.cumba.corej.core.run.CtPresence.UNKNOWN_RELEASE
                + ". Correct the date, or " + hatch;
        String unseeded = "The Define-XML declares controlled-terminology package"
                + " 'sdtmct-2023-12-15' (def:Standards), which is not held by the metadata store at"
                + " s.zip. Seed the store with it, or " + hatch;
        String malformed = "The Define-XML declares controlled-terminology package"
                + " 'sdtmct-Draft' (def:Standards), which "
                + net.cumba.corej.core.run.CtPresence.MALFORMED_ID
                + " (expected <family>ct-<yyyy-mm-dd>). Correct the id, or " + hatch;
        for (boolean seeding : new boolean[]
        {
                false, true
        })
        {
            assertThat(RunExecutor.failureMessage(
                    new net.cumba.corej.core.run.StudyValidationException(unknown), seeding))
                            .startsWith(unknown).contains("'ctPackages'").doesNotContain("seed")
                            .doesNotContain("has no CT Packages field");
            assertThat(RunExecutor.failureMessage(
                    new net.cumba.corej.core.run.StudyValidationException(malformed), seeding))
                            .startsWith(malformed).contains("'ctPackages'").doesNotContain("seed")
                            .doesNotContain("has no CT Packages field");
            assertThat(RunExecutor.failureMessage(
                    new net.cumba.corej.core.run.StudyValidationException(unseeded), seeding))
                            .startsWith(unseeded).endsWith(RunExecutor.CT_HATCH_REMEDY)
                            .contains("re-seed the server's metadata store");
        }
    }


    /**
     * The counterpart: a real result succeeds AND leaves the report artifacts behind. Without this
     * the persist block has no coverage in either direction (the four VoidMethodCall mutants on it
     * were NO_COVERAGE).
     */
    @Test
    void aRealEngineResultSucceedsAndPersistsTheReport()
    {
        ReportStore store = tempReportStore();
        executor = new RunExecutor(propsWithParallelism(1),
                new RunRegistry(store, new CorejProperties()), new FixedRunner(emptyResult()),
                store, unusedSessions(), new RunLogDebugCapture());

        CheckRun run = newRun("rok");
        executor.submit(run);
        executor.awaitTerminal(run, 5);

        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.hasReport(run.id())).isTrue();
    }


    @Test
    void cancelRunningRunAbortsAtBoundary() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                tempReportStore(), unusedSessions(), new RunLogDebugCapture());

        CheckRun run = newRun("r1");
        executor.submit(run);
        runner.awaitFirstStarted();

        executor.requestCancel(run);
        assertThat(run.isCancelRequested()).isTrue();

        runner.releaseAll();
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(run.status()).isEqualTo(RunStatus.CANCELLED));
    }


    /**
     * A3-1: a cancel that reaches a running run only sets its flag. The run stays RUNNING, so its
     * session stays guarded as in flight, until the engine reaches its next cancellation check and
     * ends it CANCELLED, with no report.
     */
    @Test
    void cancellingARunningRunKeepsItRunningUntilTheBoundary() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        ReportStore store = tempReportStore();
        RunRegistry registry = new RunRegistry(store, new CorejProperties());
        executor = new RunExecutor(propsWithParallelism(1), registry, runner, store,
                unusedSessions(), new RunLogDebugCapture());
        CheckRun run = newRun("r-running");
        executor.submit(run);
        runner.awaitFirstStarted();

        executor.requestCancel(run);
        assertThat(run.status()).as("a running run is not marked by the cancel")
                .isEqualTo(RunStatus.RUNNING);
        assertThat(registry.hasInFlightRuns("s1")).isTrue();
        assertThat(run.future()).isNotNull();
        assertThat(run.future().isCancelled()).isFalse();

        runner.releaseAll();
        executor.awaitTerminal(run, 10);
        assertThat(run.future().isDone()).isTrue();
        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(store.hasReport(run.id())).isFalse();
        assertThat(persistedStatus(store, run.id())).isEqualTo("CANCELLED");
    }


    /**
     * A3-1b, RL-P1: a cancel that arrives after the engine's last cancellation check does not stop
     * the run; it ends SUCCEEDED with its report.
     */
    @Test
    void aCancelAfterTheLastBoundaryEndsSucceededWithItsReport() throws InterruptedException
    {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CheckRunner flagBlind = run ->
        {
            started.countDown();
            try
            {
                if (!release.await(5, TimeUnit.SECONDS))
                {
                    throw new IllegalStateException("runner not released in time");
                }
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return emptyResult();
        };
        ReportStore store = tempReportStore();
        executor = new RunExecutor(propsWithParallelism(1),
                new RunRegistry(store, new CorejProperties()), flagBlind, store, unusedSessions(),
                new RunLogDebugCapture());
        CheckRun run = newRun("r-late");
        executor.submit(run);
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

        executor.requestCancel(run);
        release.countDown();
        executor.awaitTerminal(run, 10);

        assertThat(run.future()).isNotNull();
        assertThat(run.future().isDone()).isTrue();
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.hasReport(run.id())).isTrue();
    }


    /**
     * A run that went CANCELLED between the worker's flag check and its start (the flag is not set
     * here, so the decisive read is the start's own refusal) never runs.
     */
    @Test
    void aRunCancelledBetweenTheFlagCheckAndTheStartNeverRuns()
    {
        AtomicInteger calls = new AtomicInteger();
        CheckRunner runner = run ->
        {
            calls.incrementAndGet();
            return emptyResult();
        };
        ReportStore store = tempReportStore();
        executor = new RunExecutor(propsWithParallelism(1),
                new RunRegistry(store, new CorejProperties()), runner, store, unusedSessions(),
                new RunLogDebugCapture());
        CheckRun run = newRun("r-between");
        run.markCancelled();

        executor.submit(run);
        executor.awaitTerminal(run, 5);

        assertThat(calls).as("a run cancelled before its start is never run").hasValue(0);
        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);
    }


    /** The run's state as the run registry last persisted it. */
    private static String persistedStatus(ReportStore aStore, String aRunId)
    {
        return aStore.loadAllRunRecords().records().stream().filter(r -> r.id().equals(aRunId))
                .map(RunRecord::status).findFirst().orElse("<not persisted>");
    }


    /**
     * A run whose cancellation was requested before a worker picked it up is cancelled without
     * running, and the cancellation is persisted.
     */
    @Test
    void aRunCancelledBeforeItStartsNeverRunsAndIsPersistedCancelled()
    {
        AtomicInteger calls = new AtomicInteger();
        CheckRunner runner = run ->
        {
            calls.incrementAndGet();
            return emptyResult();
        };
        ReportStore store = tempReportStore();
        executor = new RunExecutor(propsWithParallelism(1),
                new RunRegistry(store, new CorejProperties()), runner, tempReportStore(),
                unusedSessions(), new RunLogDebugCapture());
        CheckRun run = newRun("r-pre");
        run.requestCancel();

        executor.submit(run);
        executor.awaitTerminal(run, 5);

        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(calls).as("no work is done for a run cancelled before it started").hasValue(0);
        assertThat(persistedStatus(store, "r-pre")).isEqualTo("CANCELLED");
    }


    /** A queued run pulled by a cancel request is persisted as cancelled: it never runs. */
    @Test
    void aQueuedRunPulledByACancelIsPersistedCancelled() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        ReportStore store = tempReportStore();
        executor = new RunExecutor(propsWithParallelism(1),
                new RunRegistry(store, new CorejProperties()), runner, tempReportStore(),
                unusedSessions(), new RunLogDebugCapture());
        CheckRun first = newRun("r1");
        CheckRun queued = newRun("r2");
        executor.submit(first);
        runner.awaitFirstStarted();
        executor.submit(queued);

        executor.requestCancel(queued);

        assertThat(persistedStatus(store, "r2")).isEqualTo("CANCELLED");
        runner.releaseAll();
        executor.awaitTerminal(first, 5);
    }


    /**
     * The engine aborting at a boundary ({@code CancelledException}) ends the run CANCELLED, not
     * FAILED.
     */
    @Test
    void anEngineCancellationEndsTheRunCancelled()
    {
        CheckRunner runner = run ->
        {
            throw new CancelledException("study validation cancelled");
        };
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                tempReportStore(), unusedSessions(), new RunLogDebugCapture());
        CheckRun run = newRun("r-abort");

        executor.submit(run);
        executor.awaitTerminal(run, 5);

        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run.failureMessage()).isNull();
        assertThat(run.failureKind()).as("a cancelled run did not fail").isNull();
    }


    /**
     * An Error ends the run FAILED with its message (or, without one, its class name) and its stack
     * trace in the run log, rather than leaving the run RUNNING.
     */
    @Test
    void anErrorFailsTheRunWithItsMessageOrItsClassName()
    {
        for (Error error : List.of(new LinkageError("planted linkage failure"),
                new StackOverflowError()))
        {
            CheckRunner runner = run ->
            {
                throw error;
            };
            RunExecutor errors = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                    tempReportStore(), unusedSessions(), new RunLogDebugCapture());
            try
            {
                CheckRun run = newRun("r-error");
                errors.submit(run);
                errors.awaitTerminal(run, 5);

                assertThat(run.status()).isEqualTo(RunStatus.FAILED);
                assertThat(run.failureKind()).isEqualTo(FailureKind.EXECUTION);
                assertThat(run.failureMessage())
                        .isEqualTo(error.getMessage() != null ? error.getMessage()
                                : error.getClass().getSimpleName());
                assertThat(run.logLines())
                        .anyMatch(l -> l.startsWith("ERROR " + error.getClass().getName()));
            }
            finally
            {
                errors.shutdown();
            }
        }
    }


    /**
     * A failure while the failure itself is being recorded still leaves the run terminal: the last
     * guard marks it FAILED as terminated abnormally.
     */
    @Test
    void aFailureWhileRecordingAFailureStillEndsTheRunFailed()
    {
        RuntimeException poisoned = new IllegalStateException("engine failure")
        {

            private static final long serialVersionUID = 1L;

            @Override
            public void printStackTrace(java.io.PrintWriter aWriter)
            {
                throw new AssertionError("planted: the stack trace cannot be rendered");
            }
        };
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(),
                new ThrowingRunner(poisoned), tempReportStore(), unusedSessions(),
                new RunLogDebugCapture());
        CheckRun run = newRun("r-poisoned");

        executor.submit(run);
        executor.awaitTerminal(run, 5);

        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.failureMessage()).isEqualTo("Run terminated abnormally");
        assertThat(run.failureKind()).isEqualTo(FailureKind.EXECUTION);
    }


    /** A wait that is interrupted returns at once and keeps the thread's interrupt status. */
    @Test
    void anInterruptedWaitReturnsAndKeepsTheInterruptStatus() throws InterruptedException
    {
        GatedRunner runner = new GatedRunner();
        executor = new RunExecutor(propsWithParallelism(1), tempRunRegistry(), runner,
                tempReportStore(), unusedSessions(), new RunLogDebugCapture());
        CheckRun run = newRun("r-wait");
        executor.submit(run);
        runner.awaitFirstStarted();

        Thread.currentThread().interrupt();
        executor.awaitTerminal(run, 5);

        assertThat(Thread.interrupted()).as("the interrupt status is restored").isTrue();
        assertThat(run.status()).isEqualTo(RunStatus.RUNNING);
        runner.releaseAll();
        executor.awaitTerminal(run, 5);
    }


    /**
     * RO-T8 (PLAN-bugfix-archive-run-options-and-remote-exit-code, RO-D9): a failed run says why in
     * a structured kind - INPUT for exactly the failures a local CLI run reports as exit 2
     * ({@code StudyValidationException}, and {@code BadRunRequestException}, the request refusal
     * the CLI's usage error stands for), EXECUTION for everything else. The message is unchanged.
     */
    @Test
    void aFailedRunIsClassifiedAsTheLocalCliWouldExit()
    {
        record Case(Exception thrown, FailureKind kind)
        {
        }
        List<Case> cases = List.of(
                new Case(new net.cumba.corej.core.run.StudyValidationException(
                        "library contains no datasets."), FailureKind.INPUT),
                new Case(new BadRunRequestException("'ruleThreads' must be >= 1"),
                        FailureKind.INPUT),
                new Case(new IllegalStateException("engine broke"), FailureKind.EXECUTION),
                new Case(new IOException("disk full"), FailureKind.EXECUTION));
        for (Case c : cases)
        {
            CheckRunner runner = run ->
            {
                if (c.thrown() instanceof IOException io)
                {
                    throw io;
                }
                throw (RuntimeException) c.thrown();
            };
            RunExecutor classified = new RunExecutor(propsWithParallelism(1), tempRunRegistry(),
                    runner, tempReportStore(), unusedSessions(), new RunLogDebugCapture());
            try
            {
                CheckRun run = newRun("r-kind");
                classified.submit(run);
                classified.awaitTerminal(run, 5);

                assertThat(run.status()).isEqualTo(RunStatus.FAILED);
                assertThat(run.failureKind()).as(c.thrown().toString()).isEqualTo(c.kind());
                assertThat(run.failureMessage())
                        .isEqualTo(RunExecutor.failureMessage(c.thrown(), false));
                assertThat(RunExecutor.failureKind(c.thrown())).isEqualTo(c.kind());
            }
            finally
            {
                classified.shutdown();
            }
        }
    }
}
