package net.cumba.corej.rest.config;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.cumba.cdisc.metadata.store.CodetableState;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.StoreFormatException;
import net.cumba.cdisc.metadata.store.StoredCodetables;
import net.cumba.cdisc.metadata.store.pickle.HttpArchivePickleSource;
import net.cumba.cdisc.metadata.store.pickle.LocalPickleSource;
import net.cumba.cdisc.metadata.store.pickle.PickleSource;
import net.cumba.cdisc.metadata.store.seed.CdiscLibraryAccess;
import net.cumba.cdisc.metadata.store.seed.PickleStoreSeeder;
import net.cumba.cdisc.metadata.store.seed.StoreErrata;
import net.cumba.cdisc.metadata.store.seed.StoreReferenceLists;
import net.cumba.cdisc.metadata.store.seed.StoreSeedOptions;
import net.cumba.cdisc.metadata.store.seed.StoreSeedReport;
import net.cumba.cdisc.metadata.store.seed.StoreSupplements;
import net.cumba.cdisc.metadata.store.seed.WebApiStoreSeeder;
import net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader;
import net.cumba.cdisc.metadata.store.standards.StoreCatalogue;
import net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory;
import net.cumba.datatable.metadatacache.MetadataCacheLocator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Seeds the unified CDISC metadata store at startup — from the Python engine's pickle metadata
 * ({@code PickleStoreSeeder}), or from the live CDISC Library API ({@code WebApiStoreSeeder},
 * opt-in via {@code corej.cache-seed.from-api}, needs an API key) — so a deployment has library
 * metadata available without any manual step.
 *
 * <p>
 * Opt-in via {@code corej.cache-seed.enabled}. There is deliberately <b>no HTTP endpoint</b>:
 * seeding performs outbound network I/O, writes to a server-side file and can take minutes.
 * Exposing that to callers would be a privileged operation needing its own authorisation story, so
 * every input is server-configured instead.
 * </p>
 *
 * <p>
 * Failures are logged and swallowed. A metadata store is an optimisation, not a precondition — a
 * network outage or an upstream layout change must not stop the service from starting. (A run
 * without a store skips the library-dependent rules, ruling R2.)
 * </p>
 *
 * <p>
 * ⭐ An existing target is skipped only when it OPENS at this build's store format. A store of an
 * older format (every deployment's store after a format bump — 3 → 4 with
 * PLAN-store-cdash-codelist-ids, 2 → 3 with PLAN-define-ct-evaluation before it) is re-seeded with
 * {@code refresh}, because the engine now REFUSES such a store and aborts every run on it (T1-10
 * a), and "target exists ⇒ skip" would have stranded a container volume on it forever (S11). ⚠ This
 * runs only with {@code corej.cache-seed.enabled=true} — the default is {@code false}, so a
 * deployment that provisions its store out of band must re-provision it itself (see
 * {@code application.yaml} and {@code docker-compose.yml}).
 * </p>
 *
 * <p>
 * ⭐ An existing store of this build's format is re-seeded too, without {@code refresh}, when it was
 * corrected under another errata register than this build's — or under none ({@link StoreErrata},
 * R-N19 N19-M1, ruling (b)): a register change reaches a store only through a seed, so without this
 * the build's corrections (the {@code sendct-2018-12-21} CSV quoting, {@code ct.1}) never reached a
 * deployment's store. Without {@code refresh} the existing store is the seed's baseline: its CT
 * packages are carried and corrected, its products re-acquired from the source. A re-seed that
 * cannot run or fails (the source unreachable, no API key) keeps the existing store, still
 * published, and warns that it stays on the old register — never a failed start. So does a re-seed
 * that would drop products while the seed reported warnings (a failed fetch among them: SL-Q3 (d),
 * owner 2026-11-13), so the next start retries; one that would drop products the source simply does
 * not offer (no seed warning) is published with a WARN naming them.
 * </p>
 *
 * <p>
 * ⭐ A seed never writes the target directly (RV-CLI-SEED M1): it seeds a staging copy beside it and
 * publishes it by one atomic move only when it yielded metadata (a product or a CT package; the
 * seed supplements alone are nothing); a seed that yielded nothing leaves the target as it was
 * (absent, or the existing store, still published) with a WARN. ⭐ A seed that drops products the
 * existing store held — neither seeded nor carried (a partial source, a CDISC Library fetch that
 * failed, or {@code refresh=true} ignoring the store's own), or one holding no product over a store
 * a NEWER build wrote, whose products this build cannot list — is published with a WARN naming them
 * and the remedy ({@code refresh=true} once the source offers them: a published loss is not
 * re-acquired at the next start). The service does what its administrator configured (SL-D1, owner
 * 2026-11-13). The one exception is the automatic stale-errata re-seed above, which nobody asked
 * for: when its loss comes with seed warnings (a failed fetch among them) it keeps the store on its
 * old register and the next start retries (SL-Q3 (d)). An OLDER build's store holds nothing this
 * build can serve and is re-seeded once (NS5: RV-SEEDFOLD-confirm MED-A). Onto a fresh deployment
 * (no store yet: nothing to lose) a partial seed is published, its warnings logged. ⚠ Unlike the
 * CLI and the data browser, a start-up seed does not check that another writer published the store
 * while it ran (SL-C14, a named gap). Concurrent starts on one store (replicas sharing a volume)
 * never sweep each other's staging files: each holds a lock beside its own for the whole seed, and
 * only a set whose lock is free is swept (RV-SEEDFIX M1; {@link #sweepStaleStaging}).
 * </p>
 *
 * <p>
 * ⭐ When the engine has no store configured (neither {@code CDISC_METADATA_STORE} nor
 * {@code cdisc.metadata.store}), the resolved target — the {@code target-store} property or the
 * application default — is also <b>published into {@code cdisc.metadata.store}</b> once the store
 * exists: the engine resolves the store through that property
 * ({@code StoreMetadataProviderFactory.resolveConfiguredFile}) and cannot know this service's
 * configuration itself. An explicitly configured environment/property is never overridden.
 * </p>
 *
 * <p>
 * ⚠⚠ That publication is <b>not</b> what makes an explicit {@code target-store} win (review finding
 * F2): the system property is the <em>lowest</em> tier of {@code resolveConfiguredFile}, below
 * {@code CDISC_METADATA_STORE}, and this method publishes nothing at all once anything else is
 * configured — which is exactly how a deployment could seed {@code target-store=B} here and then
 * validate against an ambient {@code CDISC_METADATA_STORE=A} forever, with no warning. What closes
 * that is {@code StudyValidationCheckRunner.configuredRunStore}, which hands the same
 * {@code target-store} to every run on {@code StudyValidationParams.metadataStore()} — the explicit
 * top tier. The two are additive: the publication still serves the readers that have no params of
 * their own (the product catalogue behind {@code /meta}) and the zero-configuration application
 * default, which has no other channel. Do not delete either.
 * </p>
 */
@Component
@ConditionalOnProperty(prefix = "corej.cache-seed", name = "enabled", havingValue = "true")
public class CacheSeedInitializer implements ApplicationRunner
{

    /**
     * This surface's remedy for an OLD-FORMAT metadata store (PLAN-define-ct-evaluation T1-10 m1;
     * review round 1, REST L1/L4): the engine's message is neutral, and what the operator can do
     * depends on whether start-up seeding is already on. With seeding OFF, switching it on is the
     * fix — an old-format store is rebuilt at start-up even without {@code refresh=true}. With
     * seeding ON, the start-up seed evidently did not replace the store, so the remedy is the
     * seeding failure in the start-up log, not the same switch again.
     */
    public static String storeFormatRemedy(StoreFormatException aProblem, boolean aSeedingEnabled)
    {
        if (aProblem.writtenByNewerBuild())
        {
            // Review round 2 (M-NEWER): a NEWER-build store is never replaced by start-up
            // seeding on its own - a downgrade is an explicit operator action.
            return " Upgrade this service, or set corej.cache-seed.refresh=true (with"
                    + " corej.cache-seed.enabled=true) for one start-up to replace it"
                    + " deliberately, then restart.";
        }
        if (aSeedingEnabled)
        {
            return " Start-up seeding is enabled (corej.cache-seed.enabled=true) but did not"
                    + " replace this store: check the start-up log for the seeding failure"
                    + " (corej.cache-seed.from-dir / from-api), or re-provision the store file,"
                    + " then restart.";
        }
        return " Set corej.cache-seed.enabled=true so the service re-seeds it at start-up (an"
                + " old-format store is rebuilt even without corej.cache-seed.refresh=true), or"
                + " re-provision the store file, then restart.";
    }

    private static final Logger LOG = LoggerFactory.getLogger(CacheSeedInitializer.class);

    /**
     * The suffix of the staging file beside the target, {@code <store>.<digits>.staging}: the
     * separator after the store's name keeps one store's sweep off another's whose name only
     * extends it ({@code cache5} and {@code cache51}; RV-SEEDFIX M1).
     */
    private static final String STAGING_SUFFIX = ".staging";

    /**
     * The suffix of the lock file a live seed holds beside its staging file for the whole seed
     * ({@code <staging>.lock}; RV-SEEDFIX M1): the sweep leaves every staging file whose lock is
     * held.
     */
    private static final String STAGING_LOCK_SUFFIX = ".lock";

    /**
     * What follows the target's name in the staging files: the staging file, the seeder's own
     * temporary file beside it ({@code <staging><digits>.seeding}) and its lock; group 1 is the
     * staging file's number.
     */
    private static final String STAGING_TAIL = "\\.(\\d+)\\.staging(?:\\d+\\.seeding|\\.lock)?";

    /**
     * How old a staging set's LOCK file must be before a later start may sweep the set, its lock
     * free (RV-SEEDFOLD-confirm L-a, L-d). Judged by the lock file, which each seed creates fresh
     * and never copies: on Windows the baseline copy keeps the store's own mtime (CopyFileEx), so
     * the staging file can look as old as the store while its seed is live. A free lock proves the
     * seed dead where the file system shares its locks; the hour is the margin for one that does
     * not (host-local locks: NFS {@code local_lock}, an SMB share with locking off), where a free
     * lock proves nothing about another host. ⚠ The trade-off: on such a share a seed on another
     * replica that takes longer than an hour can lose its staging files to a sweep (a seed takes
     * minutes).
     */
    private static final java.time.Duration LOCKED_STALE_AFTER = java.time.Duration.ofHours(1);

    /**
     * How old every file of a staging set WITHOUT a lock file must be before a later start may
     * sweep it (RV-SEEDFIX M1): a seed between creating its staging file and its lock (the staging
     * file is fresh then), or a leftover whose lock is gone. No seed runs this long.
     */
    private static final java.time.Duration UNLOCKED_STALE_AFTER = java.time.Duration.ofHours(24);

    private final CorejProperties.CacheSeed config;

    /**
     * @param aProperties
     *            the bound {@code corej.*} configuration.
     */
    public CacheSeedInitializer(CorejProperties aProperties)
    {
        config = aProperties.getCacheSeed();
    }


    @Override
    public void run(ApplicationArguments aArgs)
    {
        // Everything, including target resolution, sits inside the try: Path.of on a malformed
        // target-store throws InvalidPathException, and no default tier (an application that did
        // not map cdisc.metadata.store.default) leaves nothing to seed. Both are unchecked and
        // would otherwise escape run() and abort context startup —
        // exactly what this class promises cannot happen.
        Path target = null;
        String staleErrata = null;
        // PLAN-feature-store-iso3166-countries LOW-3: the shipped reference lists re-seed a store
        // the way the errata register does
        String staleLists = null;
        try
        {
            if (config.isFromApi() && config.getFromDir() != null && !config.getFromDir().isBlank())
            {
                LOG.warn("corej.cache-seed.from-api and corej.cache-seed.from-dir are mutually "
                        + "exclusive; skipping metadata store seeding");
                return;
            }
            target = resolveTargetStore();
            boolean refresh = config.isRefresh();
            if (!refresh && Files.isRegularFile(target))
            {
                StoreFormatException oldFormat = oldFormatOf(target);
                if (oldFormat == null)
                {
                    staleErrata = staleErrataOf(target);
                    staleLists = staleReferenceListsOf(target, staleErrata != null);
                    if (staleErrata == null && staleLists == null)
                    {
                        LOG.info(
                                "Metadata store at {} already exists; skipping seeding "
                                        + "(set corej.cache-seed.refresh=true to rebuild it)",
                                target);
                        warnIfCodetablesNotSeeded(target);
                        publishDefaultIfUnconfigured(target);
                        return;
                    }
                    if (staleErrata != null)
                    {
                        LOG.info("Metadata store at {} was corrected under errata register {},"
                                + " this build's is {}: re-seeding it (its CT packages are carried"
                                + " and corrected) so the build's corrections apply", target,
                                staleErrata, StoreErrata.shippedDigest());
                    }
                    if (staleLists != null)
                    {
                        LOG.info(
                                "Metadata store at {} holds reference lists {}, this build's are"
                                        + " {}: re-seeding it so the build's reference lists apply",
                                target, staleLists, StoreReferenceLists.shippedDigest());
                    }
                }
                else if (oldFormat.writtenByNewerBuild())
                {
                    // Review round 2 (M-NEWER a): a store written by a NEWER build is not
                    // re-seeded on its own - that would silently downgrade it. Loud, and left
                    // alone - but still PUBLISHED (review round 3, M1): a zero-configuration
                    // deployment finds its store through this publication, and without it
                    // every run silently degraded (R2) and /meta answered an empty list instead
                    // of the T1-10 (a) abort / 503 that name this same remedy.
                    publishDefaultIfUnconfigured(target);
                    LOG.error(
                            "Metadata store at {} is format {} and this build reads format {}:"
                                    + " it was written by a NEWER build, so start-up seeding"
                                    + " leaves it alone.{}",
                            target, oldFormat.foundVersion(), oldFormat.knownVersion(),
                            storeFormatRemedy(oldFormat, true));
                    return;
                }
                else
                {
                    LOG.warn(
                            "Metadata store at {} is format {} and this build reads format {};"
                                    + " the engine refuses it, so it is re-seeded in full now",
                            target, oldFormat.foundVersion(), oldFormat.knownVersion());
                    refresh = true;
                }
            }
            LOG.info("Seeding metadata store at {} …", target);
            // G-350 (ENG-D21): a configured codetables folder rebuilds the store's codetables
            // part; without one the existing part is carried forward (refresh drops it).
            StoreSeedOptions options = StoreSeedOptions.of(target).withRefresh(refresh)
                    .withFetchedAt(Instant.now().toString()).withCodetablesDir(codetablesDir());
            StoreSeedReport report;
            if (config.isFromApi())
            {
                // every request goes to the Library: no response cache, so CDISC_API_CACHE is
                // read by no seed (PLAN-feature-seed-from-cdisc-api SC-Q7); a non-https
                // CDISC_API_URL is refused by the seed, caught below like any seed failure
                CdiscLibraryAccess access = CdiscLibraryAccess.openIfConfigured().orElse(null);
                if (access == null)
                {
                    LOG.warn("corej.cache-seed.from-api needs a CDISC Library API key "
                            + "(CDISC_API_KEY / cdisc.library.api.key); skipping metadata store "
                            + "seeding — configure a key, or seed from pickles instead");
                    keepStaleStore(target, staleErrata, staleLists, "no CDISC Library API key");
                    return;
                }
                report = seedStaged(new WebApiStoreSeeder(access)::seed, options,
                        staleErrata != null || staleLists != null);
            }
            else
            {
                try (PickleSource source = buildSource())
                {
                    report = seedStaged(new PickleStoreSeeder(source)::seed, options,
                            staleErrata != null || staleLists != null);
                }
            }
            if (report == null)
            {
                // Not published (logged): the existing store, if any, stays and serves.
                if (staleErrata != null || staleLists != null)
                {
                    keepStaleStore(target, staleErrata, staleLists, "the seed was not published");
                }
                else
                {
                    publishDefaultIfUnconfigured(target);
                }
                return;
            }
            publishDefaultIfUnconfigured(target);
        }
        catch (IOException | RuntimeException e)
        {
            // Never fail startup: the store is an optimisation, not a precondition. Catching both
            // the declared IOException and any unchecked failure covers every way seeding can go
            // wrong (unreachable host, malformed archive, unwritable target) without swallowing
            // Errors. Same idiom as the CLI's seedCache.
            if (target != null && (staleErrata != null || staleLists != null))
            {
                keepStaleStore(target, staleErrata, staleLists, String.valueOf(e.getMessage()));
            }
            else
            {
                LOG.warn("Metadata store seeding failed ({}); continuing without it",
                        e.getMessage(), e);
            }
        }
    }

    /** One store seeder's {@code seed}, as a shape {@link #seedStaged} can drive. */
    @FunctionalInterface
    private interface StoreSeeding
    {

        StoreSeedReport seed(StoreSeedOptions aOptions) throws IOException;
    }

    /**
     * Seeds a <b>staging</b> copy of the target beside it and publishes it by one atomic move only
     * when the seed yielded metadata (RV-CLI-SEED M1). Seeding the target directly wrote a
     * supplement-only store from an empty source (which then blocked every later start's seed,
     * "already exists") and let {@code refresh=true} replace a filled store with an empty one. A
     * seed that drops products the existing store held ({@link #productsNoLongerHeld}) is published
     * with a WARN naming them (SL-Q3 (d), owner 2026-11-13: the service does what its administrator
     * configured), except on the automatic stale-errata re-seed when the seed reported warnings (a
     * failed fetch among them): that one is not published, so the caller keeps the store on its old
     * register and the next start retries. The staging file is locked for the whole seed
     * (RV-SEEDFIX M1). The report's lines are logged naming the target, never the staging file.
     *
     * @param aAutomaticReseed
     *            whether this is the automatic stale-errata re-seed (nobody asked for it), not a
     *            seed the configuration asked for ({@code refresh=true}, no store, an older
     *            build's)
     * @return the report when the seed was published, {@code null} when it was not (logged: a seed
     *         that yielded nothing, or the automatic re-seed's loss with seed warnings)
     */
    private static @Nullable StoreSeedReport seedStaged(StoreSeeding aSeeding,
            StoreSeedOptions aOptions, boolean aAutomaticReseed)
        throws IOException
    {
        Path target = aOptions.target().toAbsolutePath();
        Path dir = target.getParent();
        if (dir == null)
        {
            throw new IOException("the store file has no directory: " + target);
        }
        Files.createDirectories(dir);
        sweepStaleStaging(target);
        try (StagingLock lock = StagingLock.create(target))
        {
            Path staging = lock.staging();
            try
            {
                return seedLocked(aSeeding, aOptions, staging, target, aAutomaticReseed);
            }
            finally
            {
                deleteQuietly(staging);
            }
        }
    }


    /** {@link #seedStaged} under the staging file's lock. */
    private static @Nullable StoreSeedReport seedLocked(StoreSeeding aSeeding,
            StoreSeedOptions aOptions, Path aStaging, Path aTarget, boolean aAutomaticReseed)
        throws IOException
    {
        HeldProducts baseline = HeldProducts.NONE;
        if (Files.isRegularFile(aTarget))
        {
            Files.copy(aTarget, aStaging, StandardCopyOption.REPLACE_EXISTING);
            baseline = heldProducts(aTarget);
        }
        else
        {
            // the seeder must see an ABSENT baseline, not an empty file it would warn about
            Files.delete(aStaging);
        }
        StoreSeedReport report;
        try
        {
            report = aSeeding.seed(new StoreSeedOptions(aStaging, aOptions.refresh(),
                    aOptions.fetchedAt(), aOptions.provenanceOverride(), aOptions.codetablesDir()));
        }
        catch (IOException | RuntimeException e)
        {
            String message = e.getMessage();
            String named = message == null ? null : naming(message, aStaging, aTarget);
            if (named == null || named.equals(message))
            {
                throw e;
            }
            throw new IOException(named, e);
        }
        int products = report.productsSeeded() + report.productsCarried();
        boolean nothing = products + report.ctPackagesFetched() + report.ctPackagesCarried() == 0;
        @Nullable
        NoLongerHeld loss = nothing ? null : productsNoLongerHeld(report, baseline, aStaging);
        // SL-Q3 (d): only the automatic re-seed's loss that comes with seed warnings is kept.
        boolean kept = loss != null && aAutomaticReseed && !report.warnings().isEmpty();
        String verb = nothing || kept ? "not written" : "seeded";
        LOG.info("Metadata store {}: {}", verb, naming(report.summary(), aStaging, aTarget));
        report.ctPackagesMissed().forEach(m -> LOG.warn("  store seed, missing: {}", m));
        report.warnings().forEach(w -> LOG.warn("  store seed: {}", naming(w, aStaging, aTarget)));
        // The summary only counts stale errata; their ids and reasons are the details.
        report.details()
                .forEach(d -> LOG.info("  store seed, detail: {}", naming(d, aStaging, aTarget)));
        // G-350 V1 at seed time: what the codetables part now holds, or why it is not seeded.
        report.codetableLines()
                .forEach(l -> LOG.info("  store seed, {}", naming(l, aStaging, aTarget)));
        if (nothing)
        {
            LOG.warn("Metadata store seeding yielded no metadata, so {} is unchanged: check"
                    + " corej.cache-seed.from-dir (or the pickle archive: repo-uri, ref,"
                    + " repo-path; or from-api)", aTarget);
            return null;
        }
        if (kept && loss != null)
        {
            LOG.warn("Metadata store at {}: the re-seed under this build's errata register would"
                    + " drop {} of the {} the store holds, {}, while the seed reported {} (a failed"
                    + " fetch among them, see above); not published, retried at the next start.",
                    aTarget, NoLongerHeld.count(loss.dropped().size(), "product"), loss.held(),
                    loss.dropped(), NoLongerHeld.count(report.warnings().size(), "warning"));
            return null;
        }
        moveAtomically(aStaging, aTarget);
        if (loss != null)
        {
            LOG.warn("{}", loss.publishedWarning(aTarget, aOptions.refresh()));
        }
        return report;
    }

    /**
     * The products a published seed no longer holds (SL-C9): the dropped keys, or, over a NEWER
     * build's store whose products cannot be listed, its format version.
     *
     * @param held
     *            how many products the existing store held (0 for a NEWER build's store)
     * @param dropped
     *            the dropped product keys, sorted; empty for a NEWER build's store
     * @param newerFormat
     *            the NEWER build's store format; empty otherwise
     */
    record NoLongerHeld(int held, List<String> dropped, OptionalInt newerFormat)
    {

        NoLongerHeld
        {
            dropped = List.copyOf(dropped);
        }


        /**
         * The WARN a published loss logs: what is gone, why, and how to get it back (review
         * RV-O21-M L7: the remedy differs by route).
         *
         * @param aTarget
         *            the store
         * @param aRefresh
         *            whether {@code corej.cache-seed.refresh=true} (or an older build's store) made
         *            the seed ignore the store's own products; otherwise this is the automatic
         *            errata re-seed, published because it reported no warning
         */
        String publishedWarning(Path aTarget, boolean aRefresh)
        {
            if (newerFormat.isPresent())
            {
                return "Metadata store at " + aTarget + " published over a format "
                        + newerFormat.getAsInt() + " store whose products this build cannot list:"
                        + " corej.cache-seed.refresh=true replaced it with a seed holding no"
                        + " product.";
            }
            String head = "Metadata store at " + aTarget + " published without "
                    + count(dropped.size(), "product") + " of the " + held + " the old store held: "
                    + dropped;
            return aRefresh
                    ? head + ". corej.cache-seed.refresh=true ignores the store's own products, and"
                            + " the source does not offer these (or their fetch failed). To get"
                            + " them back, configure a source that offers them and restart with"
                            + " corej.cache-seed.refresh=true."
                    : head + ". The source does not offer them, and the store's own could not be"
                            + " carried (another errata register). They are not re-acquired at the"
                            + " next start: restart with corej.cache-seed.refresh=true once the"
                            + " source offers them.";
        }


        /** {@code aCount} with {@code aNoun}, plural unless 1. */
        static String count(int aCount, String aNoun)
        {
            return aCount + " " + aNoun + (aCount == 1 ? "" : "s");
        }
    }


    /**
     * The products an existing store holds, as the seed report counts them: the seed supplements
     * aside (they complete a store, they are not one).
     *
     * @param keys
     *            the held product keys, sorted; empty for a store written by a newer build
     * @param newerFormat
     *            the store's format version when a NEWER build wrote it: its products cannot be
     *            listed, so it counts as holding some (RV-SEEDFIX L1); empty for this build's
     *            format, an older one, or no store (RV-SEEDFOLD-confirm L-f: an explicit signal,
     *            never a sentinel version)
     */
    record HeldProducts(Set<String> keys, OptionalInt newerFormat)
    {

        /**
         * No store, an OLDER build's store, or one that does not open (unreadable): nothing this
         * build could serve.
         */
        static final HeldProducts NONE = new HeldProducts(Set.of(), OptionalInt.empty());

        HeldProducts
        {
            keys = Set.copyOf(new TreeSet<>(keys));
        }
    }

    /**
     * The products the existing store holds ({@link HeldProducts}). A store written by a NEWER
     * build holds products this build cannot list (RV-SEEDFIX L1); an OLDER build's store holds
     * nothing this build can serve (the engine refuses it and the seed re-acquires it in full: NS5,
     * "re-seeded once", RV-SEEDFOLD-confirm MED-A), nor does a store that does not open otherwise
     * (unreadable, not a store).
     */
    private static HeldProducts heldProducts(Path aStore)
    {
        try
        {
            return new HeldProducts(productKeys(aStore), OptionalInt.empty());
        }
        catch (StoreFormatException e)
        {
            return e.writtenByNewerBuild()
                    ? new HeldProducts(Set.of(), OptionalInt.of(e.foundVersion()))
                    : HeldProducts.NONE;
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Metadata store at {} did not open to count its products", aStore, e);
            return HeldProducts.NONE;
        }
    }


    /**
     * The product keys a store holds, by the store's own catalogue: the seed supplements aside. ⚠ A
     * full load of the store: the store module has no manifest-only read (RV-SEEDFIX L3).
     */
    private static Set<String> productKeys(Path aStore) throws IOException
    {
        Set<String> supplements = StoreSupplements.shippedKeys();
        try (MetadataStore opened = MetadataStore.open(aStore))
        {
            return new StoreCatalogue(opened).heldProducts().stream()
                    .filter(key -> !supplements.contains(key))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }


    /**
     * The products a seed would no longer hold ({@link NoLongerHeld}), or {@code null} when it
     * keeps them all: a product the store holds that is neither seeded nor carried (RV-CLI-SEED M1:
     * every one; RV-SEEDFIX M2: any one), or a seed holding no product over a store a NEWER build
     * wrote, whose products this build cannot list (RV-SEEDFIX L1, reachable only under
     * {@code refresh=true}). No existing store, or an older build's: nothing to lose.
     *
     * @throws IOException
     *             the staged store did not open
     */
    static @Nullable NoLongerHeld productsNoLongerHeld(StoreSeedReport aReport,
            HeldProducts aBaseline, Path aStaged)
        throws IOException
    {
        int staged = aReport.productsSeeded() + aReport.productsCarried();
        if (aBaseline.newerFormat().isPresent())
        {
            return staged > 0 ? null : new NoLongerHeld(0, List.of(), aBaseline.newerFormat());
        }
        if (aBaseline.keys().isEmpty())
        {
            return null;
        }
        Set<String> dropped = new TreeSet<>(aBaseline.keys());
        if (staged > 0)
        {
            dropped.removeAll(productKeys(aStaged));
        }
        return dropped.isEmpty() ? null
                : new NoLongerHeld(aBaseline.keys().size(), List.copyOf(dropped),
                        OptionalInt.empty());
    }


    /**
     * {@code aText} with the staging file's path replaced by the target's where it is the whole
     * path: the seeder's own temporary file {@code <staging>NNN.seeding} keeps its name.
     */
    private static String naming(String aText, Path aStaging, Path aTarget)
    {
        return aText.replaceAll(Pattern.quote(aStaging.toString()) + "(?![\\w.-])",
                Matcher.quoteReplacement(aTarget.toString()));
    }


    /**
     * Removes the staging files an earlier start left beside {@code aTarget} (killed mid-seed, so
     * its {@code finally} never ran). Only this class's names for this target match
     * ({@code <store>.<digits>.staging}, its {@code .seeding} temporary and its lock), judged as a
     * SET per staging number ({@link #staleSet}): a live seed holds its lock, and a concurrent one
     * (a second replica on a shared volume, a CLI seed of the same store) must never lose its
     * baseline (RV-SEEDFIX M1). The lock file goes last.
     */
    private static void sweepStaleStaging(Path aTarget)
    {
        Path dir = aTarget.getParent();
        if (dir == null)
        {
            return;
        }
        String name = aTarget.getFileName().toString();
        Pattern ours = Pattern.compile(Pattern.quote(name) + STAGING_TAIL);
        List<Path> siblings;
        try (var listing = Files.list(dir))
        {
            siblings = listing.toList();
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Stale staging files beside {} not swept", aTarget, e);
            return;
        }
        Map<String, List<Path>> sets = new TreeMap<>();
        for (Path sibling : siblings)
        {
            Matcher match = ours.matcher(sibling.getFileName().toString());
            if (match.matches())
            {
                sets.computeIfAbsent(match.group(1), _ -> new java.util.ArrayList<>()).add(sibling);
            }
        }
        Instant now = Instant.now();
        sets.forEach((number, files) ->
        {
            Path lock = dir.resolve(name + "." + number + STAGING_SUFFIX + STAGING_LOCK_SUFFIX);
            if (staleSet(lock, files, now))
            {
                files.stream().filter(file -> !file.equals(lock))
                        .forEach(CacheSeedInitializer::deleteQuietly);
                deleteQuietly(lock);
            }
        });
    }


    /**
     * Whether a staging set may be swept. With a lock file: when the lock is free and the LOCK file
     * is {@link #LOCKED_STALE_AFTER an hour} old, however young or old the staging file
     * (RV-SEEDFOLD-confirm L-a, L-d). Without one: when every file of the set is
     * {@link #UNLOCKED_STALE_AFTER a day} old. A file whose age cannot be read is young.
     */
    private static boolean staleSet(Path aLock, List<Path> aFiles, Instant aNow)
    {
        if (Files.exists(aLock, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        {
            return olderThan(aLock, aNow.minus(LOCKED_STALE_AFTER)) && !StagingLock.isHeld(aLock);
        }
        Instant before = aNow.minus(UNLOCKED_STALE_AFTER);
        return aFiles.stream().allMatch(file -> olderThan(file, before));
    }


    /** Whether {@code aFile} was last modified before {@code aTime}; unknown: not. */
    private static boolean olderThan(Path aFile, Instant aTime)
    {
        try
        {
            return Files.getLastModifiedTime(aFile).toInstant().isBefore(aTime);
        }
        catch (IOException | RuntimeException _)
        {
            return false;
        }
    }

    /**
     * The lock a live seed holds on {@code <staging>.lock} for the whole seed (RV-SEEDFIX M1), so a
     * concurrent start's sweep leaves its staging files alone. A file of its own, not the staging
     * file: the baseline copy and the seeder's atomic write REPLACE the staging file (a lock does
     * not follow the name), and on Windows a locked file can be neither read through another handle
     * (the seeder's) nor moved (the publication). Where the lock cannot be taken (a file system
     * without locks) the seed goes on unlocked, with a warning: still correct, only unprotected
     * against a concurrent sweep, which then judges the set by its lock file's age
     * ({@link #LOCKED_STALE_AFTER}); a lock file that cannot be probed counts as held.
     */
    private static final class StagingLock implements AutoCloseable
    {

        /**
         * The lock files this JVM holds (RV-SEEDFOLD-confirm L-b), consulted before any probe: on
         * POSIX, closing a probe's channel on a file releases EVERY lock this JVM holds on it, so a
         * sweep in this JVM must never probe a lock of this JVM's own.
         */
        private static final Set<Path> HELD = java.util.concurrent.ConcurrentHashMap.newKeySet();

        private final Path staging;

        private final Path file;

        private final java.nio.channels.FileChannel channel;

        private StagingLock(Path aStaging, Path aFile, java.nio.channels.FileChannel aChannel)
        {
            staging = aStaging;
            file = aFile;
            channel = aChannel;
        }


        /** The staging file this lock guards. */
        Path staging()
        {
            return staging;
        }


        /**
         * Creates the staging file beside {@code aTarget} ({@code <store>.<digits>.staging}), then
         * creates and locks its {@code <staging>.lock}.
         */
        static StagingLock create(Path aTarget) throws IOException
        {
            Path staging = Files.createTempFile(aTarget.toAbsolutePath().getParent(),
                    aTarget.getFileName() + ".", STAGING_SUFFIX);
            try
            {
                return hold(staging);
            }
            catch (IOException | RuntimeException e)
            {
                deleteQuietly(staging);
                throw e;
            }
        }


        /**
         * Creates {@code <aStaging>.lock}, records it as held by this JVM and locks it, blocking:
         * the file is fresh and uniquely named, so only a passing probe can hold it, and only for
         * an instant (RV-SEEDFOLD-confirm L-e). A lock that cannot be taken is a warning, not a
         * failure.
         */
        private static StagingLock hold(Path aStaging) throws IOException
        {
            Path file = aStaging.resolveSibling(aStaging.getFileName() + STAGING_LOCK_SUFFIX);
            java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(file,
                    java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE);
            HELD.add(key(file));
            try
            {
                channel.lock();
            }
            catch (IOException | RuntimeException e)
            {
                LOG.warn("{} could not be locked, so this seed is not protected against a"
                        + " concurrent start's sweep: {}", file, e.getMessage());
            }
            return new StagingLock(aStaging, file, channel);
        }


        /** The key of {@code aLock} in {@link #HELD}. */
        private static Path key(Path aLock)
        {
            return aLock.toAbsolutePath().normalize();
        }


        /**
         * Whether a seed holds {@code aLock}: this JVM's own ({@link #HELD}, never probed), or its
         * lock cannot be taken. An absent file is not held; a file that cannot be probed counts as
         * held (left, never swept).
         */
        static boolean isHeld(Path aLock)
        {
            if (HELD.contains(key(aLock)))
            {
                return true;
            }
            try (java.nio.channels.FileChannel probe = java.nio.channels.FileChannel.open(aLock,
                    java.nio.file.StandardOpenOption.WRITE);
                    java.nio.channels.FileLock taken = probe.tryLock())
            {
                return taken == null;
            }
            catch (java.nio.file.NoSuchFileException _)
            {
                return false;
            }
            catch (IOException | RuntimeException _)
            {
                // OverlappingFileLockException: this JVM holds it; anything else: cannot tell
                return true;
            }
        }


        /**
         * Releases the lock (closing the channel), then removes the file, then forgets it as held
         * (last: a sweep in this JVM never probes it while it exists).
         */
        @Override
        public void close()
        {
            try
            {
                channel.close();
            }
            catch (IOException e)
            {
                LOG.warn("{} could not be closed: {}", file, e.getMessage());
            }
            deleteQuietly(file);
            HELD.remove(key(file));
        }
    }

    /** Deletes a file of this class's making; a failure is logged, never thrown. */
    private static void deleteQuietly(Path aFile)
    {
        try
        {
            Files.deleteIfExists(aFile);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("{} could not be removed: {}", aFile, e.getMessage());
        }
    }


    /** Replaces the target with the staged store: atomically where the file system can. */
    private static void moveAtomically(Path aStaging, Path aTarget) throws IOException
    {
        try
        {
            Files.move(aStaging, aTarget, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        }
        catch (AtomicMoveNotSupportedException _)
        {
            Files.move(aStaging, aTarget, StandardCopyOption.REPLACE_EXISTING);
        }
    }


    /**
     * PLAN-feature-store-iso3166-countries LOW-3 / MED-B: the reference-lists digest the existing
     * store records when its lists are not this build's ({@link StoreReferenceLists#isCurrent};
     * {@code "none"} when it records none or an older build dropped the part), else {@code null} —
     * also for a part a NEWER build wrote (a WARN names its revision; never re-seeded for the lists
     * alone) and when the store does not open.
     *
     * @param aTarget
     *            the existing store
     * @param aErrataReseeds
     *            whether a stale errata register re-seeds the store anyway: that re-seed replaces a
     *            newer build's lists, so the WARN says so instead of "not re-seeding them"
     *            (RV-P56T2 LOW-2)
     * @return the recorded digest of stale lists, or {@code null}
     */
    static @Nullable String staleReferenceListsOf(Path aTarget, boolean aErrataReseeds)
    {
        try (MetadataStore opened = MetadataStore.open(aTarget))
        {
            if (StoreReferenceLists.writtenByNewerBuild(opened))
            {
                // CL-P56 MED-B: an older service never re-seeds a newer build's lists, or two
                // builds sharing the store would re-seed it at every start
                LOG.warn(
                        "Metadata store at {}: the metadata store's reference lists were written"
                                + " by a newer build (revision {}); {}",
                        aTarget, opened.referenceLists().revision(),
                        aErrataReseeds
                                ? "the errata re-seed below replaces them with this build's once"
                                        + " it is published"
                                : "not re-seeding them");
                return null;
            }
            if (StoreReferenceLists.isCurrent(opened))
            {
                return null;
            }
            String recorded = StoreReferenceLists.recordedDigest(opened);
            return recorded == null ? "none" : recorded;
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Metadata store at {} did not open for the reference-lists check", aTarget,
                    e);
            return null;
        }
    }


    /**
     * The errata register the existing store records when it is not this build's
     * ({@link StoreErrata}; {@code "none"} when it records none), else {@code null} — also when the
     * store does not open, which keeps today's disposition (left to the run's refusal).
     */
    static @Nullable String staleErrataOf(Path aTarget)
    {
        try (MetadataStore opened = MetadataStore.open(aTarget))
        {
            String recorded = StoreErrata.recordedDigest(opened);
            return StoreErrata.shippedDigest().equals(recorded) ? null
                    : recorded == null ? "none" : recorded;
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Metadata store at {} did not open for the errata check", aTarget, e);
            return null;
        }
    }


    /**
     * R-N19 N19-M1: a re-seed for this build's errata register did not run or failed. The existing
     * store is kept and still published; the warning names the register it stays on.
     */
    private static void keepStaleStore(Path aTarget, @Nullable String aStaleErrata,
            @Nullable String aStaleLists, String aWhy)
    {
        if (aStaleErrata == null && aStaleLists == null)
        {
            return;
        }
        if (aStaleErrata != null)
        {
            LOG.warn("Metadata store at {} keeps errata register {}: re-seeding it under this"
                    + " build's register {} did not succeed ({}), so the build's corrections are"
                    + " missing from it until a seed does; the existing store serves as it is",
                    aTarget, aStaleErrata, StoreErrata.shippedDigest(), aWhy);
        }
        if (aStaleLists != null)
        {
            LOG.warn("Metadata store at {} keeps reference lists {}: re-seeding it with this"
                    + " build's {} did not succeed ({}), so rules reading them are SKIPPED until a"
                    + " seed does; the existing store serves as it is", aTarget, aStaleLists,
                    StoreReferenceLists.shippedDigest(), aWhy);
        }
        publishDefaultIfUnconfigured(aTarget);
    }


    /** The configured codetables folder (G-350), or {@code null} when none is configured. */
    private @Nullable Path codetablesDir()
    {
        String dir = config.getCodetablesDir();
        return dir == null || dir.isBlank() ? null : Path.of(dir).toAbsolutePath();
    }


    /**
     * G-350 (V2 for this surface): a codetables folder is configured but the existing store is left
     * alone (no {@code refresh}), so the folder is not read on this start. Start-up says so, and
     * names {@code refresh=true}, when the folder would change the store's part: the part is not
     * seeded or outdated, or the folder's recognised files (name and SHA-256, read by the store's
     * own {@link CodetableFolderReader}) differ from the files the part was seeded from (review
     * REV-B M2 — the same folder PATH with added, removed or replaced files). A folder in step with
     * the part, or a folder without a recognised file over a part that is not seeded, says only
     * what is the case. A store that does not open is left to the run's own refusal.
     */
    private void warnIfCodetablesNotSeeded(Path aTarget)
    {
        Path folder = codetablesDir();
        if (folder == null)
        {
            return;
        }
        StoredCodetables part;
        try (MetadataStore opened = MetadataStore.open(aTarget))
        {
            part = opened.codetables();
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Metadata store at {} did not open for the codetables check", aTarget, e);
            return;
        }
        Map<String, String> folderFiles;
        try
        {
            folderFiles = recognisedFiles(folder);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.warn("corej.cache-seed.codetables-dir names {}, which cannot be read ({}); the"
                    + " folder is not read on this start, and a seed from it would fail the same"
                    + " way", folder, e.getMessage());
            return;
        }
        CodetableState state = part.state();
        Map<String, String> seededFrom = sourcesOf(part);
        if (state == CodetableState.SEEDED && folderFiles.equals(seededFrom))
        {
            return;
        }
        OptionalInt newer = state == CodetableState.NOT_SEEDED
                ? CodetableFolderReader.newerReaderRevision(aTarget)
                : OptionalInt.empty();
        if (newer.isPresent())
        {
            // Review REV-C L-1: this build reads a part a NEWER reader wrote as not seeded, and
            // refresh=true would replace it - so no refresh advice, only what is the case.
            LOG.warn("corej.cache-seed.codetables-dir names {} but the codetables of the metadata"
                    + " store at {} were written by a newer build (reader revision {} > {}), which"
                    + " this service cannot read: the store's codetables come from that newer build;"
                    + " the folder is not read on this start and start-up seeding leaves them"
                    + " alone", folder, aTarget, newer.getAsInt(), CodetableFolderReader.REVISION);
            return;
        }
        if (state == CodetableState.NOT_SEEDED && folderFiles.isEmpty())
        {
            LOG.warn("corej.cache-seed.codetables-dir names {} but it holds no codetable file this"
                    + " build recognises (<ID>_Codetable_Mapping_<yyyy-MM-dd>.xlsx), and the"
                    + " metadata store at {} holds none either", folder, aTarget);
            return;
        }
        if (state != CodetableState.SEEDED)
        {
            LOG.warn("corej.cache-seed.codetables-dir names {} but the metadata store at {}"
                    + " holds codetables in state {}; the folder is not read on this start: set"
                    + " corej.cache-seed.refresh=true for one start-up to seed them from the"
                    + " folder", folder, aTarget, state);
            return;
        }
        LOG.warn("corej.cache-seed.codetables-dir names {}, whose codetable files differ from the"
                + " ones the metadata store at {} was seeded from (folder: {}; store: {}); the"
                + " folder is not read on this start: set corej.cache-seed.refresh=true for one"
                + " start-up to re-seed from it", folder, aTarget, folderFiles.keySet(),
                seededFrom.keySet());
    }


    /**
     * The folder's codetable files as the store's reader recognises them: file name to lower-case
     * SHA-256 hex, read by {@link CodetableFolderReader#read} itself so the recognition (name
     * pattern, known ids, one file per edition) cannot drift from what a seed would record.
     */
    static Map<String, String> recognisedFiles(Path aFolder) throws IOException
    {
        return sourcesOf(CodetableFolderReader.read(aFolder).codetables());
    }


    /** The files a part was seeded from (file name to SHA-256); empty without a part. */
    static Map<String, String> sourcesOf(StoredCodetables aPart)
    {
        Map<String, String> files = new TreeMap<>();
        if (aPart instanceof StoredCodetables.Seeded seeded)
        {
            seeded.sources().forEach(src -> files.put(src.file(), src.sha256()));
        }
        return files;
    }


    /**
     * The typed old-format refusal for an existing target, or {@code null} when it opens — or fails
     * for any OTHER reason, which keeps today's disposition (an existing file is left alone;
     * {@code refresh=true} replaces it).
     */
    private static @Nullable StoreFormatException oldFormatOf(Path aTarget)
    {
        try (MetadataStore opened = MetadataStore.open(aTarget))
        {
            LOG.debug("Metadata store at {} opens at format {}", aTarget,
                    opened.manifest().formatVersion());
            return null;
        }
        catch (StoreFormatException e)
        {
            return e;
        }
        catch (IOException | RuntimeException e)
        {
            return null;
        }
    }


    private PickleSource buildSource()
    {
        String fromDir = config.getFromDir();
        if (fromDir != null && !fromDir.isBlank())
        {
            return new LocalPickleSource(Path.of(fromDir));
        }
        return new HttpArchivePickleSource(
                orDefault(config.getRepoUri(), HttpArchivePickleSource.DEFAULT_REPO_URI),
                blankToNull(config.getRef()),
                orDefault(config.getRepoPath(), HttpArchivePickleSource.DEFAULT_REPO_PATH),
                blankToNull(config.getArchiveUrlTemplate()), null);
    }


    /**
     * The store file to seed: the explicit {@code target-store} property, else the engine's own
     * configuration ({@code CDISC_METADATA_STORE} before {@code cdisc.metadata.store} — the same
     * order the engine reads), else the application default: the store's default tier
     * ({@code cdisc.metadata.store.default}, which {@code CorejRestApplication.main} maps onto
     * {@code ~/.cumbaDataBrowser/metadata-cache.zip}). Unlike a read, the target need not exist —
     * seeding is what creates it. With none of them there is nothing to seed: an
     * {@link IllegalStateException} naming them, which {@link #run} logs.
     */
    private Path resolveTargetStore()
    {
        String configured = config.getTargetStore();
        if (configured != null && !configured.isBlank())
        {
            return Path.of(configured).toAbsolutePath();
        }
        Path fromEnvironment = MetadataCacheLocator.configuredStore();
        if (fromEnvironment != null)
        {
            return fromEnvironment.toAbsolutePath();
        }
        return MetadataCacheLocator.configuredDefaultStore().map(Path::toAbsolutePath)
                .orElseThrow(() -> new IllegalStateException(
                        "no metadata store to seed: set corej.cache-seed.target-store, "
                                + MetadataCacheLocator.ENV_METADATA_STORE + ", "
                                + MetadataCacheLocator.SP_METADATA_STORE + " or "
                                + MetadataCacheLocator.SP_METADATA_STORE_DEFAULT));
    }


    /**
     * Publishes {@code aTarget} into {@code cdisc.metadata.store} when nothing outside configured a
     * store and the file exists — see the class comment. An explicit configuration (environment
     * variable or system property) always wins and is never touched.
     */
    private static void publishDefaultIfUnconfigured(Path aTarget)
    {
        if (MetadataCacheLocator.configuredStore() == null && Files.isRegularFile(aTarget))
        {
            System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, aTarget.toString());
            LOG.info("Published {} as {} for this process", aTarget,
                    StoreMetadataProviderFactory.STORE_PROPERTY);
        }
    }


    private static String orDefault(@Nullable String aValue, String aDefault)
    {
        return aValue == null || aValue.isBlank() ? aDefault : aValue;
    }


    private static @Nullable String blankToNull(@Nullable String aValue)
    {
        return aValue == null || aValue.isBlank() ? null : aValue;
    }
}
