package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import net.cumba.corej.core.report.ReportAssembler;
import net.cumba.corej.core.report.ValidationReportBuilder;
import net.cumba.corej.core.run.CancelledException;
import net.cumba.corej.core.run.StudyValidationResult;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.report.ReportStore;
import net.cumba.corej.rest.session.SessionRegistry;
import net.cumba.corej.rest.session.SessionRunGuard;
import net.cumba.corej.rest.web.CheckController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.HttpStatus;

/**
 * A run deleted ({@code DELETE /api/checks/{id}}) in the window after its terminal status is set
 * and before the status is written to disk must stay deleted: the late write may neither put its
 * run record back (it reappears after a restart) nor leave its execution log behind. The window is
 * forced, never waited for: a registry whose {@code persist} first stops at a latch — before any
 * write of the record — holds the writer exactly there while the delete runs on the test thread, so
 * the bounds below only decide how long a failing run takes.
 */
class RunDeleteRaceTest
{

    @TempDir
    Path tmp;

    private CorejProperties props;

    private ReportStore reports;

    private SessionRegistry sessions;

    private RunExecutor executor;

    /** How a started run ends; each ends through {@code execute}'s {@code finally} persist. */
    enum Ending
    {
        SUCCEEDED, FAILED, CANCELLED
    }


    /**
     * A registry whose first persist of {@link #target}'s terminal state stops before it writes
     * anything, until the test releases it. Every other persist passes straight through.
     */
    private static final class PausingRegistry extends RunRegistry
    {

        final CountDownLatch reached = new CountDownLatch(1);

        final CountDownLatch release = new CountDownLatch(1);

        private final String target;

        private final AtomicBoolean armed = new AtomicBoolean(true);

        PausingRegistry(ReportStore aStore, CorejProperties aProps, String aTarget)
        {
            super(aStore, aProps);
            target = aTarget;
        }


        @Override
        public void persist(CheckRun run)
        {
            if (run.id().equals(target) && run.status().isTerminal() && armed.getAndSet(false))
            {
                reached.countDown();
                await(release);
            }
            super.persist(run);
        }
    }


    /**
     * A report store whose write of {@link #target}'s terminal record stops halfway, at a latch.
     */
    private static final class PausingStore extends ReportStore
    {

        final CountDownLatch reached = new CountDownLatch(1);

        final CountDownLatch release = new CountDownLatch(1);

        private final String target;

        private final AtomicBoolean armed = new AtomicBoolean(true);

        PausingStore(CorejProperties aProps, String aTarget)
        {
            super(aProps);
            target = aTarget;
        }


        @Override
        public void persistRunRecord(RunRecord record)
        {
            if (record.id().equals(target) && RunStatus.valueOf(record.status()).isTerminal()
                    && armed.getAndSet(false))
            {
                reached.countDown();
                await(release);
            }
            super.persistRunRecord(record);
        }
    }

    @BeforeEach
    void setUp() throws IOException
    {
        props = new CorejProperties();
        props.getSessions().setDir(tmp.resolve("sessions").toString());
        props.getReports().setDir(tmp.resolve("reports").toString());
        props.getRuns().setMaxParallel(1);
        reports = initialised(new ReportStore(props));
        sessions = new SessionRegistry(props,
                new StaticListableBeanFactory().getBeanProvider(SessionRunGuard.class));
        invokeInit(sessions, SessionRegistry.class);
    }


    @AfterEach
    void tearDown()
    {
        if (executor != null)
        {
            executor.shutdown();
        }
    }


    private static void await(CountDownLatch aLatch)
    {
        try
        {
            if (!aLatch.await(10, TimeUnit.SECONDS))
            {
                throw new IllegalStateException("latch not released in time");
            }
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }


    /** Runs a report store's {@code @PostConstruct} (also for a subclass of it). */
    private static <T extends ReportStore> T initialised(T aStore)
    {
        invokeInit(aStore, ReportStore.class);
        return aStore;
    }


    private static void invokeInit(Object aBean, Class<?> aDeclaringType)
    {
        try
        {
            var init = aDeclaringType.getDeclaredMethod("init");
            init.setAccessible(true);
            init.invoke(aBean);
        }
        catch (ReflectiveOperationException e)
        {
            throw new IllegalStateException(e);
        }
    }


    private static StudyValidationResult emptyResult()
    {
        return new StudyValidationResult(new ValidationReportBuilder().build(),
                ReportAssembler.Conformance.builder().standard("sdtmig").version("3-4").build(),
                List.of(), List.of(), 0, 0.0, List.of(), Map.of(), Set.of());
    }


    private static CheckRunner endingWith(Ending anEnding)
    {
        return run -> switch (anEnding)
        {
        case SUCCEEDED -> emptyResult();
        case FAILED -> throw new IllegalStateException("engine failure");
        case CANCELLED -> throw new CancelledException("study validation cancelled");
        };
    }


    private CheckRun newRun(String anId)
    {
        String session = sessions.create().id();
        return new CheckRun(anId, session,
                new CheckRunRequest(null, null, null, null, null, null, null, null, null));
    }


    private CheckController controller(RunRegistry aRuns)
    {
        return new CheckController(sessions, aRuns, executor, reports, props);
    }


    /** The run's id among the records a restart would read. */
    private List<String> persistedIds()
    {
        return reports.loadAllRunRecords().records().stream().map(RunRecord::id).toList();
    }


    /** What a restart would make of the stored records. */
    private RunRegistry restarted()
    {
        RunRegistry fresh = new RunRegistry(reports, props);
        fresh.reload();
        return fresh;
    }


    private void assertGoneForGood(String aRunId)
    {
        assertThat(persistedIds()).as("no run record is written back after the delete")
                .doesNotContain(aRunId);
        assertThat(reports.hasLog(aRunId)).as("no execution log is written back").isFalse();
        assertThat(reports.hasReport(aRunId)).as("no report is left behind").isFalse();
        RunRegistry fresh = restarted();
        assertThatThrownBy(() -> fresh.get(aRunId)).as("the deleted run stays deleted on restart")
                .isInstanceOf(RunNotFoundException.class);
    }


    /**
     * A started run deleted after its terminal status is set but before {@code execute}'s
     * {@code finally} has persisted it: the terminal record and the execution log are not written
     * back. (A {@code SUCCEEDED} record written back would be dropped by the restart scan for its
     * missing report, so for that ending the record and the log on disk are the evidence.)
     */
    @ParameterizedTest
    @EnumSource(Ending.class)
    void aRunDeletedAsItEndsIsNotWrittenBack(Ending anEnding)
    {
        CheckRun run = newRun("r-end-" + anEnding);
        PausingRegistry runs = new PausingRegistry(reports, props, run.id());
        executor = new RunExecutor(props, runs, endingWith(anEnding), reports, sessions,
                new RunLogDebugCapture());
        executor.submit(run);
        await(runs.reached);
        assertThat(run.status().name()).isEqualTo(anEnding.name());

        assertThat(controller(runs).delete(run.id()).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);
        runs.release.countDown();
        executor.awaitTerminal(run, 10);

        assertThat(run.future().isDone()).as("the worker has left execute").isTrue();
        assertGoneForGood(run.id());
    }


    /**
     * A run whose cancel flag a worker reads before the cancel has marked it ({@code execute}'s
     * first branch) is marked {@code CANCELLED} and persisted by the worker; deleted in between, it
     * stays deleted.
     */
    @Test
    void aRunCancelledAtPickupAndDeletedIsNotWrittenBack()
    {
        CheckRun run = newRun("r-flag");
        PausingRegistry runs = new PausingRegistry(reports, props, run.id());
        executor = new RunExecutor(props, runs, endingWith(Ending.SUCCEEDED), reports, sessions,
                new RunLogDebugCapture());
        run.requestCancel();
        executor.submit(run);
        await(runs.reached);
        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);

        controller(runs).delete(run.id());
        runs.release.countDown();
        executor.awaitTerminal(run, 10);

        assertThat(run.future().isDone()).as("the worker has left execute").isTrue();
        assertGoneForGood(run.id());
    }


    /**
     * A queued run cancelled by a client is marked {@code CANCELLED} and persisted by the
     * cancelling thread; deleted by another client in between, it stays deleted.
     */
    @Test
    void aQueuedRunCancelledAndDeletedIsNotWrittenBack() throws InterruptedException
    {
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch free = new CountDownLatch(1);
        CheckRun first = newRun("r-busy");
        CheckRun queued = newRun("r-queued");
        PausingRegistry runs = new PausingRegistry(reports, props, queued.id());
        executor = new RunExecutor(props, runs, run ->
        {
            busy.countDown();
            await(free);
            return emptyResult();
        }, reports, sessions, new RunLogDebugCapture());
        executor.submit(first);
        await(busy);
        executor.submit(queued);
        Thread canceller = new Thread(() -> executor.requestCancel(queued), "canceller");
        canceller.start();
        await(runs.reached);
        assertThat(queued.status()).isEqualTo(RunStatus.CANCELLED);

        controller(runs).delete(queued.id());
        runs.release.countDown();
        canceller.join(10_000);
        free.countDown();
        executor.awaitTerminal(first, 10);

        assertThat(canceller.isAlive()).as("the cancel has returned").isFalse();
        assertGoneForGood(queued.id());
    }


    /**
     * A delete that arrives while the terminal record is being written waits for the write and then
     * removes it: the write is never left standing behind the delete. The delete runs on its own
     * thread; the record write is released once that thread is blocked or done, a state the test
     * reads, never a time it guesses.
     */
    @Test
    void aDeleteDuringTheTerminalWriteRemovesWhatTheWriteLeft() throws InterruptedException
    {
        CheckRun run = newRun("r-mid");
        PausingStore store = initialised(new PausingStore(props, run.id()));
        reports = store;
        RunRegistry runs = new RunRegistry(store, props);
        executor = new RunExecutor(props, runs, endingWith(Ending.FAILED), store, sessions,
                new RunLogDebugCapture());
        executor.submit(run);
        await(store.reached);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread deleter = new Thread(() ->
        {
            try
            {
                controller(runs).delete(run.id());
            }
            catch (RuntimeException e)
            {
                failure.set(e);
            }
        }, "deleter");
        deleter.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (deleter.isAlive() && deleter.getState() != Thread.State.BLOCKED
                && System.nanoTime() < deadline)
        {
            Thread.onSpinWait();
        }

        store.release.countDown();
        deleter.join(10_000);
        executor.awaitTerminal(run, 10);

        assertThat(deleter.isAlive()).as("the delete has returned").isFalse();
        assertThat(failure.get()).as("the delete succeeded").isNull();
        assertGoneForGood(run.id());
    }
}
