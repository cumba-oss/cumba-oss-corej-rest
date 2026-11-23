package net.cumba.corej.rest.config;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.cumba.cdisc.metadata.store.MetadataStore;
import net.cumba.cdisc.metadata.store.MetadataStoreFixtures;
import net.cumba.cdisc.metadata.store.ReferenceListFixtures;
import net.cumba.cdisc.metadata.store.StoreProvenance;
import net.cumba.cdisc.metadata.store.seed.StoreErrata;
import net.cumba.cdisc.metadata.store.seed.StoreReferenceLists;
import net.cumba.corej.rest.LogbackCapture;
import net.razorvine.pickle.Pickler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.DefaultApplicationArguments;

/**
 * The start-up re-seed on the shipped reference lists (PLAN-feature-store-iso3166-countries LOW-3,
 * CL-P56 MED-B): a store of this build's errata register whose reference lists are not this build's
 * is re-seeded WITHOUT {@code refresh}, the log naming both digests; a store whose part a NEWER
 * build wrote is left alone, byte for byte, with a WARN naming the revision; a current store is
 * left alone.
 */
class CacheSeedInitializerReferenceListsTest
{

    private static final String DEAD_FORGE = "http://127.0.0.1:1/forge/repo";

    @Test
    void aStoreWithOtherReferenceListsIsReseeded(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        MetadataStoreFixtures.populatedWriter().referenceLists(ReferenceListFixtures.iso("AAA"))
                .addProvenance(new StoreProvenance(StoreReferenceLists.PROVENANCE_SOURCE,
                        "sha256:" + "0".repeat(64) + " lists:ISO3166-1-ALPHA3@test-1", ""))
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(target);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pickleDir(root), target).run(new DefaultApplicationArguments());

            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.INFO).stream()
                    .anyMatch(m -> m.equals("Metadata store at " + target.toAbsolutePath()
                            + " holds reference lists sha256:" + "0".repeat(64) + ", this build's"
                            + " are " + StoreReferenceLists.shippedDigest() + ": re-seeding it so"
                            + " the build's reference lists apply")),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.INFO).toString());
        }
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertTrue(StoreReferenceLists.isCurrent(opened), "re-seeded with this build's lists");
            assertEquals(249, opened.referenceLists().codes("ISO3166-1-ALPHA3").size());
        }
    }


    @Test
    void aStoreWithoutReferenceListsIsReseeded(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        MetadataStoreFixtures.populatedWriter()
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(target);
        initializer(pickleDir(root), target).run(new DefaultApplicationArguments());
        try (MetadataStore opened = MetadataStore.open(target))
        {
            assertTrue(StoreReferenceLists.isCurrent(opened),
                    "a store seeded before the lists existed gains them on its own");
        }
    }


    @Test
    void aNewerBuildsPartIsNotReseededAndTheWarnNamesTheRevision(@TempDir Path root)
        throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        MetadataStoreFixtures.populatedWriter()
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""))
                .write(target);
        ReferenceListFixtures.replacePart(target,
                "{\"revision\":2,\"lists\":[]}".getBytes(StandardCharsets.UTF_8));
        byte[] before = Files.readAllBytes(target);
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pickleDir(root), target).run(new DefaultApplicationArguments());

            assertEquals(List.of("Metadata store at " + target.toAbsolutePath() + ": the metadata"
                    + " store's reference lists were written by a newer build (revision 2); not"
                    + " re-seeding them"), log.messagesAt(ch.qos.logback.classic.Level.WARN));
            assertFalse(log.messagesAt(ch.qos.logback.classic.Level.INFO).stream()
                    .anyMatch(m -> m.startsWith("Metadata store seeded")));
        }
        assertArrayEquals(before, Files.readAllBytes(target), "the store is left alone");
    }


    /**
     * RV-P56T2 LOW-2: a stale errata register still re-seeds the store, and a published re-seed
     * replaces a newer build's lists with this build's, so the WARN must not say "not re-seeding
     * them" (the fixture's one-package seed is not published; the wording is the claim here).
     */
    @Test
    void aNewerBuildsPartUnderStaleErrataIsReplacedAndTheWarnSaysSo(@TempDir Path root)
        throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        MetadataStoreFixtures.populatedWriter()
                .addProvenance(
                        new StoreProvenance("errata-register", "sha256:" + "0".repeat(64), ""))
                .write(target);
        ReferenceListFixtures.replacePart(target,
                "{\"revision\":2,\"lists\":[]}".getBytes(StandardCharsets.UTF_8));
        try (LogbackCapture log = new LogbackCapture(CacheSeedInitializer.class,
                ch.qos.logback.classic.Level.TRACE))
        {
            initializer(pickleDir(root), target).run(new DefaultApplicationArguments());

            assertTrue(log.messagesAt(ch.qos.logback.classic.Level.WARN)
                    .contains("Metadata store at " + target.toAbsolutePath() + ": the metadata"
                            + " store's reference lists were written by a newer build (revision"
                            + " 2); the errata re-seed below replaces them with this build's"
                            + " once it is published"),
                    () -> log.messagesAt(ch.qos.logback.classic.Level.WARN).toString());
        }
    }


    @Test
    void aCurrentStoreIsLeftAlone(@TempDir Path root) throws IOException
    {
        Path target = root.resolve("metadata-cache.zip");
        currentStore().write(target);
        byte[] before = Files.readAllBytes(target);
        initializer(pickleDir(root), target).run(new DefaultApplicationArguments());
        assertArrayEquals(before, Files.readAllBytes(target));
    }


    /**
     * The populated fixture store recording this build's errata register and reference lists — what
     * a test that expects start-up to leave a store alone must write.
     */
    static net.cumba.cdisc.metadata.store.MetadataStoreWriter currentStore()
    {
        return MetadataStoreFixtures.populatedWriter()
                .referenceLists(ReferenceListFixtures.iso("USA"))
                .addProvenance(
                        new StoreProvenance(StoreReferenceLists.PROVENANCE_SOURCE,
                                StoreReferenceLists.shippedDigest()
                                        + " lists:ISO3166-1-ALPHA3@cldr-49",
                                ""))
                .addProvenance(
                        new StoreProvenance("errata-register", StoreErrata.shippedDigest(), ""));
    }


    private static CacheSeedInitializer initializer(Path aFromDir, Path aTargetStore)
    {
        CorejProperties props = new CorejProperties();
        CorejProperties.CacheSeed seed = props.getCacheSeed();
        seed.setEnabled(true);
        seed.setRepoUri(DEAD_FORGE);
        seed.setFromDir(aFromDir.toString());
        seed.setTargetStore(aTargetStore.toString());
        seed.setRefresh(false);
        return new CacheSeedInitializer(props);
    }


    /** A one-package pickle folder, the {@code CacheSeedInitializerTest} fixture's shape. */
    private static Path pickleDir(Path aRoot) throws IOException
    {
        Path dir = Files.createDirectories(aRoot.resolve("pkl"));
        Map<String, Object> ct = new java.util.LinkedHashMap<>();
        ct.put("package", "sdtmct-2024-09-27");
        ct.put("codelists", List.of());
        Files.write(dir.resolve("sdtmct-2024-09-27.pkl"), new Pickler().dumps(ct));
        return dir;
    }
}
