package net.cumba.corej.rest.web.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Objects;
import net.cumba.corej.rest.run.CheckRun;
import net.cumba.corej.rest.run.FailureKind;
import net.cumba.corej.rest.run.RunStatus;
import org.jspecify.annotations.Nullable;

/**
 * Status snapshot of a check run, including the growing progress view. {@code totalDatasets} is
 * {@code -1} until discovered; {@code processedDatasets} jumps to the total when the run completes
 * (the engine assembles its report at the end), while {@code rulesExecuted} ticks up live.
 */
@Schema(description = "Status and progress of a check run")
public record CheckStatusResponse(@Schema(description = "Check-run id") String checkRunId,
        @Schema(description = "Owning session id") String sessionId,
        @Schema(description = "Owning session's display name, or null when unnamed/deleted") @Nullable String sessionName,
        @Schema(description = "Lifecycle state") RunStatus status,
        @Schema(description = "Target datasets discovered (-1 until known)") int totalDatasets,
        @Schema(description = "Datasets completed") int processedDatasets,
        @Schema(description = "Rules executed so far") int rulesExecuted,
        @Schema(description = "Findings: the authoritative total once SUCCEEDED; while RUNNING, a "
                + "running tally over the datasets finished so far; null otherwise") @Nullable Integer findingCount,
        @Schema(description = "Failure detail (only when FAILED)") @Nullable String message,
        @Schema(description = "Why the run failed (only when FAILED): INPUT = a failure a local run"
                + " reports as exit 2 (the run's input or options, or what they name on this"
                + " server, such as a CT package its metadata store lacks; the CLI exits 2),"
                + " EXECUTION = the run broke (the CLI exits 1)") @Nullable FailureKind failureKind,
        @Schema(description = "Creation time (ISO-8601)") String createdAt,
        @Schema(description = "Start time (ISO-8601), null while PENDING") @Nullable String startedAt,
        @Schema(description = "Completion time (ISO-8601), null until terminal") @Nullable String finishedAt)
{

    /** Snapshot with no resolved session name (e.g. callers that do not have the registry). */
    public static CheckStatusResponse from(CheckRun run)
    {
        return from(run, null);
    }


    /**
     * Snapshot carrying the owning session's current display name ({@code null} when unnamed or the
     * session no longer exists). The name is resolved live by the caller, so renames are reflected.
     */
    public static CheckStatusResponse from(CheckRun run, @Nullable String sessionName)
    {
        // SUCCEEDED → the authoritative count (held independently of the in-memory result, so it
        // survives a restore from disk); RUNNING → the live running tally over finished datasets;
        // PENDING/FAILED/CANCELLED → no count.
        // The status is read ONCE (D6 T2 lane B L1): the run's state is volatile and a poll racing
        // RUNNING → FAILED would otherwise report status RUNNING with a failureKind, breaking
        // "null unless FAILED", or a count that does not belong to the reported status.
        RunStatus status = run.status();
        Integer findingCount;
        if (status == RunStatus.SUCCEEDED)
        {
            findingCount = run.findingCount();
        }
        else if (status == RunStatus.RUNNING)
        {
            findingCount = run.findingsSoFar();
        }
        else
        {
            findingCount = null;
        }
        // createdAt is set at construction (Instant.now()) and never null, so its ISO form is
        // always present; startedAt/finishedAt may be null until the run reaches that stage.
        return new CheckStatusResponse(run.id(), run.sessionId(), sessionName, status,
                run.totalDatasets(), run.processedDatasets(), run.rulesExecuted(), findingCount,
                run.failureMessage(), status == RunStatus.FAILED ? run.failureKind() : null,
                Objects.requireNonNull(iso(run.createdAt())), iso(run.startedAt()),
                iso(run.finishedAt()));
    }


    private static @Nullable String iso(@Nullable Instant instant)
    {
        return instant == null ? null : instant.toString();
    }
}
