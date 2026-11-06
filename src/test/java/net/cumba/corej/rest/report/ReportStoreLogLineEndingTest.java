package net.cumba.corej.rest.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * {@code PLAN-engine-lf-output} S6 and review L2: the run log {@code GET /api/checks/{id}/log/file}
 * serves verbatim, and the rule-definitions document {@code rules-<runId>.json}, end every line
 * with {@code \n} on a Windows-hosted server. Persisted in a FORKED JVM started with
 * {@code -Dline.separator=\r\n} ({@link LogWindowsSeparatorWrite}): the separator is fixed at JVM
 * start and Jackson's default indenter reads it once, and Linux CI's separator is already
 * {@code \n}. Listed in the pom's {@code pitest.excludedTestClasses}.
 */
class ReportStoreLogLineEndingTest
{

    @Test
    void aLogPersistedOnAWindowsSeparatorEndsEveryLineWithLf(@TempDir Path aTmp) throws Exception
    {
        String host = System.lineSeparator();
        Path forked = fork(aTmp, host);
        String windows = LogWindowsSeparatorWrite.store(forked)
                .rawLog(LogWindowsSeparatorWrite.RUN_ID);
        // 2. no CR anywhere
        assertEquals(-1, windows.indexOf('\r'), "the run log holds a \\r (offset)");
        // 3. identical to the in-process persist of the same log
        ReportStore local = LogWindowsSeparatorWrite
                .store(Files.createDirectories(aTmp.resolve("local")));
        local.persistLog(LogWindowsSeparatorWrite.RUN_ID, LogWindowsSeparatorWrite.log());
        String here = local.rawLog(LogWindowsSeparatorWrite.RUN_ID);
        assertEquals(here, windows, "the Windows persist differs from the in-process one");
        // 4. no movement on a \n host: the pre-fix writer shape gives the same text
        if ("\n".equals(host))
        {
            assertEquals(
                    JsonMapper.builder().build().writerWithDefaultPrettyPrinter()
                            .writeValueAsString(LogWindowsSeparatorWrite.log()),
                    here, "the fix moved the run log's bytes on a \\n host");
        }
    }


    @Test
    void ruleDefinitionsPersistedOnAWindowsSeparatorEndEveryLineWithLf(@TempDir Path aTmp)
        throws Exception
    {
        String host = System.lineSeparator();
        Path forked = fork(aTmp, host);
        String windows = Files.readString(LogWindowsSeparatorWrite.ruleDefsFile(forked));
        // 2. no CR anywhere
        assertEquals(-1, windows.indexOf('\r'), "the rule definitions hold a \\r (offset)");
        // 3. identical to the in-process assembly of the same result
        String here = RuleDefsAssembler.assemble(LogWindowsSeparatorWrite.result());
        assertEquals(here, windows, "the Windows persist differs from the in-process one");
        assertTrue(here.indexOf('\n') > 0, "precondition: the document is pretty-printed");
        // 4. no movement on a \n host: the pre-fix shape (JsonNode.toPrettyString) gives the same
        if ("\n".equals(host))
        {
            assertEquals(JsonMapper.builder().build().readTree(here).toPrettyString(), here,
                    "the fix moved the rule definitions' bytes on a \\n host");
        }
    }


    /**
     * Runs {@link LogWindowsSeparatorWrite} in a JVM on a {@code \r\n} separator and checks
     * (assertion 1, anti-vacuity) that it really ran on one, Jackson's default included.
     *
     * @return the forked store's directory
     */
    private static Path fork(Path aTmp, String aHost) throws IOException, InterruptedException
    {
        Path forked = Files.createDirectories(aTmp.resolve("fork").resolve("reports"));
        Path log = aTmp.resolve("fork.log");
        List<String> command = new ArrayList<>(
                List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        if (!"\r\n".equals(aHost))
        {
            // On Windows \r\n already is the default; a raw CR/LF in an argument is best avoided.
            command.add("-Dline.separator=\r\n");
        }
        command.add("-Duser.home=" + System.getProperty("user.home"));
        command.add("-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"));
        command.addAll(List.of("-cp", System.getProperty("java.class.path"),
                LogWindowsSeparatorWrite.class.getName(), forked.toString()));
        Process fork = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        try
        {
            assertTrue(fork.waitFor(120, TimeUnit.SECONDS), "the forked write did not finish");
            assertEquals(0, fork.exitValue(), () -> "the forked write failed: " + readQuietly(log));
        }
        finally
        {
            fork.destroyForcibly();
        }
        // 1. anti-vacuity: the fork really ran on a Windows separator, Jackson's default included
        assertEquals("line.separator=\\r\\n\nindenter=\\r\\n\n",
                Files.readString(forked.resolveSibling(LogWindowsSeparatorWrite.SEPARATOR_FILE)),
                "precondition: the fork did not run on a \\r\\n line separator");
        return forked;
    }


    private static String readQuietly(Path aLog)
    {
        try
        {
            return Files.readString(aLog);
        }
        catch (IOException e)
        {
            return "(log unreadable: " + e + ")";
        }
    }
}
