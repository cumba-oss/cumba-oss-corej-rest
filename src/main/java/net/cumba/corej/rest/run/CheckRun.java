package net.cumba.corej.rest.run;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.core.run.StudyValidationResult;
import org.jspecify.annotations.Nullable;

/**
 * Mutable state of a single check run: identity, the request that drives it, lifecycle status,
 * progress counters, cancellation flag, the executor {@link Future}, timestamps, and (on success)
 * the engine result's finding count. Thread-safe — status transitions are synchronized and the live
 * counters are atomic, since progress is fed from validator worker threads while a status request
 * reads on another.
 */
public final class CheckRun
{

    private final String id;

    private final String sessionId;

    private final CheckRunRequest request;

    private final Instant createdAt;

    private final AtomicBoolean cancelRequested = new AtomicBoolean();

    private final AtomicInteger rulesExecuted = new AtomicInteger();

    /**
     * Running tally of findings across the datasets finished so far, fed live by the per-dataset
     * progress callback. A best-effort count surfaced while the run is {@code RUNNING}; on
     * {@code SUCCEEDED} the authoritative {@link #findingCount} from the report is reported
     * instead.
     */
    private final AtomicInteger findingsSoFar = new AtomicInteger();

    /**
     * Run-relevant log lines appended via the capture sink ({@link RunLogDebugCapture} taps the
     * engine's {@code System.Logger} and forwards each line to {@link #addLogLine}). Synchronized
     * because the engine may emit from rule worker threads while a terminal status reader copies
     * them.
     */
    private final List<String> logLines = Collections.synchronizedList(new ArrayList<>());

    /**
     * Guards the status transitions below. A PRIVATE lock, not {@code this}: {@link #restore} is a
     * public static factory that hands the instance out, so the intrinsic lock of a {@code
     * CheckRun} is reachable by any caller holding one, and an unrelated {@code synchronized (run)}
     * elsewhere would then contend with (or deadlock against) a status transition. Nothing outside
     * this class locks on a {@code CheckRun} today, so this is a containment change only, with
     * identical mutual exclusion among the four {@code mark*} methods. Flagged by SpotBugs 4.10 as
     * USO_UNSAFE_METHOD_SYNCHRONIZATION.
     */
    private final Object statusLock = new Object();

    /**
     * Orders every write of this run's stored state (its run record and its execution log) against
     * the run's deletion, and guards {@link #deleted}. A lock of its own, not {@link #statusLock}:
     * a write holds it across file I/O, and a status read must never wait for a disk.
     */
    private final Object storageLock = new Object();

    /** Set by {@link #markDeleted}, never cleared; guarded by {@link #storageLock}. */
    private boolean deleted;

    private volatile RunStatus status = RunStatus.PENDING;

    private volatile int totalDatasets = -1;

    private volatile int processedDatasets;

    private volatile @Nullable Instant startedAt;

    private volatile @Nullable Instant finishedAt;

    private volatile @Nullable String failureMessage;

    /** Why the run failed (RO-D9); {@code null} unless {@code FAILED}, or for an older record. */
    private volatile @Nullable FailureKind failureKind;

    /**
     * Authoritative finding count, captured on {@code SUCCEEDED} from the engine result; the result
     * itself is not kept, so a finished run does not pin it in memory, and a run rebuilt from disk
     * reports the count the same way.
     */
    private volatile @Nullable Integer findingCount;

    private volatile @Nullable Future<?> future;

    /**
     * Creates a new {@code PENDING} run stamped with the current time.
     *
     * @param id
     *            the run id
     * @param sessionId
     *            the session whose files the run checks
     * @param request
     *            the run's parameters
     */
    public CheckRun(String id, String sessionId, CheckRunRequest request)
    {
        this(id, sessionId, request, Instant.now());
    }


    private CheckRun(String id, String sessionId, CheckRunRequest request, Instant createdAt)
    {
        this.id = id;
        this.sessionId = sessionId;
        this.request = request;
        this.createdAt = createdAt;
    }


    /**
     * Rebuild a run from its persisted {@link RunRecord} (e.g. after a service restart). Restores
     * identity, status and timestamps directly; the transient runtime fields (future, cancellation
     * flag) start at their defaults; the report artifacts are served from disk, and
     * {@link #findingCount()} carries the count.
     */
    public static CheckRun restore(RunRecord record)
    {
        CheckRun run = new CheckRun(record.id(), record.sessionId(), record.request(),
                Instant.parse(record.createdAt()));
        run.status = RunStatus.valueOf(record.status());
        run.startedAt = record.startedAt() == null ? null : Instant.parse(record.startedAt());
        run.finishedAt = record.finishedAt() == null ? null : Instant.parse(record.finishedAt());
        run.totalDatasets = record.totalDatasets();
        run.processedDatasets = record.processedDatasets();
        run.rulesExecuted.set(record.rulesExecuted());
        run.findingCount = record.findingCount();
        run.failureMessage = record.failureMessage();
        run.failureKind = record.failureKind();
        return run;
    }


    public String id()
    {
        return id;
    }


    public String sessionId()
    {
        return sessionId;
    }


    public CheckRunRequest request()
    {
        return request;
    }


    public RunStatus status()
    {
        return status;
    }


    public Instant createdAt()
    {
        return createdAt;
    }


    public @Nullable Instant startedAt()
    {
        return startedAt;
    }


    public @Nullable Instant finishedAt()
    {
        return finishedAt;
    }


    public @Nullable String failureMessage()
    {
        return failureMessage;
    }


    /**
     * Why the run failed (PLAN-bugfix-archive-run-options-and-remote-exit-code RO-D9).
     *
     * @return the kind; {@code null} unless the run failed, or when its record predates the kind
     */
    public @Nullable FailureKind failureKind()
    {
        return failureKind;
    }


    /**
     * Authoritative finding count once the run has {@code SUCCEEDED}, else {@code null}. Survives a
     * restore from disk.
     */
    public @Nullable Integer findingCount()
    {
        return findingCount;
    }


    /** Add a just-completed dataset's findings to the live running tally. */
    public void addDatasetFindings(int datasetFindings)
    {
        findingsSoFar.addAndGet(datasetFindings);
    }


    /** Findings counted across the datasets finished so far (a running, monotonic tally). */
    public int findingsSoFar()
    {
        return findingsSoFar.get();
    }


    public int totalDatasets()
    {
        return totalDatasets;
    }


    public int processedDatasets()
    {
        return processedDatasets;
    }


    public int rulesExecuted()
    {
        return rulesExecuted.get();
    }

    // ------------------------------------------------------------------
    // Progress (fed by the ProgressListener bridge)
    // ------------------------------------------------------------------


    public void setTotalDatasets(int total)
    {
        this.totalDatasets = total;
    }


    public void setProcessedDatasets(int processed)
    {
        this.processedDatasets = processed;
    }


    /**
     * Counts one more executed rule; safe to call from engine worker threads.
     */
    public void incrementRulesExecuted()
    {
        rulesExecuted.incrementAndGet();
    }


    /**
     * Appends a run-relevant log line (called from the capture sink {@link RunLogDebugCapture}).
     */
    public void addLogLine(String line)
    {
        logLines.add(line);
    }


    /** A snapshot of the run-relevant log lines collected so far, in order. */
    public List<String> logLines()
    {
        synchronized (logLines)
        {
            return List.copyOf(logLines);
        }
    }


    /**
     * An atomic snapshot of the log lines from {@code from} (clamped) to the end, paired with the
     * cursor to resume from. Both are captured under the same lock so that a line appended between
     * reading the tail and reading the size can neither be skipped nor duplicated across polls:
     * {@code nextFrom} is exactly the index past the last returned line, and (lines being
     * append-only) the next request for {@code from == nextFrom} returns precisely the lines added
     * since.
     */
    public LogTail logTailFrom(int from)
    {
        synchronized (logLines)
        {
            int size = logLines.size();
            int start = Math.min(Math.max(from, 0), size);
            return new LogTail(List.copyOf(logLines.subList(start, size)), size);
        }
    }

    /**
     * A tail of the live log: the lines from the requested offset and the cursor to resume from.
     */
    public record LogTail(List<String> lines, int nextFrom)
    {

        public LogTail
        {
            lines = lines == null ? List.of() : List.copyOf(lines);
        }
    }

    // ------------------------------------------------------------------
    // Cancellation
    // ------------------------------------------------------------------

    /**
     * Request cancellation; the executor pulls a queued run, a running run aborts at a boundary.
     */
    public void requestCancel()
    {
        cancelRequested.set(true);
    }


    /** Polled by the orchestrator's cancellation {@code BooleanSupplier}. */
    public boolean isCancelRequested()
    {
        return cancelRequested.get();
    }


    public @Nullable Future<?> future()
    {
        return future;
    }


    public void setFuture(Future<?> future)
    {
        this.future = future;
    }

    // ------------------------------------------------------------------
    // Status transitions (terminal states are sticky)
    // ------------------------------------------------------------------


    /**
     * Transitions {@code PENDING} to {@code RUNNING} and records the start time; changes nothing in
     * any other state, so a run cancelled while queued stays cancelled. With
     * {@link #cancelIfPending()} it is one of the two halves of the pending race: the status lock
     * lets exactly one of them move a {@code PENDING} run.
     *
     * @return {@code true} when the run started; {@code false}: the run was cancelled before it
     *         started — the caller must not run it
     */
    public boolean markRunning()
    {
        synchronized (statusLock)
        {
            boolean pending = status == RunStatus.PENDING;
            if (pending)
            {
                status = RunStatus.RUNNING;
                startedAt = Instant.now();
            }
            return pending;
        }
    }


    /**
     * Transitions to {@code SUCCEEDED} from any non-terminal state, taking the authoritative
     * {@link #findingCount()} from the engine result; a no-op once the run is terminal.
     *
     * @param result
     *            the engine result; {@code null} leaves the finding count {@code null}
     */
    public void markSucceeded(@Nullable StudyValidationResult result)
    {
        synchronized (statusLock)
        {
            if (!status.isTerminal())
            {
                this.findingCount = result == null ? null : result.findingCount();
                status = RunStatus.SUCCEEDED;
                finishedAt = Instant.now();
            }
        }
    }


    /**
     * Transitions to {@code FAILED} as a run that broke ({@link FailureKind#EXECUTION}); see
     * {@link #markFailed(String, FailureKind)}.
     *
     * @param message
     *            the failure description reported for the run
     */
    public void markFailed(String message)
    {
        markFailed(message, FailureKind.EXECUTION);
    }


    /**
     * Transitions to {@code FAILED} from any non-terminal state, recording the message, why it
     * failed and the finish time; a no-op once the run is terminal.
     *
     * @param message
     *            the failure description reported for the run
     * @param kind
     *            why it failed (RO-D9)
     */
    public void markFailed(String message, FailureKind kind)
    {
        synchronized (statusLock)
        {
            if (!status.isTerminal())
            {
                failureMessage = message;
                failureKind = kind;
                status = RunStatus.FAILED;
                finishedAt = Instant.now();
            }
        }
    }


    /**
     * Transitions a {@code PENDING} run to {@code CANCELLED} and records the finish time; changes
     * nothing in any other state and never touches the cancellation flag. With
     * {@link #markRunning()} it is one of the two halves of the pending race: the status lock lets
     * exactly one of them move a {@code PENDING} run.
     *
     * @return whether the run moved to {@code CANCELLED}
     */
    public boolean cancelIfPending()
    {
        synchronized (statusLock)
        {
            boolean pending = status == RunStatus.PENDING;
            if (pending)
            {
                status = RunStatus.CANCELLED;
                finishedAt = Instant.now();
            }
            return pending;
        }
    }


    /** Transition to {@code CANCELLED} from any non-terminal state. */
    public void markCancelled()
    {
        synchronized (statusLock)
        {
            if (!status.isTerminal())
            {
                status = RunStatus.CANCELLED;
                finishedAt = Instant.now();
            }
        }
    }

    // ------------------------------------------------------------------
    // Storage vs. deletion
    // ------------------------------------------------------------------


    /**
     * Runs one write of this run's stored state (its run record or its execution log) unless the
     * run has been deleted. A write and {@link #markDeleted} exclude each other, so a write either
     * lands before the deletion, which then removes it with the rest, or is skipped: a worker that
     * persists the terminal state of a run a client deleted a moment earlier cannot write the run
     * back, and the run does not reappear after a restart.
     *
     * @param aWrite
     *            the write
     */
    public void writeUnlessDeleted(Runnable aWrite)
    {
        synchronized (storageLock)
        {
            if (!deleted)
            {
                aWrite.run();
            }
        }
    }


    /**
     * Marks this run deleted and runs {@code aRemoval} (dropping the run from the index and its
     * artifacts from disk) while no write of its stored state is in progress; every later
     * {@link #writeUnlessDeleted} write is skipped.
     *
     * @param aRemoval
     *            the removal
     */
    public void markDeleted(Runnable aRemoval)
    {
        synchronized (storageLock)
        {
            deleted = true;
            aRemoval.run();
        }
    }
}
