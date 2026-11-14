package net.cumba.corej.rest.run;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Parameters for starting a check run against a session's staged files. The data library is the
 * session itself (its uploaded files); file-valued fields name files already uploaded into the
 * session (bare names, no path).
 *
 * <p>
 * Per the service's design, CDISC-Library parameters (API key, cache dir, CT fetch) are backend
 * configuration (system properties / env), not request fields — so they are intentionally absent
 * here.
 * </p>
 *
 * <p>
 * {@code useCase} is the run's use case, one code of letters (e.g. {@code INDH}, {@code PROD},
 * {@code NONCLIN}); blank means none. Rules whose {@code Scope.Use_Case} names only other use cases
 * are not executed and are reported {@code SKIPPED} (owner ruling X1,
 * {@code PLAN-use-case-scope-filter}); a list such as {@code "INDH, PROD"} is rejected with 400. ⚠
 * The field's {@code @Schema} text is deliberately left as it is: changing it changes the OpenAPI
 * document, which the web SPAs' generated types are checked against.
 * </p>
 *
 * <p>
 * Read strictly at the top level ({@link CheckRunRequestKeys},
 * {@code PLAN-corej-engine-pack-l-gaps} T2fix2): a key that is none of these components is a 400
 * naming it, never ignored — as a key inside {@code collectedDates} is
 * ({@link CollectedDateDeclarationDeserializer}). The OpenAPI document is unchanged.
 * </p>
 *
 * <p>
 * {@code datasetDomains} and {@code cdashScenarios} ({@code PLAN-feature-remote-collected-date-
 * convention} CDC-X1, CDC-D8) are the CLI's {@code --dataset-domain NAME=DOMAIN} and
 * {@code --cdash-scenario NAME=DOMAIN:SCENARIO} declarations as given, as lists rather than JSON
 * objects: an object keeps one value per name, so a dataset declared twice would lose the engine's
 * conflict check. The run hands each raw list to the engine
 * ({@code StudyValidationParams.Builder.datasetDomainAliasDeclarations} /
 * {@code datasetCdashScenarioDeclarations}), which refuses a malformed or conflicting declaration —
 * a 400 naming the key ({@code StudyValidationCheckRunner}). A {@code null} inside either list is
 * refused by this record's constructor, a 400 like a {@code null} in any other list field.
 * </p>
 *
 * <p>
 * {@code ctPackages} ({@code PLAN-feature-rest-report-surface} RS1, calls C1 – C3) is the CLI's
 * {@code -ct}: handed to the engine as given
 * ({@code StudyValidationParams.Builder.controlledTerminologyPackages}), which then treats it as it
 * treats {@code -ct}. The request check before it is deliberately <b>stricter</b> than the engine
 * ({@code StudyValidationCheckRunner.requireStoreBackedFields}): a blank or repeated id is a 400,
 * and with a store that opens every id must be held, whatever its root.
 * </p>
 */
@Schema(description = "Parameters for a check run over a session's staged files")
public record CheckRunRequest(@Schema(description = "TIG use case (optional)") String useCase,
        @Schema(description = "Name of an uploaded define.xml to use as metadata overlay (optional)") String defineXmlFilename,
        @Schema(deprecated = true,
                description = "DEPRECATED — use 'datasetFilter' instead. Names of uploaded files "
                        + "to load as reference libraries (optional). A dataset the filter does "
                        + "not match is still loaded as reference data — visible to rules, never "
                        + "validated — which is what this field was for. Only formats a library "
                        + "supplier can open are accepted; any other format is rejected with 400 "
                        + "naming the file, its format and the supported list.") List<String> referenceDataFilenames,
        @Schema(description = "Explicit Define-XML version; null reads it from the library") String defineVersion,
        @Schema(description = "Include filter of CORE rule ids; when non-empty, only these rules run") List<String> includeRules,
        @Schema(description = "Exclude filter of CORE rule ids; when non-empty, all but these rules run") List<String> excludeRules,
        @Schema(description = "Names of uploaded rule-package files to load in addition to bundled rules") List<String> rulesFilenames,
        @Schema(description = "Restrict validation to these dataset/domain names; empty validates all") List<String> datasetFilter,
        @Schema(description = "Rule worker threads per dataset (>= 1); default 1") Integer ruleThreads,
        @Schema(description = "Max findings to materialise per rule (per dataset); additional "
                + "violations are counted but not listed. Null (the default) uses the service "
                + "default (corej.engine.max-errors-per-rule / MAX_ERRORS_PER_RULE); <= 0 means "
                + "unlimited.") @Nullable Integer maxErrorsPerRule,
        @Schema(description = "Ordered CDISC Library products consulted for metadata, highest "
                + "precedence first (e.g. adam/adamig-1-3; a bare product id is accepted when "
                + "unambiguous against the server's metadata cache). Selects METADATA only - "
                + "rules are selected by 'rulesPackages'. Null or empty uses the standards the "
                + "selected rule packages declare — and is therefore REQUIRED (400) when rules "
                + "are selected only by 'rulesFilenames', since an uploaded rules file declares "
                + "no standard.") List<String> metadataProducts,
        @Schema(description = "Weakest check level to evaluate: Reject, Error, Warning or Info. "
                + "A rule's declared levels below it are not evaluated, and a rule with no level "
                + "at or above it is skipped with a stated reason rather than passing silently. "
                + "Null (the default) means Warning, so Reject+Error+Warning evaluate and Info "
                + "does not. This is a RUN option only — no rule package and no rule may carry "
                + "one. Notice is NOT a threshold — it is a report-only kind outside the "
                + "ladder, authored by no rule.", allowableValues =
        {
                "Reject", "Error", "Warning", "Info"
        }, example = "Warning") net.cumba.datatable.report.@Nullable Severity severityThreshold,
        @Schema(description = "Rule packages to run, by short name (e.g. cdisc-adamig-1-3 for "
                + "rules-cdisc-adamig-1-3.json). REQUIRED unless 'rulesFilenames' names uploaded "
                + "rule files instead; the two are unioned. The selected packages declare the "
                + "CDISC Library standards the run resolves metadata against, which is why this "
                + "replaced the removed 'standard' and 'version' fields.",
                requiredMode = Schema.RequiredMode.REQUIRED) List<String> rulesPackages,
        @Schema(description = "The study's declared collected-date convention (optional): "
                + "month names in the local language and further collected layouts, read beside "
                + "DD-MON-YYYY and the English month abbreviations, and the unknown-part tokens. "
                + "Null (the default) reads the house convention only.") @Nullable CollectedDateDeclaration collectedDates,
        @Schema(description = "Dataset domain declarations (optional), "
                + "each NAME=DOMAIN (e.g. AE_EXPORT=AE): the dataset NAME - a member name, "
                + "case-blind, with or without its file extension - is a DOMAIN dataset for every "
                + "rule when it carries no DOMAIN column and the define declares none. A dataset "
                + "declared twice with two domains, a blank name or a blank domain is rejected "
                + "with 400. Empty or absent declares none.") List<String> datasetDomains,
        @Schema(description = "Declared CDASHIG scenarios (optional), "
                + "each NAME=DOMAIN:SCENARIO, split at the first ':' (e.g. LB=LB:Central "
                + "Processing): the dataset NAME is placed in the bound CDASHIG's scenario of that "
                + "exact, case-sensitive name before any inference from its columns. A dataset "
                + "declared twice with two scenarios, or a declaration without '=' or ':' or with "
                + "a blank part, is rejected with 400; a scenario the run's CDASHIG lacks, a domain "
                + "other than the dataset's, or a run that binds no CDASHIG fails the run. Empty "
                + "or absent declares none.") List<String> cdashScenarios,
        @Schema(description = "Controlled-terminology package ids (e.g. sdtmct-2024-03-29), in "
                + "order - the CLI's -ct. When non-empty the run uses exactly these and the "
                + "define's def:Standards and the Trial Summary are out of play; empty or absent "
                + "keeps that default. Every id must be held by the server's metadata store (GET "
                + "/api/meta/run-options lists them): with a store configured, an id it does not "
                + "hold - whatever its standard - a blank id or an id named twice is rejected "
                + "with 400, a check stricter than the CLI's.") List<String> ctPackages){

    public CheckRunRequest
    {
        referenceDataFilenames = referenceDataFilenames == null ? List.of()
                : List.copyOf(referenceDataFilenames);
        includeRules = includeRules == null ? List.of() : List.copyOf(includeRules);
        excludeRules = excludeRules == null ? List.of() : List.copyOf(excludeRules);
        rulesFilenames = rulesFilenames == null ? List.of() : List.copyOf(rulesFilenames);
        datasetFilter = datasetFilter == null ? List.of() : List.copyOf(datasetFilter);
        metadataProducts = metadataProducts == null ? List.of() : List.copyOf(metadataProducts);
        rulesPackages = rulesPackages == null ? List.of() : List.copyOf(rulesPackages);
        datasetDomains = datasetDomains == null ? List.of() : List.copyOf(datasetDomains);
        cdashScenarios = cdashScenarios == null ? List.of() : List.copyOf(cdashScenarios);
        ctPackages = ctPackages == null ? List.of() : List.copyOf(ctPackages);
    }


    /**
     * The request without an explicit controlled-terminology selection
     * ({@code PLAN-feature-rest-report-surface} RS1: {@code ctPackages} empty, the define's
     * {@code def:Standards}, else the Trial Summary's). Keeps the positional callers of the sixteen
     * fields working.
     *
     * @param useCase
     *            the run's use case (one code; blank = none)
     * @param defineXmlFilename
     *            an uploaded define.xml to use as the metadata overlay
     * @param referenceDataFilenames
     *            uploaded files to load as reference libraries
     * @param defineVersion
     *            explicit Define-XML version
     * @param includeRules
     *            rule-id include filter
     * @param excludeRules
     *            rule-id exclude filter
     * @param rulesFilenames
     *            uploaded rule-package files
     * @param datasetFilter
     *            dataset/domain restriction
     * @param ruleThreads
     *            rule worker threads per dataset
     * @param maxErrorsPerRule
     *            findings materialised per rule, or {@code null} for the service default
     * @param metadataProducts
     *            the ordered CDISC Library products consulted for metadata
     * @param severityThreshold
     *            the weakest check level evaluated, or {@code null} for Warning
     * @param rulesPackages
     *            the rule packages to run
     * @param collectedDates
     *            the declared collected-date convention, or {@code null} for the house convention
     * @param datasetDomains
     *            the dataset domain declarations ({@code NAME=DOMAIN}), as given
     * @param cdashScenarios
     *            the CDASHIG scenario declarations ({@code NAME=DOMAIN:SCENARIO}), as given
     */
    public CheckRunRequest(String useCase, String defineXmlFilename,
            List<String> referenceDataFilenames, String defineVersion, List<String> includeRules,
            List<String> excludeRules, List<String> rulesFilenames, List<String> datasetFilter,
            Integer ruleThreads, @Nullable Integer maxErrorsPerRule, List<String> metadataProducts,
            net.cumba.datatable.report.@Nullable Severity severityThreshold,
            List<String> rulesPackages, @Nullable CollectedDateDeclaration collectedDates,
            List<String> datasetDomains, List<String> cdashScenarios)
    {
        this(useCase, defineXmlFilename, referenceDataFilenames, defineVersion, includeRules,
                excludeRules, rulesFilenames, datasetFilter, ruleThreads, maxErrorsPerRule,
                metadataProducts, severityThreshold, rulesPackages, collectedDates, datasetDomains,
                cdashScenarios, List.of());
    }


    /**
     * The request without dataset domain or CDASH scenario declarations
     * ({@code PLAN-feature-remote-collected-date-convention} CDC-D8: none declared). Keeps the
     * positional callers of the fourteen fields working.
     *
     * @param useCase
     *            the run's use case (one code; blank = none)
     * @param defineXmlFilename
     *            an uploaded define.xml to use as the metadata overlay
     * @param referenceDataFilenames
     *            uploaded files to load as reference libraries
     * @param defineVersion
     *            explicit Define-XML version
     * @param includeRules
     *            rule-id include filter
     * @param excludeRules
     *            rule-id exclude filter
     * @param rulesFilenames
     *            uploaded rule-package files
     * @param datasetFilter
     *            dataset/domain restriction
     * @param ruleThreads
     *            rule worker threads per dataset
     * @param maxErrorsPerRule
     *            findings materialised per rule, or {@code null} for the service default
     * @param metadataProducts
     *            the ordered CDISC Library products consulted for metadata
     * @param severityThreshold
     *            the weakest check level evaluated, or {@code null} for Warning
     * @param rulesPackages
     *            the rule packages to run
     * @param collectedDates
     *            the declared collected-date convention, or {@code null} for the house convention
     */
    public CheckRunRequest(String useCase, String defineXmlFilename,
            List<String> referenceDataFilenames, String defineVersion, List<String> includeRules,
            List<String> excludeRules, List<String> rulesFilenames, List<String> datasetFilter,
            Integer ruleThreads, @Nullable Integer maxErrorsPerRule, List<String> metadataProducts,
            net.cumba.datatable.report.@Nullable Severity severityThreshold,
            List<String> rulesPackages, @Nullable CollectedDateDeclaration collectedDates)
    {
        this(useCase, defineXmlFilename, referenceDataFilenames, defineVersion, includeRules,
                excludeRules, rulesFilenames, datasetFilter, ruleThreads, maxErrorsPerRule,
                metadataProducts, severityThreshold, rulesPackages, collectedDates, List.of(),
                List.of(), List.of());
    }


    /**
     * The request without a declared collected-date convention
     * ({@code PLAN-corej-engine-pack-l-gaps} P6: {@code collectedDates} is {@code null}, the house
     * convention). Keeps the positional callers of the thirteen fields working.
     *
     * @param useCase
     *            the run's use case (one code; blank = none)
     * @param defineXmlFilename
     *            an uploaded define.xml to use as the metadata overlay
     * @param referenceDataFilenames
     *            uploaded files to load as reference libraries
     * @param defineVersion
     *            explicit Define-XML version
     * @param includeRules
     *            rule-id include filter
     * @param excludeRules
     *            rule-id exclude filter
     * @param rulesFilenames
     *            uploaded rule-package files
     * @param datasetFilter
     *            dataset/domain restriction
     * @param ruleThreads
     *            rule worker threads per dataset
     * @param maxErrorsPerRule
     *            findings materialised per rule, or {@code null} for the service default
     * @param metadataProducts
     *            the ordered CDISC Library products consulted for metadata
     * @param severityThreshold
     *            the weakest check level evaluated, or {@code null} for Warning
     * @param rulesPackages
     *            the rule packages to run
     */
    public CheckRunRequest(String useCase, String defineXmlFilename,
            List<String> referenceDataFilenames, String defineVersion, List<String> includeRules,
            List<String> excludeRules, List<String> rulesFilenames, List<String> datasetFilter,
            Integer ruleThreads, @Nullable Integer maxErrorsPerRule, List<String> metadataProducts,
            net.cumba.datatable.report.@Nullable Severity severityThreshold,
            List<String> rulesPackages)
    {
        this(useCase, defineXmlFilename, referenceDataFilenames, defineVersion, includeRules,
                excludeRules, rulesFilenames, datasetFilter, ruleThreads, maxErrorsPerRule,
                metadataProducts, severityThreshold, rulesPackages, null, List.of(), List.of(),
                List.of());
    }


    /**
     * Convenience constructor without the {@code maxErrorsPerRule} field (defaults it to
     * {@code null} = use the service default). Keeps existing positional callers working.
     *
     * @param useCase
     *            the run's use case (one code; blank = none)
     * @param defineXmlFilename
     *            an uploaded define.xml to use as the metadata overlay
     * @param referenceDataFilenames
     *            uploaded files to load as reference libraries
     * @param defineVersion
     *            explicit Define-XML version
     * @param includeRules
     *            rule-id include filter
     * @param excludeRules
     *            rule-id exclude filter
     * @param rulesFilenames
     *            uploaded rule-package files
     * @param datasetFilter
     *            dataset/domain restriction
     * @param ruleThreads
     *            rule worker threads per dataset
     */
    public CheckRunRequest(String useCase, String defineXmlFilename,
            List<String> referenceDataFilenames, String defineVersion, List<String> includeRules,
            List<String> excludeRules, List<String> rulesFilenames, List<String> datasetFilter,
            Integer ruleThreads)
    {
        this(useCase, defineXmlFilename, referenceDataFilenames, defineVersion, includeRules,
                excludeRules, rulesFilenames, datasetFilter, ruleThreads, null, List.of(), null,
                List.of(), null, List.of(), List.of(), List.of());
    }
}
