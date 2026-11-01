package net.cumba.corej.rest.run;

import jakarta.annotation.PostConstruct;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.corej.rest.report.ReportStore;
import net.cumba.corej.rest.session.SessionRunGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * In-memory registry of all check runs across all sessions, backed by per-run {@code run-<id>.json}
 * records in the {@link ReportStore}'s directory so the index survives a restart. Also serves as
 * the {@link SessionRunGuard} the session layer consults before deleting a session: a session with
 * any {@code PENDING}/{@code RUNNING} run cannot be deleted.
 */
@Component
public class RunRegistry implements SessionRunGuard
{

    private static final Logger LOG = LoggerFactory.getLogger(RunRegistry.class);

    private final ReportStore reportStore;

    private final CorejProperties properties;

    private final ConcurrentMap<String, CheckRun> runs = new ConcurrentHashMap<>();

    /**
     * F-rest-03: what the startup scan could not read. Recorded rather than only logged, so the
     * fact that the run list is incomplete is queryable and not just a line in yesterday's log.
     */
    private volatile List<String> unreadableRunRecords = List.of();

    /** F-rest-03: {@code false} when the startup scan of the reports dir did not complete. */
    private volatile boolean rehydrationComplete = true;

    /**
     * Spring constructor. The index starts empty; it is rebuilt from the persisted records at
     * {@code @PostConstruct} when {@code corej.persistence.rehydrate-on-startup} is on.
     *
     * @param reportStore
     *            holds the per-run records and the report artifacts
     * @param properties
     *            the service configuration; only the persistence settings are read
     */
    public RunRegistry(ReportStore reportStore, CorejProperties properties)
    {
        this.reportStore = reportStore;
        this.properties = properties;
    }


    /**
     * Rebuild the run index from persisted records at startup. Terminal runs load as-is (their
     * report/log artifacts are already on disk). A run that was still in flight when the process
     * stopped cannot resume, so it is rehydrated as {@code FAILED}. A {@code SUCCEEDED} record
     * whose report file has gone missing is dropped entirely (and its stale record removed). This
     * runs after {@code ReportStore}'s init (a constructor dependency), so its directory is ready.
     */
    @PostConstruct
    void reload()
    {
        if (!properties.getPersistence().isRehydrateOnStartup())
        {
            return;
        }
        ReportStore.RunRecordScan scan = reportStore.loadAllRunRecords();
        unreadableRunRecords = scan.unreadable();
        rehydrationComplete = scan.complete();
        for (RunRecord record : scan.records())
        {
            CheckRun run = CheckRun.restore(record);
            if (run.status() == RunStatus.SUCCEEDED && !reportStore.hasReport(run.id()))
            {
                LOG.warn("Dropping run {}: recorded SUCCEEDED but report file is missing",
                        run.id());
                reportStore.delete(run.id());
                continue;
            }
            if (run.status().isInFlight())
            {
                run.markFailed("Run interrupted by server restart");
                reportStore.persistRunRecord(RunRecord.of(run));
            }
            runs.put(run.id(), run);
        }
        if (!runs.isEmpty())
        {
            LOG.info("Rehydrated {} run(s) from persisted records", runs.size());
        }
        // F-rest-03: a partial recovery must not read as a clean one. Both branches below describe
        // runs that exist on disk and are absent from GET /api/checks.
        if (!unreadableRunRecords.isEmpty())
        {
            LOG.error(
                    "Rehydration skipped {} unreadable run record(s): {} - those runs are missing "
                            + "from the run list although their report artifacts may still be on disk",
                    unreadableRunRecords.size(), unreadableRunRecords);
        }
        if (!rehydrationComplete)
        {
            LOG.error("The scan of the run-record directory did not complete: the rehydrated run "
                    + "list is TRUNCATED and an unknown number of runs are missing from it");
        }
    }


    /**
     * File names of run records the startup scan could not read, i.e. runs that exist on disk and
     * are absent from this registry. Empty after a clean rehydration.
     */
    public List<String> unreadableRunRecords()
    {
        return List.copyOf(unreadableRunRecords);
    }


    /**
     * Whether the startup scan of the run-record directory completed. When {@code false} the run
     * list is a truncated view and the number of missing runs is unknown.
     */
    public boolean isRehydrationComplete()
    {
        return rehydrationComplete;
    }


    /**
     * Adds the run to the index (replacing any run with the same id) and writes its on-disk record.
     * A failed record write is logged, not thrown, as in {@link #persist(CheckRun)}.
     *
     * @param run
     *            the run to register
     */
    public void register(CheckRun run)
    {
        runs.put(run.id(), run);
        persist(run);
    }


    /**
     * Persist a run's current state to its on-disk record (best-effort). Skipped once the run has
     * been {@linkplain #delete deleted}, so a late write cannot bring a deleted run back.
     */
    public void persist(CheckRun run)
    {
        run.writeUnlessDeleted(() -> reportStore.persistRunRecord(RunRecord.of(run)));
    }


    /**
     * Returns the run with the given id.
     *
     * @throws RunNotFoundException
     *             if the id is unknown.
     */
    public CheckRun get(String runId)
    {
        CheckRun run = runs.get(runId);
        if (run == null)
        {
            throw new RunNotFoundException(runId);
        }
        return run;
    }


    /**
     * Deletes a terminal run: drops it from the index and deletes its stored artifacts, the run
     * record first ({@link ReportStore#delete(String)}). The deletion is ordered against every
     * write of the run's record and execution log ({@link CheckRun#writeUnlessDeleted}): a write in
     * progress finishes first and is deleted with the rest, a later one is skipped. So a worker or
     * a cancel that persists the run's terminal state just after a client deleted it cannot write
     * the run back, and it does not reappear after a restart. Deleting a run twice is harmless.
     *
     * @param run
     *            the run to delete
     * @throws RunConflictException
     *             while the run is {@code PENDING} or {@code RUNNING}: a cancelled running run
     *             stays {@code RUNNING} until the engine's next cancellation check, and the message
     *             says so
     */
    public void delete(CheckRun run)
    {
        RunStatus status = run.status();
        if (status.isInFlight())
        {
            throw new RunConflictException("run " + run.id() + " is " + status + "; "
                    + (run.isCancelRequested()
                            ? "cancellation requested; the run ends at the engine's next check"
                                    + " — retry once it is terminal"
                            : "cancel it and retry once it is terminal"));
        }
        run.markDeleted(() ->
        {
            runs.remove(run.id());
            reportStore.delete(run.id());
        });
    }


    /**
     * Every registered run, across all sessions, in no particular order.
     *
     * @return a live view of the index, not a copy: it reflects later registrations and removals,
     *         is safe to iterate concurrently with them, and a removal through it removes the run
     */
    public Collection<CheckRun> all()
    {
        return runs.values();
    }


    @Override
    public boolean hasInFlightRuns(String sessionId)
    {
        return runs.values().stream()
                .anyMatch(r -> r.sessionId().equals(sessionId) && r.status().isInFlight());
    }
}
