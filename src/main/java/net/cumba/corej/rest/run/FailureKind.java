package net.cumba.corej.rest.run;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Why a check run failed (PLAN-bugfix-archive-run-options-and-remote-exit-code RO-D9): the
 * structured reason a client branches on instead of matching the free-text message. The local CLI
 * is the authority for the split: {@code INPUT} is a failure the same run made locally reports as
 * exit 2, everything else is {@code EXECUTION} (exit 1).
 */
@Schema(description = "Why a check run failed: INPUT = a failure a local run reports as exit 2"
        + " (the run's input or options, or what they name on this server, such as a CT package its"
        + " metadata store lacks); EXECUTION = the run broke")
public enum FailureKind
{

    /**
     * The engine refused the run's input or options ({@code StudyValidationException}), or the
     * request was refused inside the run ({@code BadRunRequestException}) - what a local run
     * reports as exit 2, including what the options name on this server (a CT package its metadata
     * store lacks, a store of an older format).
     */
    INPUT,

    /**
     * The run broke: any other exception or error, a run left unfinished, or a run interrupted by a
     * server restart.
     */
    EXECUTION
}
