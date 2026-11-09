package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Unit tests for {@link CheckRun} state transitions and progress counters. */
class CheckRunTest
{

    private static CheckRun newRun()
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null,
                null);
        return new CheckRun("run-1", "sess-1", req);
    }


    @Test
    void startsPendingWithUnknownProgress()
    {
        CheckRun run = newRun();
        assertThat(run.status()).isEqualTo(RunStatus.PENDING);
        assertThat(run.totalDatasets()).isEqualTo(-1);
        assertThat(run.processedDatasets()).isZero();
        assertThat(run.rulesExecuted()).isZero();
        assertThat(run.startedAt()).isNull();
        assertThat(run.finishedAt()).isNull();
        assertThat(run.createdAt()).isNotNull();
    }


    @Test
    void runningThenSucceededSetsTimestamps()
    {
        CheckRun run = newRun();
        run.markRunning();
        assertThat(run.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run.startedAt()).isNotNull();

        run.markSucceeded(null);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.finishedAt()).isNotNull();
    }


    @Test
    void markFailedRecordsMessage()
    {
        CheckRun run = newRun();
        run.markRunning();
        run.markFailed("boom");
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.failureMessage()).isEqualTo("boom");
    }


    @Test
    void markCancelledFromPending()
    {
        CheckRun run = newRun();
        run.markCancelled();
        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run.finishedAt()).isNotNull();
    }


    @Test
    void terminalStateIsSticky()
    {
        CheckRun run = newRun();
        run.markRunning();
        run.markSucceeded(null);

        run.markFailed("ignored");
        run.markCancelled();
        run.markRunning();

        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.failureMessage()).isNull();
    }


    @Test
    void markRunningReportsWhetherItStarted()
    {
        CheckRun run = newRun();
        assertThat(run.markRunning()).isTrue();
        assertThat(run.status()).isEqualTo(RunStatus.RUNNING);
        var startedAt = run.startedAt();
        assertThat(startedAt).isNotNull();

        assertThat(run.markRunning()).as("a second start is refused").isFalse();
        assertThat(run.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(run.startedAt()).isSameAs(startedAt);
    }


    @Test
    void markRunningRefusesACancelledRun()
    {
        CheckRun run = newRun();
        assertThat(run.cancelIfPending()).isTrue();

        assertThat(run.markRunning()).isFalse();
        assertThat(run.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(run.startedAt()).isNull();
    }


    @Test
    void cancelIfPendingMovesOnlyAPendingRun()
    {
        CheckRun pending = newRun();
        assertThat(pending.cancelIfPending()).isTrue();
        assertThat(pending.status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(pending.finishedAt()).isNotNull();
        assertThat(pending.isCancelRequested()).as("the flag is not touched").isFalse();

        CheckRun running = newRun();
        running.markRunning();
        assertThat(running.cancelIfPending()).isFalse();
        assertThat(running.status()).isEqualTo(RunStatus.RUNNING);
        assertThat(running.finishedAt()).isNull();

        CheckRun succeeded = newRun();
        succeeded.markRunning();
        succeeded.markSucceeded(null);
        assertThat(succeeded.cancelIfPending()).isFalse();
        assertThat(succeeded.status()).isEqualTo(RunStatus.SUCCEEDED);
    }


    @Test
    void progressCountersUpdate()
    {
        CheckRun run = newRun();
        run.setTotalDatasets(3);
        run.setProcessedDatasets(2);
        run.incrementRulesExecuted();
        run.incrementRulesExecuted();
        assertThat(run.totalDatasets()).isEqualTo(3);
        assertThat(run.processedDatasets()).isEqualTo(2);
        assertThat(run.rulesExecuted()).isEqualTo(2);
    }


    @Test
    void cancellationFlagIsObservable()
    {
        CheckRun run = newRun();
        assertThat(run.isCancelRequested()).isFalse();
        run.requestCancel();
        assertThat(run.isCancelRequested()).isTrue();
    }


    /** A run restored from its record carries the record's executed-rule count. */
    @Test
    void restoreCarriesTheExecutedRuleCount()
    {
        String now = java.time.Instant.now().toString();
        CheckRun run = CheckRun.restore(new RunRecord("r1", "s1",
                new CheckRunRequest(null, null, null, null, null, null, null, null, null),
                "SUCCEEDED", now, now, now, 3, 3, 120, 7, null, null));

        assertThat(run.rulesExecuted()).isEqualTo(120);
        assertThat(run.findingCount()).isEqualTo(7);
    }


    /**
     * A write of the run's stored state runs until the run is deleted and is skipped after; the
     * deletion runs its removal once per call.
     */
    @Test
    void aWriteRunsUntilTheRunIsDeleted()
    {
        CheckRun run = newRun();
        java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger removals = new java.util.concurrent.atomic.AtomicInteger();

        run.writeUnlessDeleted(writes::incrementAndGet);
        run.markDeleted(removals::incrementAndGet);
        run.writeUnlessDeleted(writes::incrementAndGet);

        assertThat(writes).as("the write after the deletion is skipped").hasValue(1);
        assertThat(removals).hasValue(1);
    }


    /** RO-T9: the failure kind is part of the run's record and comes back with a restore. */
    @Test
    void theFailureKindIsRecordedAndRestored()
    {
        CheckRun run = newRun();
        run.markRunning();
        run.markFailed("library contains no datasets.", FailureKind.INPUT);
        assertThat(run.failureKind()).isEqualTo(FailureKind.INPUT);
        CheckRun restored = CheckRun.restore(RunRecord.of(run));
        assertThat(restored.failureKind()).isEqualTo(FailureKind.INPUT);
        assertThat(restored.failureMessage()).isEqualTo("library contains no datasets.");

        CheckRun broke = newRun();
        broke.markFailed("boom");
        assertThat(broke.failureKind()).as("the one-argument form is EXECUTION")
                .isEqualTo(FailureKind.EXECUTION);
        broke.markFailed("again", FailureKind.INPUT);
        assertThat(broke.failureKind()).as("a terminal run keeps its kind")
                .isEqualTo(FailureKind.EXECUTION);
        assertThat(newRun().failureKind()).isNull();
    }
}
