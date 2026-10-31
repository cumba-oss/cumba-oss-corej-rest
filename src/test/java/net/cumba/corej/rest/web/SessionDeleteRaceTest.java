package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.cumba.corej.core.report.ReportAssembler;
import net.cumba.corej.core.report.ValidationReportBuilder;
import net.cumba.corej.core.run.StudyValidationResult;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.report.ReportStore;
import net.cumba.corej.rest.run.CheckRun;
import net.cumba.corej.rest.run.CheckRunRequest;
import net.cumba.corej.rest.run.CheckRunner;
import net.cumba.corej.rest.run.RunExecutor;
import net.cumba.corej.rest.run.RunLogDebugCapture;
import net.cumba.corej.rest.run.RunRegistry;
import net.cumba.corej.rest.session.Session;
import net.cumba.corej.rest.session.SessionBusyException;
import net.cumba.corej.rest.session.SessionNotFoundException;
import net.cumba.corej.rest.session.SessionRegistry;
import net.cumba.corej.rest.session.SessionRunGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

/**
 * RS15: deleting a session checked for in-flight runs and removed the session with no lock spanning
 * both, so a run started in between ran against a session whose directory was being deleted. The
 * interleaving is forced on the decisive read — the delete's in-flight check — by a guard that
 * answers first and then waits (bounded) for the start; a fix makes the start wait for the delete
 * instead, so the bound only decides how long the test takes, never its verdict.
 */
class SessionDeleteRaceTest
{

    @TempDir
    Path tmp;

    /** Runner holding every run in flight until the test ends. */
    private static final class HeldRunner implements CheckRunner
    {

        final CountDownLatch release = new CountDownLatch(1);

        @Override
        public StudyValidationResult run(CheckRun run) throws IOException
        {
            try
            {
                release.await(30, TimeUnit.SECONDS);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
            return new StudyValidationResult(new ValidationReportBuilder().build(),
                    ReportAssembler.Conformance.builder().standard("sdtmig").version("3-4").build(),
                    List.of(), List.of(), 0, 0.0, List.of(), Map.of(), Set.of());
        }
    }

    private static void init(Object aBean)
    {
        try
        {
            var init = aBean.getClass().getDeclaredMethod("init");
            init.setAccessible(true);
            init.invoke(aBean);
        }
        catch (ReflectiveOperationException e)
        {
            throw new IllegalStateException(e);
        }
    }


    private static ObjectProvider<SessionRunGuard> provider(SessionRunGuard aGuard)
    {
        return new ObjectProvider<>()
        {

            @Override
            public SessionRunGuard getObject()
            {
                return aGuard;
            }


            @Override
            public SessionRunGuard getObject(Object... args)
            {
                return aGuard;
            }


            @Override
            public SessionRunGuard getIfAvailable()
            {
                return aGuard;
            }


            @Override
            public SessionRunGuard getIfUnique()
            {
                return aGuard;
            }


            @Override
            public Iterator<SessionRunGuard> iterator()
            {
                return List.of(aGuard).iterator();
            }


            @Override
            public Stream<SessionRunGuard> stream()
            {
                return Stream.of(aGuard);
            }
        };
    }


    @Test
    void aRunStartedWhileItsSessionIsDeletedIsRefusedOrTheDeleteIs() throws Exception
    {
        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(tmp.resolve("sessions").toString());
        props.getReports().setDir(tmp.resolve("reports").toString());
        ReportStore reports = new ReportStore(props);
        init(reports);
        RunRegistry runs = new RunRegistry(reports, props);

        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        SessionRunGuard decisive = id ->
        {
            boolean busy = runs.hasInFlightRuns(id); // the decisive read ...
            checked.countDown();
            try
            {
                started.await(3, TimeUnit.SECONDS); // ... then a start may run, if it can
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
            }
            return busy;
        };
        SessionRegistry sessions = new SessionRegistry(props, provider(decisive));
        init(sessions);
        HeldRunner runner = new HeldRunner();
        RunExecutor executor = new RunExecutor(props, runs, runner, reports, sessions,
                new RunLogDebugCapture());
        CheckController controller = new CheckController(sessions, runs, executor, reports, props);
        CheckRunRequest request = JsonMapper.builder().build()
                .readValue("{\"rulesPackages\":[\"cdisc-sdtmig-3-4\"]}", CheckRunRequest.class);
        Session session = sessions.create();

        AtomicReference<String> deleted = new AtomicReference<>("?");
        AtomicReference<String> run = new AtomicReference<>("?");
        Thread deleter = new Thread(() ->
        {
            try
            {
                sessions.delete(session.id());
                deleted.set("deleted");
            }
            catch (SessionBusyException e)
            {
                deleted.set("refused");
            }
            catch (RuntimeException e)
            {
                deleted.set("error " + e);
            }
        });
        Thread starter = new Thread(() ->
        {
            try
            {
                controller.start(session.id(), request);
                run.set("started");
            }
            catch (SessionNotFoundException e)
            {
                run.set("refused");
            }
            catch (RuntimeException e)
            {
                run.set("error " + e);
            }
            finally
            {
                started.countDown();
            }
        });
        try
        {
            deleter.start();
            assertThat(checked.await(10, TimeUnit.SECONDS)).isTrue();
            starter.start();
            starter.join(15_000);
            deleter.join(15_000);
            assertThat(List.of(deleted.get(), run.get())).doesNotContain("?")
                    .allMatch(o -> !o.startsWith("error"));
            assertThat(deleted.get().equals("deleted") && run.get().equals("started"))
                    .as("deleted=%s run=%s: a run must never start on a session being deleted",
                            deleted.get(), run.get())
                    .isFalse();
        }
        finally
        {
            runner.release.countDown();
            var shutdown = RunExecutor.class.getDeclaredMethod("shutdown");
            shutdown.setAccessible(true);
            shutdown.invoke(executor);
        }
    }


    /**
     * A3-1: a cancel that reaches a running run only flags it; the run stays in flight until the
     * engine stops, so the session's files stay guarded against deletion all that time. Today's
     * defect marked the run CANCELLED at once and freed the files while the engine still read them.
     */
    @Test
    void aCancelledRunThatIsStillRunningKeepsItsSessionBusy() throws Exception
    {
        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(tmp.resolve("sessions").toString());
        props.getReports().setDir(tmp.resolve("reports").toString());
        ReportStore reports = new ReportStore(props);
        init(reports);
        RunRegistry runs = new RunRegistry(reports, props);
        SessionRegistry sessions = new SessionRegistry(props, provider(runs));
        init(sessions);
        CountDownLatch started = new CountDownLatch(1);
        HeldRunner held = new HeldRunner();
        CheckRunner runner = aRun ->
        {
            started.countDown();
            return held.run(aRun); // flag-blind: it ends SUCCEEDED once released
        };
        RunExecutor executor = new RunExecutor(props, runs, runner, reports, sessions,
                new RunLogDebugCapture());
        Session session = sessions.create();
        sessions.addFile(session.id(), "DM.csv",
                new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)));
        CheckRunRequest request = JsonMapper.builder().build()
                .readValue("{\"rulesPackages\":[\"cdisc-sdtmig-3-4\"]}", CheckRunRequest.class);
        CheckRun run = new CheckRun("r-busy", session.id(), request);
        try
        {
            executor.submit(run);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

            executor.requestCancel(run);
            assertThatThrownBy(() -> sessions.deleteFile(session.id(), "DM.csv"))
                    .isInstanceOf(SessionBusyException.class);
            assertThatThrownBy(() -> sessions.deleteAllFiles(session.id()))
                    .isInstanceOf(SessionBusyException.class);
            assertThatThrownBy(() -> sessions.delete(session.id()))
                    .isInstanceOf(SessionBusyException.class);

            held.release.countDown();
            executor.awaitTerminal(run, 10);
            assertThat(run.status().isTerminal()).isTrue();
            sessions.delete(session.id());
            assertThatThrownBy(() -> sessions.get(session.id()))
                    .isInstanceOf(SessionNotFoundException.class);
        }
        finally
        {
            held.release.countDown();
            var shutdown = RunExecutor.class.getDeclaredMethod("shutdown");
            shutdown.setAccessible(true);
            shutdown.invoke(executor);
        }
    }
}
