package net.cumba.corej.rest.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import net.cumba.corej.rest.config.CorejProperties;
import tools.jackson.core.util.DefaultIndenter;

/**
 * Entry point for {@link ReportStoreLogLineEndingTest}'s forked write
 * ({@code PLAN-engine-lf-output} S6): persists the fixed run log of {@link #log()} through
 * {@link ReportStore#persistLog} into a store at {@code args[0]}, plus {@value #SEPARATOR_FILE}
 * recording the separator this JVM really ran on. Launched with {@code -Dline.separator=\r\n}: the
 * separator is fixed at JVM start and Jackson's default indenter reads it once, so an in-process
 * switch is unsound.
 */
public final class LogWindowsSeparatorWrite
{

    /** The anti-vacuity record. */
    static final String SEPARATOR_FILE = "separator.txt";

    /** The run id of the fixed log. */
    static final String RUN_ID = "run-lf";

    private LogWindowsSeparatorWrite()
    {
    }


    /** A fixed run log. */
    static RunLog log()
    {
        return new RunLog("run-2", "sess-1", "SUCCEEDED", null, null, null, 1.0, null, List.of(),
                List.of(), 0, null, List.of("INFO started", "WARN one domain skipped"));
    }


    /** A store over the given directory, as the server builds it. */
    static ReportStore store(Path aDir) throws IOException
    {
        CorejProperties props = new CorejProperties();
        props.getReports().setDir(aDir.toString());
        props.getReports().getCache().setMaxEntries(4);
        props.getReports().getCache().setTtl(Duration.ofMinutes(5));
        ReportStore store = new ReportStore(props);
        store.init();
        return store;
    }


    /** Escapes CR and LF so the record reads the same on any host. */
    static String escaped(String aText)
    {
        return aText.replace("\r", "\\r").replace("\n", "\\n");
    }


    /**
     * Persists the log and writes the separator record.
     *
     * @param aArgs
     *            {@code aArgs[0]}: the store directory; the record is written beside it.
     * @throws IOException
     *             if a write fails; the forked JVM then exits non-zero.
     */
    public static void main(String[] aArgs) throws IOException
    {
        Path dir = Path.of(aArgs[0]);
        store(dir).persistLog(RUN_ID, log());
        Files.writeString(dir.resolveSibling(SEPARATOR_FILE),
                "line.separator=" + escaped(System.lineSeparator()) + "\nindenter="
                        + escaped(DefaultIndenter.SYSTEM_LINEFEED_INSTANCE.getEol()) + "\n",
                StandardCharsets.UTF_8);
    }
}
