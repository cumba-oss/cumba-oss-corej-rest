package net.cumba.corej.rest.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import net.cumba.cdisc.metadata.store.CodetableState;
import net.cumba.cdisc.metadata.store.MetadataProductCatalogue;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.MetadataStoreLocation;
import net.cumba.cdisc.metadata.store.StoreFormatException;
import net.cumba.cdisc.metadata.store.StoredCodetables;
import net.cumba.corej.core.RulePackageManifest;
import net.cumba.corej.core.exec.ScopeMatcher;
import net.cumba.corej.core.run.StudyValidationService;
import net.cumba.corej.rest.config.CacheSeedInitializer;
import net.cumba.corej.rest.config.CorejProperties;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * Valid-value metadata for the non-free-text run properties, derived from the rule packs present in
 * the effective rules directory ({@code COREJ_RULES_DIR} / {@code corej.rules.dir} /
 * {@code ./rules}). The web UI uses these to render dropdowns instead of text fields. Sourcing is
 * rules-directory-only for now; surfacing the CDISC Library catalogue (e.g. a cached-only mode) is
 * a future enhancement.
 */
@RestController
@RequestMapping("/api/meta")
@Tag(name = "meta", description = "Valid values for run properties")
public class MetaController
{

    private static final Logger LOG = LoggerFactory.getLogger(MetaController.class);

    /** Read for the seeding switch, which decides the old-format-store remedy (REST L4). */
    private final CorejProperties properties;

    /** The unit-test constructor: default properties, i.e. start-up seeding off. */
    public MetaController()
    {
        this(new CorejProperties());
    }


    /**
     * Spring constructor.
     *
     * @param aProperties
     *            the service configuration: the configured metadata store and the seeding switch
     */
    @Autowired
    public MetaController(CorejProperties aProperties)
    {
        properties = aProperties;
    }

    /** Published Define-XML versions offered for the run form (display-only passthrough). */
    private static final List<String> DEFINE_VERSIONS = List.of("2.1.0", "2.0.0", "1.0.0");

    /** The invariant rule-package filename prefix: {@code rules-<short>.json}. */
    private static final String RULE_PACKAGE_PREFIX = "rules-";

    /** The invariant rule-package filename suffix. */
    private static final String RULE_PACKAGE_SUFFIX = ".json";

    /**
     * A rule package short name ({@code cdisc-sdtmig-3-4}): no path separator, no leading dot, so
     * {@code rules-<name>.json} names a file directly inside the rules directory (RS21).
     */
    private static final Pattern PACKAGE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /** The catalogue's cache-key namespace prefix, stripped for the {@code -mp} spelling. */
    private static final String STANDARDS_PREFIX = "standards/";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * {@code GET /api/meta/run-options}: the run form's valid values, read from the effective rules
     * directory's package manifest and from the catalogue of the metadata store the runs read.
     *
     * @return the packages, the Define-XML versions and the metadata products
     * @throws ResponseStatusException
     *             with HTTP 503 when that metadata store has a format this engine refuses; the
     *             reason names the problem and this deployment's remedy
     */
    @GetMapping("/run-options")
    @Operation(summary = "Valid values for the run form",
            description = "The selectable rule PACKAGES (short names, each with the CDISC Library "
                    + "standards it declares), the Define-XML version list, and the declarable "
                    + "CDISC Library metadata products (R4 — optional, ordered, metadata only), and "
                    + "the CT packages the server's metadata store holds (the run's 'ctPackages'). "
                    + "Plan 2 (R1/R5): a run names packages, not a standard + version, so the "
                    + "former standards / families / defaultFamily fields are gone.")
    public RunOptions runOptions()
    {
        // The store the RUNS read (review round 3, M-REST-TIER): the deployment's target-store
        // outranks the ambient configuration here as for the run. Opened ONCE for both of its
        // offers, the products and the held CT packages (RV-O13-M-A L4: an open inflates and
        // hashes the whole store).
        Path store = MetadataStoreLocation.resolveConfiguredFile(
                net.cumba.corej.rest.run.StudyValidationCheckRunner.configuredRunStore(properties));
        StoreOffer offer = storeOffer(store, MetadataStore::open,
                properties.getCacheSeed().isEnabled());
        return runOptions(offer.productKeys(), offer.ctPackages());
    }

    /**
     * What the run form offers from one store: its declarable product catalogue and the CT packages
     * it holds.
     *
     * @param productKeys
     *            the catalogue's {@code standards/...} keys, in the store's order
     * @param ctPackages
     *            the held CT package ids ({@link MetadataStore#heldCtPackageIds()}: sorted)
     */
    record StoreOffer(Set<String> productKeys, List<String> ctPackages)
    {
    }

    /**
     * The run form's offer from the store the runs read, opened once ({@code
     * PLAN-feature-rest-report-surface} RS1 call C4; RV-O13-M-A L4): its product catalogue (the
     * keys {@link MetadataProductCatalogue#open} reads) and its held CT packages
     * ({@link MetadataStore#heldCtPackageIds()}, sorted).
     *
     * @param aStore
     *            the store file the runs read, or {@code null} when none is configured or the
     *            configured file is missing
     * @param aOpener
     *            opens it
     * @param aSeedingEnabled
     *            whether start-up seeding is on (it picks the store-format remedy)
     * @return both lists; empty without a store, or when it cannot be opened
     * @throws ResponseStatusException
     *             with HTTP 503 when the store has a format this engine refuses (review round 1,
     *             REST L4: an empty product list would read as "no store configured" while every
     *             run on it fails), naming the problem and this deployment's remedy
     */
    static StoreOffer storeOffer(@Nullable Path aStore, StoreOpener aOpener,
            boolean aSeedingEnabled)
    {
        if (aStore == null)
        {
            return new StoreOffer(Set.of(), List.of());
        }
        try (MetadataStore opened = aOpener.open(aStore))
        {
            return new StoreOffer(new LinkedHashSet<>(opened.productCatalogue()),
                    opened.heldCtPackageIds());
        }
        catch (StoreFormatException problem)
        {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    problem.describe() + "."
                            + CacheSeedInitializer.storeFormatRemedy(problem, aSeedingEnabled),
                    problem);
        }
        catch (IOException e)
        {
            LOG.warn("Metadata store {} could not be read for its products and CT packages", aStore,
                    e);
            return new StoreOffer(Set.of(), List.of());
        }
    }


    /**
     * {@code GET /api/meta/store-status}: the codetables part of the metadata store the runs read
     * (PLAN-corej-engine-sdtm-increment-gaps G-350, V1) — seeded, not seeded or outdated, its
     * editions and reader revision, and this deployment's remedy.
     *
     * @return the status; {@code UNKNOWN} when no store is configured, or the configured file is
     *         missing (its line says so)
     * @throws ResponseStatusException
     *             with HTTP 503 when that store has a format this engine refuses (the
     *             {@code run-options} reason and remedy) or cannot be read (an unchecked failure of
     *             the open included; the cause is kept)
     */
    @GetMapping("/store-status")
    @Operation(summary = "The metadata store's codetables part",
            description = "G-350 V1: whether the store the runs read holds the CDISC codetables "
                    + "(SEEDED), lacks them (NOT_SEEDED) or holds a part an older reader wrote "
                    + "(OUTDATED): the codetable rules SKIP with \"re-seed\" until the store is "
                    + "seeded with corej.cache-seed.codetables-dir (start-up seeding needs "
                    + "corej.cache-seed.enabled=true). NOT_SEEDED also when a newer build wrote "
                    + "the part: this build does not read it and leaves it alone (readerRevision "
                    + "and the line name that build's reader revision; the rules SKIP saying so). "
                    + "UNKNOWN when no store is configured, or "
                    + "when the configured store file does not exist (the line says which).")
    public StoreStatus storeStatus()
    {
        String explicit = net.cumba.corej.rest.run.StudyValidationCheckRunner
                .configuredRunStore(properties);
        boolean seedingEnabled = properties.getCacheSeed().isEnabled();
        Path store = MetadataStoreLocation.resolveConfiguredFile(explicit);
        if (store == null)
        {
            // Review REV-B L6: a store that is NAMED (target-store, CDISC_METADATA_STORE or
            // cdisc.metadata.store) but missing is not "no store configured".
            return anyStoreConfigured(explicit) ? StoreStatus.missing(seedingEnabled)
                    : StoreStatus.UNKNOWN;
        }
        return statusOf(store, MetadataStore::open, seedingEnabled);
    }

    /** How {@link #statusOf} opens a store: {@link MetadataStore#open}, or a test's fake. */
    @FunctionalInterface
    interface StoreOpener
    {

        /** Opens the store at {@code aStore}. */
        MetadataStore open(Path aStore) throws IOException;
    }

    /**
     * The status of the existing store file {@code aStore}, opened through {@code aOpener}; the 503
     * mapping of {@link #storeStatus()}.
     */
    static StoreStatus statusOf(Path aStore, StoreOpener aOpener, boolean aSeedingEnabled)
    {
        try (MetadataStore opened = aOpener.open(aStore))
        {
            return StoreStatus.of(opened.codetables(), aSeedingEnabled);
        }
        catch (StoreFormatException e)
        {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    e.describe() + "." + CacheSeedInitializer.storeFormatRemedy(e, aSeedingEnabled),
                    e);
        }
        catch (IOException | RuntimeException e)
        {
            // Review REV-B L6: an unchecked failure of the open (a malformed part the reader
            // refuses) is the documented 503 with its cause, not a 500.
            LOG.warn("Metadata store {} could not be read for its status", aStore, e);
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "the metadata store cannot be read", e);
        }
    }


    /**
     * Whether any tier of the run's store location names a store file — the explicit
     * {@code target-store}, {@link MetadataStoreLocation#STORE_ENV} or
     * {@link MetadataStoreLocation#STORE_PROPERTY} — whether or not that file exists.
     */
    static boolean anyStoreConfigured(@Nullable String aExplicit)
    {
        return isNamed(aExplicit) || isNamed(System.getenv(MetadataStoreLocation.STORE_ENV))
                || isNamed(System.getProperty(MetadataStoreLocation.STORE_PROPERTY));
    }


    private static boolean isNamed(@Nullable String aValue)
    {
        return aValue != null && !aValue.isBlank();
    }


    /**
     * The assembly half of {@link #runOptions()}, with the catalogue's keys and the store's held CT
     * packages supplied explicitly. The product list is offered in the {@code -mp} spelling the CLI
     * documents ({@code <group>/<product>}, e.g. {@code adam/adamig-1-3}).
     *
     * <p>
     * ⭐ <b>Plan 2 Phase 7 / R4 — the keys come from {@link MetadataProductCatalogue}, never from
     * {@code PickleCache.standardKeys()}.</b> The catalogue is the one place that knows which of
     * the two sources contributed and applies the {@code "Implementation Guide"} type filter; a raw
     * pickle enumeration would offer sub-resources and foundational models the run can never load.
     * Since cache P4 the catalogue is the unified metadata store's, re-read per resolution (the old
     * process-wide memo was removed in 19db89e), so a re-seeded store is picked up without a
     * restart. ⚑ The list is a convenience, not a veto (same principle as R12 for packages): the
     * run form offers what the catalogue enumerates, and {@code ProductKeyResolver} — not this
     * endpoint — decides what a submitted token resolves to.
     * </p>
     *
     * <p>
     * Separated (review R-17) for the same reason as {@link #productOptions(Set)}: the catalogue
     * itself is built from the configured metadata store ({@code CDISC_METADATA_STORE} /
     * {@code cdisc.metadata.store}), so a test asserting the endpoint carries the product list
     * would pass vacuously (empty list, every per-element assertion satisfied) wherever none is
     * configured. This seam lets the test pin the assembly against a fixed key set.
     * </p>
     */
    RunOptions runOptions(Set<String> catalogueKeys, List<String> ctPackages)
    {
        return new RunOptions(packages(), DEFINE_VERSIONS, productOptions(catalogueKeys),
                ctPackages);
    }


    /**
     * {@code GET /api/meta/rules?package=<name>}: the rule ids of one rule package, sorted, each
     * with the first description seen for it ({@code null} when the rule has none), plus the sorted
     * {@code Use_Case} codes of the rules whose value the loader would accept.
     *
     * @param packageName
     *            the package short name; the file read is {@code rules-<name>.json} in the
     *            effective rules directory
     * @return the options; both lists are empty when no such file exists or it cannot be read (the
     *         read failure is logged, the answer is still 200)
     * @throws ResponseStatusException
     *             400 for a name that is no package short name (a path separator, {@code ..}, a
     *             leading dot) — it could name a file outside the rules directory
     */
    @GetMapping("/rules")
    @Operation(summary = "Rule ids (with descriptions) and use cases for one rule package",
            description = "The CORE rule ids in the named package (each with its description, for "
                    + "include/exclude selection) and any Use_Case tokens it defines. Empty when "
                    + "no such package exists.")
    public RuleOptions rules(@RequestParam("package") String packageName)
    {
        // absolute before normalised: a relative "." normalises to the empty path, whose
        // children have no parent to compare, so every valid package was refused (RB8 3)
        Path dir = Path.of(StudyValidationService.effectiveRulesDir()).toAbsolutePath().normalize();
        Path pack = dir.resolve(RULE_PACKAGE_PREFIX + packageName + RULE_PACKAGE_SUFFIX);
        if (!PACKAGE_NAME.matcher(packageName).matches() || packageName.contains("..")
                || !dir.equals(pack.normalize().getParent()))
        {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "not a rule package name: '" + packageName + "'");
        }
        // Keep first-seen description per id; ids sorted for a stable dropdown order.
        Map<String, String> descriptionsById = new TreeMap<>();
        Set<String> useCases = new TreeSet<>();
        if (Files.isRegularFile(pack))
        {
            collect(pack, descriptionsById, useCases);
        }
        List<RuleOption> rules = new ArrayList<>();
        descriptionsById.forEach((id, desc) -> rules.add(new RuleOption(id, desc)));
        return new RuleOptions(rules, new ArrayList<>(useCases));
    }


    /**
     * Loads the rules directory's {@code packages.json}; empty (never null) if absent/unreadable.
     */
    private static RulePackageManifest manifest(Path dir)
    {
        try
        {
            return RulePackageManifest.load(dir);
        }
        catch (IOException e)
        {
            LOG.warn("Failed to read {} in {}", RulePackageManifest.FILE_NAME, dir, e);
            return new RulePackageManifest(List.of());
        }
    }


    /**
     * The selectable rule packages, from the manifest, sorted by short name.
     *
     * <p>
     * ⚑ <b>R12 — the manifest is metadata, the filesystem decides.</b> This listing is for the run
     * form's picker, so it reports what the manifest describes; a package present on disk but
     * unmanifested still RUNS when named explicitly, and the engine logs it. The two are allowed to
     * differ, and the engine — not this endpoint — is the authority.
     * </p>
     */
    private List<PackageOption> packages()
    {
        Path dir = Path.of(StudyValidationService.effectiveRulesDir());
        List<PackageOption> out = new ArrayList<>();
        for (RulePackageManifest.Entry e : manifest(dir).packages())
        {
            String file = e.file() == null ? "" : e.file();
            if (!file.startsWith(RULE_PACKAGE_PREFIX) || !file.endsWith(RULE_PACKAGE_SUFFIX))
            {
                continue;
            }
            String shortName = file.substring(RULE_PACKAGE_PREFIX.length(),
                    file.length() - RULE_PACKAGE_SUFFIX.length());
            List<String> declared = new ArrayList<>();
            for (net.cumba.corej.core.model.StandardRef ref : e.standards())
            {
                declared.add(ref.id());
            }
            out.add(new PackageOption(shortName, e.family(), e.standard(), e.version(),
                    e.ruleCount(), declared));
        }
        out.sort(java.util.Comparator.comparing(PackageOption::name));
        return out;
    }


    /**
     * The pure half of the product list in {@link #runOptions()}: catalogue keys ({@code
     * standards/adam/adamig-1-3}) to the {@code -mp} spelling ({@code adam/adamig-1-3}), sorted for
     * a stable picker.
     *
     * <p>
     * Separated so the mapping is testable without an environment: the catalogue itself comes from
     * the unified metadata store the runs read — the deployment's own target store
     * ({@code corej.cache-seed.target-store}, via {@code configuredRunStore}) first, else
     * {@code CDISC_METADATA_STORE}, else {@code cdisc.metadata.store} — so a test asserting against
     * the live catalogue would pass vacuously wherever no store is configured.
     * </p>
     */
    static List<String> productOptions(Set<String> keys)
    {
        List<String> out = new ArrayList<>();
        for (String key : keys)
        {
            out.add(key.startsWith(STANDARDS_PREFIX) ? key.substring(STANDARDS_PREFIX.length())
                    : key);
        }
        java.util.Collections.sort(out);
        return out;
    }


    private static void collect(Path pack, Map<String, String> descriptionsById,
            Set<String> useCases)
    {
        try
        {
            JsonNode root = MAPPER.readTree(Files.readString(pack, StandardCharsets.UTF_8));
            JsonNode rules = root.get("rules");
            if (rules == null)
            {
                return;
            }
            Iterator<JsonNode> it = rules.elements();
            while (it.hasNext())
            {
                JsonNode rule = it.next();
                JsonNode id = rule.path("Core").path("Id");
                if (id.isTextual())
                {
                    JsonNode description = rule.path("Description");
                    descriptionsById.putIfAbsent(id.asText(),
                            description.isTextual() ? description.asText() : null);
                }
                // Use_Case lives under Scope (Scope.java binds it there, and the generated
                // packages carry it there). This read used to be rule.path("Use_Case") — a key no
                // package has — so the web UI's use-case picker never got a code and fell back to
                // free text (PLAN-use-case-scope-filter F1, corrected by its review round 1).
                JsonNode useCase = rule.path("Scope").path("Use_Case");
                // Offer codes only from a value the loader ACCEPTS (review rounds 1-2, L3/L2):
                // ScopeMatcher.isWellFormedUseCaseValue is the loader's own R-4.10 / R-4.10a check,
                // so a rule that load-errors (" NONCLIN ,", "nonclin", "INDH;PROD") contributes no
                // choice. After that check every code is upper-case, so the TreeSet's exact
                // de-duplication is the right one.
                if (useCase.isTextual() && ScopeMatcher.isWellFormedUseCaseValue(useCase.asText()))
                {
                    useCases.addAll(ScopeMatcher.useCaseCodes(useCase.asText()));
                }
            }
        }
        catch (IOException e)
        {
            LOG.warn("Failed to read rule pack {}", pack, e);
        }
    }

    /**
     * The metadata store's codetables part (G-350 V1).
     *
     * @param codetables
     *            {@code SEEDED}, {@code NOT_SEEDED}, {@code OUTDATED}, or {@code UNKNOWN} when no
     *            store is configured or the configured file does not exist
     * @param editions
     *            the part's editions, {@code <ID>@<yyyy-MM-dd>} by id then date; empty unless
     *            seeded or outdated
     * @param readerRevision
     *            the reader revision that wrote the part, 0 without one
     * @param line
     *            the V1 line, e.g. {@code Codetables: seeded (DD@2023-06-30; reader revision 1)}
     */
    @Schema(description = "The metadata store's codetables part (G-350)")
    public record StoreStatus(@Schema(description = "SEEDED, NOT_SEEDED (no part: re-seed with "
            + "corej.cache-seed.codetables-dir and corej.cache-seed.refresh=true; or a part a newer "
            + "build wrote, which this build does not read and leaves alone), OUTDATED (an "
            + "older reader wrote it: re-seed) or UNKNOWN (no store configured, or the configured "
            + "store file does not exist)", allowableValues =
    {
            "SEEDED", "NOT_SEEDED", "OUTDATED", "UNKNOWN"
        }) String codetables,
            @Schema(description = "the seeded editions, <ID>@<yyyy-MM-dd>") List<String> editions,
            @Schema(description = "the reader revision that wrote the part, 0 without one") int readerRevision,
            @Schema(description = "the human-readable status line") String line){

        /** No store configured: nothing can be told. */
        public static final StoreStatus UNKNOWN = new StoreStatus("UNKNOWN", List.of(), 0,
                "Codetables: unknown (no metadata store configured)");

        /** Null-safe canonicalisation of the components. */
        public StoreStatus
        {
            editions = editions == null ? List.of() : List.copyOf(editions);
        }


        /**
         * A store file is configured but does not exist (review REV-B L6): nothing can be told of
         * its codetables, and the line says why and what to do.
         *
         * @param aSeedingEnabled
         *            whether start-up seeding is on ({@code corej.cache-seed.enabled})
         */
        static StoreStatus missing(boolean aSeedingEnabled)
        {
            return new StoreStatus("UNKNOWN", List.of(), 0,
                    "Codetables: unknown (the configured metadata store file does not exist: "
                            + (aSeedingEnabled ? "check the start-up log for the seeding failure"
                                    : "set corej.cache-seed.enabled=true to seed it at start-up,"
                                            + " or provision the file")
                            + ")");
        }


        /**
         * This surface's remedy for a part that is not seeded or outdated (review REV-B M1, the
         * {@code storeFormatRemedy} precedent): the folder is read only by a start-up seed, which
         * runs only with {@code corej.cache-seed.enabled=true}, and into an existing store only
         * with {@code corej.cache-seed.refresh=true}.
         */
        static String reseedRemedy(boolean aSeedingEnabled)
        {
            return aSeedingEnabled
                    ? "re-seed with corej.cache-seed.codetables-dir and"
                            + " corej.cache-seed.refresh=true"
                    : "re-seed with corej.cache-seed.enabled=true, corej.cache-seed.codetables-dir"
                            + " and corej.cache-seed.refresh=true";
        }


        /**
         * The status of an open store's part.
         *
         * @param aSeedingEnabled
         *            whether start-up seeding is on: the remedy names
         *            {@code corej.cache-seed.enabled=true} when it is off
         */
        static StoreStatus of(StoredCodetables aCodetables, boolean aSeedingEnabled)
        {
            CodetableState state = aCodetables.state();
            if (!(aCodetables instanceof StoredCodetables.Seeded seeded))
            {
                // PLAN-engine-corpus-unowned-gaps UG-4 (U-12): a part a newer build wrote is not
                // "not seeded" — re-seeding is no remedy here; readerRevision is that part's, as
                // the field's description says
                java.util.OptionalInt newer = aCodetables.newerReaderRevision();
                if (newer.isPresent())
                {
                    return new StoreStatus(state.name(), List.of(), newer.getAsInt(),
                            "Codetables: written by a newer build (reader revision "
                                    + newer.getAsInt() + " > "
                                    + net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader.REVISION
                                    + "); this build does not read them and leaves them alone");
                }
                return new StoreStatus(state.name(), List.of(), 0,
                        "Codetables: not seeded: " + reseedRemedy(aSeedingEnabled));
            }
            List<String> editions = seeded.editions().stream().map(e -> e.id() + "@" + e.edition())
                    .toList();
            String listed = editions.isEmpty() ? "no editions" : String.join(", ", editions);
            String line = state == CodetableState.OUTDATED
                    ? "Codetables: outdated: " + reseedRemedy(aSeedingEnabled)
                    : "Codetables: seeded (" + listed + "; reader revision "
                            + seeded.readerRevision() + ")";
            return new StoreStatus(state.name(), editions, seeded.readerRevision(), line);
        }
    }


    /** Valid values for the run form's fields. */
    @Schema(description = "Valid values for the run form")
    public record RunOptions(@Schema(
            description = "Selectable rule packages, sorted by short name") List<PackageOption> packages,
            @Schema(description = "Define-XML version options") List<String> defineVersions,
            @Schema(description = "Declarable CDISC Library metadata products, as <group>/<product>") List<String> metadataProducts,
            @Schema(description = "Controlled-terminology package ids the metadata store the runs "
                    + "read holds, sorted - the values a run may name in 'ctPackages'; empty "
                    + "when no store is configured") List<String> ctPackages)
    {

        /** Null-safe canonicalisation of the components. */
        public RunOptions
        {
            packages = packages == null ? List.of() : List.copyOf(packages);
            defineVersions = defineVersions == null ? List.of() : List.copyOf(defineVersions);
            metadataProducts = metadataProducts == null ? List.of() : List.copyOf(metadataProducts);
            ctPackages = ctPackages == null ? List.of() : List.copyOf(ctPackages);
        }
    }


    /**
     * One selectable rule package.
     *
     * @param name
     *            the short name a run passes as {@code rulesPackages}, e.g.
     *            {@code cdisc-sdtmig-3-4} (the file is {@code rules-<name>.json})
     * @param family
     *            the rule family, e.g. {@code CDISC} — display only; it is part of {@code name}
     * @param standard
     *            the standard display name, e.g. {@code SDTMIG} — display only
     * @param version
     *            the version display form, e.g. {@code 3.4} — display only
     * @param ruleCount
     *            how many rules the package holds
     * @param standards
     *            the CDISC Library product ids the package declares (R6)
     */
    @Schema(description = "A selectable rule package")
    public record PackageOption(@Schema(
            description = "Short name to pass as rulesPackages, e.g. cdisc-sdtmig-3-4") String name,
            @Schema(description = "Rule family (display only)") String family,
            @Schema(description = "Standard display name (display only)") String standard,
            @Schema(description = "Version display form (display only)") String version,
            @Schema(description = "Number of rules in the package") int ruleCount,
            @Schema(description = "CDISC Library product ids this package declares") List<String> standards)
    {

        /** Null-safe canonicalisation of the components. */
        public PackageOption
        {
            standards = standards == null ? List.of() : List.copyOf(standards);
        }
    }


    /** Rule options (id + description) and use cases for one rule package. */
    @Schema(description = "Rules and use cases for one rule package")
    public record RuleOptions(@Schema(
            description = "CORE rules in the matching pack (id + description)") List<RuleOption> rules,
            @Schema(description = "Use_Case tokens defined by the pack") List<String> useCases)
    {

        public RuleOptions
        {
            rules = rules == null ? List.of() : List.copyOf(rules);
            useCases = useCases == null ? List.of() : List.copyOf(useCases);
        }
    }


    /** One selectable CORE rule: its id and human-readable description. */
    @Schema(description = "A CORE rule id and its description")
    public record RuleOption(@Schema(description = "CORE rule id") String id,
            @Schema(description = "Rule description (may be null)") String description)
    {
    }
}
