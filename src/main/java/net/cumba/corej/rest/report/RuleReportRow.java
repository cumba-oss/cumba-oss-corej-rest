package net.cumba.corej.rest.report;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * One rule's outcome (a {@code Rules_Report} entry) for a run.
 *
 * <p>
 * {@code pmdaRuleId}, {@code severity} and {@code relrecKey} are the v2 report's rule metadata
 * ({@code PLAN-feature-rest-report-surface} RS2, call C5): read from the run's v2 document, they
 * are {@code null} for a run persisted without one, for a v2 document written before the engine
 * carried them, and for a row whose rule the run did not load. A value is carried as the engine
 * wrote it — {@code pmdaRuleId} is {@code ""} for a rule with no PMDA id.
 * </p>
 */
@Schema(description = "A rule's outcome in the run")
public record RuleReportRow(@Schema(description = "CORE rule id") @Nullable String coreId,
        @Schema(description = "Rule report version") @Nullable String version,
        @Schema(description = "CDISC rule id(s)") @Nullable String cdiscRuleId,
        @Schema(description = "FDA rule id(s)") @Nullable String fdaRuleId,
        @Schema(description = "Rule message") @Nullable String message,
        @Schema(description = "Outcome status (e.g. SUCCESS, SOME_ISSUES, ERROR)") @Nullable String status,
        @Schema(description = "PMDA rule id(s), sorted and comma-separated; empty when the rule has "
                + "none. v2 rule metadata: absent for a run without it") @Nullable String pmdaRuleId,
        @Schema(description = "The rule's DECLARED severity (e.g. Error, Warning), never the levels "
                + "of its findings. v2 rule metadata: absent for a run without it") @Nullable String severity,
        @Schema(description = "The key the rule's forward RELREC merge paired on (e.g. STUDYID, "
                + "USUBJID, RELID); absent when the rule states none. v2 rule metadata") @Nullable String relrecKey)
{

    /**
     * A row without the v2 rule metadata — what a run persisted without a v2 document yields.
     *
     * @param coreId
     *            the CORE rule id
     * @param version
     *            the rule report version
     * @param cdiscRuleId
     *            the CDISC rule id(s)
     * @param fdaRuleId
     *            the FDA rule id(s)
     * @param message
     *            the rule message
     * @param status
     *            the outcome status
     */
    public RuleReportRow(@Nullable String coreId, @Nullable String version,
            @Nullable String cdiscRuleId, @Nullable String fdaRuleId, @Nullable String message,
            @Nullable String status)
    {
        this(coreId, version, cdiscRuleId, fdaRuleId, message, status, null, null, null);
    }
}
