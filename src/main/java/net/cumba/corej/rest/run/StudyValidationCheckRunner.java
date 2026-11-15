package net.cumba.corej.rest.run;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import net.cumba.cdisc.metadata.store.MetadataProductCatalogue;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.MetadataStoreLocation;
import net.cumba.cdisc.metadata.store.Presence;
import net.cumba.cdisc.metadata.store.standards.ProductKeyResolver;
import net.cumba.corej.core.exec.RuleExecutionStatus;
import net.cumba.corej.core.expr.eval.CollectedDateTokens;
import net.cumba.corej.core.metadata.ConfiguredProductCatalogue;
import net.cumba.corej.core.report.LibraryValidator;
import net.cumba.corej.core.run.CtPresence;
import net.cumba.corej.core.run.ProgressListener;
import net.cumba.corej.core.run.StudyValidationParams;
import net.cumba.corej.core.run.StudyValidationResult;
import net.cumba.corej.core.run.StudyValidationService;
import net.cumba.corej.rest.session.Session;
import net.cumba.corej.rest.session.SessionFilenames;
import net.cumba.datatable.io.FileInfo;
import net.cumba.datatable.manager.IDataTableManager;
import net.cumba.datatable.manager.local.LocalDataTableManager;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Production {@link CheckRunner}: bridges a {@link CheckRunRequest} + its session onto the engine's
 * {@link StudyValidationService}. The data library is the session's staging directory (mirroring
 * the CLI's {@code -d}); file-valued request fields resolve to files inside that directory. The
 * run's progress counters and cancellation flag are wired to the service via a
 * {@link ProgressListener} and a cancellation {@code BooleanSupplier}.
 */
@Component
public class StudyValidationCheckRunner implements CheckRunner
{

    private static final Logger LOG = LoggerFactory.getLogger(StudyValidationCheckRunner.class);

    private final net.cumba.corej.rest.session.SessionRegistry sessions;

    private final net.cumba.corej.rest.config.CorejProperties properties;

    private final RunLogDebugCapture debugCapture;

    /**
     * Spring constructor; stores the injected collaborators and validates nothing.
     *
     * @param sessions
     *            resolves a run's session (its staging directory is the data library)
     * @param properties
     *            the service configuration (engine limits, the configured metadata store)
     * @param debugCapture
     *            supplies the task decorator that carries the run's log sink onto engine worker
     *            threads
     */
    public StudyValidationCheckRunner(net.cumba.corej.rest.session.SessionRegistry sessions,
            net.cumba.corej.rest.config.CorejProperties properties, RunLogDebugCapture debugCapture)
    {
        this.sessions = sessions;
        this.properties = properties;
        this.debugCapture = debugCapture;
    }


    @Override
    public StudyValidationResult run(CheckRun run) throws IOException
    {
        Session session = sessions.get(run.sessionId());
        // The task decorator propagates this run's log-capture sink onto every engine worker
        // thread, so engine INFO/WARN logged off the run-worker thread is still attributed here.
        return new StudyValidationService()
                .validate(buildParams(run, session, properties.getEngine().getMaxErrorsPerRule(),
                        debugCapture.contextPropagator(), configuredRunStore(properties)));
    }


    /**
     * The metadata store this deployment explicitly names, or {@code null} when it names none.
     *
     * <p>
     * ⭐ Review finding F2. {@code corej.cache-seed.target-store} is the <b>only</b> place this
     * service's configuration can name a store file, and it is by construction the same file the
     * run must read: a deployment that seeds B and then validates against an ambient
     * {@code CDISC_METADATA_STORE}=A is the reported defect, and it was silent — the seeding log
     * says B, every run uses A, nothing warns. Handing it to the engine on
     * {@code StudyValidationParams.metadataStore()} — the explicit top tier of
     * {@code StoreMetadataProviderFactory.resolveConfiguredFile} — is what closes that.
     * </p>
     *
     * <p>
     * ⚠ Deliberately <b>not</b> gated on {@code corej.cache-seed.enabled}: a deployment that
     * provisions the store out of band (baked into the image, mounted as a volume) and only
     * <em>points</em> at it would otherwise keep the identical inversion in a narrower form. An
     * operator who names a store file means that file, whether or not this process is the one that
     * writes it. Deployments that name none (the default, blank) are unaffected: the engine's own
     * environment-then-property resolution is reached exactly as before.
     * </p>
     *
     * @param aProperties
     *            the bound {@code corej.*} configuration
     * @return the absolute store path, or {@code null} when unconfigured
     */
    public static @Nullable String configuredRunStore(
            net.cumba.corej.rest.config.CorejProperties aProperties)
    {
        String configured = aProperties.getCacheSeed().getTargetStore();
        if (configured == null || configured.isBlank())
        {
            return null;
        }
        // Absolutised for the same reason CacheSeedInitializer absolutises its seed target: the
        // engine resolves the path against its own working directory, not the config file's.
        return Path.of(configured).toAbsolutePath().toString();
    }


    /**
     * The manager a validation run loads its data through: dictionary formats switched off
     * (PLAN-dictionary-backed-formats, owner ruling OQ3 (a), 2026-10-10). The engine reads the
     * dictionaries itself and reads no format, so resolving them at load would only parse every
     * dictionary the define binds a second time, on every run.
     *
     * @return a new local manager with dictionary formats switched off.
     */
    static LocalDataTableManager validationManager()
    {
        return new LocalDataTableManager(false);
    }


    /**
     * Validate a request against its session before a run is created. Checks required fields, that
     * every referenced file is a bare name actually present in the session, and that every
     * {@code referenceDataFilenames} entry names a format some registered library supplier can
     * actually open.
     *
     * @throws BadRunRequestException
     *             on any violation
     */
    public static void validate(CheckRunRequest req, Session session)
    {
        validate(req, session, validationManager(), null);
    }


    /**
     * As {@link #validate(CheckRunRequest, Session)}, resolving {@code metadataProducts} tokens
     * against the store the RUN will read (review round 3, M-REST-TIER): {@code aMetadataStore} is
     * {@link #configuredRunStore} — the deployment's {@code target-store} — which outranks the
     * ambient configuration for the run, so it must for the request's validation too. Before this
     * an out-of-band deployment ({@code target-store=B}, seeding disabled, so
     * {@code CacheSeedInitializer} never ran and published nothing) answered 400 "no catalogue" for
     * a short token while every run read B.
     *
     * @param aMetadataStore
     *            the deployment's explicitly named store, or {@code null} for the ambient
     *            configuration alone
     */
    public static void validate(CheckRunRequest req, Session session,
            @Nullable String aMetadataStore)
    {
        validate(req, session, validationManager(), aMetadataStore);
    }


    /**
     * The body of {@link #validate(CheckRunRequest, Session)}, with the manager that publishes the
     * accepted reference-data formats supplied explicitly.
     *
     * <p>
     * The accepted set comes from {@link IDataTableManager#getSupportedDataLibraryInfos()} — the
     * <em>library</em> half of the file-format SPI, not the table half — so it tracks the
     * registered {@code ILibrarySupplier}s and stays correct when one is added or dropped. A
     * literal extension list here would rot silently, which is exactly the failure this check
     * exists to prevent; {@code StudyValidationCheckRunnerTest} pins that by injecting a manager
     * publishing a format this codebase does not have and requiring the decision to follow it.
     * </p>
     *
     * @param req
     *            the request to validate
     * @param session
     *            the session its file-valued fields resolve against
     * @param manager
     *            the manager whose published library formats decide what reference data is
     *            acceptable
     * @throws BadRunRequestException
     *             on any violation
     */
    static void validate(CheckRunRequest req, Session session, IDataTableManager manager)
    {
        validate(req, session, manager, null);
    }


    /** The body of the three {@code validate} overloads; see each for its parameters. */
    static void validate(CheckRunRequest req, Session session, IDataTableManager manager,
            @Nullable String aMetadataStore)
    {
        // ⛔ R3 / R5 — 'standard' and 'version' are gone; a run must NAME ITS RULES. Either
        // arm satisfies it: a bundled package by short name, or uploaded rule files.
        if (req.rulesPackages().isEmpty() && req.rulesFilenames().isEmpty())
        {
            throw new BadRunRequestException("'rulesPackages' is required (or 'rulesFilenames' to "
                    + "run uploaded rule files). Rules are selected by package; the package "
                    + "declares the CDISC Library standard the run resolves metadata against.");
        }
        // V4 (review R-7): an uploaded rules file declares no CDISC Library standard and
        // matches no manifest entry, so a request selecting rules ONLY by 'rulesFilenames'
        // and naming no 'metadataProducts' is certain to fail — asynchronously, after the
        // 201. Reject it here like every other malformed request, naming the field that
        // fixes it.
        if (req.rulesPackages().isEmpty() && !req.rulesFilenames().isEmpty()
                && req.metadataProducts().isEmpty())
        {
            throw new BadRunRequestException("'metadataProducts' is required when rules are "
                    + "selected only by 'rulesFilenames': an uploaded rules file declares no "
                    + "CDISC Library standard, so the run would have no metadata to resolve "
                    + "against. Name the product(s) to use (e.g. adam/adamig-1-3), or select "
                    + "a bundled package in 'rulesPackages'.");
        }
        if (req.ruleThreads() != null && req.ruleThreads() < 1)
        {
            throw new BadRunRequestException("'ruleThreads' must be >= 1");
        }
        // PLAN-use-case-scope-filter T1-3: the run names ONE use case (blank = none). A list such
        // as "INDH, PROD" would reach the engine as one code and exclude every rule that declares
        // a use case; reject it here, with the engine's own wording, before the 201.
        String useCase = StudyValidationParams.normalizeUseCase(req.useCase());
        if (useCase != null && !StudyValidationParams.isWellFormedUseCase(useCase))
        {
            throw new BadRunRequestException(
                    "'useCase': " + StudyValidationParams.useCaseError(useCase));
        }
        if (!req.includeRules().isEmpty() && !req.excludeRules().isEmpty())
        {
            throw new BadRunRequestException(
                    "only one of 'includeRules' / 'excludeRules' may be set, not both");
        }
        // Plan C §3.4: NOTICE sits OUTSIDE the ladder — "a report-only kind, authored by no rule"
        // (Severity's own javadoc) — so it is not a threshold. The field binds the whole enum, so
        // without this it would be accepted here while the CLI (CdiscValidate) and the .cdt
        // #runLevel directive (RuleTestCdt) both reject it. It is not inert either: NOTICE holds
        // the highest ordinal, so it admits every rung and acts as a second, undocumented spelling
        // for enabling the INFO rung that the default threshold deliberately excludes.
        if (req.severityThreshold() == net.cumba.datatable.report.Severity.NOTICE)
        {
            throw new BadRunRequestException(
                    "'severityThreshold' expects one of Reject, Error, Warning, Info — got: Notice");
        }
        // PLAN-corej-engine-pack-l-gaps P6 (G-511): a declared collected-date convention the
        // engine refuses (a table not of 12 names, a name naming two months, a layout outside the
        // vocabulary) is a REQUEST error too — a 400 here, never a failed run after the 201
        collectedDateTokens(req);
        // PLAN-feature-remote-collected-date-convention CDC-X1 / CDC-D8: a dataset domain or CDASH
        // scenario declaration the engine refuses (malformed, or one dataset declared twice with
        // two domains / scenarios) is a request error as well — the engine's setters, on a scratch
        // builder, are the one authority
        declareDatasets(StudyValidationParams.builder(), req);
        // An unresolvable metadataProducts token is a REQUEST error: reject it here with a
        // 400 like every other malformed field, not asynchronously on the run worker after a
        // 201. The resolution is the one buildParams later applies (ProductKeyResolver over the
        // catalogue of the same store), so the two sites cannot disagree in logic. An
        // omitted/empty list stays legal whenever a rules package is selected - the packages'
        // declared standards supply the products (R7); the file-only shape was already rejected
        // above (V4). PLAN-feature-rest-report-surface RS1 (C3): an explicit CT list the store
        // the run reads cannot serve is a request error too. Both read that store, opened once
        // (RV-O13-M-A L4).
        requireStoreBackedFields(req.metadataProducts(), req.ctPackages(),
                MetadataStoreLocation.resolveConfiguredFile(aMetadataStore), MetadataStore::open);
        requireSessionFile(session, req.defineXmlFilename(), "defineXmlFilename");
        for (String name : req.rulesFilenames())
        {
            requireSessionFile(session, name, "rulesFilenames");
        }
        if (req.referenceDataFilenames() != null)
        {
            List<FileInfo> libraryFormats = manager.getSupportedDataLibraryInfos();
            for (String name : req.referenceDataFilenames())
            {
                requireSessionFile(session, name, "referenceDataFilenames");
                requireLibraryFormat(name, libraryFormats);
            }
        }
    }

    /**
     * How {@link #requireStoreBackedFields} opens a store: {@link MetadataStore#open}, or a test's.
     */
    @FunctionalInterface
    interface StoreOpener
    {

        /**
         * Opens the store at {@code aStore}.
         *
         * @param aStore
         *            the store file
         * @return the opened store
         * @throws IOException
         *             when it cannot be opened ({@code StoreFormatException} included)
         */
        MetadataStore open(Path aStore) throws IOException;
    }

    /**
     * The request checks that read the store the run reads, with <b>one</b> open of it (RV-O13-M-A
     * L4: an open inflates and hashes the whole store): the {@code metadataProducts} tokens resolve
     * against its catalogue, and the {@link CheckRunRequest#ctPackages()} check
     * ({@code PLAN-feature-rest-report-surface} RS1, call C3) — <b>deliberately stricter than the
     * engine</b>, which filters the named ids per consumed CT root and enforces presence only once
     * a store serves the run.
     *
     * <ul>
     * <li>A blank CT id, or one named twice, is a 400 whatever the store, before it is opened (the
     * CLI's {@code -ct} accepts a repeat locally; a request repeating one cannot have meant
     * it).</li>
     * <li>A token that does not resolve is a 400 naming it — against an empty catalogue when no
     * store resolves (only full-form keys resolve then), as {@link #resolveMetadataProducts}
     * does.</li>
     * <li>With a store that opens, every CT id must be {@link Presence#PRESENT}, <em>whatever its
     * root</em> — an {@code adamct-…} id on an SDTM run included, though the engine would ignore it
     * — else a 400 naming the field, the id and why: malformed, no CDISC CT release of that date
     * (the store's published list is non-empty and lacks it), or not held (a seeding gap). The
     * browser's picker offers only held packages, so it can never name one either.</li>
     * <li>No store configured, the file missing, or an {@link IOException} opening it — a store
     * whose hash-checked part does not bind included, which {@code MetadataStore.open} raises as
     * one (CL-F1 LOW-1), as every engine surface reads it: no CT check — the engine runs the R2
     * degraded run (CT rules SKIP) exactly as for a missing store, and the list is not enforced
     * there. A {@code StoreFormatException} (an {@code IOException}) keeps today's path: the run
     * fails with the store-format remedy ({@code RunExecutor}). The tokens then resolve against
     * {@link MetadataProductCatalogue#open}'s own reading of the failure — the one path that opens
     * a second time.</li>
     * </ul>
     *
     * <p>
     * The run-time abort stays the authority: a store re-published between this check and the run
     * (start-up seeding publishes atomically) fails the run with the engine's explicit-source text,
     * {@code failureKind: INPUT}.
     * </p>
     *
     * @param aTokens
     *            the requested {@code metadataProducts} tokens
     * @param aIds
     *            the requested CT package ids, in order
     * @param aStore
     *            the store the run reads ({@link MetadataStoreLocation#resolveConfiguredFile} of
     *            {@link #configuredRunStore}), or {@code null} when none resolves to a file
     * @param aOpener
     *            opens {@code aStore}
     * @throws BadRunRequestException
     *             on the first token or id refused, naming it
     */
    static void requireStoreBackedFields(List<String> aTokens, List<String> aIds,
            @Nullable Path aStore, StoreOpener aOpener)
    {
        Set<String> seen = new HashSet<>();
        for (String id : aIds)
        {
            if (id.isBlank())
            {
                throw new BadRunRequestException("'ctPackages' must not contain a blank id");
            }
            if (!seen.add(id))
            {
                throw new BadRunRequestException("'ctPackages' names '" + id + "' twice");
            }
        }
        if (aStore == null)
        {
            resolveTokens(aTokens, MetadataProductCatalogue.of(Set.of()));
            return;
        }
        if (aTokens.isEmpty() && aIds.isEmpty())
        {
            return;
        }
        MetadataStore store;
        try
        {
            store = aOpener.open(aStore);
        }
        catch (IOException e)
        {
            // C3: unopenable (a StoreFormatException included) - no CT pre-check; the run
            // degrades, or fails with the store-format remedy, exactly as without an explicit list.
            // A store whose hash-checked part does not bind is an IOException too: the store raises
            // it as one (cumba-cdisc, CL-F1 LOW-1), so this check and the run read it the same way
            // (final review R1 L6 caught a RuntimeException here; the run then failed on it)
            LOG.debug("ctPackages not pre-checked: the metadata store {} does not open", aStore, e);
            if (!aTokens.isEmpty())
            {
                resolveTokens(aTokens, MetadataProductCatalogue.open(aStore));
            }
            return;
        }
        try (store)
        {
            if (!aTokens.isEmpty())
            {
                resolveTokens(aTokens,
                        MetadataProductCatalogue.of(new LinkedHashSet<>(store.productCatalogue())));
            }
            requireHeld(aIds, store);
        }
    }


    /** The tokens resolved against {@code aCatalogue}; an unresolvable one is a 400 naming it. */
    private static void resolveTokens(List<String> aTokens, MetadataProductCatalogue aCatalogue)
    {
        if (aTokens.isEmpty())
        {
            return;
        }
        try
        {
            ProductKeyResolver.resolveAll(aTokens, aCatalogue);
        }
        catch (IllegalArgumentException e)
        {
            String message = e.getMessage();
            throw new BadRunRequestException(
                    message != null ? message : "invalid 'metadataProducts'", e);
        }
    }


    /** Every id {@link Presence#PRESENT} in the opened {@code aStore}, else the C3 400. */
    private static void requireHeld(List<String> aIds, MetadataStore aStore)
    {
        if (aIds.isEmpty())
        {
            return;
        }
        List<String> published = aStore.publishedCtPackages();
        for (String id : aIds)
        {
            Presence presence = aStore.presence(id);
            if (presence == Presence.MALFORMED)
            {
                throw new BadRunRequestException("'ctPackages': '" + id + "' "
                        + CtPresence.MALFORMED_ID + " (expected <family>ct-<yyyy-mm-dd>)");
            }
            if (presence == Presence.ABSENT)
            {
                throw new BadRunRequestException(
                        "'ctPackages': '" + id + "' is not held by this server's metadata store - "
                                + (!published.isEmpty() && !published.contains(id)
                                        ? CtPresence.UNKNOWN_RELEASE
                                        : "re-seeding the store with it would supply it")
                                + "; GET /api/meta/run-options lists the packages it holds");
            }
        }
    }


    /**
     * The single resolution path for {@link CheckRunRequest#metadataProducts()}: tokens resolve
     * against the server's configured product catalogue (since cache P4 the unified metadata
     * store's {@code MetadataProductCatalogue}; full-key tokens resolve without it). Called by
     * {@link #buildParams(CheckRun, Session)} to hand the engine the resolved keys;
     * {@link #validate(CheckRunRequest, Session)} rejects a bad token with a 400 before a run
     * exists through {@link #requireStoreBackedFields}, which applies the same
     * {@code ProductKeyResolver} to the catalogue of the same store (opened once with the CT check,
     * RV-O13-M-A L4), so the two sites cannot diverge.
     *
     * @param req
     *            the request whose {@code metadataProducts} tokens are resolved
     * @param aMetadataStore
     *            the store the run reads ({@link #configuredRunStore}), or {@code null} for the
     *            ambient configuration — the same precedence the engine applies to the run (review
     *            round 3, M-REST-TIER)
     * @return the resolved {@code standards/...} cache keys, in declaration order; empty when the
     *         request declares none
     * @throws IllegalArgumentException
     *             when any token fails to resolve; the message names every offending token
     */
    static List<String> resolveMetadataProducts(CheckRunRequest req,
            @Nullable String aMetadataStore)
    {
        return ConfiguredProductCatalogue.resolveAllConfigured(req.metadataProducts(),
                aMetadataStore);
    }


    /**
     * {@link #resolveMetadataProducts} as a request check: an unresolvable token is a
     * {@link BadRunRequestException} naming it, the classification {@code validate}'s
     * {@link #requireStoreBackedFields} applies too; here for {@code buildParams} (the run, where
     * it fails the run with {@code failureKind: INPUT}), so the two cannot classify the same token
     * differently.
     *
     * @param req
     *            the request whose {@code metadataProducts} tokens are resolved
     * @param aMetadataStore
     *            the store the run reads, or {@code null} for the ambient configuration
     * @return the resolved {@code standards/...} cache keys, in declaration order
     * @throws BadRunRequestException
     *             when any token fails to resolve
     */
    static List<String> resolveRequestedMetadataProducts(CheckRunRequest req,
            @Nullable String aMetadataStore)
    {
        try
        {
            return resolveMetadataProducts(req, aMetadataStore);
        }
        catch (IllegalArgumentException e)
        {
            String message = e.getMessage();
            throw new BadRunRequestException(
                    message != null ? message : "invalid 'metadataProducts'", e);
        }
    }


    /**
     * The run's collected-date convention: the request's {@code collectedDates} declaration, or the
     * house convention when it declares none. One method for {@code validate} (the 400) and
     * {@code buildParams} (the run), so the two cannot disagree.
     *
     * @param req
     *            the request
     * @return the convention the engine reads collected dates by
     * @throws BadRunRequestException
     *             when the engine refuses the declaration, naming the field
     */
    static CollectedDateTokens collectedDateTokens(CheckRunRequest req)
    {
        CollectedDateDeclaration declared = req.collectedDates();
        if (declared == null)
        {
            return CollectedDateTokens.DEFAULT;
        }
        try
        {
            return declared.toTokens();
        }
        catch (IllegalArgumentException e)
        {
            throw new BadRunRequestException("'collectedDates': " + e.getMessage(), e);
        }
    }


    /**
     * Hands the request's dataset domain and CDASH scenario declarations to the engine as the raw
     * lists ({@code PLAN-feature-remote-collected-date-convention} CDC-D8): never through a map,
     * which would keep one value per dataset and so hide the engine's conflict check. One method
     * for {@code validate} (the 400, on a scratch builder) and {@code buildParams} (the run).
     *
     * @param b
     *            the builder the declarations are set on
     * @param req
     *            the request
     * @return {@code b}
     * @throws BadRunRequestException
     *             when the engine refuses a declaration, naming the key
     */
    static StudyValidationParams.Builder declareDatasets(StudyValidationParams.Builder b,
            CheckRunRequest req)
    {
        try
        {
            b.datasetDomainAliasDeclarations(req.datasetDomains());
        }
        catch (IllegalArgumentException e)
        {
            throw new BadRunRequestException("'datasetDomains': " + e.getMessage(), e);
        }
        try
        {
            b.datasetCdashScenarioDeclarations(req.cdashScenarios());
        }
        catch (IllegalArgumentException e)
        {
            throw new BadRunRequestException("'cdashScenarios': " + e.getMessage(), e);
        }
        return b;
    }


    /** Map a (validated) request + session onto engine params. */
    static StudyValidationParams buildParams(CheckRun run, Session session)
    {
        return buildParams(run, session, null);
    }


    static StudyValidationParams buildParams(CheckRun run, Session session,
            @Nullable Integer defaultMaxErrorsPerRule)
    {
        return buildParams(run, session, defaultMaxErrorsPerRule, UnaryOperator.identity());
    }


    static StudyValidationParams buildParams(CheckRun run, Session session,
            @Nullable Integer defaultMaxErrorsPerRule, UnaryOperator<Runnable> taskDecorator)
    {
        return buildParams(run, session, defaultMaxErrorsPerRule, taskDecorator, null);
    }


    /**
     * @param metadataStore
     *            the store this deployment explicitly names ({@link #configuredRunStore}), or
     *            {@code null} to let the engine resolve one from {@code CDISC_METADATA_STORE} /
     *            {@code cdisc.metadata.store}. A non-null value outranks both (finding F2).
     */
    static StudyValidationParams buildParams(CheckRun run, Session session,
            @Nullable Integer defaultMaxErrorsPerRule, UnaryOperator<Runnable> taskDecorator,
            @Nullable String metadataStore)
    {
        CheckRunRequest req = run.request();
        IDataTableManager manager = validationManager();
        StudyValidationParams.Builder b = StudyValidationParams.builder().manager(manager)
                .dataLibrary(session.directory().toString()).useCase(req.useCase())
                // -mp tokens are resolved against the catalogue of the store THIS run reads
                // via the same choke point validate() already ran, so a token that passed
                // validation resolves identically here - and one that no longer resolves (the
                // store re-seeded since the 201) is the same request error validate() raises
                // (D6 T2 lane B L2: INPUT, the CLI's exit 2, not an EXECUTION failure)
                .metadataProducts(resolveRequestedMetadataProducts(req, metadataStore))
                .defineVersion(req.defineVersion()).includeRules(req.includeRules())
                .excludeRules(req.excludeRules())
                // datasetFilter() is normalised to a non-null (possibly empty) list in
                // CheckRunRequest's canonical constructor; an empty set is the builder's
                // "no filter" sentinel, matching the prior null-clears-it semantics.
                .datasetFilter(new LinkedHashSet<>(req.datasetFilter()))
                .ruleThreads(req.ruleThreads() != null ? req.ruleThreads() : 1)
                .maxErrorsPerRule(req.maxErrorsPerRule() != null ? req.maxErrorsPerRule()
                        : defaultMaxErrorsPerRule)
                // Plan C §3.4: null = the engine default (Warning). There is deliberately no
                // service-level default for it — the threshold decides which findings exist, so it
                // is stated by the caller who will read the report, never ambiently configured.
                .severityThreshold(req.severityThreshold())
                // P6 (G-511): the study's declared month names, layouts and unknown-part tokens
                // (CDC-Q4 (b)); null = the house convention
                .collectedDateTokens(collectedDateTokens(req))
                // RS1 (C1): the explicit CT list, as the CLI's -ct hands it over - non-empty takes
                // the define's def:Standards and the Trial Summary out of play
                .controlledTerminologyPackages(req.ctPackages())
                // F2: the deployment's explicitly named store (configuredRunStore) travels on the
                // params channel — the factory's top tier, above CDISC_METADATA_STORE. The seed
                // target and the run's store are the same file by construction; seeding one and
                // reading another is the defect this closes. null → the engine resolves its own.
                .metadataStore(metadataStore).progressListener(progressListenerFor(run))
                .cancellation(run::isCancelRequested)
                // No logListener: the RunLogDebugCapture appender now captures every engine line
                // (INFO/WARN included), so a listener here would double-record emit-routed lines.
                // The decorator carries this run's capture sink onto the engine's worker threads.
                .taskDecorator(taskDecorator);
        // CDC-X1: the dataset domain and CDASH scenario declarations, as given (a scenario the
        // bound CDASHIG lacks fails the run, the engine's abort, as it does locally)
        declareDatasets(b, req);
        // Rule narrowing is derived from the include/exclude lists: empty → all rules,
        // a non-empty include/exclude switches the builder to FILTERED automatically.
        if (req.defineXmlFilename() != null)
        {
            b.defineXmlPath(session.directory().resolve(req.defineXmlFilename()).toString());
        }
        if (!req.rulesPackages().isEmpty())
        {
            b.rulesPackages(req.rulesPackages());
        }
        if (!req.rulesFilenames().isEmpty())
        {
            b.rulesFiles(req.rulesFilenames().stream()
                    .map(n -> session.directory().resolve(n).toString()).toList());
        }
        if (req.referenceDataFilenames() != null && !req.referenceDataFilenames().isEmpty())
        {
            b.referenceData(req.referenceDataFilenames().stream()
                    .map(n -> session.directory().resolve(n).toString()).toList());
        }
        return b.build();
    }


    private static ProgressListener progressListenerFor(CheckRun run)
    {
        return new ProgressListener()
        {

            @Override
            public void onDatasetsDiscovered(int totalDatasets)
            {
                run.setTotalDatasets(totalDatasets);
            }


            @Override
            public void onDatasetCompleted(int processed, int totalDatasets, String domain,
                    int datasetFindings)
            {
                run.setProcessedDatasets(processed);
                run.addDatasetFindings(datasetFindings);
            }


            @Override
            public void onRuleExecuted(LibraryValidator.RuntimeEntry entry)
            {
                // Count only rules that actually ran. The runtime listener also fires for rules
                // the generator filtered out by scope — one entry per (source rule × dataset) —
                // and counting those inflated "rules executed" by roughly an order of magnitude
                // once the generation-time scope-skip audit was repaired (it had been silently
                // inert while file-loaded rules carried no id). An ERROR rule is still counted:
                // it executed and failed, unlike a SKIPPED one, which never ran.
                if (entry.status() != RuleExecutionStatus.SKIPPED)
                {
                    run.incrementRulesExecuted();
                }
            }
        };
    }


    private static void requireSessionFile(Session session, String name, String field)
    {
        if (name == null)
        {
            return;
        }
        // F-rest-04: one shared definition of "bare file name" (SessionFilenames), the same one
        // every uploaded name passed through in SessionRegistry. This copy used to check only
        // blank and the two path separators, so its safety against '..' and a NUL byte was a
        // property of the registry's exact-match lookup rather than of its own code.
        String violation = SessionFilenames.violation(name);
        if (violation != null)
        {
            throw new BadRunRequestException(
                    "'" + field + "' must be a bare file name (" + violation + "): " + name);
        }
        if (!session.hasFile(name))
        {
            throw new BadRunRequestException(
                    "'" + field + "' references a file not in the session: " + name);
        }
    }


    /**
     * Rejects a {@code referenceDataFilenames} entry whose format no registered library supplier
     * can open.
     *
     * <p>
     * Without this the request is accepted and the run dies mid-flight with a raw
     * {@code IOException: Can not open … as library!} — a 500 on a request the server had already
     * said yes to, and with no diagnosis of which file was at fault. The asymmetry it detects is
     * deliberate rather than a gap: a library is a <em>container</em> of tables, so the
     * single-table formats (CSV, Parquet, Dataset-JSON) have a table provider but no library
     * supplier, and the honest container form is a folder.
     * </p>
     *
     * <p>
     * ⛔ <b>Parquet in particular is a ruled category error, not a missing feature.</b> Since wave
     * 38 this module depends on the Parquet provider module, so {@code .parquet} <em>datasets</em>
     * load — yet that module registers only an {@code IProviderSupplier} and no
     * {@code ILibrarySupplier}, because a single {@code .parquet} file has no member namespace for
     * a container to enumerate. So a {@code .parquet} entry in {@code referenceDataFilenames} is
     * still refused here, deliberately. The same wave added the SAS and XLSX provider modules,
     * which <em>do</em> register library suppliers, widening the accepted set to
     * {@code cdt, dblib, xlsx, xpt} and the Define-XML library's {@code define*.xml} —
     * automatically, with no change to this method, because the set is read from the SPI. Pinned by
     * {@code StudyValidationCheckRunnerTest#publishedLibraryFormatsIncludeXptAndXlsx} and
     * {@code #parquetReferenceDataIsStillRejectedAfterTheProviderWasAdded}.
     * </p>
     *
     * <p>
     * ⚠ The check is on the <em>format</em>, not the content: a file whose extension is supported
     * but whose bytes are not a readable library still fails at load time. Only the "no supplier
     * could ever open this" case is decidable here, and that is the one the 500 came from.
     * </p>
     */
    private static void requireLibraryFormat(@Nullable String name, List<FileInfo> libraryFormats)
    {
        if (name == null || FileInfo.findByFileName(name, libraryFormats) != null)
        {
            return;
        }
        throw new BadRunRequestException("'referenceDataFilenames' names '" + name + "', whose "
                + describeFormat(name) + " cannot be opened as a data library: no library supplier"
                + " is registered for it. Supported reference-data formats: "
                + describeSupportedFormats(libraryFormats)
                + ". 'referenceDataFilenames' is deprecated — prefer 'datasetFilter', which leaves"
                + " a non-matching dataset loaded as reference data, visible to rules but never"
                + " validated.");
    }


    /** {@code format 'csv'} for {@code DM.csv}; {@code missing file extension} for a bare name. */
    private static String describeFormat(String name)
    {
        int dot = name.lastIndexOf('.');
        return dot < 0 || dot == name.length() - 1 ? "missing file extension"
                : "format '" + name.substring(dot + 1).toLowerCase(Locale.ROOT) + "'";
    }


    /**
     * The published library formats, lower-cased, de-duplicated and sorted. Blank-extension entries
     * are dropped: they are the folder library, and a reference-data entry is by construction a
     * bare file name inside the session, never a directory. A format whose name pattern accepts
     * only some names of its extension is listed by that pattern, not by the bare extension: the
     * Define-XML library opens {@code define*.xml} and never any other {@code .xml} (the check is
     * {@link FileInfo#findByFileName}), so listing {@code xml} would name a format the same message
     * just refused.
     */
    private static String describeSupportedFormats(List<FileInfo> libraryFormats)
    {
        String formats = libraryFormats.stream().filter(i -> !isBlank(i.getFileExtension()))
                .map(StudyValidationCheckRunner::describeLibraryFormat).distinct().sorted()
                .collect(Collectors.joining(", "));
        return formats.isEmpty() ? "(none registered)" : formats;
    }


    /**
     * {@code cdt} for a format that opens every {@code *.cdt} (a blank pattern, or the
     * {@link FileInfo#createFor} default {@code (?i).*\.cdt}); {@code define*.xml} for the pattern
     * {@code (?i)define.*\.xml}; a pattern that is no plain wildcard name is shown as the extension
     * followed by the pattern itself, so the list never claims more than is accepted.
     */
    static String describeLibraryFormat(FileInfo info)
    {
        String ext = info.getFileExtension().toLowerCase(Locale.ROOT);
        String pattern = info.getFileNamePattern();
        if (isBlank(pattern))
        {
            return ext;
        }
        String glob = asGlob(pattern);
        if (glob == null)
        {
            return ext + " (names matching " + pattern + ")";
        }
        return glob.equals("*." + ext) ? ext : glob;
    }


    /**
     * The pattern as a wildcard name ({@code *} for {@code .*}), or {@code null} when it uses any
     * other regular-expression construct. A leading case-insensitive flag is dropped and the name
     * lower-cased.
     */
    private static @Nullable String asGlob(String pattern)
    {
        boolean caseless = pattern.startsWith("(?i)");
        String p = caseless ? pattern.substring(4) : pattern;
        StringBuilder sb = new StringBuilder(p.length());
        int i = 0;
        while (i < p.length())
        {
            char c = p.charAt(i);
            if (p.startsWith(".*", i))
            {
                sb.append('*');
                i += 2;
            }
            else if (p.startsWith("\\.", i))
            {
                sb.append('.');
                i += 2;
            }
            else if (Character.isLetterOrDigit(c) || c == '_' || c == '-')
            {
                sb.append(caseless ? Character.toLowerCase(c) : c);
                i++;
            }
            else
            {
                return null;
            }
        }
        return sb.toString();
    }


    private static boolean isBlank(String s)
    {
        return s == null || s.isBlank();
    }
}
