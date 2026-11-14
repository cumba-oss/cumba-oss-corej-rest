package net.cumba.corej.rest.report;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.run.CheckRun;
import net.cumba.corej.rest.run.CheckRunRequest;
import net.cumba.corej.rest.run.RunRecord;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ReportStore}'s parsed-document caches (served until their time-to-live runs out, and a
 * zero or absent time-to-live never expires), the run-record scan, and the {@code @PreDestroy}
 * shutdown that drops the caches and removes a temporary base directory but never a configured one.
 *
 * <p>
 * A cached document is told apart from a re-read one by changing the file on disk behind the
 * store's back: {@code persist} would evict the entry itself.
 * </p>
 */
class ReportStoreCacheAndLifecycleTest
{

    private static final String RUN = "run-1";

    private static ReportStore newStore(@Nullable Path dir, @Nullable Duration ttl)
        throws IOException
    {
        CorejProperties props = new CorejProperties();
        props.getReports().setDir(dir == null ? null : dir.toString());
        props.getReports().getCache().setMaxEntries(8);
        props.getReports().getCache().setTtl(ttl);
        ReportStore store = new ReportStore(props);
        store.init();
        return store;
    }


    private static String report(String aStandard)
    {
        return "{\"Conformance_Details\":{\"Standard\":\"" + aStandard + "\"}}";
    }


    private static String reportV2(int aFindings)
    {
        StringBuilder findings = new StringBuilder("[");
        for (int i = 0; i < aFindings; i++)
        {
            if (i > 0)
            {
                findings.append(',');
            }
            findings.append("{\"core_id\":\"CORE-").append(i)
                    .append("\",\"message\":\"m\",\"executability\":\"executable\",")
                    .append("\"dataset\":\"DM\",\"domain\":\"DM\",\"location\":{\"dataset\":\"DM\",")
                    .append("\"variables\":[\"AGE\"]},\"variables\":[\"AGE\"],\"rows\":[{\"row\":1,")
                    .append("\"USUBJID\":\"S\",\"SEQ\":\"1\",\"values\":[\"v\"]}]}");
        }
        return "{\"Report_Version\":\"2.0\",\"Findings\":" + findings.append(']') + "}";
    }


    /** Writes the run's reports on disk only, the way an edit the store did not make would. */
    private static void rewriteBehindTheStore(Path aDir, String aStandard, int aFindings)
        throws IOException
    {
        Files.writeString(aDir.resolve("report-" + RUN + ".json"), report(aStandard));
        Files.writeString(aDir.resolve("report-v2-" + RUN + ".json"), reportV2(aFindings));
    }


    /** Parses both documents into the caches and returns what they hold. */
    private static String warm(ReportStore aStore) throws IOException
    {
        aStore.persist(RUN, report("SDTMIG"));
        aStore.persistV2(RUN, reportV2(1));
        assertThat(aStore.findingsPage(RUN, 0, 10).total()).isEqualTo(1);
        return aStore.conformance(RUN).standard();
    }


    @Test
    void aCachedDocumentIsServedWhileItsTtlRuns(@TempDir Path dir) throws IOException
    {
        ReportStore store = newStore(dir, Duration.ofMinutes(30));
        assertThat(warm(store)).isEqualTo("SDTMIG");

        rewriteBehindTheStore(dir, "SENDIG", 3);

        assertThat(store.conformance(RUN).standard()).as("the report tree comes from the cache")
                .isEqualTo("SDTMIG");
        assertThat(store.findingsPage(RUN, 0, 10).total())
                .as("the parsed findings come from the cache").isEqualTo(1);
    }


    @Test
    void aDocumentOlderThanItsTtlIsReadAgain(@TempDir Path dir) throws Exception
    {
        ReportStore store = newStore(dir, Duration.ofMillis(1));
        assertThat(warm(store)).isEqualTo("SDTMIG");

        rewriteBehindTheStore(dir, "SENDIG", 3);
        Thread.sleep(20);

        assertThat(store.conformance(RUN).standard()).as("an expired tree is re-read")
                .isEqualTo("SENDIG");
        assertThat(store.findingsPage(RUN, 0, 10).total()).as("expired findings are re-read")
                .isEqualTo(3);
    }


    @Test
    void aZeroTtlNeverExpires(@TempDir Path dir) throws Exception
    {
        ReportStore store = newStore(dir, Duration.ZERO);
        assertThat(warm(store)).isEqualTo("SDTMIG");

        rewriteBehindTheStore(dir, "SENDIG", 3);
        Thread.sleep(20);

        assertThat(store.conformance(RUN).standard()).isEqualTo("SDTMIG");
        assertThat(store.findingsPage(RUN, 0, 10).total()).isEqualTo(1);
    }


    @Test
    void anAbsentTtlNeverExpires(@TempDir Path dir) throws Exception
    {
        ReportStore store = newStore(dir, null);
        assertThat(warm(store)).isEqualTo("SDTMIG");

        rewriteBehindTheStore(dir, "SENDIG", 3);
        Thread.sleep(20);

        assertThat(store.conformance(RUN).standard()).isEqualTo("SDTMIG");
        assertThat(store.findingsPage(RUN, 0, 10).total()).isEqualTo(1);
    }


    /** A v2 document carrying one {@code Rules_Report} row of the given declared severity. */
    private static String rulesV2(String aSeverity)
    {
        return "{\"Report_Version\":\"2.0\",\"Findings\":[],\"Rules_Report\":[{\"core_id\":"
                + "\"CORE-1\",\"status\":\"SUCCESS\",\"severity\":\"" + aSeverity + "\"}]}";
    }


    private static String severity(ReportStore aStore)
    {
        return aStore.rules(RUN).get(0).severity();
    }


    /**
     * {@code PLAN-feature-rest-report-surface} RS2: the v2 {@code Rules_Report} projection is
     * cached like the findings — served from the cache while its TTL runs, re-read once it expires
     * — and dropped at each of the four eviction sites: {@code persist}, {@code persistV2},
     * {@code delete} and {@code shutdown}.
     */
    @Test
    void theRulesProjectionIsCachedAndEvictedAtTheFourSites(@TempDir Path dir) throws Exception
    {
        Path v2 = dir.resolve("report-v2-" + RUN + ".json");
        ReportStore store = newStore(dir, Duration.ofMinutes(30));
        store.persist(RUN, report("SDTMIG"));
        store.persistV2(RUN, rulesV2("Error"));
        assertThat(severity(store)).isEqualTo("Error");
        Files.writeString(v2, rulesV2("Warning"));
        assertThat(severity(store)).as("served from the cache while its TTL runs")
                .isEqualTo("Error");

        store.persist(RUN, report("SDTMIG"));
        assertThat(severity(store)).as("persist evicts").isEqualTo("Warning");

        Files.writeString(v2, rulesV2("Notice"));
        assertThat(severity(store)).isEqualTo("Warning");
        store.persistV2(RUN, rulesV2("Info"));
        assertThat(severity(store)).as("persistV2 evicts").isEqualTo("Info");

        Files.writeString(v2, rulesV2("Reject"));
        store.shutdown();
        assertThat(severity(store)).as("shutdown clears").isEqualTo("Reject");

        store.delete(RUN);
        store.persist(RUN, report("SDTMIG"));
        Files.writeString(v2, rulesV2("Error"));
        assertThat(severity(store)).as("delete evicts (a run re-created under its id)")
                .isEqualTo("Error");

        ReportStore expiring = newStore(dir, Duration.ofMillis(1));
        assertThat(severity(expiring)).isEqualTo("Error");
        Files.writeString(v2, rulesV2("Warning"));
        Thread.sleep(20);
        assertThat(severity(expiring)).as("an expired projection is re-read").isEqualTo("Warning");
    }


    @Test
    void theRunRecordScanReadsOnlyRunRecords(@TempDir Path dir) throws IOException
    {
        ReportStore store = newStore(dir, Duration.ofMinutes(30));
        store.persistRunRecord(RunRecord.of(new CheckRun("r1", "s1",
                new CheckRunRequest(null, null, null, null, null, null, null, null, null))));
        // The other artifacts of a run share the directory; none of them is a run record.
        store.persist("r1", report("SDTMIG"));
        store.persistV2("r1", reportV2(1));
        store.persistRuleDefs("r1", "{}");

        ReportStore.RunRecordScan scan = store.loadAllRunRecords();

        assertThat(scan.records()).extracting(RunRecord::id).containsExactly("r1");
        assertThat(scan.unreadable()).as("no other artifact is read as a record").isEmpty();
        assertThat(scan.complete()).isTrue();
    }


    @Test
    void aMissingReportsDirectoryScansAsCompleteAndEmpty(@TempDir Path dir) throws IOException
    {
        Path reports = dir.resolve("reports");
        ReportStore store = newStore(reports, Duration.ofMinutes(30));
        Files.delete(reports);

        ReportStore.RunRecordScan scan = store.loadAllRunRecords();

        assertThat(scan.records()).isEmpty();
        assertThat(scan.unreadable()).isEmpty();
        assertThat(scan.complete()).as("no directory is zero records, not a truncated scan")
                .isTrue();
    }


    @Test
    void shutdownDropsTheCachesAndKeepsAConfiguredDirectory(@TempDir Path dir) throws IOException
    {
        ReportStore store = newStore(dir, Duration.ofMinutes(30));
        assertThat(warm(store)).isEqualTo("SDTMIG");
        rewriteBehindTheStore(dir, "SENDIG", 3);

        store.shutdown();

        assertThat(dir).as("a configured directory is the operator's, never deleted").isDirectory();
        assertThat(store.conformance(RUN).standard()).as("the tree cache was dropped")
                .isEqualTo("SENDIG");
        assertThat(store.findingsPage(RUN, 0, 10).total()).as("the findings cache was dropped")
                .isEqualTo(3);
    }


    @Test
    void shutdownDeletesATemporaryDirectoryWithItsContents() throws Exception
    {
        ReportStore store = newStore(null, Duration.ofMinutes(30));
        // The temporary directory is private state; reading it beats diffing java.io.tmpdir,
        // which other test JVMs (parallel Pitest minions) write into at the same time.
        var field = ReportStore.class.getDeclaredField("dir");
        field.setAccessible(true);
        Path temp = (Path) field.get(store);
        assertThat(temp.getFileName().toString()).startsWith("corej-reports");
        store.persist(RUN, report("SDTMIG"));
        assertThat(temp.resolve("report-" + RUN + ".json")).exists();

        store.shutdown();

        assertThat(temp).as("the temporary directory and its reports are removed").doesNotExist();
    }
}
