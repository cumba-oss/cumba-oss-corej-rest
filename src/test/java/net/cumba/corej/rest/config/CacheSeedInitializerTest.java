package net.cumba.corej.rest.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.cumba.cdisc.metadata.store.CodetableFixtures;
import net.cumba.cdisc.metadata.store.CodetableState;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.MetadataStoreFixtures;
import net.cumba.cdisc.metadata.store.MetadataStoreWriter;
import net.cumba.cdisc.metadata.store.StoreProvenance;
import net.cumba.cdisc.metadata.store.StoredCodelist;
import net.cumba.cdisc.metadata.store.StoredCtPackage;
import net.cumba.cdisc.metadata.store.StoredTerm;
import net.cumba.cdisc.metadata.store.seed.StoreErrata;
import net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader;
import net.cumba.cdisc.metadata.store.seed.codetable.CodetableWorkbooks;
import net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory;
import net.cumba.corej.rest.LogbackCapture;
import net.cumba.datatable.metadatacache.MetadataCacheLocator;
import net.razorvine.pickle.Pickler;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

/**
 * {@link CacheSeedInitializer}: startup seeding of the unified metadata store from a local pickle
 * directory, and — the property that matters most — that a seeding failure never propagates out of
 * startup.
 */
@org.junit.jupiter.api.extension.ExtendWith(net.cumba.corej.rest.HomeStaysCleanExtension.class)
class CacheSeedInitializerTest
{

    /**
     * The repository every seeding configuration here names unless a test serves its own: a port
     * nothing listens on. Seeding never reaches it - from-dir or from-api decides - but a flipped
     * branch that falls through to the archive source then fails at once instead of downloading the
     * real upstream archive (which made those mutants TIMED_OUT, not killed).
     */
    private static final String DEAD_FORGE = "http://127.0.0.1:1/forge/repo";

    /**
     * ⚠ {@code CacheSeedInitializer} publishes the seeded store into {@code cdisc.metadata.store}
     * when nothing else configured one — a process-global side effect these tests must isolate and
     * restore, or they would leak a temp-file store into every later test in this JVM.
     */
    private @Nullable String savedStoreProperty;

    @BeforeEach
    void saveStoreProperty()
    {
        savedStoreProperty = System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
    }


    @AfterEach
    void restoreStoreProperty()
    {
        if (savedStoreProperty == null)
        {
            System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        }
        else
        {
            System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, savedStoreProperty);
        }
    }


    private static Path pickleDir(Path aRoot) throws IOException
    {
        Path dir = Files.createDirectories(aRoot.resolve("pkl"));
        Map<String, Object> ct = new LinkedHashMap<>();
        ct.put("package", "sdtmct-2024-09-27");
        ct.put("codelists", List.of());
        Files.write(dir.resolve("sdtmct-2024-09-27.pkl"), new Pickler().dumps(ct));
        return dir;
    }


    /** A pickle folder offering a CT package and one product, {@code standards/sdtmig/3-4}. */
    private static Path productPickleDir(Path aRoot) throws IOException
    {
        Path dir = Files.createDirectories(aRoot.resolve("pkl-products"));
        Map<String, Object> ct = new LinkedHashMap<>();
        ct.put("package", "sdtmct-2024-09-27");
        ct.put("codelists", List.of());
        Files.write(dir.resolve("sdtmct-2024-09-27.pkl"), new Pickler().dumps(ct));
        Map<String, Object> self = new LinkedHashMap<>();
        self.put("href", "/mdr/sdtmig/3-4");
        Map<String, Object> links = new LinkedHashMap<>();
        links.put("self", self);
        Map<String, Object> ig = new LinkedHashMap<>();
        ig.put("_links", links);
        ig.put("name", "SDTMIG");
        Map<String, Object> standards = new LinkedHashMap<>();
        standards.put("standards/sdtmig/3-4", ig);
        Files.write(dir.resolve("standards_details.pkl"), new Pickler().dumps(standards));
        return dir;
    }


    private static CacheSeedInitializer initializer(Path aFromDir, Path aTargetStore,
            boolean aRefresh)
    {
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromDir(aFromDir.toString());
        seed.setTargetStore(aTargetStore.toString());
        seed.setRefresh(aRefresh);
        return new CacheSeedInitializer(props);
    }


    private static CacheSeedInitializer initializer(Path aFromDir, Path aTargetStore,
            boolean aRefresh, Path aCodetablesDir)
    {
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromDir(aFromDir.toString());
        seed.setTargetStore(aTargetStore.toString());
        seed.setRefresh(aRefresh);
        seed.setCodetablesDir(aCodetablesDir.toString());
        return new CacheSeedInitializer(props);
    }


    /** A codetables folder holding one synthetic DD-shaped mapping file (no CDISC content). */
    private static Path codetablesDir(Path aRoot) throws IOException
    {
        Path dir = Files.createDirectories(aRoot.resolve("codetables"));
        CodetableWorkbooks.ddShaped().write(dir.resolve("DD_Codetable_Mapping_2023-06-30.xlsx"));
        return dir;
    }


    private static CodetableState codetableStateOf(Path aStore) throws IOException
    {
        try (MetadataStore opened = MetadataStore.open(aStore))
        {
            return opened.codetables().state();
        }
    }


    /**
     * G-350 (ENG-D21): {@code corej.cache-seed.codetables-dir} is read into the store's codetables
     * part at start-up, and the seed's {@code codetables:} lines are logged.
     */
    @Test
    void aConfiguredCodetablesFolderIsSeededIntoTheStore(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        Path folder = codetablesDir(root);
        CacheSeedInitializer initializer = initializer(pickleDir(root), target, false, folder);

        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer.run(new DefaultApplicationArguments());

            assertEquals(CodetableState.SEEDED, codetableStateOf(target));
            List<String> info = log.messagesAt(ch.qos.logback.classic.Level.INFO);
            assertTrue(
                    info.stream().anyMatch(m -> m.equals("  store seed, codetables: read 1 "
                            + "editions from " + folder.toAbsolutePath() + ": DD@2023-06-30")),
                    info::toString);
        }
    }


    /**
     * An existing store is not re-seeded without {@code refresh}, so a codetables folder named for
     * a store that holds none would never be read: start-up says so and names the remedy, and the
     * remedy ({@code refresh=true}) seeds the folder.
     */
    @Test
    void aFolderForAnExistingStoreWithoutCodetablesNamesTheRefreshRemedy(@TempDir Path root)
        throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        Path pkl = pickleDir(root);
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        assertEquals(CodetableState.NOT_SEEDED, codetableStateOf(target));

        CacheSeedInitializer skipped = initializer(pkl, target, false, codetablesDir(root));
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            skipped.run(new DefaultApplicationArguments());

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertEquals(1, warnings.size(), warnings::toString);
            assertTrue(
                    warnings.get(0).contains("holds codetables in state NOT_SEEDED")
                            && warnings.get(0).contains("corej.cache-seed.refresh=true"),
                    warnings.get(0));
        }
        assertEquals(CodetableState.NOT_SEEDED, codetableStateOf(target),
                "without refresh the existing store is left alone");

        initializer(pkl, target, true, codetablesDir(root)).run(new DefaultApplicationArguments());
        assertEquals(CodetableState.SEEDED, codetableStateOf(target));
    }


    /**
     * Review REV-B M2: the store records the files its codetables were read from (name and
     * SHA-256), not the folder path. On a start without refresh, a folder in step with the part is
     * silent; the SAME folder path with an added file — and with a replaced file — WARNs that the
     * folder is not read on this start and names {@code refresh=true}; the store is left alone.
     */
    @Test
    void aChangedFileInTheSameFolderWarnsThatTheFolderIsNotReadOnThisStart(@TempDir Path root)
        throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        Path pkl = pickleDir(root);
        Path folder = codetablesDir(root);
        initializer(pkl, target, false, folder).run(new DefaultApplicationArguments());
        assertEquals(CodetableState.SEEDED, codetableStateOf(target));

        assertEquals(List.of(), warningsOfAStartWithout(pkl, target, folder),
                "a folder in step with the store's part is silent");

        // an unrecognised file changes nothing the reader would read
        Files.writeString(folder.resolve("notes.txt"), "not a codetable");
        assertEquals(List.of(), warningsOfAStartWithout(pkl, target, folder));

        Path added = folder.resolve("DD_Codetable_Mapping_2024-01-01.xlsx");
        CodetableWorkbooks.ddShaped().write(added);
        List<String> warnings = warningsOfAStartWithout(pkl, target, folder);
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(
                warnings.get(0).contains("differ from the ones the metadata store")
                        && warnings.get(0).contains("the folder is not read on this start")
                        && warnings.get(0).contains("corej.cache-seed.refresh=true"),
                warnings.get(0));
        assertEquals(List.of("DD_Codetable_Mapping_2023-06-30.xlsx"), storedSources(target),
                "without refresh the existing store is left alone");

        // replaced bytes under the recorded name: the same file name, another SHA-256
        Files.delete(added);
        Path recorded = folder.resolve("DD_Codetable_Mapping_2023-06-30.xlsx");
        Map<String, String> before = CacheSeedInitializer.recognisedFiles(folder);
        CodetableWorkbooks.ddShaped().sheet("Notes", List.of(List.of("an ignored sheet")))
                .write(recorded);
        assertEquals(before.keySet(), CacheSeedInitializer.recognisedFiles(folder).keySet());
        warnings = warningsOfAStartWithout(pkl, target, folder);
        assertEquals(1, warnings.size(), warnings::toString);
        assertTrue(warnings.get(0).contains("the folder is not read on this start"),
                warnings.get(0));

        // the remedy reads the folder, and the next start is silent (no loop)
        initializer(pkl, target, true, folder).run(new DefaultApplicationArguments());
        assertEquals(List.of(), warningsOfAStartWithout(pkl, target, folder));
    }


    /**
     * Review REV-C L-1: over a store whose codetables a NEWER reader wrote (this build reads them
     * as not seeded) the WARN says they come from a newer build, and gives no refresh advice —
     * refresh=true would replace them.
     */
    @Test
    void aNewerReadersPartWarnsWithoutRefreshAdvice(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        Path pkl = pickleDir(root);
        Path folder = codetablesDir(root);
        int newer = CodetableFolderReader.REVISION + 1;
        // seeded under this build's errata register, so only the codetables are in question
        MetadataStoreFixtures.populatedWriter().codetables(CodetableFixtures.seeded(newer))
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(target);
        assertEquals(CodetableState.NOT_SEEDED, codetableStateOf(target),
                "premise: this build does not bind a newer reader's part");
        byte[] before = Files.readAllBytes(target);

        List<String> warnings = warningsOfAStartWithout(pkl, target, folder);

        assertEquals(List.of("corej.cache-seed.codetables-dir names " + folder + " but the"
                + " codetables of the metadata store at " + target + " were written by a newer"
                + " build (reader revision " + newer + " > " + CodetableFolderReader.REVISION
                + "), which this service cannot read: the store's codetables come from that newer"
                + " build; the folder is not read on this start and start-up seeding leaves them"
                + " alone"), warnings);
        assertEquals(-1, java.util.Arrays.mismatch(before, Files.readAllBytes(target)),
                "the store is left alone");
    }


    private static List<String> storedSources(Path aStore) throws IOException
    {
        try (MetadataStore opened = MetadataStore.open(aStore))
        {
            return List.copyOf(CacheSeedInitializer.sourcesOf(opened.codetables()).keySet());
        }
    }


    /** Runs a start-up over an existing store without refresh and returns its WARN messages. */
    private static List<String> warningsOfAStartWithout(Path aPkl, Path aTarget, Path aFolder)
    {
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(aPkl, aTarget, false, aFolder).run(new DefaultApplicationArguments());
            return log.messagesAt(ch.qos.logback.classic.Level.WARN);
        }
    }


    @Test
    void seedsTheConfiguredTargetStoreAtStartup(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");

        initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

        // The load-bearing check: the written file must open through the ENGINE's own reader.
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages());
        }
    }


    /**
     * The seeded store is published into {@code cdisc.metadata.store} when nothing else configured
     * one — that property is how the engine finds the store, and without the publication a seeded
     * deployment would still run degraded (every library rule skipping) with nothing red.
     */
    @Test
    void theSeededStoreIsPublishedForTheEngine(@TempDir Path root) throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        Path target = root.resolve("metadata-cache.zip");

        initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

        assertEquals(target.toAbsolutePath().toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY));
    }


    /** An explicitly configured store property is never overridden by the publication. */
    @Test
    void anExplicitStoreConfigurationIsNotOverridden(@TempDir Path root) throws IOException
    {
        Path elsewhere = root.resolve("operator-store.zip");
        System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, elsewhere.toString());
        Path target = root.resolve("metadata-cache.zip");

        initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

        assertEquals(elsewhere.toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY));
    }


    /**
     * The load-bearing behaviour: a metadata store is an optimisation, not a precondition, so an
     * unreachable source must not abort application startup.
     */
    @Test
    void aSeedingFailureDoesNotPropagate(@TempDir Path root)
    {
        CacheSeedInitializer initializer = initializer(root.resolve("does-not-exist"),
                root.resolve("metadata-cache.zip"), false);

        assertDoesNotThrow(() -> initializer.run(new DefaultApplicationArguments()));
        assertFalse(Files.exists(root.resolve("metadata-cache.zip")));
    }


    /**
     * H2 regression guard. Target resolution used to sit outside the try block, so a malformed
     * target threw {@code InvalidPathException} straight out of {@code run()} and aborted Spring
     * context startup — the one thing this class promises cannot happen.
     */
    @Test
    void aMalformedTargetStoreDoesNotAbortStartup(@TempDir Path root) throws IOException
    {
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromDir(pickleDir(root).toString());
        // A NUL byte is rejected by Path.of on every platform. Built explicitly rather than
        // embedded as a raw control character in the source, and asserted so the test cannot
        // silently degrade into using a perfectly valid path.
        String malformed = "bad" + (char) 0 + "path";
        assertThrows(InvalidPathException.class, () -> Path.of(malformed));
        seed.setTargetStore(malformed);
        CacheSeedInitializer initializer = new CacheSeedInitializer(props);

        assertDoesNotThrow(() -> initializer.run(new DefaultApplicationArguments()));
    }


    /**
     * M9: with the store already present and {@code refresh} false, startup must not re-run the
     * whole download/extract/read cycle just to rebuild an existing store.
     */
    @Test
    void anExistingStoreIsNotReseeded(@TempDir Path root) throws IOException
    {
        Path pkl = pickleDir(root);
        Path target = root.resolve("metadata-cache.zip");
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        assertTrue(Files.isRegularFile(target));
        Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(0));

        // A source that would explode if it were resolved proves the short-circuit fired.
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromDir(root.resolve("nonexistent-source").toString());
        seed.setTargetStore(target.toString());
        new CacheSeedInitializer(props).run(new DefaultApplicationArguments());

        assertEquals(0, Files.getLastModifiedTime(target).toMillis(),
                "an existing store must be left completely alone");
    }


    /**
     * NS5 (PLAN-define-ct-evaluation S11): an existing store of an OLD FORMAT is re-seeded even
     * with {@code refresh=false} — the engine refuses such a store outright, so "target exists ⇒
     * skip" would strand the deployment on it forever. The old store is produced by the relabel
     * trick {@code MetadataStoreCorruptionTest} uses (formatVersion rewritten to 1, which no reader
     * has known since 2026-09-08), so the case is red on any build that skips an existing file and
     * stays meaningful across future bumps. The source is CT-only: an older store holds nothing
     * this build can serve, so the product-loss refusal never keeps it (RV-SEEDFOLD-confirm MED-A,
     * coordinator ruling, review option (a); only a NEWER build's store is protected).
     */
    @Test
    void anOldFormatStoreIsReseededEvenWithoutRefresh(@TempDir Path root) throws IOException
    {
        Path pkl = pickleDir(root);
        Path target = root.resolve("metadata-cache.zip");
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        relabelFormatVersion(target, 1);
        assertThrows(net.cumba.cdisc.metadata.store.StoreFormatException.class,
                () -> MetadataStore.open(target), "the relabelled store must be refused");

        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        assertNoStagingBeside(target);

        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages(),
                    "re-seeded in full: the target opens at the current format again");
        }
    }


    /**
     * Review round 2 (M-NEWER a): a store written by a NEWER build is NOT re-seeded without
     * {@code refresh=true} - a downgrade is an explicit operator action - and with it, it is.
     */
    @Test
    void aNewerFormatStoreIsLeftAloneUnlessRefreshIsExplicit(@TempDir Path root) throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        Path pkl = pickleDir(root);
        Path target = root.resolve("metadata-cache.zip");
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        relabelFormatVersion(target, 99);
        byte[] before = Files.readAllBytes(target);
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);

        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        assertTrue(java.util.Arrays.equals(before, Files.readAllBytes(target)),
                "a newer-build store is left byte-for-byte alone without refresh");
        assertThrows(net.cumba.cdisc.metadata.store.StoreFormatException.class,
                () -> MetadataStore.open(target), "still the newer store");
        // Review round 3 (M1): still PUBLISHED, so a zero-configuration deployment reaches the
        // T1-10 (a) abort naming the newer-build remedy - not a silent R2 degrade and an empty
        // /meta list. The run opens its store through exactly this resolution and factory.
        assertEquals(target.toAbsolutePath().toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY),
                "the newer-build store is published for the engine");
        Path resolved = StoreMetadataProviderFactory.resolveConfiguredFile(null);
        assertEquals(target.toAbsolutePath(), resolved);
        net.cumba.cdisc.metadata.store.StoreFormatException abort = assertThrows(
                net.cumba.cdisc.metadata.store.StoreFormatException.class,
                () -> StoreMetadataProviderFactory.open(resolved));
        assertTrue(abort.writtenByNewerBuild());
        String failure = net.cumba.corej.rest.run.RunExecutor
                .failureMessage(new IOException(abort.describe(), abort), true);
        assertTrue(failure.contains("written by a newer build"), failure);
        assertTrue(failure.contains("Upgrade this service"), failure);
        // ... and /meta answers 503 with the same remedy instead of 200 with an empty list.
        CorejProperties seeding = new CorejProperties();
        seeding.getCacheSeed().setEnabled(true);
        org.springframework.web.server.ResponseStatusException meta = assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> new net.cumba.corej.rest.web.MetaController(seeding).runOptions());
        assertEquals(503, meta.getStatusCode().value());
        assertTrue(String.valueOf(meta.getReason()).contains("Upgrade this service"),
                meta.getReason());

        // SL-Q3 (d), owner 2026-11-13 (was RV-SEEDFIX L1's refusal): refresh=true is the
        // administrator's explicit choice, so a CT-only seed replaces the newer store too, with a
        // WARN that names what it cannot list
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pkl, target, true).run(new DefaultApplicationArguments());

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertTrue(warnings.stream()
                    .anyMatch(m -> m.equals("Metadata store at " + target.toAbsolutePath()
                            + " published over a format 99 store whose products this build cannot"
                            + " list: corej.cache-seed.refresh=true replaced it with a seed holding"
                            + " no product.")),
                    warnings::toString);
            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.ERROR).isEmpty(),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.ERROR).toString());
        }
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages(),
                    "refresh=true published the CT-only seed over the newer store");
        }
        assertNoStagingBeside(target);

        initializer(productPickleDir(root), target, true).run(new DefaultApplicationArguments());
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages(),
                    "refresh=true replaces it deliberately");
            assertTrue(opened.product("standards/sdtmig/3-4").isPresent());
        }
    }


    /** Rewrites the store's manifest {@code formatVersion} in place (a copy, entry by entry). */
    private static void relabelFormatVersion(Path aStore, int aVersion) throws IOException
    {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(aStore.toFile()))
        {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> names = zip.entries();
            while (names.hasMoreElements())
            {
                java.util.zip.ZipEntry entry = names.nextElement();
                entries.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
            }
        }
        String manifest = new String(entries.get("manifest.json"),
                java.nio.charset.StandardCharsets.UTF_8);
        String relabelled = manifest.replaceFirst("\"formatVersion\" : \\d+",
                "\"formatVersion\" : " + aVersion);
        assertTrue(!relabelled.equals(manifest), "the relabel must change the manifest");
        entries.put("manifest.json", relabelled.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                Files.newOutputStream(aStore)))
        {
            for (Map.Entry<String, byte[]> entry : entries.entrySet())
            {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
    }

    /** The CT package {@code ct.1} corrects (PLAN-bugfix-ct-quoted-values, {@code #493}). */
    private static final String QUOTED_CT = "sendct-2018-12-21";

    /** The errata register digest every store seeded before {@code ct.1} records. */
    private static final String OLD_ERRATA = "sha256:c675b7b64111dedf89bf6d47e3fc276a0dd083a7f16f95e895dd47ec20ba6ab1";

    /** A value CSV-wrapped as the source served it when {@code aWrapped}, else bare. */
    private static String wrap(boolean aWrapped, String aValue)
    {
        return aWrapped ? "\"" + aValue + "\"" : aValue;
    }


    /**
     * {@value #QUOTED_CT} as the source served it before {@code ct.1}: CSV-wrapped values in the
     * register entry's census (store-errata.json: 15 codelist definitions, 3095 term definitions,
     * 1042 submission values, 83 preferred terms, 317 synonyms), every one holding a comma.
     * Synthetic values, no CDISC content.
     */
    private static StoredCtPackage quotedSendCt()
    {
        int codelists = 15;
        List<List<StoredTerm>> terms = new java.util.ArrayList<>();
        for (int c = 0; c < codelists; c++)
        {
            terms.add(new java.util.ArrayList<>());
        }
        for (int i = 0; i < 3095; i++)
        {
            terms.get(i % codelists)
                    .add(new StoredTerm(wrap(i < 1042, "VALUE " + i + ", MALIGNANT"), "C9" + i,
                            wrap(i < 83, "Preferred " + i + ", Term"),
                            wrap(true, "Definition " + i + ", text"),
                            List.of(wrap(i < 317, "Synonym " + i + ", one"), "Plain " + i)));
        }
        List<StoredCodelist> out = new java.util.ArrayList<>();
        for (int c = 0; c < codelists; c++)
        {
            out.add(new StoredCodelist("CL" + c, "C8" + c, "Codelist " + c, "Codelist " + c,
                    wrap(true, "Codelist definition " + c + ", text"), null, true, terms.get(c)));
        }
        return new StoredCtPackage(QUOTED_CT, out);
    }


    /**
     * A store holding {@link #quotedSendCt}, corrected (as its provenance says) under
     * {@code aErrata}.
     */
    private static void writeStoreUnder(Path aTarget, String aErrata) throws IOException
    {
        new MetadataStoreWriter().addCtPackage(quotedSendCt())
                .publishedCtPackages(List.of(QUOTED_CT))
                .addProvenance(new StoreProvenance("pickle", "an earlier seed", ""))
                .addProvenance(new StoreProvenance("errata-register", aErrata, "")).write(aTarget);
    }


    /**
     * The populated fixture store corrected under {@link #OLD_ERRATA}, publishing only the CT
     * packages it holds: the fixture's published-only package would make every seed warn that it is
     * not obtainable, and SL-Q3 (d) decides the automatic re-seed by its warnings.
     */
    private static MetadataStoreWriter staleStoreWithoutUnobtainableCt()
    {
        return MetadataStoreFixtures.populatedWriter()
                .publishedCtPackages(List.of(MetadataStoreFixtures.PKG_SDTM_1,
                        MetadataStoreFixtures.PKG_SDTM_2, MetadataStoreFixtures.PKG_QSFT))
                .addProvenance(new StoreProvenance("errata-register", OLD_ERRATA, ""));
    }


    private static String recordedErrata(Path aStore) throws IOException
    {
        try (MetadataStore opened = MetadataStore.open(aStore))
        {
            return opened.manifest().provenance().stream()
                    .filter(l -> "errata-register".equals(l.source())).map(StoreProvenance::ref)
                    .findFirst().orElse("none");
        }
    }


    /**
     * R-N19 N19-M1 (ruling (b)): a store of this build's format, seeded under the errata register
     * before {@code ct.1}, is re-seeded at start-up WITHOUT {@code refresh} — its CT packages are
     * carried and the CT pass unquotes {@value #QUOTED_CT} — and the next start leaves it alone.
     * Before the fix an existing store was skipped and stayed quoted for good.
     */
    @Test
    void aStoreCorrectedUnderAnotherErrataRegisterIsReseededAndItsCtUnquoted(@TempDir Path root)
        throws IOException
    {
        Path pkl = pickleDir(root);
        Path target = root.resolve("metadata-cache.zip");
        writeStoreUnder(target, OLD_ERRATA);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pkl, target, false).run(new DefaultApplicationArguments());

            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.INFO).stream()
                    .anyMatch(m -> m.contains("was corrected under errata register " + OLD_ERRATA)
                            && m.contains("re-seeding it")),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.INFO).toString());
        }
        try (MetadataStore opened = MetadataStore.open(target))
        {
            StoredCtPackage pkg = opened.ctPackage(QUOTED_CT).orElseThrow();
            StoredTerm first = pkg.codelists().get(0).terms().get(0);
            assertEquals("VALUE 0, MALIGNANT", first.submissionValue());
            assertEquals("Definition 0, text", first.definition());
            assertEquals("Codelist definition 0, text", pkg.codelists().get(0).definition());
            assertEquals(0,
                    pkg.codelists().stream().flatMap(c -> c.terms().stream())
                            .filter(t -> t.submissionValue().startsWith("\"")).count(),
                    "no submission value stays CSV-wrapped");
            assertTrue(opened.publishedCtPackages().contains("sdtmct-2024-09-27"),
                    "re-seeded from the configured source");
        }
        String current = recordedErrata(target);
        assertNotEquals(OLD_ERRATA, current);
        assertTrue(current.startsWith("sha256:"), current);

        // the next start: the store records this build's register, so it is left alone (no loop)
        Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(0));
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        assertEquals(0, Files.getLastModifiedTime(target).toMillis(),
                "a store seeded under this build's register is not re-seeded");
    }


    /**
     * R-N19 N19-M1: a re-seed for this build's register that fails (here: the source is missing; in
     * a deployment an unreachable network or no API key) keeps the existing store, still published,
     * and warns that it stays on the old register — never a failed start.
     */
    @Test
    void aFailedErrataReseedKeepsTheStoreAndNamesTheRegisterItStaysOn(@TempDir Path root)
        throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        Path target = root.resolve("metadata-cache.zip");
        writeStoreUnder(target, OLD_ERRATA);
        byte[] before = Files.readAllBytes(target);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            assertDoesNotThrow(() -> initializer(root.resolve("nonexistent-source"), target, false)
                    .run(new DefaultApplicationArguments()));

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertTrue(warnings.stream()
                    .anyMatch(m -> m.contains("keeps errata register " + OLD_ERRATA)
                            && m.contains("did not succeed")),
                    warnings::toString);
        }
        assertArrayEquals(before, Files.readAllBytes(target), "the existing store is kept as is");
        assertEquals(target.toAbsolutePath().toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY),
                "the kept store is still published");
    }


    /**
     * RV-CLI-SEED M1 (a): a fresh deployment whose source is an empty (or mis-mounted) folder used
     * to write a supplement-only store and publish it; every later start then skipped seeding
     * because the target existed. Nothing is written now, and the next start with a real source
     * seeds.
     */
    @Test
    void aFreshDeploymentWithAnEmptySourceWritesNoStoreAndALaterStartSeeds(@TempDir Path root)
        throws IOException
    {
        Path empty = Files.createDirectories(root.resolve("empty"));
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(empty, target, false).run(new DefaultApplicationArguments());

            assertTrue(
                    log.messagesAt(ch.qos.logback.classic.Level.WARN).stream()
                            .anyMatch(m -> m.contains("yielded no metadata")
                                    && m.contains(target + " is unchanged")),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.WARN).toString());
        }
        assertFalse(Files.exists(target), "an empty seed must not write a store");
        assertOnlyTheStoreIfAny(target);

        initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

        assertTrue(Files.isRegularFile(target), "the next start with a source seeds the store");
        assertOnlyTheStoreIfAny(target);
    }


    /**
     * RV-CLI-SEED M1 (b): {@code refresh=true} ignores the existing store whole, so an empty source
     * used to REPLACE a filled store. The store keeps its bytes and is still published: a seed that
     * yields nothing is never published (SL-Q3, unchanged by (d)).
     */
    @Test
    void refreshWithAnEmptySourceKeepsAFilledStore(@TempDir Path root) throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Files.createDirectories(target.getParent());
        MetadataStoreFixtures.populatedWriter()
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(target);
        byte[] before = Files.readAllBytes(target);
        Path empty = Files.createDirectories(root.resolve("empty"));

        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        initializer(empty, target, true).run(new DefaultApplicationArguments());

        assertArrayEquals(before, Files.readAllBytes(target),
                "a filled store is never replaced by an empty seed");
        assertOnlyTheStoreIfAny(target);
        assertEquals(target.toAbsolutePath().toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY),
                "the kept store is still published");
    }


    /**
     * SL-Q3 (d), owner 2026-11-13 (was the RV-CLI-SEED M1 (b) refusal): {@code refresh=true} is the
     * administrator's choice, so a source offering CT packages only replaces a filled store; a WARN
     * names every product the new store no longer holds and the remedy, the INFO says "seeded", and
     * nothing is logged at ERROR.
     */
    @Test
    void refreshWithASourceWithoutProductsIsPublishedWithAWarning(@TempDir Path root)
        throws IOException
    {
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Files.createDirectories(target.getParent());
        MetadataStoreFixtures.populatedWriter()
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(target);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pickleDir(root), target, true).run(new DefaultApplicationArguments());

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertTrue(warnings.stream().anyMatch(m -> m.equals("Metadata store at "
                    + target.toAbsolutePath() + " published without 3 products of the 3 the old"
                    + " store held: [models/sdtm/2-0, standards/adam/adamig-1-3,"
                    + " standards/sdtmig/3-4]. corej.cache-seed.refresh=true ignores the store's"
                    + " own products, and the source does not offer these (or their fetch"
                    + " failed). To get them back, configure a source that offers them and"
                    + " restart with corej.cache-seed.refresh=true.")), warnings::toString);
            assertTrue(
                    log.messagesAt(ch.qos.logback.classic.Level.INFO).stream()
                            .anyMatch(m -> m.startsWith("Metadata store seeded: ")),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.INFO).toString());
            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.ERROR).isEmpty(),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.ERROR).toString());
        }
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertFalse(opened.product("standards/sdtmig/3-4").isPresent(), "published");
            assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages());
        }
        assertOnlyTheStoreIfAny(target);
    }


    /**
     * SL-Q3 (d), owner 2026-11-13 (was the RV-CLI-SEED M1 (c) refusal): a store corrected under
     * another errata register cannot carry its products, so the automatic re-seed from a source
     * that offers none drops every one. With no seed warning the loss comes from the configured
     * source, not an outage: published, a WARN naming every product, no "keeps errata register".
     */
    @Test
    void aStaleErrataReseedThatDropsEveryProductWithoutSeedWarningsIsPublished(@TempDir Path root)
        throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Files.createDirectories(target.getParent());
        staleStoreWithoutUnobtainableCt().write(target);
        byte[] before = Files.readAllBytes(target);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertTrue(warnings.stream()
                    .anyMatch(m -> m.contains(target + " published without 3 products of the 3"
                            + " the old store held: [models/sdtm/2-0, standards/adam/adamig-1-3,"
                            + " standards/sdtmig/3-4]. The source does not offer them, and the"
                            + " store's own could not be carried (another errata register).")
                            && m.contains("restart with corej.cache-seed.refresh=true once the"
                                    + " source offers them")),
                    warnings::toString);
            assertFalse(warnings.stream().anyMatch(m -> m.contains("keeps errata register")),
                    warnings::toString);
            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.ERROR).isEmpty(),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.ERROR).toString());
        }
        assertFalse(java.util.Arrays.equals(before, Files.readAllBytes(target)), "published");
        assertNotEquals(OLD_ERRATA, recordedErrata(target));
        assertOnlyTheStoreIfAny(target);
        assertEquals(target.toAbsolutePath().toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY),
                "the published store is published for the engine");
    }


    /**
     * SL-Q3 (d), owner 2026-11-13 (was the RV-SEEDFIX M2 refusal): the automatic stale-errata
     * re-seed from a source that offers SOME of the store's products (here one of three: a partial
     * pickle folder) with no seed warning is published, a WARN naming the two dropped products and
     * the remedy; it is not a "keeps errata register" case, and the next start skips the store
     * (this build's register now), so the WARN's remedy is the way back.
     */
    @Test
    void aStaleErrataReseedThatDropsSomeProductsWithoutSeedWarningsIsPublished(@TempDir Path root)
        throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Files.createDirectories(target.getParent());
        staleStoreWithoutUnobtainableCt().write(target);
        byte[] before = Files.readAllBytes(target);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(productPickleDir(root), target, false)
                    .run(new DefaultApplicationArguments());

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertTrue(warnings.stream()
                    .anyMatch(m -> m.contains(target + " published without 2 products of the 3"
                            + " the old store held: [models/sdtm/2-0, standards/adam/adamig-1-3]")),
                    warnings::toString);
            assertFalse(warnings.stream().anyMatch(m -> m.contains("keeps errata register")),
                    warnings::toString);
            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.ERROR).isEmpty(),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.ERROR).toString());
        }
        assertFalse(java.util.Arrays.equals(before, Files.readAllBytes(target)), "published");
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertTrue(opened.product("standards/sdtmig/3-4").isPresent());
            assertFalse(opened.product("models/sdtm/2-0").isPresent());
        }
        assertOnlyTheStoreIfAny(target);

        // the next start: this build's register, so the store is left alone (the loss stays)
        Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(0));
        initializer(productPickleDir(root), target, false).run(new DefaultApplicationArguments());
        assertEquals(0, Files.getLastModifiedTime(target).toMillis(),
                "a published loss is not re-seeded at the next start");
    }


    /**
     * SL-Q3 (d), owner 2026-11-13: the automatic stale-errata re-seed whose loss comes with seed
     * warnings (here an excluded CT package; in a deployment a failed fetch among them) is not
     * published: the kept WARN names the products, the caller's "keeps errata register" WARN
     * follows, the INFO says "not written", the store keeps its bytes, and the next start re-seeds.
     */
    @Test
    void aStaleErrataReseedThatDropsProductsWithSeedWarningsKeepsTheStoreAndRetries(
            @TempDir Path root)
        throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Files.createDirectories(target.getParent());
        staleStoreWithoutUnobtainableCt().write(target);
        byte[] before = Files.readAllBytes(target);
        Path pkl = productPickleDir(root);
        Map<String, Object> invalid = new LinkedHashMap<>();
        invalid.put("package", "Xct-2024-09-27");
        invalid.put("codelists", List.of());
        Files.write(pkl.resolve("Xct-2024-09-27.pkl"), new Pickler().dumps(invalid));

        for (int start = 1; start <= 2; start++)
        {
            try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                    ch.qos.logback.classic.Level.TRACE))
            {
                initializer(pkl, target, false).run(new DefaultApplicationArguments());

                List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
                int round = start;
                assertTrue(warnings.stream().anyMatch(m -> m.equals("Metadata store at "
                        + target.toAbsolutePath() + ": the re-seed under this build's errata"
                        + " register would drop 2 products of the 3 the store holds,"
                        + " [models/sdtm/2-0, standards/adam/adamig-1-3], while the seed reported"
                        + " 1 warning (a failed fetch among them, see above); not published,"
                        + " retried at the next start.")), () -> round + ": " + warnings);
                assertTrue(
                        warnings.stream()
                                .anyMatch(m -> m.contains("keeps errata register " + OLD_ERRATA)
                                        && m.contains("the seed was not published")),
                        () -> round + ": " + warnings);
                assertTrue(
                        log.messagesAt(ch.qos.logback.classic.Level.INFO).stream()
                                .anyMatch(m -> m.startsWith("Metadata store not written: ")),
                        () -> log.messagesAt(ch.qos.logback.classic.Level.INFO).toString());
                assertTrue(
                        log.messagesAt(ch.qos.logback.classic.Level.INFO).stream()
                                .anyMatch(m -> m.contains("re-seeding it")),
                        () -> round + ": the start re-seeds again");
            }
            assertArrayEquals(before, Files.readAllBytes(target), "the store is kept as is");
            assertOnlyTheStoreIfAny(target);
            assertEquals(target.toAbsolutePath().toString(),
                    System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY),
                    "the kept store is still published");
        }
    }


    /**
     * RV-SEEDFIX M1, RV-SEEDFOLD-confirm L-a/L-d: the staging files a killed start left are swept
     * by the next seed when their lock is free and the LOCK file is an hour old, however young the
     * staging file (L-d: a restart loop must not pile up store-sized copies for a day); a set
     * without a lock file when it is a day old. Not a set whose lock file is young, however old its
     * staging file (L-a: on Windows the baseline copy keeps the store's mtime), nor a lock-less set
     * younger than a day. Another store's are not swept either, also where that store's name only
     * extends this one's ({@code metadata-cache.zip1}, with and without the separator).
     */
    @Test
    void aStaleStagingFileIsSweptByTheNextSeed(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Path dir = Files.createDirectories(target.getParent());
        aged(Files.writeString(dir.resolve("metadata-cache.zip.8123.staging"), "killed"));
        aged(Files.writeString(dir.resolve("metadata-cache.zip.8123.staging77.seeding"), "x"));
        aged(Files.writeString(dir.resolve("metadata-cache.zip.8123.staging.lock"), ""));
        // L-d: the lock file an hour old and free, the staging file young: a dead start's
        Files.writeString(dir.resolve("metadata-cache.zip.5.staging"), "young, its start dead");
        agedBy(Files.writeString(dir.resolve("metadata-cache.zip.5.staging.lock"), ""), 2);
        // no lock file, a day old: a leftover of its own
        aged(Files.writeString(dir.resolve("metadata-cache.zip.6.staging"), "lock-less"));
        List<Path> kept = List.of(
                aged(Files.writeString(dir.resolve("metadata-cache.zip1.8123.staging"), "zip1's")),
                aged(Files.writeString(dir.resolve("metadata-cache.zip18123.staging"), "zip1's")),
                Files.writeString(dir.resolve("metadata-cache.zip.9.staging"), "young"),
                agedBy(Files.writeString(dir.resolve("metadata-cache.zip.7.staging"), "lock-less"),
                        2),
                // L-a: a staging file as old as the store it copies, its lock file fresh
                aged(Files.writeString(dir.resolve("metadata-cache.zip.4711.staging"), "a copy")),
                Files.writeString(dir.resolve("metadata-cache.zip.4711.staging.lock"), ""));

        initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

        assertTrue(Files.isRegularFile(target));
        List<Path> expected = new java.util.ArrayList<>(kept);
        expected.add(target);
        try (var listing = Files.list(dir))
        {
            assertEquals(expected.stream().sorted().toList(), listing.sorted().toList(),
                    "the stale staging files are gone, another store's and a young one are not");
        }
    }


    /**
     * RV-SEEDFIX M1: a live seed's staging files — its lock held (here by this JVM, as a replica
     * sharing the volume holds it) — survive another start's sweep, however old: the victim would
     * otherwise seed without its baseline and publish a store that drops products.
     */
    @Test
    void aLiveSeedsStagingFilesSurviveAConcurrentSweep(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Path dir = Files.createDirectories(target.getParent());
        Path staging = aged(Files.writeString(dir.resolve("metadata-cache.zip.8123.staging"),
                "a live seed's baseline"));
        Path seeding = aged(
                Files.writeString(dir.resolve("metadata-cache.zip.8123.staging77.seeding"), "x"));
        Path lockFile = dir.resolve("metadata-cache.zip.8123.staging.lock");
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(lockFile,
                java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE);
                java.nio.channels.FileLock held = channel.lock())
        {
            assertTrue(held.isValid());
            aged(lockFile);

            initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

            assertTrue(Files.isRegularFile(target));
            assertEquals("a live seed's baseline", Files.readString(staging));
            assertTrue(Files.exists(seeding));
            assertTrue(Files.exists(lockFile));
        }
    }


    /**
     * RV-SEEDFOLD-confirm L-c: a live seed's staging files survive another start's sweep when its
     * lock is held by ANOTHER PROCESS (a replica sharing the volume) — the case the lock exists
     * for, which a lock held by this JVM never reaches (the probe's {@code tryLock} answers
     * {@code null} instead of throwing).
     */
    @Test
    void aStagingSetLockedByAnotherProcessSurvivesTheSweep(@TempDir Path root) throws Exception
    {
        Path target = root.resolve("store").resolve("metadata-cache.zip");
        Path dir = Files.createDirectories(target.getParent());
        Path staging = aged(Files.writeString(dir.resolve("metadata-cache.zip.8123.staging"),
                "another process's baseline"));
        Path lockFile = aged(
                Files.writeString(dir.resolve("metadata-cache.zip.8123.staging.lock"), ""));
        try (ChildJvmLock held = ChildJvmLock.hold(lockFile))
        {
            initializer(pickleDir(root), target, false).run(new DefaultApplicationArguments());

            assertTrue(Files.isRegularFile(target));
            assertTrue(held.isAlive(), "the child held the lock through the sweep");
            assertEquals("another process's baseline", Files.readString(staging));
            assertTrue(Files.exists(lockFile));
        }
    }


    /** Backdates {@code aFile} two days: older than the sweep's age floors. */
    private static Path aged(Path aFile) throws IOException
    {
        return agedBy(aFile, 48);
    }


    /** Backdates {@code aFile} by {@code aHours} hours. */
    private static Path agedBy(Path aFile, int aHours) throws IOException
    {
        Files.setLastModifiedTime(aFile, java.nio.file.attribute.FileTime
                .from(java.time.Instant.now().minus(java.time.Duration.ofHours(aHours))));
        return aFile;
    }


    /** No staging file (nor its lock or seeding temporary) is left beside the store. */
    private static void assertNoStagingBeside(Path aTarget) throws IOException
    {
        try (var listing = Files.list(aTarget.getParent()))
        {
            assertEquals(
                    List.of(), listing.map(p -> p.getFileName().toString())
                            .filter(n -> n.contains(".staging")).toList(),
                    "no staging file may be left");
        }
    }


    /** The target's directory holds the store (when there is one) and no staging file. */
    private static void assertOnlyTheStoreIfAny(Path aTarget) throws IOException
    {
        if (!Files.isDirectory(aTarget.getParent()))
        {
            return;
        }
        try (var listing = Files.list(aTarget.getParent()))
        {
            assertEquals(Files.exists(aTarget) ? List.of(aTarget) : List.of(), listing.toList(),
                    "no staging file may be left beside the store");
        }
    }


    /** {@code refresh} rebuilds even an existing store, re-acquiring everything. */
    @Test
    void refreshRebuildsAnExistingStore(@TempDir Path root) throws IOException
    {
        Path pkl = pickleDir(root);
        Path target = root.resolve("metadata-cache.zip");
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        Files.setLastModifiedTime(target, java.nio.file.attribute.FileTime.fromMillis(0));

        initializer(pkl, target, true).run(new DefaultApplicationArguments());

        assertTrue(Files.getLastModifiedTime(target).toMillis() > 0,
                "refresh must rebuild the store");
    }


    /**
     * {@code from-api} without an API key skips seeding with a WARN — never a throw, never a
     * network attempt, and startup continues.
     */
    @Test
    void fromApiWithoutAnApiKeySkipsSeeding(@TempDir Path root)
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getenv("CDISC_API_KEY") == null
                        && System.getProperty("cdisc.library.api.key") == null,
                "a CDISC Library API key is configured — the keyless skip is untestable");
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromApi(true);
        seed.setTargetStore(root.resolve("metadata-cache.zip").toString());
        CacheSeedInitializer initializer = new CacheSeedInitializer(props);

        assertDoesNotThrow(() -> initializer.run(new DefaultApplicationArguments()));
        assertFalse(Files.exists(root.resolve("metadata-cache.zip")));
    }


    /** {@code from-api} beside {@code from-dir} is a configuration contradiction: skip, WARN. */
    @Test
    void fromApiBesideFromDirSkipsSeeding(@TempDir Path root) throws IOException
    {
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromApi(true);
        seed.setFromDir(pickleDir(root).toString());
        seed.setTargetStore(root.resolve("metadata-cache.zip").toString());
        CacheSeedInitializer initializer = new CacheSeedInitializer(props);

        assertDoesNotThrow(() -> initializer.run(new DefaultApplicationArguments()));
        assertFalse(Files.exists(root.resolve("metadata-cache.zip")));
    }


    /**
     * An existing store that is not re-seeded is still published for the engine: a
     * zero-configuration restart finds its store through this publication.
     */
    @Test
    void anExistingStoreThatIsNotReseededIsStillPublished(@TempDir Path root) throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the publication branch is untestable");
        Path pkl = pickleDir(root);
        Path target = root.resolve("metadata-cache.zip");
        initializer(pkl, target, false).run(new DefaultApplicationArguments());
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);

        initializer(pkl, target, false).run(new DefaultApplicationArguments());

        assertEquals(target.toAbsolutePath().toString(),
                System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY));
    }


    /**
     * {@code from-api} is checked for a key, and only that: a {@code from-dir} that is absent or
     * blank is no contradiction, and a missing key is the WARN that names it, never a seeding
     * failure.
     */
    @Test
    void fromApiWithoutAKeyNamesTheMissingKeyWhateverABlankFromDir(@TempDir Path root)
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getenv("CDISC_API_KEY") == null
                        && System.getProperty("cdisc.library.api.key") == null,
                "a CDISC Library API key is configured — the keyless skip is untestable");
        for (String fromDir : java.util.Arrays.asList(null, "", "  "))
        {
            CorejProperties props = new CorejProperties();
            props.getCacheSeed().setEnabled(true);
            props.getCacheSeed().setRepoUri(DEAD_FORGE);
            props.getCacheSeed().setFromApi(true);
            props.getCacheSeed().setFromDir(fromDir);
            props.getCacheSeed().setTargetStore(root.resolve("metadata-cache.zip").toString());
            try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                    ch.qos.logback.classic.Level.TRACE))
            {
                new CacheSeedInitializer(props).run(new DefaultApplicationArguments());

                List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
                assertEquals(1, warnings.size(), fromDir + ": " + warnings);
                assertTrue(
                        warnings.get(0).startsWith(
                                "corej.cache-seed.from-api needs a CDISC" + " Library API key"),
                        fromDir + ": " + warnings);
            }
            assertFalse(Files.exists(root.resolve("metadata-cache.zip")));
        }
    }


    /**
     * T2 review H1 of PLAN-feature-seed-from-cdisc-api: a configured key carrying an invisible
     * character (U+200B, U+FEFF) is refused before any request; startup continues, the WARN names
     * the refusal, and no log event - message or stack trace - holds any part of the key. Before,
     * the JDK's HTTP client refused the header with the whole key in its message, which this WARN
     * logged with its trace. The https base URL points at a port nothing listens on. Fake keys
     * only.
     */
    @Test
    void fromApiWithAnInvisibleCharacterInTheKeyLogsNoPartOfIt(@TempDir Path root)
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                System.getenv("CDISC_API_KEY") == null && System.getenv("CDISC_API_URL") == null,
                "the environment's key or URL would override the test's");
        String savedKey = System.getProperty("cdisc.library.api.key");
        String savedUrl = System.getProperty("cdisc.library.api.url");
        System.setProperty("cdisc.library.api.url", "https://127.0.0.1:1/api/");
        try
        {
            for (String key : new String[]
            {
                    "SENTINEL-HEAD\u200BSENTINEL-TAIL", "\uFEFFSENTINEL-HEAD-SENTINEL-TAIL"
            })
            {
                System.setProperty("cdisc.library.api.key", key);
                CorejProperties props = new CorejProperties();
                props.getCacheSeed().setEnabled(true);
                props.getCacheSeed().setRepoUri(DEAD_FORGE);
                props.getCacheSeed().setFromApi(true);
                props.getCacheSeed().setTargetStore(root.resolve("metadata-cache.zip").toString());
                try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                        ch.qos.logback.classic.Level.TRACE))
                {
                    assertDoesNotThrow(() -> new CacheSeedInitializer(props)
                            .run(new DefaultApplicationArguments()));

                    List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
                    assertEquals(1, warnings.size(), warnings.toString());
                    assertTrue(warnings.get(0).startsWith("Metadata store seeding failed ("),
                            warnings.toString());
                    assertTrue(warnings.get(0).contains("visible ASCII"), warnings.toString());
                    for (ch.qos.logback.classic.spi.ILoggingEvent e : log.events())
                    {
                        String trace = e.getThrowableProxy() == null ? ""
                                : ch.qos.logback.classic.spi.ThrowableProxyUtil
                                        .asString(e.getThrowableProxy());
                        assertFalse((e.getFormattedMessage() + trace).contains("SENTINEL"),
                                e.getFormattedMessage());
                    }
                }
                assertFalse(Files.exists(root.resolve("metadata-cache.zip")));
            }
        }
        finally
        {
            restoreProperty("cdisc.library.api.key", savedKey);
            restoreProperty("cdisc.library.api.url", savedUrl);
        }
    }


    private static void restoreProperty(String aName, @Nullable String aSaved)
    {
        if (aSaved == null)
        {
            System.clearProperty(aName);
        }
        else
        {
            System.setProperty(aName, aSaved);
        }
    }


    /**
     * Without a {@code target-store} the engine's configured store is seeded: the same file the
     * engine will read.
     */
    @Test
    void withoutATargetStoreTheEnginesConfiguredStoreIsSeeded(@TempDir Path root) throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the system-property tier is untestable");
        Path configured = root.resolve("engine-store.zip");
        System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, configured.toString());
        CorejProperties props = new CorejProperties();
        props.getCacheSeed().setEnabled(true);
        props.getCacheSeed().setRepoUri(DEAD_FORGE);
        props.getCacheSeed().setFromDir(pickleDir(root).toString());

        new CacheSeedInitializer(props).run(new DefaultApplicationArguments());

        try (MetadataStore opened = MetadataStore.open(configured))
        {
            assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages());
        }
    }


    /**
     * With nothing configured, the target is the application's default store: the store's default
     * tier, which {@code CorejRestApplication.main} maps onto the home store. The source here does
     * not exist, so nothing is written there; the log names the target that was chosen.
     */
    @Test
    void withNothingConfiguredTheDefaultStoreIsTheTarget(@TempDir Path root) throws IOException
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the default tier is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        String savedDefault = System.getProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT);
        Path defaultStore = root.resolve("app").resolve("metadata-cache.zip").toAbsolutePath();
        System.setProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT, defaultStore.toString());
        CorejProperties props = new CorejProperties();
        props.getCacheSeed().setEnabled(true);
        props.getCacheSeed().setRepoUri(DEAD_FORGE);
        props.getCacheSeed().setFromDir(root.resolve("no-such-source").toString());
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            new CacheSeedInitializer(props).run(new DefaultApplicationArguments());

            List<String> info = log.messagesAt(ch.qos.logback.classic.Level.INFO);
            assertTrue(
                    info.stream().anyMatch(
                            m -> m.startsWith("Seeding metadata store at " + defaultStore + " ")),
                    info::toString);
        }
        finally
        {
            restoreProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT, savedDefault);
        }
    }


    /**
     * With nothing configured and no default tier mapped (an application that did not call
     * {@code CorejRestApplication.main}'s mapping) there is nothing to seed: one warning naming the
     * inputs, no exception out of {@code run}, nothing published.
     */
    @Test
    void withNoDefaultTierNothingIsSeededAndTheWarningNamesTheInputs(@TempDir Path root)
    {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getenv("CDISC_METADATA_STORE") == null,
                "CDISC_METADATA_STORE is set — the default tier is untestable");
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        String savedDefault = System.getProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT);
        System.clearProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT);
        CorejProperties props = new CorejProperties();
        props.getCacheSeed().setEnabled(true);
        props.getCacheSeed().setRepoUri(DEAD_FORGE);
        props.getCacheSeed().setFromDir(root.resolve("no-such-source").toString());
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            new CacheSeedInitializer(props).run(new DefaultApplicationArguments());

            List<String> warnings = log.messagesAt(ch.qos.logback.classic.Level.WARN);
            assertTrue(warnings.stream().anyMatch(m -> m.contains("no metadata store to seed: set "
                    + "corej.cache-seed.target-store, CDISC_METADATA_STORE, cdisc.metadata.store or "
                    + "cdisc.metadata.store.default")), warnings::toString);
            assertNull(System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY));
        }
        finally
        {
            restoreProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT, savedDefault);
        }
    }


    /**
     * Without {@code from-dir} the pickles come from the configured source archive: repository,
     * ref, path inside the archive and URL template, each as configured. A local server stands in
     * for the forge and records what was asked of it.
     */
    @Test
    void withoutFromDirTheConfiguredArchiveIsDownloadedAndSeeded(@TempDir Path root)
        throws IOException
    {
        byte[] archive = archiveWithPickleUnder(root, "repo-v7/meta/pkl/");
        List<String> requested = new java.util.concurrent.CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            requested.add(exchange.getRequestURI().toString());
            boolean known = "/forge/repo/download/v7.tgz"
                    .equals(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(known ? 200 : 404, known ? archive.length : -1);
            if (known)
            {
                exchange.getResponseBody().write(archive);
            }
            exchange.close();
        });
        server.start();
        try
        {
            Path target = root.resolve("metadata-cache.zip");
            CorejProperties props = new CorejProperties();
            CorejProperties.CacheSeed seed = props.getCacheSeed();
            seed.setEnabled(true);
            seed.setRepoUri("http://127.0.0.1:" + server.getAddress().getPort() + "/forge/repo");
            seed.setRef("v7");
            seed.setRepoPath("meta/pkl");
            seed.setArchiveUrlTemplate("{repo}/download/{ref}.tgz");
            seed.setTargetStore(target.toString());

            new CacheSeedInitializer(props).run(new DefaultApplicationArguments());

            assertEquals(List.of("/forge/repo/download/v7.tgz"), requested);
            try (MetadataStore opened = MetadataStore.open(target))
            {
                assertEquals(List.of("sdtmct-2024-09-27"), opened.publishedCtPackages(),
                        "the pickle under the configured repo-path was seeded");
            }
        }
        finally
        {
            server.stop(0);
        }
    }


    /** A gzipped tar holding the CT pickle of {@link #pickleDir} under {@code aEntryDir}. */
    private static byte[] archiveWithPickleUnder(Path aRoot, String aEntryDir) throws IOException
    {
        byte[] pickle = Files.readAllBytes(pickleDir(aRoot).resolve("sdtmct-2024-09-27.pkl"));
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (org.apache.commons.compress.archivers.tar.TarArchiveOutputStream tar = new org.apache.commons.compress.archivers.tar.TarArchiveOutputStream(
                new java.util.zip.GZIPOutputStream(bytes)))
        {
            org.apache.commons.compress.archivers.tar.TarArchiveEntry entry = new org.apache.commons.compress.archivers.tar.TarArchiveEntry(
                    aEntryDir + "sdtmct-2024-09-27.pkl");
            entry.setSize(pickle.length);
            tar.putArchiveEntry(entry);
            tar.write(pickle);
            tar.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }


    @Test
    void defaultsLeaveSeedingDisabled()
    {
        CorejProperties.CacheSeed seed = new CorejProperties().getCacheSeed();

        assertFalse(seed.isEnabled(), "seeding must be opt-in");
        assertFalse(seed.isRefresh());
        assertFalse(seed.isFromApi());
        assertNull(seed.getRepoUri());
        assertNull(seed.getFromDir());
        assertNull(seed.getTargetStore());
    }
}
