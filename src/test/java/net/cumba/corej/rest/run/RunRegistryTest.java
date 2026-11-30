package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.report.ReportStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Unit tests for {@link RunRegistry}: its {@code SessionRunGuard} role and on-disk persistence. */
class RunRegistryTest
{

    private static CheckRun run(String id, String sessionId)
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null,
                null);
        return new CheckRun(id, sessionId, req);
    }


    /**
     * Build an initialised, temp-dir-backed ReportStore (its {@code init()} is package-private).
     */
    private static ReportStore store(Path dir)
    {
        CorejProperties props = new CorejProperties();
        props.getReports().setDir(dir.toString());
        ReportStore store = new ReportStore(props);
        try
        {
            var init = ReportStore.class.getDeclaredMethod("init");
            init.setAccessible(true);
            init.invoke(store);
        }
        catch (ReflectiveOperationException e)
        {
            throw new IllegalStateException(e);
        }
        return store;
    }


    /**
     * The build user is root when a file it creates is owned by uid 0 (also under
     * {@code unshare -r}); a file system without the {@code unix} view has no uid to ask.
     */
    private static boolean runsAsRoot(Path aDir) throws IOException
    {
        if (!aDir.getFileSystem().supportedFileAttributeViews().contains("unix"))
        {
            return false;
        }
        Path probe = Files.createTempFile(aDir, "uid", ".probe");
        try
        {
            return ((Number) Files.getAttribute(probe, "unix:uid")).intValue() == 0;
        }
        finally
        {
            Files.delete(probe);
        }
    }


    /**
     * Skips unless the file system stores mode bits: a probe file in {@code aDir}, given
     * {@code aMode}, reads it back. The skip asks the file system only, never the test's own lock.
     */
    private static void assumeModeBitsStored(Path aDir,
            java.util.Set<java.nio.file.attribute.PosixFilePermission> aMode)
        throws IOException
    {
        Path probe = Files.createTempFile(aDir, "mode", ".probe");
        try
        {
            Files.setPosixFilePermissions(probe, aMode);
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    aMode.equals(Files.getPosixFilePermissions(probe)),
                    "the file system keeps no mode bits (a probe file does not read them back)");
        }
        finally
        {
            Files.setPosixFilePermissions(probe,
                    java.util.Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            Files.delete(probe);
        }
    }


    private static RunRegistry registry(ReportStore store)
    {
        return new RunRegistry(store, new CorejProperties());
    }


    @Test
    void registerGetDelete(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        RunRegistry registry = registry(store);
        CheckRun r = run("r1", "s1");
        registry.register(r);
        assertThat(registry.get("r1")).isSameAs(r);
        assertThat(registry.all()).containsExactly(r);
        r.markFailed("boom");

        registry.delete(r);

        assertThatThrownBy(() -> registry.get("r1")).isInstanceOf(RunNotFoundException.class);
        assertThat(registry.all()).isEmpty();
        assertThat(store.loadAllRunRecords().records()).as("the record is deleted too").isEmpty();
    }


    /**
     * A run in flight is never deleted: it stays in the index and on disk, and the refusal says how
     * to get it deleted — differently once a cancel has been taken, because a cancelled running run
     * stays {@code RUNNING} until the engine's next cancellation check.
     */
    @Test
    void deleteRefusesARunInFlightNamingTheWayOut(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        RunRegistry registry = registry(store);
        CheckRun pending = run("r-p", "s1");
        CheckRun running = run("r-r", "s1");
        registry.register(pending);
        registry.register(running);
        running.markRunning();
        running.requestCancel();

        assertThatThrownBy(() -> registry.delete(pending)).isInstanceOf(RunConflictException.class)
                .hasMessage("run r-p is PENDING; cancel it and retry once it is terminal");
        assertThatThrownBy(() -> registry.delete(running)).isInstanceOf(RunConflictException.class)
                .hasMessage("run r-r is RUNNING; cancellation requested; the run ends at the"
                        + " engine's next check — retry once it is terminal");
        assertThat(registry.all()).containsExactlyInAnyOrder(pending, running);
        assertThat(store.loadAllRunRecords().records()).hasSize(2);
        registry.persist(running);
        assertThat(store.loadAllRunRecords().records()).as("a refused delete leaves writes alone")
                .anyMatch(rec -> rec.id().equals("r-r") && "RUNNING".equals(rec.status()));
    }


    /**
     * A persist after the delete writes nothing (the worker's late write of a run deleted as it
     * ended), and deleting a run twice is harmless.
     */
    @Test
    void aPersistAfterTheDeleteWritesNothing(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        RunRegistry registry = registry(store);
        CheckRun r = run("r-late", "s1");
        registry.register(r);
        r.markCancelled();
        registry.delete(r);

        registry.persist(r);
        registry.delete(r);

        assertThat(store.loadAllRunRecords().records()).isEmpty();
        assertThatThrownBy(() -> registry.get("r-late")).isInstanceOf(RunNotFoundException.class);
    }


    @Test
    void getUnknownThrows(@TempDir Path dir)
    {
        assertThatThrownBy(() -> registry(store(dir)).get("nope"))
                .isInstanceOf(RunNotFoundException.class);
    }


    @Test
    void hasInFlightRunsTracksStatusAndSession(@TempDir Path dir)
    {
        RunRegistry registry = registry(store(dir));
        CheckRun r = run("r1", "s1");
        registry.register(r);

        assertThat(registry.hasInFlightRuns("s1")).isTrue();
        assertThat(registry.hasInFlightRuns("other")).isFalse();

        r.markRunning();
        assertThat(registry.hasInFlightRuns("s1")).isTrue();

        r.markSucceeded(null);
        assertThat(registry.hasInFlightRuns("s1")).isFalse();
    }


    @Test
    void registerWritesRecordRehydratableByFreshRegistry(@TempDir Path dir) throws IOException
    {
        ReportStore store = store(dir);
        RunRegistry first = registry(store);
        CheckRun r = run("r1", "s1");
        first.register(r);
        r.markRunning();
        first.persist(r);
        r.markFailed("boom");
        first.persist(r);

        // A fresh registry over the same store rebuilds the run from its record.
        RunRegistry second = registry(store);
        second.reload();
        CheckRun restored = second.get("r1");
        assertThat(restored.status()).isEqualTo(RunStatus.FAILED);
        assertThat(restored.sessionId()).isEqualTo("s1");
        assertThat(restored.failureMessage()).isEqualTo("boom");
    }


    @Test
    void reloadMarksInterruptedInFlightRunAsFailed(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        RunRegistry first = registry(store);
        CheckRun r = run("r1", "s1");
        first.register(r);
        r.markRunning();
        first.persist(r); // persisted while RUNNING — simulates a crash mid-run

        RunRegistry second = registry(store);
        second.reload();
        CheckRun restored = second.get("r1");
        assertThat(restored.status()).isEqualTo(RunStatus.FAILED);
        assertThat(restored.failureMessage()).contains("interrupted");
        assertThat(restored.failureKind()).as("RO-T9: a restart interruption broke the run")
                .isEqualTo(FailureKind.EXECUTION);
    }


    @Test
    void reloadDropsSucceededRunWithMissingReport(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        RunRegistry first = registry(store);
        CheckRun r = run("r1", "s1");
        first.register(r);
        r.markSucceeded(null); // SUCCEEDED but no report file was ever persisted
        first.persist(r);

        RunRegistry second = registry(store);
        second.reload();
        assertThatThrownBy(() -> second.get("r1")).isInstanceOf(RunNotFoundException.class);
    }


    @Test
    void reloadDropsAStaleRunEvenWhenOneOfItsFilesCannotBeDeleted(@TempDir Path dir)
        throws IOException
    {
        // RS3, review H2: reload deletes a SUCCEEDED run whose v1 report is missing; an
        // undeletable sibling must neither abort the bean's init nor keep the record on disk
        ReportStore store = store(dir);
        RunRegistry first = registry(store);
        CheckRun r = run("r1", "s1");
        first.register(r);
        r.markSucceeded(null);
        first.persist(r);
        Files.createDirectories(dir.resolve("log-r1.json").resolve("in-use"));

        RunRegistry second = registry(store);
        second.reload();
        assertThatThrownBy(() -> second.get("r1")).isInstanceOf(RunNotFoundException.class);
        assertThat(dir.resolve("run-r1.json")).as("the stale record went with it").doesNotExist();
        RunRegistry third = registry(store(dir));
        third.reload();
        assertThat(third.all()).isEmpty();
    }


    @Test
    void reloadSkippedWhenRehydrateDisabled(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        registry(store).register(run("r1", "s1"));

        CorejProperties props = new CorejProperties();
        props.getPersistence().setRehydrateOnStartup(false);
        RunRegistry second = new RunRegistry(store, props);
        second.reload();
        assertThatThrownBy(() -> second.get("r1")).isInstanceOf(RunNotFoundException.class);
    }


    @Test
    void corruptRunRecordIsSkippedOnReload(@TempDir Path dir) throws IOException
    {
        ReportStore store = store(dir);
        registry(store).register(run("good", "s1"));
        Files.writeString(dir.resolve("run-bad.json"), "{ not valid json", StandardCharsets.UTF_8);

        RunRegistry second = registry(store);
        second.reload();
        assertThat(second.get("good")).isNotNull();
        assertThatThrownBy(() -> second.get("bad")).isInstanceOf(RunNotFoundException.class);
        // F-rest-03: the skip must not be silent. A run whose record is truncated vanishes from
        // GET /api/checks while its report/log files stay on disk, so the fact that the run list is
        // incomplete has to be recorded, not merely logged and forgotten.
        assertThat(second.unreadableRunRecords()).containsExactly("run-bad.json");
        assertThat(second.isRehydrationComplete()).isTrue();
    }


    /** The FAILED state a restart gives an interrupted run is written back to its record. */
    @Test
    void reloadPersistsTheFailureOfAnInterruptedRun(@TempDir Path dir)
    {
        ReportStore store = store(dir);
        RunRegistry first = registry(store);
        CheckRun r = run("r1", "s1");
        first.register(r);
        r.markRunning();
        first.persist(r);

        registry(store).reload();

        assertThat(store.loadAllRunRecords().records()).singleElement()
                .satisfies(rec -> assertThat(rec.status()).isEqualTo("FAILED"));
    }


    /** A clean scan is complete; one that cannot list the directory says so. */
    @Test
    void rehydrationReportsWhetherTheScanCompleted(@TempDir Path dir) throws IOException
    {
        ReportStore store = store(dir);
        RunRegistry clean = registry(store);
        clean.reload();
        assertThat(clean.isRehydrationComplete()).isTrue();

        java.nio.file.attribute.PosixFileAttributeView view = Files.getFileAttributeView(dir,
                java.nio.file.attribute.PosixFileAttributeView.class);
        org.junit.jupiter.api.Assumptions.assumeTrue(view != null, "no POSIX permissions here");
        org.junit.jupiter.api.Assumptions.assumeFalse(runsAsRoot(dir),
                "runs as root, which lists a mode-000 directory; CI runs as uid 1000");
        assumeModeBitsStored(dir, java.util.Set.of());
        view.setPermissions(java.util.Set.of());
        try
        {
            assertThat(view.readAttributes().permissions())
                    .as("the lock took effect (its bits read back as set)").isEmpty();
            assertThat(Files.isReadable(dir))
                    .as("a non-root user must be refused a mode-000 directory").isFalse();
            RunRegistry truncated = registry(store);
            truncated.reload();
            assertThat(truncated.isRehydrationComplete()).isFalse();
        }
        finally
        {
            view.setPermissions(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }


    /**
     * RO-T9 (PLAN-bugfix-archive-run-options-and-remote-exit-code): the failure kind survives a
     * restart, and a record written before the kind existed (a released server's) restores with
     * none - the CLI then keeps its old exit code.
     */
    @Test
    void theFailureKindSurvivesARestartAndALegacyRecordHasNone(@TempDir Path dir) throws IOException
    {
        ReportStore store = store(dir);
        RunRegistry first = registry(store);
        CheckRun r = run("r1", "s1");
        first.register(r);
        r.markRunning();
        r.markFailed("library contains no datasets.", FailureKind.INPUT);
        first.persist(r);
        Path record = dir.resolve("run-r1.json");
        String json = Files.readString(record, StandardCharsets.UTF_8);
        assertThat(json).contains("\"failureKind\":\"INPUT\"");

        RunRegistry second = registry(store);
        second.reload();
        assertThat(second.get("r1").failureKind()).isEqualTo(FailureKind.INPUT);

        Files.writeString(record, json.replace(",\"failureKind\":\"INPUT\"", ""),
                StandardCharsets.UTF_8);
        assertThat(Files.readString(record, StandardCharsets.UTF_8)).doesNotContain("failureKind");
        RunRegistry legacy = registry(store);
        legacy.reload();
        CheckRun old = legacy.get("r1");
        assertThat(old.status()).isEqualTo(RunStatus.FAILED);
        assertThat(old.failureMessage()).isEqualTo("library contains no datasets.");
        assertThat(old.failureKind()).isNull();
    }
}
