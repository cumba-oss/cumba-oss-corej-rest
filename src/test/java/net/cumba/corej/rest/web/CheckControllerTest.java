package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.report.ReportStore;
import net.cumba.corej.rest.run.CheckRun;
import net.cumba.corej.rest.run.CheckRunRequest;
import net.cumba.corej.rest.run.RunConflictException;
import net.cumba.corej.rest.run.RunExecutor;
import net.cumba.corej.rest.run.RunLogDebugCapture;
import net.cumba.corej.rest.run.RunRecord;
import net.cumba.corej.rest.run.RunRegistry;
import net.cumba.corej.rest.session.SessionRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;

/**
 * {@link CheckController} called directly, without a Spring context: the cancel, raw log and
 * rule-definition endpoints over a real report store and run registry. The session registry is a
 * mock nothing here calls (as in {@code RunExecutorTest}); the runner is never reached because no
 * run is submitted.
 */
class CheckControllerTest
{

    @TempDir
    Path dir;

    private ReportStore reports;

    private RunRegistry runs;

    private RunExecutor executor;

    private CheckController controller;

    @BeforeEach
    void setUp() throws Exception
    {
        CorejProperties props = new CorejProperties();
        props.getReports().setDir(dir.toString());
        reports = new ReportStore(props);
        var init = ReportStore.class.getDeclaredMethod("init");
        init.setAccessible(true);
        init.invoke(reports);
        runs = new RunRegistry(reports, props);
        SessionRegistry sessions = mock(SessionRegistry.class);
        executor = new RunExecutor(props, runs, run ->
        {
            throw new IllegalStateException("no run is submitted here");
        }, reports, sessions, new RunLogDebugCapture());
        controller = new CheckController(sessions, runs, executor, reports, props);
    }


    @AfterEach
    void tearDown() throws Exception
    {
        var shutdown = RunExecutor.class.getDeclaredMethod("shutdown");
        shutdown.setAccessible(true);
        shutdown.invoke(executor);
    }


    private static CheckRunRequest request()
    {
        return new CheckRunRequest(null, null, null, null, null, null, null, null, null);
    }


    private CheckRun registered(String aId, String aStatus)
    {
        String now = Instant.now().toString();
        CheckRun run = CheckRun.restore(new RunRecord(aId, "s1", request(), aStatus, now, now, now,
                1, 1, 1, "SUCCEEDED".equals(aStatus) ? 0 : null, null, null));
        runs.register(run);
        return run;
    }


    @Test
    void cancelSignalsTheRun()
    {
        CheckRun run = new CheckRun("r-cancel", "s1", request());
        runs.register(run);

        ResponseEntity<Void> answer = controller.cancel("r-cancel");

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(run.isCancelRequested()).as("the cancel reaches the run").isTrue();
    }


    @Test
    void theRawLogIsServedAsAnAttachment() throws IOException
    {
        registered("r-log", "SUCCEEDED");
        Files.writeString(dir.resolve("log-r-log.json"), "{\n  \"runId\" : \"r-log\"\n}");

        ResponseEntity<String> answer = controller.logFile("r-log");

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(answer.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION))
                .isEqualTo("attachment; filename=\"log-r-log.json\"");
        assertThat(answer.getBody()).isEqualTo("{\n  \"runId\" : \"r-log\"\n}");
    }


    @Test
    void aRunWithoutALogIsAConflict()
    {
        registered("r-nolog", "FAILED");

        assertThatThrownBy(() -> controller.logFile("r-nolog"))
                .isInstanceOf(RunConflictException.class)
                .hasMessage("run r-nolog is FAILED; no execution log available");
    }


    @Test
    void aRuleDefinitionOfASucceededRunIsServed() throws IOException
    {
        registered("r-def", "SUCCEEDED");
        reports.persist("r-def", "{}");
        reports.persistRuleDefs("r-def",
                "{\"CG0001\":{\"source\":{\"Description\":\"base\"},\"expanded\":null}}");

        ResponseEntity<JsonNode> answer = controller.ruleDefinition("r-def", "CG0001");

        assertThat(answer.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(answer.getBody()).isNotNull();
        assertThat(answer.getBody().get("source").get("Description").asString()).isEqualTo("base");
    }


    /**
     * A run in flight is not deleted, and the refusal names the way out: cancel, then delete once
     * the run is terminal. "Cancel it first" alone is advice a client follows straight into the
     * next 409, because a cancelled running run stays {@code RUNNING} until the engine's next
     * cancellation check.
     */
    @Test
    void deletingARunInFlightNamesCancelThenRetryOnceTerminal()
    {
        registered("r-busy", "RUNNING");

        assertThatThrownBy(() -> controller.delete("r-busy"))
                .isInstanceOf(RunConflictException.class)
                .hasMessage("run r-busy is RUNNING; cancel it and retry once it is terminal");
        assertThat(runs.get("r-busy").status().name()).as("the run is kept").isEqualTo("RUNNING");
    }


    /**
     * A cancelled run that is still running is refused with what the client cannot see from the
     * status alone: the cancel has been taken, the run ends at the engine's next check, and the
     * delete is to be retried once the run is terminal.
     */
    @Test
    void deletingACancelledRunStillRunningSaysItEndsAtTheNextCheck()
    {
        registered("r-cancelled", "RUNNING");
        assertThat(controller.cancel("r-cancelled").getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        assertThatThrownBy(() -> controller.delete("r-cancelled"))
                .isInstanceOf(RunConflictException.class)
                .hasMessage("run r-cancelled is RUNNING; cancellation requested; the run ends at"
                        + " the engine's next check — retry once it is terminal");
    }
}
