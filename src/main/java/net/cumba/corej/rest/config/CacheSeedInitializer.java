package net.cumba.corej.rest.config;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * published, and warns that it stays on the old register — never a failed start.
 * </p>
 *
 * <p>
 * ⭐ A seed never writes the target directly (RV-CLI-SEED M1): it seeds a staging copy beside it and
 * publishes it by one atomic move only when it yielded metadata (a product or a CT package; the
 * seed supplements alone are nothing) and does not drop every product the existing store held.
 * Otherwise the target is left as it was (absent, or the existing store, still published) and the
 * log says why: a WARN for a seed that yielded nothing, an ERROR naming the remedy for one that
 * would drop the products — the stale-errata re-seed above included, which then keeps the store on
 * its old register. A partial seed (some fetches failed, warnings logged) is published, as before.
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

    /** The suffix of the staging file beside the target. */
    private static final String STAGING_SUFFIX = ".staging";

    /**
     * What follows the target's name in a staging file ({@code createTempFile}'s random number and
     * {@link #STAGING_SUFFIX}), and in the seeder's own temporary file beside it.
     */
    private static final Pattern STAGING_TAIL = Pattern.compile("\\d+\\.staging(\\d+\\.seeding)?");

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
                    if (staleErrata == null)
                    {
                        LOG.info(
                                "Metadata store at {} already exists; skipping seeding "
                                        + "(set corej.cache-seed.refresh=true to rebuild it)",
                                target);
                        warnIfCodetablesNotSeeded(target);
                        publishDefaultIfUnconfigured(target);
                        return;
                    }
                    LOG.info("Metadata store at {} was corrected under errata register {}, this"
                            + " build's is {}: re-seeding it (its CT packages are carried and"
                            + " corrected) so the build's corrections apply", target, staleErrata,
                            StoreErrata.shippedDigest());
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
                    keepStaleStore(target, staleErrata, "no CDISC Library API key");
                    return;
                }
                report = seedStaged(new WebApiStoreSeeder(access)::seed, options);
            }
            else
            {
                try (PickleSource source = buildSource())
                {
                    report = seedStaged(new PickleStoreSeeder(source)::seed, options);
                }
            }
            if (report == null)
            {
                // Not published (logged): the existing store, if any, stays and serves.
                if (staleErrata != null)
                {
                    keepStaleStore(target, staleErrata, "the seed was not published");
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
            if (target != null && staleErrata != null)
            {
                keepStaleStore(target, staleErrata, String.valueOf(e.getMessage()));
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
     * when the seed yielded metadata and keeps the existing store's products (RV-CLI-SEED M1; the
     * rule editor's {@code StoreSeeding.run} is the precedent). Seeding the target directly wrote a
     * supplement-only store from an empty source (which then blocked every later start's seed,
     * "already exists"), let {@code refresh=true} replace a filled store with an empty one, and let
     * the stale-errata re-seed drop every product of a store whose products cannot be carried
     * (another register) when the source offers none. The report's lines are logged naming the
     * target, never the staging file.
     *
     * @return the report when the seed was published, {@code null} when it was not (logged: a seed
     *         that yielded nothing, or one that would drop every product)
     */
    private static @Nullable StoreSeedReport seedStaged(StoreSeeding aSeeding,
            StoreSeedOptions aOptions)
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
        Path staging = Files.createTempFile(dir, target.getFileName().toString(), STAGING_SUFFIX);
        try
        {
            int baselineProducts = 0;
            if (Files.isRegularFile(target))
            {
                Files.copy(target, staging, StandardCopyOption.REPLACE_EXISTING);
                baselineProducts = heldProducts(target);
            }
            else
            {
                // the seeder must see an ABSENT baseline, not an empty file it would warn about
                Files.delete(staging);
            }
            StoreSeedReport report;
            try
            {
                report = aSeeding.seed(
                        new StoreSeedOptions(staging, aOptions.refresh(), aOptions.fetchedAt(),
                                aOptions.provenanceOverride(), aOptions.codetablesDir()));
            }
            catch (IOException | RuntimeException e)
            {
                String message = e.getMessage();
                String named = message == null ? null : naming(message, staging, target);
                if (named == null || named.equals(message))
                {
                    throw e;
                }
                throw new IOException(named, e);
            }
            int products = report.productsSeeded() + report.productsCarried();
            boolean nothing = products + report.ctPackagesFetched()
                    + report.ctPackagesCarried() == 0;
            boolean dropsProducts = !nothing && products == 0 && baselineProducts > 0;
            String verb = nothing || dropsProducts ? "not written" : "seeded";
            LOG.info("Metadata store {}: {}", verb, naming(report.summary(), staging, target));
            report.ctPackagesMissed().forEach(m -> LOG.warn("  store seed, missing: {}", m));
            report.warnings()
                    .forEach(w -> LOG.warn("  store seed: {}", naming(w, staging, target)));
            // The summary only counts stale errata; their ids and reasons are the details.
            report.details()
                    .forEach(d -> LOG.info("  store seed, detail: {}", naming(d, staging, target)));
            // G-350 V1 at seed time: what the codetables part now holds, or why it is not seeded.
            report.codetableLines()
                    .forEach(l -> LOG.info("  store seed, {}", naming(l, staging, target)));
            if (nothing)
            {
                LOG.warn("Metadata store seeding yielded no metadata, so {} is unchanged: check"
                        + " corej.cache-seed.from-dir (or the pickle archive: repo-uri, ref,"
                        + " repo-path; or from-api)", target);
                return null;
            }
            if (dropsProducts)
            {
                LOG.error("Metadata store at {} holds {} products and the seed holds none:"
                        + " publishing it would drop every one of them, so the store is unchanged."
                        + " The seed source offers no product, and the store's own cannot be"
                        + " carried (they were corrected under another errata register, or"
                        + " corej.cache-seed.refresh=true ignores them). Configure a source that"
                        + " offers the products (corej.cache-seed.from-dir with the standards"
                        + " pickles, the pickle archive, or corej.cache-seed.from-api), or delete"
                        + " the store to drop them deliberately; then restart.", target,
                        baselineProducts);
                return null;
            }
            moveAtomically(staging, target);
            return report;
        }
        finally
        {
            deleteQuietly(staging);
        }
    }


    /**
     * The products the existing store holds, counted by the store's own catalogue as the seed
     * report counts them: the seed supplements aside (they complete a store, they are not one). A
     * store that does not open (unreadable, another format) counts as holding none: this build
     * cannot serve them.
     */
    private static int heldProducts(Path aStore)
    {
        Set<String> supplements = StoreSupplements.shippedKeys();
        try (MetadataStore opened = MetadataStore.open(aStore))
        {
            return (int) new StoreCatalogue(opened).heldProducts().stream()
                    .filter(key -> !supplements.contains(key)).count();
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Metadata store at {} did not open to count its products", aStore, e);
            return 0;
        }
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
     * its {@code finally} never ran); only this class's names for this target match.
     */
    private static void sweepStaleStaging(Path aTarget)
    {
        String name = aTarget.getFileName().toString();
        try (var siblings = Files.list(aTarget.getParent()))
        {
            siblings.filter(p ->
            {
                String sibling = p.getFileName().toString();
                return sibling.startsWith(name)
                        && STAGING_TAIL.matcher(sibling.substring(name.length())).matches();
            }).forEach(CacheSeedInitializer::deleteQuietly);
        }
        catch (IOException | RuntimeException e)
        {
            LOG.debug("Stale staging files beside {} not swept", aTarget, e);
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
    private static void keepStaleStore(Path aTarget, @Nullable String aStaleErrata, String aWhy)
    {
        if (aStaleErrata == null)
        {
            return;
        }
        LOG.warn("Metadata store at {} keeps errata register {}: re-seeding it under this build's"
                + " register {} did not succeed ({}), so the build's corrections are missing from"
                + " it until a seed does; the existing store serves as it is", aTarget,
                aStaleErrata, StoreErrata.shippedDigest(), aWhy);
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
