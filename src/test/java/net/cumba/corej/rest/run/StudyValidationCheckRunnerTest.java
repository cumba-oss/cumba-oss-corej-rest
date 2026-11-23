package net.cumba.corej.rest.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import net.cumba.corej.core.exec.RuleExecutionStatus;
import net.cumba.corej.core.report.LibraryValidator;
import net.cumba.corej.core.run.StudyValidationParams;
import net.cumba.corej.core.run.StudyValidationParams.RuleSelectionMode;
import net.cumba.corej.rest.session.Session;
import net.cumba.corej.rest.session.SessionRegistry;
import net.cumba.datatable.io.FileInfo;
import net.cumba.datatable.manager.IDataTableManager;
import net.cumba.datatable.manager.local.LocalDataTableManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Tests the request→params mapping and request validation of {@link StudyValidationCheckRunner}.
 */
@SpringBootTest
@org.junit.jupiter.api.extension.ExtendWith(net.cumba.corej.rest.HomeStaysCleanExtension.class)
class StudyValidationCheckRunnerTest
{

    /**
     * ⚑ Plan 2 (R3/R5) — {@code standard} / {@code version} left the request, and a run must now
     * NAME ITS RULES. Every request below that is meant to reach its own subject carries this, so
     * validate() gets past the "'rulesPackages' is required" guard rather than failing on it.
     */
    private static final List<String> RULE_PACKAGES = List.of("cdisc-sdtmig-3-4");

    /** Copies {@code req} with {@link #RULE_PACKAGES} as its rule selection. */
    private static CheckRunRequest withRulePackages(CheckRunRequest req)
    {
        return new CheckRunRequest(req.useCase(), req.defineXmlFilename(),
                req.referenceDataFilenames(), req.defineVersion(), req.includeRules(),
                req.excludeRules(), req.rulesFilenames(), req.datasetFilter(), req.ruleThreads(),
                req.maxErrorsPerRule(), req.metadataProducts(), req.severityThreshold(),
                RULE_PACKAGES);
    }

    @TempDir
    private static Path stagingBase;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> stagingBase.resolve("sessions").toString());
    }

    @Autowired
    private SessionRegistry sessions;

    private Session session;

    @BeforeEach
    void setUp() throws Exception
    {
        session = sessions.create();
        sessions.addFile(session.id(), "DM.csv", bytes("x"));
        sessions.addFile(session.id(), "define.xml", bytes("<x/>"));
        sessions.addFile(session.id(), "extra-rules.json", bytes("{}"));
        // Reference-data fixtures. Since wave 38 registered provider-{sas,xlsx,parquet} in this
        // module's pom, three of these are openable as a library (.cdt, .xpt, .xlsx) and four are
        // not — and the split is a property of the SPI, not of the file names:
        // ⚠ .xls is in the UNOPENABLE group, deliberately: legacy binary Excel was never readable
        // by this engine (ExcelProviderSupplier's javadoc — excel-streaming-reader cannot read it),
        // and it is published by neither the table nor the library half. Kept as a fixture so
        // legacyXlsIsNotAnExcelFormatThisEngineReads below can pin that it stays rejected.
        // openable → a supplier implements ILibrarySupplier for the extension
        // unopenable→ .parquet and .ndjson have a *table* provider but no library supplier, and
        // "refnoext" resolves to no format at all.
        // ⚠ .parquet is the interesting one: adding provider-parquet made .parquet *datasets*
        // readable without making .parquet reference data acceptable. See
        // parquetIsReadableAsADatasetButStillRejectedAsReferenceData below.
        sessions.addFile(session.id(), "ref.cdt", bytes("x"));
        sessions.addFile(session.id(), "ref.xpt", bytes("x"));
        sessions.addFile(session.id(), "ref.xls", bytes("x"));
        sessions.addFile(session.id(), "ref.xlsx", bytes("x"));
        sessions.addFile(session.id(), "ref.parquet", bytes("x"));
        sessions.addFile(session.id(), "ref.ndjson", bytes("x"));
        sessions.addFile(session.id(), "ref.zzzlib", bytes("x"));
        sessions.addFile(session.id(), "refnoext", bytes("x"));
    }


    /** A request whose only non-trivial content is its {@code referenceDataFilenames} list. */
    private static CheckRunRequest withReferenceData(String... names)
    {
        return new CheckRunRequest(null, null, List.of(names), null, null, null, null, null, null,
                null, List.of(), null, RULE_PACKAGES);
    }


    private static ByteArrayInputStream bytes(String s)
    {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }


    /** A minimal request declaring the given {@code metadataProducts} tokens. */
    private static CheckRunRequest withMetadataProducts(String... tokens)
    {
        return new CheckRunRequest(null, null, null, null, null, null, null, null, null, null,
                List.of(tokens), null, List.of("cdisc-adamig-1-3"));
    }

    @Autowired
    private StudyValidationCheckRunner runner;

    /**
     * PLAN-report-conformance-fields P10 — a REAL run through this runner, not a seam: the REST
     * result's conformance block carries the engine jar's own {@code CORE_Engine_Version} (the
     * runner constructs the service with no argument, which stamped nothing before D4) and the cap
     * the run applied ({@code maxErrorsPerRule = 2} over a rule flagging all three DM rows: two
     * findings listed, header {@code "2"} / {@code "True"}).
     */
    @Test
    void run_stampsTheEngineVersionAndTheAppliedCap() throws Exception
    {
        net.cumba.corej.core.run.StudyValidationResult result = runner
                .run(new CheckRun("run-cap", capSession().id(), capRequest(2)));

        java.util.Map<String, Object> c = result.sections().conformanceDetails();
        String engine = net.cumba.corej.core.VersionInfo
                .forClass(net.cumba.corej.core.run.StudyValidationService.class).version();
        assertThat(engine).as("CONTROL: the engine jar's version.properties is filtered")
                .isNotEqualTo("unknown");
        assertThat(c.get("CORE_Engine_Version")).isEqualTo(engine);
        assertThat(c.get("Issue_Limit_Per_Rule")).isEqualTo("2");
        assertThat(c.get("Issue_Limit_Per_Dataset")).isEqualTo("True");
        assertThat(result.sections().issueDetails().stream()
                .filter(row -> "CORE-REST-CAP".equals(row.get("core_id"))).count())
                        .as("the cap really applied").isEqualTo(2L);
    }


    /**
     * {@code PLAN-bugfix-corej-rule-per-domain-copies} MD-6 / MD-7 (phase B4): REST has no code of
     * its own for a merged rule id - the request's ids reach the engine verbatim and the engine
     * maps them. A REAL run over an uploaded rules file whose {@code ruleIdMap} merged
     * {@code CORE-REST-MRG-DM} into {@code CORE-REST-MRG-SURV}: excluding the removed id excludes
     * the survivor (never refused, never dropped), selecting it runs the survivor, and a rule
     * nothing was merged into keeps running.
     */
    @Test
    void run_aRemovedRuleIdSelectsOrExcludesItsSurvivor() throws Exception
    {
        assertThat(mergedFindings(List.of(), List.of(), "CORE-REST-MRG-SURV"))
                .as("CONTROL: the survivor flags every DM row").isEqualTo(3L);
        assertThat(mergedFindings(List.of(), List.of("CORE-REST-MRG-DM"), "CORE-REST-MRG-SURV"))
                .as("excluding the removed id excludes the survivor").isZero();
        assertThat(mergedFindings(List.of(), List.of("CORE-REST-MRG-DM"), "CORE-REST-MRG-KEEP"))
                .as("the run ran: the other rule still fires").isEqualTo(3L);
        assertThat(mergedFindings(List.of("CORE-REST-MRG-DM"), List.of(), "CORE-REST-MRG-SURV"))
                .as("selecting the removed id runs the survivor").isEqualTo(3L);
        assertThat(mergedFindings(List.of("CORE-REST-MRG-DM"), List.of(), "CORE-REST-MRG-KEEP"))
                .as("and only it").isZero();
    }


    /** The findings of {@code aRule} in a real run of the merged rules file with the filters. */
    private long mergedFindings(List<String> aInclude, List<String> aExclude, String aRule)
        throws Exception
    {
        Session real = sessions.create();
        sessions.addFile(real.id(), "dm.csv",
                bytes("STUDYID,USUBJID\nS1,S1-001\nS1,S1-002\nS1,S1-003\n"));
        sessions.addFile(real.id(), "rules.json", bytes("""
                {"rules": {
                  "s": {"Core": {"Id": "CORE-REST-MRG-SURV"},
                        "Check": {"expression": "not empty(USUBJID)"}},
                  "k": {"Core": {"Id": "CORE-REST-MRG-KEEP"},
                        "Check": {"expression": "not empty(STUDYID)"}}},
                 "ruleIdMap": {"CORE-REST-MRG-DM": {"survivor": "CORE-REST-MRG-SURV",
                   "class": "UNION", "scope": {"Domains": {"Include": ["DM"]}}}}}
                """));
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, aInclude, aExclude,
                List.of("rules.json"), null, 1, null, List.of("standards/custom/1-0"), null,
                List.of());
        net.cumba.corej.core.run.StudyValidationResult result = runner
                .run(new CheckRun("run-mrg-" + System.nanoTime(), real.id(), req));
        return result.sections().issueDetails().stream()
                .filter(row -> aRule.equals(row.get("core_id"))).count();
    }

    @Autowired
    private RunLogDebugCapture debugCapture;

    @Autowired
    private net.cumba.corej.rest.report.ReportStore reportStore;

    /** A three-row DM plus a rule flagging every row, in a fresh session. */
    private Session capSession() throws Exception
    {
        Session real = sessions.create();
        sessions.addFile(real.id(), "dm.csv",
                bytes("STUDYID,USUBJID\nS1,S1-001\nS1,S1-002\nS1,S1-003\n"));
        sessions.addFile(real.id(), "rules.json", bytes("""
                {"rules": {"u1": {"id": "u1", "Core": {"Id": "CORE-REST-CAP"},
                  "Check": {"expression": "not empty(USUBJID)"}}}}
                """));
        return real;
    }


    private static CheckRunRequest capRequest(@org.jspecify.annotations.Nullable Integer cap)
    {
        return new CheckRunRequest(null, null, null, null, null, null, List.of("rules.json"), null,
                1, cap, List.of("standards/custom/1-0"), null, List.of());
    }


    /**
     * Review L5 (a): with no per-request cap the runner falls back to the deployment's configured
     * {@code corej.engine.max-errors-per-rule}, and the header states THAT value — the one the run
     * applied.
     */
    @Test
    void run_withoutARequestCap_statesTheConfiguredServiceDefault() throws Exception
    {
        net.cumba.corej.rest.config.CorejProperties configured = new net.cumba.corej.rest.config.CorejProperties();
        configured.getEngine().setMaxErrorsPerRule(1);
        StudyValidationCheckRunner configuredRunner = new StudyValidationCheckRunner(sessions,
                configured, debugCapture);

        net.cumba.corej.core.run.StudyValidationResult result = configuredRunner
                .run(new CheckRun("run-cfg", capSession().id(), capRequest(null)));

        java.util.Map<String, Object> c = result.sections().conformanceDetails();
        assertThat(c.get("Issue_Limit_Per_Rule")).isEqualTo("1");
        assertThat(c.get("Issue_Limit_Per_Dataset")).isEqualTo("True");
        assertThat(result.sections().issueDetails().stream()
                .filter(row -> "CORE-REST-CAP".equals(row.get("core_id"))).count())
                        .as("the configured cap really applied").isEqualTo(1L);
    }


    /**
     * Review L5 (b): the whole REST chain — the run's v1 document persisted exactly as
     * {@code RunExecutor} persists it, then projected by {@code ReportStore.conformance} (what
     * {@code /conformance} serves) — carries the engine version and the applied cap.
     */
    @Test
    void run_storedV1ProjectsTheEngineVersionAndTheCapOnConformance() throws Exception
    {
        net.cumba.corej.core.run.StudyValidationResult result = runner
                .run(new CheckRun("run-chain", capSession().id(), capRequest(2)));

        String runId = "run-chain-" + UUID.randomUUID();
        try
        {
            reportStore.persist(runId, new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(result.sections().toExportDocument()));

            net.cumba.corej.rest.report.ConformanceResponse c = reportStore.conformance(runId);
            assertThat(c.coreEngineVersion()).isEqualTo(net.cumba.corej.core.VersionInfo
                    .forClass(net.cumba.corej.core.run.StudyValidationService.class).version());
            assertThat(c.issueLimitPerRule()).isEqualTo("2");
            assertThat(c.issueLimitPerDataset()).isEqualTo("True");
        }
        finally
        {
            reportStore.delete(runId);
        }
    }

    // ------------------------------------------------------------------
    // ctPackages (PLAN-feature-rest-report-surface RS1, calls C1 - C3)
    // ------------------------------------------------------------------


    /** A request naming {@code ctPackages} (and the standard rule packages). */
    private static CheckRunRequest withCtPackages(List<String> ids)
    {
        return new CheckRunRequest(null, null, null, null, null, null, null, null, null, null,
                List.of(), null, RULE_PACKAGES, null, List.of(), List.of(), ids);
    }


    /**
     * A store holding {@code sdtmct-2024-03-29} and {@code adamct-2024-03-29}, publishing those
     * plus {@code sdtmct-2025-03-28} (a CDISC release it lacks — a seeding gap).
     */
    private static Path ctStore(Path dir) throws java.io.IOException
    {
        Path file = dir.resolve("ct-store.zip");
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter()
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sdtmct-2024-03-29", List.of()))
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "adamct-2024-03-29", List.of()))
                .publishedCtPackages(
                        List.of("sdtmct-2024-03-29", "adamct-2024-03-29", "sdtmct-2025-03-28"))
                .productCatalogue(List.of()).write(file);
        return file;
    }


    /** C1: the list reaches the engine exactly as given, order kept — the CLI's {@code -ct}. */
    @Test
    void buildParams_handsTheCtPackagesToTheEngineInOrder()
    {
        StudyValidationParams p = StudyValidationCheckRunner.buildParams(
                run(withCtPackages(List.of("sdtmct-2024-03-29", "adamct-2024-03-29"))), session);
        assertThat(p.controlledTerminologyPackages()).containsExactly("sdtmct-2024-03-29",
                "adamct-2024-03-29");
        assertThat(StudyValidationCheckRunner.buildParams(run(withCtPackages(null)), session)
                .controlledTerminologyPackages()).as("absent = empty = today's default").isEmpty();
    }


    /**
     * C2 / C3: a blank id or an id named twice is a 400 whatever the store — before the store is
     * even opened.
     */
    @Test
    void ctPackages_blankOrRepeatedIdIs400WithoutOpeningTheStore()
    {
        StudyValidationCheckRunner.StoreOpener never = store ->
        {
            throw new AssertionError("the store must not be opened for a syntax refusal");
        };
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sdtmct-2024-03-29", " "), Path.of("s.zip"), never))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'ctPackages'").hasMessageContaining("blank");
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sdtmct-2024-03-29", "sdtmct-2024-03-29"), null, never))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'ctPackages' names 'sdtmct-2024-03-29' twice");
        // ... and through validate(): the request's own path
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(
                withCtPackages(List.of("sdtmct-2024-03-29", "sdtmct-2024-03-29")), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'ctPackages'");
    }


    /**
     * C3: with a store that opens every id must be held — malformed, no CDISC CT release of that
     * date, and not held (a seeding gap) are three distinct 400s naming the field and the id; an id
     * of a root the run does not consume ({@code adamct-…} on an SDTM run) is checked as well,
     * deliberately stricter than the engine's per-root filter.
     */
    @Test
    void ctPackages_everyIdMustBeHeldByAStoreThatOpens(@TempDir Path dir) throws Exception
    {
        Path store = ctStore(dir);
        StudyValidationCheckRunner.StoreOpener open = net.cumba.cdisc.metadata.store.MetadataStore::open;

        assertThatCode(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("adamct-2024-03-29", "sdtmct-2024-03-29"), store, open))
                        .as("held ids, any root, any order").doesNotThrowAnyException();
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sdtmct-2024-03-29", "sdtmct-Draft"), store, open))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'ctPackages': 'sdtmct-Draft' "
                                + net.cumba.corej.core.run.CtPresence.MALFORMED_ID);
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sdtmct-2024-03-30"), store, open))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'sdtmct-2024-03-30' is not held")
                        .hasMessageContaining(net.cumba.corej.core.run.CtPresence.UNKNOWN_RELEASE)
                        .hasMessageNotContaining("re-seed");
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sdtmct-2025-03-28"), store, open))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'sdtmct-2025-03-28' is not held")
                        .hasMessageContaining("re-seeding")
                        .hasMessageContaining("GET /api/meta/run-options").hasMessageNotContaining(
                                net.cumba.corej.core.run.CtPresence.UNKNOWN_RELEASE);
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sendct-2024-03-29"), store, open))
                        .as("an id of a root an SDTM run does not consume is still checked")
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'sendct-2024-03-29' is not held");

        // ... through validate(), against the deployment's named store (the run's store tier)
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(withCtPackages(List.of("sdtmct-2025-03-28")), session, store.toString()))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'ctPackages'");
        assertThatCode(() -> StudyValidationCheckRunner
                .validate(withCtPackages(List.of("sdtmct-2024-03-29")), session, store.toString()))
                        .doesNotThrowAnyException();
    }


    /**
     * RV-O13-M-A L4: one request check opens the store the run reads ONCE for both of its readers —
     * a short {@code metadataProducts} token resolves against its catalogue and every CT id is
     * checked against what it holds — where it used to open it twice (an open inflates and hashes
     * the whole store). A refusal of either kind costs the same single open, and a request naming
     * neither opens nothing.
     */
    @Test
    void storeBackedChecks_openTheStoreOnce(@TempDir Path dir) throws Exception
    {
        Path store = dir.resolve("ct-products.zip");
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter()
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sdtmct-2024-03-29", List.of()))
                .publishedCtPackages(List.of("sdtmct-2024-03-29", "sdtmct-2025-03-28"))
                .productCatalogue(List.of("standards/sdtmig/3-4")).write(store);
        java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
        StudyValidationCheckRunner.StoreOpener counting = path ->
        {
            opens.incrementAndGet();
            return net.cumba.cdisc.metadata.store.MetadataStore.open(path);
        };

        assertThatCode(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of("3-4"),
                List.of("sdtmct-2024-03-29"), store, counting))
                        .as("a short token AND a held CT id: both resolve")
                        .doesNotThrowAnyException();
        assertThat(opens.get()).as("one open for both checks").isEqualTo(1);

        opens.set(0);
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(
                List.of("no-such-product"), List.of("sdtmct-2024-03-29"), store, counting))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("no-such-product");
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of("3-4"),
                List.of("sdtmct-2025-03-28"), store, counting))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'sdtmct-2025-03-28' is not held");
        assertThat(opens.get()).as("one open per refused request").isEqualTo(2);

        opens.set(0);
        StudyValidationCheckRunner.requireStoreBackedFields(List.of(), List.of(), store, counting);
        assertThat(opens.get()).as("nothing to check, nothing opened").isZero();
    }


    /**
     * C3: no store configured or the file missing, or a store that does not open (an
     * {@code IOException}, a {@code StoreFormatException} included): no pre-check — the engine runs
     * degraded (or fails with the store-format remedy) exactly as without an explicit list.
     */
    @Test
    void ctPackages_noStoreOrAnUnopenableStoreIsNotPreChecked(@TempDir Path dir)
    {
        List<String> unheld = List.of("sdtmct-1999-01-01", "sdtmct-Draft");
        assertThatCode(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(), unheld,
                null, store ->
                {
                    throw new AssertionError("no store to open");
                })).doesNotThrowAnyException();
        assertThatCode(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(), unheld,
                dir.resolve("s.zip"), store ->
                {
                    throw new java.io.IOException("unreadable");
                })).doesNotThrowAnyException();
        assertThatCode(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(), unheld,
                dir.resolve("s.zip"), store ->
                {
                    throw new net.cumba.cdisc.metadata.store.StoreFormatException(store, 4, 5);
                })).doesNotThrowAnyException();
        // a named store file that does not exist resolves to no store at all
        assertThatCode(() -> StudyValidationCheckRunner.validate(withCtPackages(unheld), session,
                dir.resolve("missing.zip").toString())).doesNotThrowAnyException();
    }


    /**
     * Final review R1 L6 / CL-F1 LOW-1: a store whose parts all match the manifest's hashes but one
     * of which does not bind ({@code ct/codelists.json} as {@code {}}) threw a NullPointerException
     * out of {@code MetadataStore.open}: a 500 here, a failed run elsewhere. The store now raises
     * it as an {@code IOException} naming the store, so the request check reads it as unopenable as
     * the run does: no CT pre-check, and the tokens resolve against the empty catalogue (a full key
     * passes, a short token is the 400 the run would give).
     */
    @Test
    void storeBackedChecks_aStoreThatThrowsAtOpenIsReadAsUnopenable(@TempDir Path dir)
        throws Exception
    {
        Path good = dir.resolve("good.zip");
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter()
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sdtmct-2024-03-29", List.of()))
                .publishedCtPackages(List.of("sdtmct-2024-03-29"))
                .productCatalogue(List.of("standards/sdtmig/3-4")).write(good);
        Path bad = withPart(good, dir.resolve("bad.zip"), "ct/codelists.json", "{}");
        StudyValidationCheckRunner.StoreOpener open = net.cumba.cdisc.metadata.store.MetadataStore::open;
        // the premise: the store refuses the open as an IOException naming the unbound part
        assertThatThrownBy(() -> open.open(bad)).isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("a part does not bind");

        assertThatCode(() -> StudyValidationCheckRunner.requireStoreBackedFields(
                List.of("standards/sdtmig/3-4"), List.of("sdtmct-1999-01-01"), bad, open))
                        .as("no CT pre-check, a full key resolves").doesNotThrowAnyException();
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of("3-4"),
                List.of(), bad, open)).isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("3-4");
        // CONTROL: the untouched store opens and is checked
        assertThatThrownBy(() -> StudyValidationCheckRunner.requireStoreBackedFields(List.of(),
                List.of("sdtmct-1999-01-01"), good, open))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("'sdtmct-1999-01-01'");
    }


    /**
     * A copy of the store {@code aStore} at {@code aCopy} with the part {@code aPart} replaced by
     * {@code aContent} and the manifest's hash of it updated, so the store's integrity checks pass.
     */
    private static Path withPart(Path aStore, Path aCopy, String aPart, String aContent)
        throws Exception
    {
        java.util.Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(aStore.toFile()))
        {
            for (java.util.zip.ZipEntry e : java.util.Collections.list(zip.entries()))
            {
                try (java.io.InputStream in = zip.getInputStream(e))
                {
                    entries.put(e.getName(), in.readAllBytes());
                }
            }
        }
        byte[] content = aContent.getBytes(StandardCharsets.UTF_8);
        entries.put(aPart, content);
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.node.ObjectNode manifest = (com.fasterxml.jackson.databind.node.ObjectNode) mapper
                .readTree(entries.get("manifest.json"));
        ((com.fasterxml.jackson.databind.node.ObjectNode) manifest.get("partHashes")).put(aPart,
                java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(content)));
        entries.put("manifest.json", mapper.writeValueAsBytes(manifest));
        try (java.util.zip.ZipOutputStream out = new java.util.zip.ZipOutputStream(
                java.nio.file.Files.newOutputStream(aCopy)))
        {
            for (java.util.Map.Entry<String, byte[]> e : entries.entrySet())
            {
                out.putNextEntry(new java.util.zip.ZipEntry(e.getKey()));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
        return aCopy;
    }


    /**
     * RS1 end to end, a REAL run through a runner whose deployment names the store: the define
     * declares {@code sdtmct-2024-09-27}, which the store does not hold. Blank {@code ctPackages} ⇒
     * the engine's D3 abort naming the define's package (the control); {@code ctPackages} =
     * {@code [sdtmct-2025-03-28]}, which it holds ⇒ the run uses it, the define out of play, and
     * {@code /conformance} (the persisted v1 document through {@code ReportStore}) reports it as
     * the run's CT version.
     */
    @Test
    void run_anExplicitCtListWinsOverTheDefinesDeclaration(@TempDir Path dir) throws Exception
    {
        Path storeFile = dir.resolve("run-store.zip");
        net.cumba.cdisc.metadata.store.StoredVariable usubjid = net.cumba.cdisc.metadata.store.StoredVariable
                .builder().name("USUBJID").ordinal("1").core("Req").simpleDatatype("Char").build();
        net.cumba.cdisc.metadata.store.StoredProduct ig = net.cumba.cdisc.metadata.store.StoredProduct
                .builder().key("standards/sdtmig/3-4").version("3-4")
                .classes(List.of(new net.cumba.cdisc.metadata.store.StoredClass("SpecialPurpose",
                        null, "1", List.of(),
                        List.of(new net.cumba.cdisc.metadata.store.StoredDataset("DM",
                                "Demographics", "1", null, List.of(usubjid), null, null)),
                        null, List.of(), List.of(), List.of())))
                .build();
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter().addProduct(ig)
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sdtmct-2025-03-28",
                        List.of(new net.cumba.cdisc.metadata.store.StoredCodelist("NY", "C66742",
                                "No Yes Response", null, null, null, Boolean.FALSE,
                                List.of(new net.cumba.cdisc.metadata.store.StoredTerm("N", "C49487",
                                        "No", null, null))))))
                .publishedCtPackages(List.of("sdtmct-2025-03-28"))
                .productCatalogue(List.of("standards/sdtmig/3-4")).write(storeFile);
        net.cumba.corej.rest.config.CorejProperties props = new net.cumba.corej.rest.config.CorejProperties();
        props.getCacheSeed().setEnabled(false);
        props.getCacheSeed().setTargetStore(storeFile.toString());
        StudyValidationCheckRunner storeRunner = new StudyValidationCheckRunner(sessions, props,
                debugCapture);

        Session real = sessions.create();
        sessions.addFile(real.id(), "dm.csv", bytes("STUDYID,USUBJID\nS1,S1-001\n"));
        sessions.addFile(real.id(), "rules.json", bytes("""
                {"rules": {"u1": {"id": "u1", "Core": {"Id": "CORE-REST-CT"},
                  "Check": {"expression": "not empty(USUBJID)"}}}}
                """));
        sessions.addFile(real.id(), "define.xml", bytes("""
                <?xml version="1.0" encoding="UTF-8"?>
                <ODM xmlns:def="http://www.cdisc.org/ns/def/v2.1" ODMVersion="1.3.2"
                     FileType="Snapshot" FileOID="DEF.CT" CreationDateTime="2026-01-01T00:00:00">
                  <Study OID="S1">
                    <MetaDataVersion OID="MDV.1" Name="CT" DefineVersion="2.1.0">
                      <def:Standards>
                        <def:Standard OID="STD.1" Name="CDISC/NCI" Type="CT" PublishingSet="SDTM"
                                      Version="2024-09-27" Status="Final"/>
                      </def:Standards>
                    </MetaDataVersion>
                  </Study>
                </ODM>
                """));
        java.util.function.Function<List<String>, CheckRunRequest> request = cts -> new CheckRunRequest(
                null, "define.xml", null, null, null, null, List.of("rules.json"), null, 1, null,
                List.of("standards/sdtmig/3-4"), null, List.of(), null, List.of(), List.of(), cts);

        // CONTROL: blank -> the define's package is in play, and the store lacks it (D3)
        assertThatThrownBy(() -> storeRunner
                .run(new CheckRun("run-ct-blank", real.id(), request.apply(List.of()))))
                        .isInstanceOf(net.cumba.corej.core.run.StudyValidationException.class)
                        .hasMessageContaining("sdtmct-2024-09-27");

        CheckRunRequest explicit = request.apply(List.of("sdtmct-2025-03-28"));
        StudyValidationCheckRunner.validate(explicit, real,
                StudyValidationCheckRunner.configuredRunStore(props));
        net.cumba.corej.core.run.StudyValidationResult result = storeRunner
                .run(new CheckRun("run-ct", real.id(), explicit));
        assertThat(result.sections().conformanceDetails().get("CT_Version"))
                .isEqualTo("sdtmct-2025-03-28");
        String runId = "run-ct-" + UUID.randomUUID();
        try
        {
            reportStore.persist(runId, new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(result.sections().toExportDocument()));
            assertThat(reportStore.conformance(runId).ctVersion()).isEqualTo("sdtmct-2025-03-28");
        }
        finally
        {
            reportStore.delete(runId);
        }
    }

    // ------------------------------------------------------------------
    // metadataProducts: validate-first (F2) + catalogue-branch resolution (F3b)
    // ------------------------------------------------------------------


    /**
     * Review finding F2: an unresolvable {@code metadataProducts} token used to sail through
     * {@code validate} (201 Created) and fail asynchronously on the run worker. It must be rejected
     * up front with the same {@link BadRunRequestException} shape as every other malformed field.
     * The token below resolves in NO catalogue configuration: with a configured catalogue it
     * matches no key, and with none it is a bare suffix the verbatim branch refuses.
     */
    @Test
    void validate_unresolvableMetadataProductToken_isRejectedBeforeARunExists()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(withMetadataProducts("adamig-9-9"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("adamig-9-9");
    }


    /**
     * PACK M D6 T2 lane B L2: a token that passed {@code validate} (the 201) but no longer resolves
     * on the worker (the store re-seeded in between) fails the run as the same request error
     * {@code validate} raises, {@link BadRunRequestException} ({@code failureKind: INPUT}, the
     * CLI's exit 2, as a local run's usage error), never as an {@code IllegalArgumentException} (an
     * EXECUTION failure, exit 1).
     */
    @Test
    void buildParams_aTokenThatNoLongerResolves_isTheSameRequestErrorAsValidate()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .buildParams(run(withMetadataProducts("adamig-9-9")), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("adamig-9-9");
    }


    /** A request that differs from the legal minimal one only in its {@code useCase}. */
    private static CheckRunRequest withUseCase(String useCase)
    {
        return withRulePackages(
                new CheckRunRequest(useCase, null, null, null, null, null, null, null, null));
    }


    /**
     * PLAN-use-case-scope-filter T1-3: a run names ONE use case. A list is rejected up front (400),
     * naming the field and the value, instead of reaching the engine as one code that would exclude
     * every rule declaring a use case.
     */
    @Test
    void validate_aUseCaseList_isRejectedBeforeARunExists()
    {
        for (String bad : List.of("INDH, PROD", "IN DH", "INDH;"))
        {
            assertThatThrownBy(() -> StudyValidationCheckRunner.validate(withUseCase(bad), session))
                    .as(bad).isInstanceOf(BadRunRequestException.class)
                    .hasMessageStartingWith("'useCase': the use case must be a single code")
                    .hasMessageContaining("'" + bad + "'");
        }
    }


    /** One code of any case, padded or not, and a blank value (= none) all stay legal. */
    @Test
    void validate_aSingleUseCaseCode_orBlank_staysLegal()
    {
        for (String ok : java.util.Arrays.asList("INDH", " nonclin ", "   ", null))
        {
            assertThatCode(() -> StudyValidationCheckRunner.validate(withUseCase(ok), session))
                    .as(String.valueOf(ok)).doesNotThrowAnyException();
        }
    }


    /** The engine normalises what REST passes: a padded code arrives stripped, blank as none. */
    @Test
    void buildParams_normalisesTheUseCase()
    {
        assertThat(StudyValidationCheckRunner.buildParams(run(withUseCase(" PROD ")), session)
                .useCase()).isEqualTo("PROD");
        assertThat(
                StudyValidationCheckRunner.buildParams(run(withUseCase("  ")), session).useCase())
                        .isNull();
    }


    /** A blank token is typed-but-meaningless and must be rejected, not silently dropped. */
    @Test
    void validate_blankMetadataProductToken_isRejected()
    {
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withMetadataProducts(""), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("--metadata-products");
    }


    /**
     * {@code metadataProducts} is OPTIONAL — an omitted (null -&gt; empty) list stays legal at
     * validation time; the selected packages' declared standards supply the products. Pins that the
     * F2 check above cannot creep into rejecting the empty list. ⚑ Plan 2 (R5) deleted the other
     * half of the old contract (an omitted list defaulting to the -s/-v product).
     */
    @Test
    void validate_omittedMetadataProducts_staysLegal()
    {
        // 9-arg convenience constructor: no metadataProducts field at all (defaults to empty).
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null,
                null);
        // Acceptance is the whole contract: validate() returns nothing, it only rejects.
        assertThatCode(() -> StudyValidationCheckRunner.validate(withRulePackages(req), session))
                .doesNotThrowAnyException();
    }


    /**
     * Review finding F3b: every prior test used a full-form token that resolves to the SAME string
     * through the catalogue branch and through the empty-catalogue verbatim-passthrough branch of
     * {@code ProductKeyResolver} - no assertion failed if the catalogue returned empty
     * unconditionally. This test is branch-sensitive: the token is a BARE product id, so the
     * verbatim branch cannot resolve it at all, and its resolved form
     * ({@code standards/adam/adamig-1-3}) differs from the token. If the catalogue came back empty,
     * buildParams would throw instead of resolving.
     *
     * <p>
     * Requires the build environment's configured metadata catalogue — since cache 8b-1 the unified
     * metadata store ({@code CDISC_METADATA_STORE} / {@code cdisc.metadata.store}); skipped, not
     * red, where none is configured.
     * </p>
     */
    @Test
    void buildParams_bareTokenResolvesThroughTheConfiguredCatalogue_notVerbatim()
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory
                        .resolveConfiguredFile(null) != null,
                "requires a configured unified metadata store (CDISC_METADATA_STORE / "
                        + "cdisc.metadata.store)");

        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(run(withMetadataProducts("adamig-1-3")), session);

        assertThat(p.metadataProducts()).containsExactly("standards/adam/adamig-1-3");
    }


    /**
     * Review finding F2 (second half): the REST surface named its store in
     * {@code corej.cache-seed.target-store}, <b>seeded</b> that file at startup, and then handed
     * the engine nothing — so a deployment with {@code target-store=B} and an ambient
     * {@code CDISC_METADATA_STORE=A} seeded B and validated against A forever, silently
     * ({@code CacheSeedInitializer.publishDefaultIfUnconfigured} publishes nothing once anything
     * else is configured, and the system property it publishes into is the lowest tier anyway). The
     * fix routes the configured store onto {@code StudyValidationParams.metadataStore()}, the
     * explicit top tier of {@code StoreMetadataProviderFactory.resolveConfiguredFile}.
     *
     * <p>
     * ⚠ The ambient store installed here is the <b>system property</b>, not the environment
     * variable: a JVM cannot set its own environment, so the property is the only ambient tier a
     * test can install — and it ranks one <em>below</em> {@code CDISC_METADATA_STORE}. Losing to it
     * before the fix therefore implies losing to the environment variable a fortiori, so proving
     * the weaker case proves the reported one. (Same argument as the engine-side test in the coreJ
     * engine.)
     * </p>
     */
    @Test
    void buildParams_configuredTargetStoreOutranksAnAmbientStore(@TempDir Path dir) throws Exception
    {
        Path ambient = dir.resolve("ambient-store.zip");
        Path named = dir.resolve("named-store.zip");
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter().publishedCtPackages(List.of())
                .productCatalogue(List.of()).write(ambient);
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter().publishedCtPackages(List.of())
                .productCatalogue(List.of()).write(named);

        net.cumba.corej.rest.config.CorejProperties props = new net.cumba.corej.rest.config.CorejProperties();
        props.getCacheSeed().setTargetStore(named.toString());

        String key = net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory.STORE_PROPERTY;
        String saved = System.getProperty(key);
        try
        {
            System.setProperty(key, ambient.toString());
            StudyValidationParams p = StudyValidationCheckRunner.buildParams(
                    run(withRulePackages(new CheckRunRequest(null, null, null, null, null, null,
                            null, null, null))),
                    session, null, java.util.function.UnaryOperator.identity(),
                    StudyValidationCheckRunner.configuredRunStore(props));

            // The engine resolves the run's store through exactly this call; asserting on it
            // rather than on the raw field pins the PRECEDENCE, not just the plumbing.
            assertThat(net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory
                    .resolveConfiguredFile(p.metadataStore()))
                            .as("the store named by corej.cache-seed.target-store must outrank "
                                    + "an ambient one")
                            .isEqualTo(named.toAbsolutePath());
        }
        finally
        {
            if (saved == null)
            {
                System.clearProperty(key);
            }
            else
            {
                System.setProperty(key, saved);
            }
        }
    }


    /**
     * Review round 3 (M-REST-TIER): request validation and {@code buildParams} resolve
     * {@code metadataProducts} against the store the RUN reads - the deployment's
     * {@code target-store} - not the ambient configuration. With seeding DISABLED the initializer
     * never runs, so nothing is published: before this a short token got a 400 "no catalogue" while
     * every run read B.
     */
    @Test
    void validateAndBuildParams_resolveTokensAgainstTheDeploymentsNamedStore(@TempDir Path dir)
        throws Exception
    {
        Path named = dir.resolve("named-b.zip");
        new net.cumba.cdisc.metadata.store.MetadataStoreWriter().publishedCtPackages(List.of())
                .productCatalogue(List.of("standards/sdtmig/3-4")).write(named);
        net.cumba.corej.rest.config.CorejProperties props = new net.cumba.corej.rest.config.CorejProperties();
        props.getCacheSeed().setEnabled(false);
        props.getCacheSeed().setTargetStore(named.toString());
        String store = StudyValidationCheckRunner.configuredRunStore(props);
        String key = net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory.STORE_PROPERTY;
        String saved = System.getProperty(key);
        try
        {
            System.clearProperty(key);
            org.junit.jupiter.api.Assumptions.assumeTrue(
                    System.getenv("CDISC_METADATA_STORE") == null,
                    "CDISC_METADATA_STORE is set - the no-ambient-store case is untestable");
            CheckRunRequest shortToken = withMetadataProducts("3-4");

            // The ambient path (no store anywhere): a bare suffix cannot resolve.
            assertThatThrownBy(() -> StudyValidationCheckRunner.validate(shortToken, session))
                    .isInstanceOf(BadRunRequestException.class);
            // The run's store: it resolves, in validation AND in the params.
            assertThatCode(() -> StudyValidationCheckRunner.validate(shortToken, session, store))
                    .doesNotThrowAnyException();
            StudyValidationParams p = StudyValidationCheckRunner.buildParams(run(shortToken),
                    session, null, java.util.function.UnaryOperator.identity(), store);
            assertThat(p.metadataProducts()).containsExactly("standards/sdtmig/3-4");
            assertThat(p.metadataStore()).isEqualTo(store);
        }
        finally
        {
            if (saved == null)
            {
                System.clearProperty(key);
            }
            else
            {
                System.setProperty(key, saved);
            }
        }
    }


    private static CheckRunRequest full(List<String> include, String rulesFile, Integer threads)
    {
        return new CheckRunRequest("uc", "define.xml", List.of("DM.csv"), "2.1", include, null,
                rulesFile == null ? null : List.of(rulesFile), List.of("DM"), threads, null,
                List.of("tig/1-0/adam"), null, RULE_PACKAGES);
    }


    private CheckRun run(CheckRunRequest req)
    {
        return new CheckRun("r1", session.id(), req);
    }


    @Test
    void mapsCoreFieldsAndSessionDirectory()
    {
        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(run(full(null, null, null)), session);

        assertThat(p.manager()).isNotNull();
        assertThat(p.dataLibrary()).isEqualTo(session.directory().toString());
        assertThat(p.rulesPackages()).isEqualTo(RULE_PACKAGES);
        // -mp tokens are resolved onto full standards/... cache keys (full-form tokens
        // resolve with or without a configured metadata store).
        assertThat(p.metadataProducts()).containsExactly("standards/tig/1-0/adam");
        assertThat(p.useCase()).isEqualTo("UC");
        assertThat(p.defineVersion()).isEqualTo("2.1");
        assertThat(p.defineXmlPath())
                .isEqualTo(session.directory().resolve("define.xml").toString());
        assertThat(p.referenceData())
                .containsExactly(session.directory().resolve("DM.csv").toString());
        assertThat(p.datasetFilter()).containsExactly("DM");
        assertThat(p.ruleThreads()).isEqualTo(1);
    }


    @Test
    void mapsUploadedRulesFile()
    {
        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(run(full(null, "extra-rules.json", 4)), session);
        assertThat(p.rulesFiles())
                .containsExactly(session.directory().resolve("extra-rules.json").toString());
        assertThat(p.ruleThreads()).isEqualTo(4);
    }


    @Test
    void includeRulesImpliesFilteredMode()
    {
        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(run(full(List.of("CORE-000001"), null, null)), session);
        assertThat(p.ruleSelectionMode()).isEqualTo(RuleSelectionMode.FILTERED);
        assertThat(p.includeRules()).containsExactly("CORE-000001");
    }


    @Test
    void cancellationSupplierReflectsRunFlag()
    {
        CheckRun run = run(full(null, null, null));
        StudyValidationParams p = StudyValidationCheckRunner.buildParams(run, session);
        assertThat(p.cancellation().getAsBoolean()).isFalse();
        run.requestCancel();
        assertThat(p.cancellation().getAsBoolean()).isTrue();
    }


    /** A runtime entry with the given outcome; only {@code status} matters to the listener. */
    private static LibraryValidator.RuntimeEntry entry(RuleExecutionStatus status)
    {
        return new LibraryValidator.RuntimeEntry("DM", "dm.csv", 10L, 3, "CORE-000001", 1L, status,
                0);
    }


    @Test
    void progressListenerFeedsRunCounters()
    {
        CheckRun run = run(full(null, null, null));
        StudyValidationParams p = StudyValidationCheckRunner.buildParams(run, session);
        p.progressListener().onDatasetsDiscovered(5);
        p.progressListener().onDatasetCompleted(1, 5, "DM", 3);
        p.progressListener().onDatasetCompleted(2, 5, "AE", 4);
        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.EXECUTED));
        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.EXECUTED));
        assertThat(run.totalDatasets()).isEqualTo(5);
        assertThat(run.processedDatasets()).isEqualTo(2);
        assertThat(run.rulesExecuted()).isEqualTo(2);
        assertThat(run.findingsSoFar()).isEqualTo(7);
    }


    /**
     * "Rules executed" must count only rules that actually ran.
     *
     * <p>
     * The runtime listener also fires once per (source rule × dataset) for rules the generator
     * filtered out by scope. Those entries became real when the generation-time scope-skip audit
     * was repaired — it had been silently inert while file-loaded rules carried no {@code id} — and
     * counting them inflated the live progress figure by roughly an order of magnitude. An ERROR
     * rule still counts: it ran and failed, unlike a SKIPPED one, which never ran.
     * </p>
     */
    @Test
    void rulesExecutedCountsExecutedAndErrorButNotSkipped()
    {
        CheckRun run = run(full(null, null, null));
        StudyValidationParams p = StudyValidationCheckRunner.buildParams(run, session);

        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.EXECUTED));
        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.ERROR));
        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.SKIPPED));
        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.SKIPPED));
        p.progressListener().onRuleExecuted(entry(RuleExecutionStatus.SKIPPED));

        assertThat(run.rulesExecuted()).isEqualTo(2);
    }


    @Test
    void buildParamsDefaultsTaskDecoratorToIdentity()
    {
        // The static overloads used by these tests supply no propagator → identity (no-op),
        // so engine/CLI behaviour is unchanged for non-REST callers.
        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(run(full(null, null, null)), session);
        Runnable r = () ->
        {
        };
        assertThat(p.taskDecorator().apply(r)).isSameAs(r);
    }


    @Test
    void buildParamsThreadsSuppliedTaskDecorator()
    {
        java.util.concurrent.atomic.AtomicBoolean wrapped = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.function.UnaryOperator<Runnable> decorator = task -> () ->
        {
            wrapped.set(true);
            task.run();
        };
        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(run(full(null, null, null)), session, null, decorator);
        p.taskDecorator().apply(() ->
        {
        }).run();
        assertThat(wrapped).isTrue();
    }


    /**
     * ⛔ Plan 2 (R3/R5) — this replaces {@code validateRejectsMissingStandard} and
     * {@code validateRejectsMissingVersion}: those two fields no longer exist. The required-field
     * guard they occupied is now "a run must NAME ITS RULES" — {@code rulesPackages} or
     * {@code rulesFilenames}, and a request carrying neither is the same 400.
     */
    @Test
    void validateRejectsARequestNamingNoRules()
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null,
                null);
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class).hasMessageContaining("rulesPackages");
    }


    /**
     * V4 (review R-7): an uploaded rules file declares no CDISC Library standard, so a request
     * selecting rules ONLY by {@code rulesFilenames} and naming no {@code metadataProducts} used to
     * return 201 and fail asynchronously on the run worker. It must be a 400 at validation time,
     * naming the field that fixes it.
     */
    @Test
    void validateRejectsRulesFilenamesOnlyWithoutMetadataProducts()
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null,
                List.of("extra-rules.json"), null, null);
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class)
                .hasMessageContaining("'metadataProducts' is required")
                .hasMessageContaining("declares no CDISC Library standard");
    }


    /** The other half of the V4 guard: naming the products makes the file-only shape legal. */
    @Test
    void validateAcceptsRulesFilenamesOnlyWithMetadataProducts()
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null,
                List.of("extra-rules.json"), null, null, null, List.of("tig/1-0/adam"), null,
                List.of());
        // Acceptance is the whole contract: validate() returns nothing, it only rejects.
        assertThatCode(() -> StudyValidationCheckRunner.validate(req, session))
                .doesNotThrowAnyException();
    }


    @Test
    void validateRejectsBadRuleThreads()
    {
        CheckRunRequest req = withRulePackages(
                new CheckRunRequest(null, null, null, null, null, null, null, null, 0));
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class);
    }


    @Test
    void validateRejectsNoticeAsSeverityThreshold()
    {
        // NOTICE binds (the field is the whole Severity enum) but is not a threshold: it sits
        // outside the ladder, is authored by no rule, and is rejected by the CLI and .cdt too.
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null, 1,
                null, List.of(), net.cumba.datatable.report.Severity.NOTICE, RULE_PACKAGES);
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class)
                .hasMessageContaining("severityThreshold");
    }


    @Test
    void validateAcceptsTheFourAuthorableThresholds()
    {
        for (net.cumba.datatable.report.Severity level : List.of(
                net.cumba.datatable.report.Severity.REJECT,
                net.cumba.datatable.report.Severity.ERROR,
                net.cumba.datatable.report.Severity.WARNING,
                net.cumba.datatable.report.Severity.INFO))
        {
            CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null,
                    null, 1, null, List.of(), level, RULE_PACKAGES);
            // Acceptance is the whole contract: validate() returns nothing, it only rejects.
            assertThatCode(() -> StudyValidationCheckRunner.validate(req, session))
                    .as("severityThreshold %s", level).doesNotThrowAnyException();
        }
    }


    @Test
    void validateRejectsUnknownReferencedFile()
    {
        // ⚠ Carries RULE_PACKAGES so the V4 guard (file-only selection needs metadataProducts)
        // cannot fire first, and pins the message so the 400 is the file-existence one.
        CheckRunRequest req = withRulePackages(new CheckRunRequest(null, null, null, null, null,
                null, List.of("missing.json"), null, null));
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class).hasMessageContaining("missing.json");
    }


    @Test
    void validateRejectsBothIncludeAndExclude()
    {
        CheckRunRequest req = withRulePackages(new CheckRunRequest(null, null, null, null,
                List.of("CORE-1"), List.of("CORE-2"), null, null, null));
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class).hasMessageContaining("only one of");
    }


    /**
     * {@code PLAN-corej-engine-pack-l-gaps} P6 (G-511, EP-Q1 (a)): the request's declared
     * collected-date convention reaches the engine params; absent, the run reads the house
     * convention ({@code CollectedDateTokens.DEFAULT}) exactly as before.
     */
    @Test
    void mapsTheDeclaredCollectedDateConvention()
    {
        List<String> spanish = List.of("ENE", "FEB", "MAR", "ABR", "MAY", "JUN", "JUL", "AGO",
                "SEP", "OCT", "NOV", "DIC");
        CheckRunRequest declared = new CheckRunRequest(null, null, null, null, null, null, null,
                null, null, null, List.of(), null, RULE_PACKAGES,
                new CollectedDateDeclaration(List.of(spanish), List.of("dd.mm.yyyy")));
        StudyValidationParams p = StudyValidationCheckRunner.buildParams(run(declared), session);
        assertThat(p.collectedDateTokens().monthNames()).containsExactly(spanish);
        assertThat(p.collectedDateTokens().layouts())
                .extracting(net.cumba.corej.core.expr.eval.CollectedDateLayout::spelling)
                .containsExactly("DD.MM.YYYY");
        assertThat(p.collectedDateTokens().day())
                .isEqualTo(net.cumba.corej.core.expr.eval.CollectedDateTokens.DEFAULT.day());
        StudyValidationParams house = StudyValidationCheckRunner.buildParams(
                run(withRulePackages(
                        new CheckRunRequest(null, null, null, null, null, null, null, null, null))),
                session);
        assertThat(house.collectedDateTokens())
                .isEqualTo(net.cumba.corej.core.expr.eval.CollectedDateTokens.DEFAULT);
    }


    /** P6 (G-511): a declaration the engine refuses is a 400 naming {@code collectedDates}. */
    @Test
    void validateRejectsAnUnusableCollectedDateDeclaration()
    {
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null, null,
                null, null, List.of(), null, RULE_PACKAGES,
                new CollectedDateDeclaration(List.of(), List.of("DD MM YYYY")));
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class).hasMessageContaining("'collectedDates'")
                .hasMessageContaining("DD MM YYYY");
    }


    /**
     * {@code PLAN-feature-remote-collected-date-convention} CDC-T10 (CDC-Q4 (b)): the declared
     * unknown-part tokens reach the engine params — a part named replaces its defaults, the parts
     * not named keep theirs, an empty list declares none, and a part is matched in any letter case.
     */
    @Test
    void mapsTheDeclaredUnknownPartTokens()
    {
        CheckRunRequest dayOnly = new CheckRunRequest(null, null, null, null, null, null, null,
                null, null, null, List.of(), null, RULE_PACKAGES, new CollectedDateDeclaration(
                        List.of(), List.of(), java.util.Map.of("day", List.of("un"))));
        net.cumba.corej.core.expr.eval.CollectedDateTokens tokens = StudyValidationCheckRunner
                .buildParams(run(dayOnly), session).collectedDateTokens();
        net.cumba.corej.core.expr.eval.CollectedDateTokens house = net.cumba.corej.core.expr.eval.CollectedDateTokens.DEFAULT;
        assertThat(tokens.day()).containsExactly("UN");
        assertThat(tokens.month()).isEqualTo(house.month());
        assertThat(tokens.year()).isEqualTo(house.year());

        CheckRunRequest noneAndCase = new CheckRunRequest(null, null, null, null, null, null, null,
                null, null, null, List.of(), null, RULE_PACKAGES,
                new CollectedDateDeclaration(List.of(), List.of(),
                        java.util.Map.of("YEAR", List.of(), "Month", List.of("XX", "unk"))));
        tokens = StudyValidationCheckRunner.buildParams(run(noneAndCase), session)
                .collectedDateTokens();
        assertThat(tokens.year()).isEmpty();
        assertThat(tokens.month()).containsExactlyInAnyOrder("XX", "UNK");
        assertThat(tokens.day()).isEqualTo(house.day());
    }


    /**
     * CDC-T10: an unknown-part token the engine refuses (another part, a token holding a declared
     * layout's separator) is a 400 naming {@code collectedDates}, as a refused table or layout is.
     */
    @Test
    void validateRejectsAnUnusableUnknownPartToken()
    {
        for (CollectedDateDeclaration declared : List.of(
                new CollectedDateDeclaration(List.of(), List.of(),
                        java.util.Map.of("week", List.of("UN"))),
                new CollectedDateDeclaration(List.of(), List.of("DD.MM.YYYY"),
                        java.util.Map.of("day", List.of("U.N")))))
        {
            CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null, null,
                    null, null, null, List.of(), null, RULE_PACKAGES, declared);
            assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                    .isInstanceOf(BadRunRequestException.class)
                    .hasMessageStartingWith("'collectedDates': ")
                    .hasMessageContaining(declared.layouts().isEmpty() ? "week" : "U.N");
        }
    }


    /** A request with the given dataset domain and CDASH scenario declarations. */
    private static CheckRunRequest declaring(List<String> datasetDomains,
            List<String> cdashScenarios)
    {
        return new CheckRunRequest(null, null, null, null, null, null, null, null, null, null,
                List.of(), null, RULE_PACKAGES, null, datasetDomains, cdashScenarios);
    }


    /**
     * {@code PLAN-feature-remote-collected-date-convention} CDC-T18 (CDC-X1, CDC-D8): the request's
     * {@code datasetDomains} and {@code cdashScenarios} reach the engine params as declared (a
     * scenario name holding {@code :} intact); absent, the params carry none, as before.
     */
    @Test
    void mapsTheDatasetDomainAndCdashScenarioDeclarations()
    {
        StudyValidationParams p = StudyValidationCheckRunner
                .buildParams(
                        run(declaring(List.of("AE_EXPORT=AE", "ae_export=ae"),
                                List.of("LB=LB:Central Processing",
                                        "VS=VS:VS - Implementation Options: HorizontalGeneric"))),
                        session);
        assertThat(p.datasetDomainAliases())
                .containsExactly(java.util.Map.entry("AE_EXPORT", "AE"));
        assertThat(p.datasetCdashScenarios())
                .containsExactly(
                        java.util.Map.entry("LB",
                                new StudyValidationParams.DeclaredScenario("LB",
                                        "Central Processing")),
                        java.util.Map.entry("VS", new StudyValidationParams.DeclaredScenario("VS",
                                "VS - Implementation Options: HorizontalGeneric")));

        StudyValidationParams absent = StudyValidationCheckRunner.buildParams(
                run(withRulePackages(
                        new CheckRunRequest(null, null, null, null, null, null, null, null, null))),
                session);
        assertThat(absent.datasetDomainAliases()).isEmpty();
        assertThat(absent.datasetCdashScenarios()).isEmpty();
    }


    /**
     * CDC-T18: a declaration the engine refuses — one dataset declared with two domains (also
     * differing only in letter case and extension), into two scenarios, or without
     * {@code =DOMAIN:SCENARIO} — is a 400 naming its key, never a failed run after the 201 and
     * never the last declaration silently kept.
     */
    @Test
    void validateRejectsARefusedDatasetDeclarationNamingTheKey()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(declaring(List.of("AE_EXPORT=AE", "AE_EXPORT=CM"), List.of()), session))
                        .isInstanceOf(BadRunRequestException.class).hasMessage(
                                "'datasetDomains': dataset AE_EXPORT is aliased to two domains: AE"
                                        + " and CM");
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(
                declaring(List.of("AE_EXPORT=AE", "ae_export.xpt=CM"), List.of()), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageStartingWith("'datasetDomains': ")
                        .hasMessageContaining("AE and CM");
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(declaring(List.of("AE_EXPORT"), List.of()), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageStartingWith("'datasetDomains': ")
                        .hasMessageContaining("NAME=DOMAIN");
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(declaring(List.of(), List.of("LB=LB:A", "LB=LB:B")), session))
                        .isInstanceOf(BadRunRequestException.class).hasMessage(
                                "'cdashScenarios': dataset LB is declared in two CDASH scenarios:"
                                        + " LB:A and LB:B");
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(declaring(List.of(), List.of("LB")), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageStartingWith("'cdashScenarios': ")
                        .hasMessageContaining("NAME=DOMAIN:SCENARIO");
        // accepted: one dataset declared twice alike
        assertThatCode(() -> StudyValidationCheckRunner.validate(
                declaring(List.of("AE_EXPORT=AE", "ae_export=AE"), List.of("LB=LB:A", "lb=LB:A")),
                session)).doesNotThrowAnyException();
    }


    @Test
    void mapsMultipleRulesFiles() throws Exception
    {
        sessions.addFile(session.id(), "more-rules.json", bytes("{}"));
        CheckRunRequest req = new CheckRunRequest(null, null, null, null, null, null,
                List.of("extra-rules.json", "more-rules.json"), null, null);
        StudyValidationParams p = StudyValidationCheckRunner.buildParams(run(req), session);
        assertThat(p.rulesFiles()).containsExactly(
                session.directory().resolve("extra-rules.json").toString(),
                session.directory().resolve("more-rules.json").toString());
    }


    @Test
    void validateRejectsPathInFilename()
    {
        CheckRunRequest req = withRulePackages(new CheckRunRequest(null, "../define.xml", null,
                null, null, null, null, null, null));
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(req, session))
                .isInstanceOf(BadRunRequestException.class);
    }


    @Test
    void validateAcceptsWellFormedRequest()
    {
        // withRulePackages: since V4 a file-only selection also needs metadataProducts, and
        // this test's subject is "a well-formed request passes", not the V4 guard.
        CheckRunRequest req = withRulePackages(
                new CheckRunRequest("uc", "define.xml", List.of("ref.cdt"), "2.1", null, null,
                        List.of("extra-rules.json"), List.of("DM"), 2));
        // Acceptance is the whole contract: validate() returns nothing, it only rejects.
        assertThatCode(() -> StudyValidationCheckRunner.validate(req, session))
                .doesNotThrowAnyException();
    }

    // ------------------------------------------------------------------
    // referenceDataFilenames: reject a format that has no library supplier
    // (PLAN-reference-data-filenames-validation, wave-37 lane D)
    // ------------------------------------------------------------------


    /**
     * ⚠ <b>This test was inverted, not added.</b> Until wave 37 the request below — the shared
     * {@code full(...)} fixture, whose {@code referenceDataFilenames} is {@code ["DM.csv"]} — was
     * asserted to <i>pass</i> validation, by a test named {@code validateAcceptsWellFormedRequest}.
     * It was pinning the defect: CSV has a table provider but no library supplier, so the accepted
     * request then died mid-run with {@code IOException: Can not open … as library!} — a 500 the
     * server had promised not to produce. The assertion is reversed deliberately; deleting it would
     * have lost the record that this exact shape used to be accepted.
     */
    @Test
    void validateRejectsCsvReferenceDataThatUsedToBeAccepted()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(full(null, "extra-rules.json", 2), session))
                        .isInstanceOf(BadRunRequestException.class).hasMessageContaining("DM.csv");
    }


    /**
     * Acceptance criterion 1: the 400 has to name the file, its format and the supported list —
     * asserted on the message the response body carries, not merely on the status.
     */
    @Test
    void validateRejectionNamesTheFileItsFormatAndTheSupportedList()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(withReferenceData("ref.parquet"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("ref.parquet").hasMessageContaining("parquet")
                        .hasMessageContaining("Supported reference-data formats")
                        .hasMessageContaining("cdt").hasMessageContaining("datasetFilter");
    }


    /** Dataset-JSON is the third format the finding named; it has no library supplier either. */
    @Test
    void validateRejectsDatasetJsonReferenceData()
    {
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData("ref.ndjson"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("ref.ndjson");
    }


    /** A reference-data file of a library format must still be one the session holds. */
    @Test
    void validateRejectsReferenceDataTheSessionDoesNotHold()
    {
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData("absent.cdt"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessage("'referenceDataFilenames' references a file not in the"
                                + " session: absent.cdt");
    }


    /**
     * The format named in the rejection: a trailing dot is no extension, a leading dot starts one.
     */
    @Test
    void validateRejectionNamesTheFormatOfAnEdgeCaseName() throws Exception
    {
        sessions.addFile(session.id(), "ref.", bytes("x"));
        sessions.addFile(session.id(), ".zzz", bytes("x"));
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData("ref."), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("names 'ref.', whose missing file extension cannot");
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData(".zzz"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("names '.zzz', whose format 'zzz' cannot");
    }


    /** The supported list leaves out the blank extension of the folder library. */
    @Test
    void validateRejectionListsNoBlankFormat()
    {
        IDataTableManager stub = mock(IDataTableManager.class);
        when(stub.getSupportedDataLibraryInfos()).thenReturn(List.of(
                FileInfo.createFor("", "Folder", UUID.randomUUID().toString()),
                FileInfo.createFor("cdt", "Cumba data table", UUID.randomUUID().toString())));

        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(withReferenceData("ref.parquet"), session, stub))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("Supported reference-data formats: cdt. ");
    }


    /**
     * The Define-XML library opens {@code define*.xml}, never any other {@code .xml}: a refused
     * {@code other.xml} must not be told that {@code xml} is a supported format. The list names the
     * pattern the library accepts instead (the 400 listed a bare {@code xml} after the define
     * pattern widened to {@code define*.xml}, and before it, when it was {@code define.xml}).
     */
    @Test
    void validateRejectionListsTheDefinePatternNotABareXml() throws Exception
    {
        sessions.addFile(session.id(), "other.xml", bytes("<x/>"));
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData("other.xml"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("names 'other.xml', whose format 'xml' cannot")
                        .satisfies(e -> assertThat(supportedList(e.getMessage()))
                                .contains("cdt", "define*.xml").doesNotContain("xml"));
    }


    /**
     * How one library format is listed: the bare extension when every name of it is accepted, the
     * wildcard name when the pattern narrows it, and extension plus pattern when the pattern is no
     * plain wildcard name.
     */
    @Test
    void describeLibraryFormatNamesWhatThePatternAccepts()
    {
        String uuid = UUID.randomUUID().toString();
        assertThat(StudyValidationCheckRunner
                .describeLibraryFormat(FileInfo.createFor("CDT", "Cumba data table", uuid)))
                        .isEqualTo("cdt");
        assertThat(StudyValidationCheckRunner
                .describeLibraryFormat(FileInfo.create("xpt", "", "SAS transport", uuid)))
                        .isEqualTo("xpt");
        assertThat(StudyValidationCheckRunner.describeLibraryFormat(
                FileInfo.create("xml", "(?i)define.*\\.xml", "Define XML (define*.xml)", uuid)))
                        .isEqualTo("define*.xml");
        assertThat(StudyValidationCheckRunner.describeLibraryFormat(
                FileInfo.create("xml", "Define_v-2\\.xml", "case-sensitive", uuid)))
                        .isEqualTo("Define_v-2.xml");
        assertThat(StudyValidationCheckRunner.describeLibraryFormat(
                FileInfo.create("xml", "(?i)define[0-9]\\.xml", "Define XML", uuid)))
                        .isEqualTo("xml (names matching (?i)define[0-9]\\.xml)");
    }


    /** The entries of the "Supported reference-data formats: a, b, c." list of a 400 message. */
    private static List<String> supportedList(String message)
    {
        String marker = "Supported reference-data formats: ";
        int start = message.indexOf(marker) + marker.length();
        return List.of(message.substring(start, message.indexOf(". ", start)).split(", "));
    }


    /** A bare name with no extension resolves to no format at all, so it cannot be a library. */
    @Test
    void validateRejectsReferenceDataWithNoExtension()
    {
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData("refnoext"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("missing file extension");
    }


    /**
     * ⚑ Acceptance criterion 2 — the anti-over-reach assertion. The ruling was <i>reject by
     * format</i>, not <i>reject the field</i>: a caller succeeding today must keep succeeding. The
     * supported formats are not hard-coded here either — every format the manager publishes is
     * driven through {@code validate}, so this fails if the check ever rejects something the SPI
     * says it can open.
     *
     * <p>
     * A format is matched by its extension AND its file name pattern ({@code FileInfo.matchesName},
     * {@code PLAN-explorer-view} T2 M-H1, {@code cumba-datatable} 6c36ab65): the Define-XML library
     * opens {@code define.xml}, never any {@code .xml}. So each format is driven with the first of
     * {@code accepted.<ext>} / {@code define.<ext>} that {@code FileInfo.findByFileName} (the
     * lookup {@code requireLibraryFormat} uses) admits for it; a format admitting neither fails
     * here, so a narrower pattern is named rather than skipped.
     * </p>
     */
    @Test
    void validateAcceptsEveryFormatTheLibrarySpiPublishes() throws Exception
    {
        List<FileInfo> published = new LocalDataTableManager().getSupportedDataLibraryInfos()
                .stream()
                .filter(i -> i.getFileExtension() != null && !i.getFileExtension().isBlank())
                .toList();
        // Positive control for the assertions of absence below: the published set is non-empty.
        assertThat(published).extracting(FileInfo::getFileExtension).isNotEmpty().contains("cdt");

        for (FileInfo info : published)
        {
            String name = java.util.stream.Stream.of("accepted.", "define.")
                    .map(stem -> stem + info.getFileExtension())
                    .filter(candidate -> FileInfo.findByFileName(candidate, List.of(info)) != null)
                    .findFirst().orElseThrow(() -> new AssertionError(
                            "no test name for the published library format " + info));
            if (!session.directory().resolve(name).toFile().exists())
            {
                sessions.addFile(session.id(), name, bytes("x"));
            }
            StudyValidationCheckRunner.validate(withReferenceData(name), session);
        }
    }


    /**
     * ⚠ Acceptance criterion 3 — the list must be <b>read from</b>
     * {@link net.cumba.datatable.manager.IDataTableManager#getSupportedDataLibraryInfos()}, never
     * compiled in. The injected manager publishes one format this codebase does not have and none
     * of the ones it does; if a literal list were reintroduced, {@code ref.zzzlib} would be
     * rejected and {@code ref.cdt} accepted — the exact opposite of what is asserted here.
     */
    @Test
    void theAcceptedFormatsAreReadFromTheManagerNotHardCoded()
    {
        IDataTableManager stub = mock(IDataTableManager.class);
        when(stub.getSupportedDataLibraryInfos()).thenReturn(List.of(FileInfo.createFor("zzzlib",
                "Test-only library format", UUID.randomUUID().toString())));

        StudyValidationCheckRunner.validate(withReferenceData("ref.zzzlib"), session, stub);

        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(withReferenceData("ref.cdt"),
                session, stub)).isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("zzzlib");
    }


    /**
     * The two halves of the file-format SPI are not interchangeable, and reading the wrong one
     * would make this whole check a no-op: CSV <i>is</i> a supported data <b>table</b> format and
     * is not a supported data <b>library</b> format. Both arms are asserted so the difference is
     * measured rather than assumed.
     */
    @Test
    void csvIsATableFormatButNotALibraryFormat()
    {
        LocalDataTableManager manager = new LocalDataTableManager();
        assertThat(manager.getSupportedDataTableInfos()).extracting(FileInfo::getFileExtension)
                .contains("csv");
        assertThat(manager.getSupportedDataLibraryInfos()).extracting(FileInfo::getFileExtension)
                .doesNotContain("csv");
    }

    // ------------------------------------------------------------------
    // wave 38 / W37-D1: registering the SAS, XLSX and Parquet providers
    // in this module widened what reference data the server accepts.
    // (PLAN-reference-data-filenames-validation)
    // ------------------------------------------------------------------


    /**
     * ⚑⚑ <b>THE assertion this change exists to make, and the one that pins the dependencies.</b>
     *
     * <p>
     * Every pre-existing test in this module was green both before and after the three providers
     * were declared: {@link #validateAcceptsEveryFormatTheLibrarySpiPublishes} drives whatever the
     * SPI publishes and asserts only that the set is non-empty and contains {@code cdt}, and the
     * 400-message tests match with {@code containsString}. So the change could have landed — or
     * been reverted — with no test noticing. <i>Its success and its vacuity would have been the
     * same event.</i> This test names the transition explicitly:
     * </p>
     *
     * <pre>
     * before: cdt, dblib, xml
     * after : cdt, dblib, xlsx, xml, xpt
     * </pre>
     *
     * <p>
     * ⚠ <b>Inverted control — actually run, not asserted (2026-08-12, wave-38 lane C).</b> The
     * three dependencies were temporarily deleted from this module's {@code pom.xml}, this class
     * was re-run, and the pom was restored. Measured: <b>3 of the 4 wave-38 tests went red</b> (27
     * run, 2 failures, 1 error), this one reporting
     * </p>
     *
     * <pre>
     * Expecting ListN:
     *   ["cdt", "dblib", "xml"]
     * to contain:
     *   ["xpt", "xls", "xlsx"]
     * </pre>
     *
     * <p>
     * ⚑ That block is the <b>verbatim 2026-08-12 output</b> and is left as recorded. The assertion
     * has since dropped {@code xls}: legacy binary Excel was never readable, and
     * {@code ExcelProviderSupplier} / {@code ExcelLibrarySupplier} publish only {@code xlsx}. The
     * control's finding — that the pre-change published set was exactly {@code cdt, dblib, xml} —
     * is unaffected.
     * </p>
     *
     * <p>
     * — so the control also <em>measures</em> the pre-change published set as exactly
     * {@code cdt, dblib, xml}. {@link #validateAcceptsXptAndExcelReferenceData} errored with the
     * old 400 ({@code format 'xpt' cannot be opened as a data library … Supported reference-data
     * formats: cdt, dblib, xml}), and
     * {@link #parquetIsReadableAsADatasetButStillRejectedAsReferenceData} failed on its table-half
     * arm. ⚑ {@link #parquetReferenceDataIsStillRejectedAfterTheProviderWasAdded} stayed <b>green
     * in both worlds</b> — as it must: parquet is refused with or without its provider, which is
     * exactly why it cannot be the test that pins the dependencies.
     * </p>
     *
     * <p>
     * ⛔ Do not weaken this to a size check or a status code: a status code cannot distinguish "the
     * SPI widened" from "the fixture changed".
     * </p>
     */
    @Test
    void publishedLibraryFormatsIncludeXptAndXlsx()
    {
        List<String> extensions = new LocalDataTableManager().getSupportedDataLibraryInfos()
                .stream().map(FileInfo::getFileExtension).filter(e -> e != null && !e.isBlank())
                .map(e -> e.toLowerCase(Locale.ROOT)).distinct().sorted().toList();

        // The widening itself: these two arrive with provider-sas and provider-xlsx.
        assertThat(extensions).contains("xpt", "xlsx");
        // ⛔ …and legacy binary Excel does NOT: it is unreadable, not merely unregistered.
        assertThat(extensions).doesNotContain("xls");
        // …without losing what was already published (the pre-change set).
        assertThat(extensions).contains("cdt", "dblib", "xml");
    }


    /**
     * The widening reaches {@code validate}: an {@code .xpt} / {@code .xlsx} reference-data entry
     * is now accepted where it previously produced a 400. ⚑ Before wave 38 these three were not
     * merely rejected at request time — the REST server had no reader for them at all.
     */
    @Test
    void validateAcceptsXptAndExcelReferenceData()
    {
        // Acceptance is the whole contract: validate() returns nothing, it only rejects.
        assertThatCode(
                () -> StudyValidationCheckRunner.validate(withReferenceData("ref.xpt"), session))
                        .doesNotThrowAnyException();
        assertThatCode(
                () -> StudyValidationCheckRunner.validate(withReferenceData("ref.xlsx"), session))
                        .doesNotThrowAnyException();
    }


    /**
     * ⛔ <b>The other half of "Excel": legacy binary {@code .xls} is REJECTED, and that is
     * deliberate.</b>
     *
     * <p>
     * Three assertions in this class used to expect {@code .xls} alongside {@code .xlsx} — in the
     * published library formats, in the published table formats, and as accepted reference data.
     * All three were wrong on the engine's own terms: {@code ExcelProviderSupplier}'s javadoc
     * records that the format "was never readable" because the underlying
     * {@code excel-streaming-reader} cannot read it, and both {@code ExcelProviderSupplier.FIS} and
     * {@code ExcelLibrarySupplier.FIS} publish {@code FI_XLSX} alone. They failed only once an
     * ordered install put the two repos in one local repository — each was committed and green on
     * its own.
     * </p>
     *
     * <p>
     * ⭐ Asserting the <b>rejection</b> rather than deleting the expectation is the point: it pins
     * the engine's actual contract, so re-introducing {@code .xls} becomes a decision someone has
     * to make here rather than something that can drift back in unnoticed.
     * </p>
     */
    @Test
    void legacyXlsIsNotAnExcelFormatThisEngineReads()
    {
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withReferenceData("ref.xls"), session))
                        .isInstanceOf(BadRunRequestException.class).hasMessageContaining("xls");
    }


    /**
     * ⛔⛔ <b>Deliberate, not an oversight — do not "fix" this.</b>
     *
     * <p>
     * The Parquet provider module is on this module's classpath since wave 38, and it registers
     * <b>only</b> an {@code IProviderSupplier} — no {@code ILibrarySupplier}. That is {@code F3}'s
     * ruled <b>category error</b>: a data library is a <i>container</i> of tables, and a single
     * {@code .parquet} file has no member namespace to enumerate, so there is nothing for a library
     * supplier to open. Adding one would have to invent a one-table container.
     * </p>
     *
     * <p>
     * ⇒ {@code .parquet} <i>datasets</i> are readable (asserted in
     * {@link #parquetIsReadableAsADatasetButStillRejectedAsReferenceData}) while {@code .parquet}
     * <i>reference data</i> keeps its 400. The two rulings compose; a future reader seeing "we
     * depend on the parquet provider but reject .parquet" is looking at the intended behaviour.
     * </p>
     */
    @Test
    void parquetReferenceDataIsStillRejectedAfterTheProviderWasAdded()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(withReferenceData("ref.parquet"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("ref.parquet")
                        .hasMessageContaining("format 'parquet'")
                        .hasMessageContaining("no library supplier is registered for it");
    }


    /**
     * ⚑ What the ~30 MB of parquet transitive weight actually buys, asserted rather than assumed:
     * {@code parquet} is now a supported <b>table</b> format (so a study dataset in that format
     * loads) and is still <b>not</b> a supported <b>library</b> format. Both arms, same shape as
     * {@link #csvIsATableFormatButNotALibraryFormat} — that is the whole asymmetry in one place.
     */
    @Test
    void parquetIsReadableAsADatasetButStillRejectedAsReferenceData()
    {
        LocalDataTableManager manager = new LocalDataTableManager();
        assertThat(manager.getSupportedDataTableInfos()).extracting(FileInfo::getFileExtension)
                .contains("parquet");
        assertThat(manager.getSupportedDataLibraryInfos()).extracting(FileInfo::getFileExtension)
                .doesNotContain("parquet");
        // The sas/xlsx table halves landed too — .xpt/.sas7bdat/.xlsx datasets now load.
        assertThat(manager.getSupportedDataTableInfos()).extracting(FileInfo::getFileExtension)
                .contains("xpt", "sas7bdat", "xlsx");
        // ⛔ .xls is absent from the TABLE half as well, not only the library half.
        assertThat(manager.getSupportedDataTableInfos()).extracting(FileInfo::getFileExtension)
                .doesNotContain("xls");
    }


    /** A request naming only {@code defineXmlFilename}, for the bare-file-name checks below. */
    private static CheckRunRequest withDefineXml(String name)
    {
        return new CheckRunRequest(null, name, null, null, null, null, null, null, null, null, null,
                null, RULE_PACKAGES);
    }


    /**
     * F-rest-04. The run-side name check used to be a shorter copy of
     * {@code SessionRegistry.validateFilename}: blank plus the two path separators, nothing else.
     * {@code ".."} therefore passed it and was refused one line later by {@code session.hasFile} —
     * i.e. its safety against a relative segment was a property of the <em>registry's</em>
     * exact-match lookup, not of its own code. Both now share {@code SessionFilenames}, so the
     * rejection names the actual violation. This assertion discriminates: under the old code the
     * message read "references a file not in the session".
     */
    @Test
    void validateRejectsARelativePathSegmentAsAMalformedName()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner.validate(withDefineXml(".."), session))
                .isInstanceOf(BadRunRequestException.class)
                .hasMessageContaining("must be a bare file name")
                .hasMessageContaining("must not be a relative path segment");
    }


    /** The second rule the run-side copy had lost: a NUL byte in the name. */
    @Test
    void validateRejectsAFilenameCarryingANulByte()
    {
        assertThatThrownBy(() -> StudyValidationCheckRunner
                .validate(withDefineXml("dm" + (char) 0 + ".xpt"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("must not contain a NUL character");
    }


    /** The rules both copies always shared still reject, with the shared wording. */
    @Test
    void validateStillRejectsAPathSeparatorInAName()
    {
        assertThatThrownBy(
                () -> StudyValidationCheckRunner.validate(withDefineXml("sub/dm.xpt"), session))
                        .isInstanceOf(BadRunRequestException.class)
                        .hasMessageContaining("must not contain a path separator");
    }


    /**
     * RO-T10 (PLAN-bugfix-archive-run-options-and-remote-exit-code): the real engine's "library
     * contains no datasets" abort reaches the executor as the class the local CLI reports as exit
     * 2, so the run is classified INPUT.
     */
    @Test
    void aSessionWithoutDatasetsAbortsAsTheCliExitTwoClass() throws Exception
    {
        Session empty = sessions.create();
        sessions.addFile(empty.id(), "rules.json", bytes("""
                {"rules": {"u1": {"id": "u1", "Core": {"Id": "CORE-REST-EMPTY"},
                  "Check": {"expression": "not empty(USUBJID)"}}}}
                """));
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> runner.run(new CheckRun("run-empty", empty.id(), capRequest(null))));
        assertThat(thrown).isInstanceOf(net.cumba.corej.core.run.StudyValidationException.class)
                .hasMessageContaining("no datasets");
        assertThat(RunExecutor.failureKind((Exception) thrown)).isEqualTo(FailureKind.INPUT);
    }
}
