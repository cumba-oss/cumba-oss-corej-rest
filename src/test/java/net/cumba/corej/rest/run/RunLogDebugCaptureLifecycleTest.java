package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * {@link RunLogDebugCapture} without a Spring context: {@code detach()} undoes everything
 * {@code attach()} did to the engine logger, and the context propagator leaves a worker's own
 * capture alone — unbound while a task from a thread without a capture runs, restored after it.
 * Engine lines are logged straight into Logback here; the JUL bridge the service installs is not
 * what is under test.
 */
class RunLogDebugCaptureLifecycleTest
{

    private final Logger engine = (Logger) LoggerFactory.getLogger("net.cumba.corej.core");

    private Level savedLevel;

    @BeforeEach
    void saveLevel()
    {
        savedLevel = engine.getLevel();
    }


    @AfterEach
    void restoreLevel()
    {
        engine.setLevel(savedLevel);
    }


    /** A logger under the engine's, as the engine's own classes log. */
    private static org.slf4j.Logger engineChild()
    {
        return LoggerFactory.getLogger("net.cumba.corej.core.lifecycle");
    }


    private Set<Appender<ILoggingEvent>> appenders()
    {
        Set<Appender<ILoggingEvent>> out = new HashSet<>();
        engine.iteratorForAppenders().forEachRemaining(out::add);
        return out;
    }


    @Test
    void detachingACaptureThatNeverAttachedChangesNothing()
    {
        engine.setLevel(Level.WARN);
        Set<Appender<ILoggingEvent>> before = appenders();

        new RunLogDebugCapture().detach();

        assertThat(appenders()).isEqualTo(before);
        assertThat(engine.getLevel()).isEqualTo(Level.WARN);
    }


    @Test
    void detachRemovesAndStopsItsAppenderAndRestoresTheConfiguredLevel()
    {
        engine.setLevel(Level.WARN);
        Set<Appender<ILoggingEvent>> before = appenders();
        RunLogDebugCapture capture = new RunLogDebugCapture();
        capture.attach();
        Set<Appender<ILoggingEvent>> added = appenders();
        added.removeAll(before);
        assertThat(added).as("attach adds one appender").hasSize(1);
        Appender<ILoggingEvent> appender = added.iterator().next();
        List<String> lines = new CopyOnWriteArrayList<>();
        capture.begin(lines::add);
        try
        {
            assertThat(engine.getLevel()).as("a capturing run raises the engine logger")
                    .isEqualTo(Level.DEBUG);
            engineChild().debug("while attached");

            capture.detach();

            assertThat(engine.getLevel()).as("detach restores the configured level")
                    .isEqualTo(Level.WARN);
            assertThat(appender.isStarted()).as("detach stops its appender").isFalse();
            assertThat(appenders()).as("detach removes its appender").isEqualTo(before);
        }
        finally
        {
            capture.end();
        }
        assertThat(lines).as("the appender delivered while attached")
                .contains("DEBUG while attached");
    }


    /**
     * A task wrapped on a thread that captures nothing runs uncaptured even on a worker that has a
     * capture of its own, and the worker's capture is back once the task is done.
     */
    @Test
    void aTaskFromAnUncapturedThreadRunsUncapturedAndTheWorkersCaptureReturns() throws Exception
    {
        engine.setLevel(Level.INFO);
        RunLogDebugCapture capture = new RunLogDebugCapture();
        capture.attach();
        List<String> workerLines = new CopyOnWriteArrayList<>();
        try (ExecutorService worker = Executors.newSingleThreadExecutor())
        {
            worker.submit(() -> capture.begin(workerLines::add)).get(5, TimeUnit.SECONDS);
            // Wrapped here, on a thread without a capture.
            Runnable uncaptured = capture.contextPropagator()
                    .apply(() -> engineChild().warn("during the wrapped task"));

            worker.submit(uncaptured).get(5, TimeUnit.SECONDS);
            worker.submit(() -> engineChild().warn("after the wrapped task")).get(5,
                    TimeUnit.SECONDS);
            worker.submit(capture::end).get(5, TimeUnit.SECONDS);
        }
        finally
        {
            capture.detach();
        }
        // contains, not containsExactly: another capture alive in this JVM (a Spring context's)
        // reads the same thread binding and may deliver each line a second time
        List<String> seen = new ArrayList<>(workerLines);
        assertThat(seen).contains("WARN after the wrapped task")
                .doesNotContain("WARN during the wrapped task");
    }
}
