package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import net.cumba.cdisc.metadata.store.CodetableFixtures;
import net.cumba.cdisc.metadata.store.MetadataStoreWriter;
import net.cumba.cdisc.metadata.store.StoredCodetables;
import net.cumba.cdisc.metadata.store.seed.codetable.CodetableFolderReader;
import net.cumba.corej.core.RulePackageManifest;
import net.cumba.corej.core.metadata.store.StoreMetadataProviderFactory;
import net.cumba.corej.rest.config.CorejProperties;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for {@link MetaController}. The effective rules directory is pointed at a temp dir via
 * the {@code corej.rules.dir} system property (the {@code COREJ_RULES_DIR} env var is unset in the
 * test environment, so the property wins). The controller reads the family-scoped packs it exposes
 * from the directory's {@code packages.json} manifest, so every fixture writes one.
 */
@org.junit.jupiter.api.extension.ExtendWith(net.cumba.corej.rest.HomeStaysCleanExtension.class)
class MetaControllerTest
{

    @TempDir
    Path rulesDir;

    private @Nullable String savedStoreProperty;

    @org.junit.jupiter.api.BeforeEach
    void saveStoreProperty()
    {
        savedStoreProperty = System.getProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
    }


    @AfterEach
    void clearProperty()
    {
        System.clearProperty("corej.rules.dir");
        if (savedStoreProperty == null)
        {
            System.clearProperty(StoreMetadataProviderFactory.STORE_PROPERTY);
        }
        else
        {
            System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, savedStoreProperty);
        }
    }


    private static String pack(String coreId, String useCase)
    {
        String uc = useCase == null ? "" : ",\"Scope\":{\"Use_Case\":\"" + useCase + "\"}";
        return "{\"rules\":{\"u\":{\"Core\":{\"Id\":\"" + coreId + "\"}" + uc + "}}}";
    }


    /** Writes {@code packages.json} describing the given family-scoped entries. */
    private void writeManifest(RulePackageManifest.Entry... entries) throws IOException
    {
        new RulePackageManifest("test", List.of(entries)).writeTo(rulesDir);
    }


    /**
     * ⚑ Plan 2 (R1/R5) — this was {@code runOptionsGroupsFamiliesStandardsAndVersions}. The
     * endpoint no longer groups by family/standard/version and has no {@code defaultFamily}: a run
     * names PACKAGES, so the run form gets a flat list of selectable short names, each carrying its
     * display fields and the CDISC Library products it declares.
     */
    @Test
    void runOptionsListsTheSelectablePackages() throws IOException
    {
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-4.json"), pack("CORE-1", null));
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-3.json"), pack("CORE-2", null));
        Files.writeString(rulesDir.resolve("rules-cdisc-adamig-1-3.json"), pack("CORE-3", null));
        Files.writeString(rulesDir.resolve("rules-fda-sdtmig-3-4.json"), pack("FDA-1", null));
        writeManifest(
                new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-4.json", "CDISC", "sdtmig",
                        "3-4", 1, List.of()),
                new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-3.json", "CDISC", "sdtmig",
                        "3-3", 1, List.of()),
                new RulePackageManifest.Entry("rules-cdisc-adamig-1-3.json", "CDISC", "adamig",
                        "1-3", 1, List.of()),
                new RulePackageManifest.Entry("rules-fda-sdtmig-3-4.json", "FDA", "sdtmig", "3-4",
                        1, List.of()));
        System.setProperty("corej.rules.dir", rulesDir.toString());

        MetaController.RunOptions opts = new MetaController().runOptions();

        // Every manifested package, by the short name a run passes as rulesPackages, sorted.
        assertThat(opts.packages()).extracting(MetaController.PackageOption::name).containsExactly(
                "cdisc-adamig-1-3", "cdisc-sdtmig-3-3", "cdisc-sdtmig-3-4", "fda-sdtmig-3-4");

        // The display fields still come straight from the manifest entry.
        MetaController.PackageOption fda = opts.packages().stream()
                .filter(o -> o.name().equals("fda-sdtmig-3-4")).findFirst().orElseThrow();
        assertThat(fda.family()).isEqualTo("FDA");
        assertThat(fda.standard()).isEqualTo("sdtmig");
        assertThat(fda.version()).isEqualTo("3-4");
        assertThat(fda.ruleCount()).isEqualTo(1);
        // These manifest entries declare no library standards (the R6 array is optional).
        assertThat(fda.standards()).isEmpty();

        assertThat(opts.defineVersions()).containsExactly("2.1.0", "2.0.0", "1.0.0");
    }


    /**
     * Review rounds 1-2 (L3/L2): the picker offers codes only from a {@code Use_Case} value the
     * loader accepts ({@code ScopeMatcher.isWellFormedUseCaseValue}, R-4.10 / R-4.10a). A value the
     * loader rejects — its rule load-errors and never runs — contributes nothing, even when a code
     * inside it looks fine: {@code " NONCLIN ,"} (padding + stray comma), {@code "nonclin"} (lower
     * case), {@code "INDH;PROD, X1"} (one non-code), {@code "PROD, PROD"} (a repeat).
     */
    @Test
    void rulesOffersCodesOnlyFromValuesTheLoaderAccepts() throws IOException
    {
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-4.json"), "{\"rules\":{"
                + "\"a\":{\"Core\":{\"Id\":\"CORE-1\"},\"Scope\":{\"Use_Case\":\"INDH;PROD, X1\"}},"
                + "\"b\":{\"Core\":{\"Id\":\"CORE-2\"},\"Scope\":{\"Use_Case\":\" NONCLIN ,\"}},"
                + "\"c\":{\"Core\":{\"Id\":\"CORE-3\"},\"Scope\":{\"Use_Case\":\"nonclin\"}},"
                + "\"d\":{\"Core\":{\"Id\":\"CORE-4\"},\"Scope\":{\"Use_Case\":\"PROD, PROD\"}},"
                + "\"e\":{\"Core\":{\"Id\":\"CORE-5\"},\"Scope\":{\"Use_Case\":\"INDH, PROD\"}}}}");
        writeManifest(new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-4.json", "CDISC",
                "sdtmig", "3-4", 5, List.of()));
        System.setProperty("corej.rules.dir", rulesDir.toString());

        MetaController.RuleOptions ruleOptions = new MetaController().rules("cdisc-sdtmig-3-4");

        assertThat(ruleOptions.useCases()).containsExactly("INDH", "PROD");
    }


    @Test
    void aPackageNameThatLeavesTheRulesDirectoryIsRefused() throws IOException
    {
        // RS21: the name was concatenated into rules-<name>.json unchecked; with a rules-x
        // directory present, x/../../outside resolved to a file OUTSIDE the rules directory
        Path rules = rulesDir.resolve("rules");
        Files.createDirectories(rules.resolve("rules-x"));
        Files.writeString(rulesDir.resolve("outside.json"), pack("CORE-OUTSIDE", null));
        System.setProperty("corej.rules.dir", rules.toString());

        for (String bad : List.of("x/../../outside", "../outside", "a\\b", "", ".hidden"))
        {
            assertThatThrownBy(() -> new MetaController().rules(bad)).as(bad)
                    .isInstanceOf(ResponseStatusException.class)
                    .satisfies(e -> assertThat(((ResponseStatusException) e).getStatusCode())
                            .isEqualTo(HttpStatus.BAD_REQUEST));
        }
        assertThat(new MetaController().rules("cdisc-sdtmig-3-4").rules()).isEmpty();
    }


    @Test
    void aValidPackageNameIsServedUnderARulesDirectoryOfDot()
    {
        // RB8 3: with corej.rules.dir=. the containment check compared "." normalised (the empty
        // path) with the parent of "rules-<name>.json" normalised (null), so EVERY valid package
        // was refused with 400. The module directory has no rules-*.json, so the answer is empty.
        System.setProperty("corej.rules.dir", ".");
        assertThat(new MetaController().rules("cdisc-sdtmig-3-4").rules()).isEmpty();
        assertThatThrownBy(() -> new MetaController().rules("../outside"))
                .isInstanceOf(ResponseStatusException.class);
    }


    @Test
    void rulesReturnsCoreIdsAndUseCasesForThePackage() throws IOException
    {
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-4.json"), "{\"rules\":{"
                + "\"a\":{\"Core\":{\"Id\":\"CORE-1\"},\"Scope\":{\"Use_Case\":\"INDH, PROD\"}},"
                + "\"b\":{\"Core\":{\"Id\":\"CORE-2\"},\"Scope\":{\"Use_Case\":\"INDH\"}},"
                // A top-level Use_Case is not the rule model's shape (Scope binds it), so
                // it is not offered. The fixture used to put BOTH tokens here, which is
                // how the picker's real read (a key no package carries) stayed green.
                + "\"c\":{\"Core\":{\"Id\":\"CORE-3\"},\"Use_Case\":\"NONCLIN\"}}}");
        writeManifest(new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-4.json", "CDISC",
                "sdtmig", "3-4", 2, List.of()));
        System.setProperty("corej.rules.dir", rulesDir.toString());

        MetaController.RuleOptions ruleOptions = new MetaController().rules("cdisc-sdtmig-3-4");

        assertThat(ruleOptions.rules()).extracting(MetaController.RuleOption::id)
                .containsExactly("CORE-1", "CORE-2", "CORE-3");
        assertThat(ruleOptions.useCases()).containsExactly("INDH", "PROD");
    }


    @Test
    void rulesIsScopedToTheNamedPackage() throws IOException
    {
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-4.json"), pack("CORE-1", null));
        Files.writeString(rulesDir.resolve("rules-fda-sdtmig-3-4.json"), pack("FDA-1", null));
        writeManifest(
                new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-4.json", "CDISC", "sdtmig",
                        "3-4", 1, List.of()),
                new RulePackageManifest.Entry("rules-fda-sdtmig-3-4.json", "FDA", "sdtmig", "3-4",
                        1, List.of()));
        System.setProperty("corej.rules.dir", rulesDir.toString());

        // Naming the CDISC package sees only the CDISC pack...
        assertThat(new MetaController().rules("cdisc-sdtmig-3-4").rules())
                .extracting(MetaController.RuleOption::id).containsExactly("CORE-1");
        // ...and naming the FDA package sees only the FDA pack.
        assertThat(new MetaController().rules("fda-sdtmig-3-4").rules())
                .extracting(MetaController.RuleOption::id).containsExactly("FDA-1");
    }


    @Test
    void rulesReturnsDescriptionsWhenPresent() throws IOException
    {
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-4.json"),
                "{\"rules\":{\"u\":{\"Core\":{\"Id\":\"CORE-1\"},"
                        + "\"Description\":\"USUBJID is required\"}}}");
        writeManifest(new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-4.json", "CDISC",
                "sdtmig", "3-4", 1, List.of()));
        System.setProperty("corej.rules.dir", rulesDir.toString());

        MetaController.RuleOptions ruleOptions = new MetaController().rules("cdisc-sdtmig-3-4");

        assertThat(ruleOptions.rules()).singleElement().satisfies(r ->
        {
            assertThat(r.id()).isEqualTo("CORE-1");
            assertThat(r.description()).isEqualTo("USUBJID is required");
        });
    }


    @Test
    void rulesIsEmptyForUnknownPack() throws IOException
    {
        Files.writeString(rulesDir.resolve("rules-cdisc-sdtmig-3-4.json"), pack("CORE-1", null));
        writeManifest(new RulePackageManifest.Entry("rules-cdisc-sdtmig-3-4.json", "CDISC",
                "sdtmig", "3-4", 1, List.of()));
        System.setProperty("corej.rules.dir", rulesDir.toString());

        // A known pack resolves ...
        assertThat(new MetaController().rules("cdisc-sdtmig-3-4").rules())
                .extracting(MetaController.RuleOption::id).containsExactly("CORE-1");
        // ... and an unknown pack is empty, not an error.
        assertThat(new MetaController().rules("cdisc-sendig-9-9").rules()).isEmpty();
    }


    /**
     * G-350 V1: the store-status endpoint reports the codetables part of the store the runs read —
     * seeded (editions, revision), outdated, not seeded; UNKNOWN without a store.
     */
    @Test
    void storeStatusReportsTheCodetablesPart(@TempDir Path aDir) throws IOException
    {
        assertThat(new MetaController().storeStatus())
                .isEqualTo(MetaController.StoreStatus.UNKNOWN);

        Path seeded = aDir.resolve("seeded.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of())
                .codetables(CodetableFixtures.seeded()).write(seeded);
        MetaController.StoreStatus st = controllerOver(seeded).storeStatus();
        assertThat(st.codetables()).isEqualTo("SEEDED");
        assertThat(st.editions()).containsExactly("DD@2023-06-30", "ONCOLOGY@2026-09-25");
        assertThat(st.readerRevision()).isEqualTo(CodetableFolderReader.REVISION);
        assertThat(st.line()).isEqualTo("Codetables: seeded (DD@2023-06-30, ONCOLOGY@2026-09-25;"
                + " reader revision " + CodetableFolderReader.REVISION + ")");

        Path outdated = aDir.resolve("outdated.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of())
                .codetables(CodetableFixtures.seeded(0)).write(outdated);
        st = controllerOver(outdated).storeStatus();
        assertThat(st.codetables()).isEqualTo("OUTDATED");
        assertThat(st.line()).startsWith("Codetables: outdated: re-seed");

        Path plain = aDir.resolve("plain.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of()).write(plain);
        st = controllerOver(plain).storeStatus();
        assertThat(st.codetables()).isEqualTo("NOT_SEEDED");
        assertThat(st.editions()).isEmpty();
        assertThat(st.line()).contains("corej.cache-seed.codetables-dir");
    }


    /**
     * {@code PLAN-engine-corpus-unowned-gaps} UG-4 (U-12): a part a newer build's reader wrote is
     * NOT_SEEDED (this build does not bind it) but is never worded "not seeded": the line names
     * both revisions and offers no re-seed, and {@code readerRevision} is the part's.
     */
    @Test
    void aPartOfANewerBuildIsNamedNotOfferedAReseed()
    {
        int newer = CodetableFolderReader.REVISION + 1;
        for (boolean seeding : new boolean[]
        {
                false, true
        })
        {
            MetaController.StoreStatus st = MetaController.StoreStatus
                    .of(StoredCodetables.fromNewerReader(newer), seeding);
            assertThat(st.codetables()).isEqualTo("NOT_SEEDED");
            assertThat(st.readerRevision()).isEqualTo(newer);
            assertThat(st.editions()).isEmpty();
            assertThat(st.line()).isEqualTo("Codetables: written by a newer build (reader revision "
                    + newer + " > " + CodetableFolderReader.REVISION
                    + "); this build does not read them and leaves them alone");
        }
        // the control: no part is still "not seeded" with its remedy, revision 0
        MetaController.StoreStatus none = MetaController.StoreStatus
                .of(StoredCodetables.notSeeded(), true);
        assertThat(none.readerRevision()).isZero();
        assertThat(none.line()).startsWith("Codetables: not seeded: re-seed");
    }


    private static MetaController controllerOver(Path aStore)
    {
        return controllerOver(aStore, false);
    }


    private static MetaController controllerOver(Path aStore, boolean aSeedingEnabled)
    {
        CorejProperties p = new CorejProperties();
        p.getCacheSeed().setTargetStore(aStore.toString());
        p.getCacheSeed().setEnabled(aSeedingEnabled);
        return new MetaController(p);
    }


    /**
     * Review REV-B M1: the folder is read only by a start-up seed, which runs only with
     * {@code corej.cache-seed.enabled=true} — so with seeding off the remedy of a part that is not
     * seeded or outdated names that switch (the {@code storeFormatRemedy} precedent), and with
     * seeding on it does not.
     */
    @Test
    void storeStatusRemedyNamesTheSeedingSwitchOnlyWhenSeedingIsOff(@TempDir Path aDir)
        throws IOException
    {
        Path plain = aDir.resolve("plain.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of()).write(plain);
        Path outdated = aDir.resolve("outdated.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of())
                .codetables(CodetableFixtures.seeded(0)).write(outdated);

        assertThat(controllerOver(plain, false).storeStatus().line())
                .isEqualTo("Codetables: not seeded: re-seed with corej.cache-seed.enabled=true,"
                        + " corej.cache-seed.codetables-dir and corej.cache-seed.refresh=true");
        assertThat(controllerOver(outdated, false).storeStatus().line())
                .isEqualTo("Codetables: outdated: re-seed with corej.cache-seed.enabled=true,"
                        + " corej.cache-seed.codetables-dir and corej.cache-seed.refresh=true");
        assertThat(controllerOver(plain, true).storeStatus().line()).isEqualTo(
                "Codetables: not seeded: re-seed with corej.cache-seed.codetables-dir and"
                        + " corej.cache-seed.refresh=true");
        assertThat(controllerOver(outdated, true).storeStatus().line())
                .isEqualTo("Codetables: outdated: re-seed with corej.cache-seed.codetables-dir and"
                        + " corej.cache-seed.refresh=true");
    }


    /**
     * Review REV-B L6: a configured store file that does not exist is not "no metadata store
     * configured" — the line says the configured file is missing, with this deployment's remedy.
     */
    @Test
    void aConfiguredButMissingStoreFileSaysSo(@TempDir Path aDir)
    {
        Path missing = aDir.resolve("absent.zip");

        MetaController.StoreStatus off = controllerOver(missing, false).storeStatus();
        assertThat(off.codetables()).isEqualTo("UNKNOWN");
        assertThat(off.line()).isEqualTo("Codetables: unknown (the configured metadata store file"
                + " does not exist: set corej.cache-seed.enabled=true to seed it at start-up, or"
                + " provision the file)");
        assertThat(controllerOver(missing, true).storeStatus().line()).isEqualTo("Codetables:"
                + " unknown (the configured metadata store file does not exist: check the start-up"
                + " log for the seeding failure)");

        // the system-property tier names a store as well
        System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, missing.toString());
        assertThat(new MetaController().storeStatus().line()).contains("does not exist");
    }


    /**
     * Review REV-B L6: an unchecked failure of the store's open answers the documented 503 with its
     * cause kept, not a 500.
     */
    @Test
    void anUncheckedOpenFailureIsTheDocumented503WithItsCause(@TempDir Path aDir)
    {
        IllegalStateException cause = new IllegalStateException("a part the reader refuses");
        assertThatThrownBy(() -> MetaController.statusOf(aDir.resolve("store.zip"), p ->
        {
            throw cause;
        }, false)).isInstanceOfSatisfying(ResponseStatusException.class, e ->
        {
            assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(e.getReason()).isEqualTo("the metadata store cannot be read");
            assertThat(e.getCause()).isSameAs(cause);
        });
    }


    @Test
    void runOptionsEmptyWhenRulesDirMissing()
    {
        System.setProperty("corej.rules.dir", rulesDir.resolve("does-not-exist").toString());
        assertThat(new MetaController().runOptions().packages()).isEmpty();
    }


    /**
     * ⭐ Plan 2 Phase 7 / R4 — the metadata-product picker's options.
     *
     * <p>
     * The run form offers the products in the spelling the CLI documents ({@code <group>/
     * <product>}), so the catalogue's {@code standards/} cache-key namespace is stripped and the
     * list is sorted for a stable picker. A key that does not carry the namespace passes through
     * untouched rather than being silently dropped — the catalogue is the authority on what exists,
     * and this mapping must not be able to hide one of its entries.
     * </p>
     *
     * <p>
     * ⚑ Asserted against a FIXED key set, never the live catalogue: the catalogue is built from
     * {@code CDISC_PICKLE_CACHE_DIR} / {@code CDISC_API_CACHE}, so a test reading it would pass
     * vacuously wherever neither is configured.
     * </p>
     */
    @Test
    void metadataProductOptionsStripTheNamespaceAndSort()
    {
        assertThat(MetaController.productOptions(new java.util.LinkedHashSet<>(
                List.of("standards/sdtmig/3-4", "standards/adam/adamig-1-3", "tig/1-0/adam"))))
                        .containsExactly("adam/adamig-1-3", "sdtmig/3-4", "tig/1-0/adam");
        assertThat(MetaController.productOptions(java.util.Set.of())).isEmpty();
    }


    /**
     * The form's three sources are independent: an empty rules directory must still offer the
     * Define-XML versions and the metadata products the catalogue enumerates.
     *
     * <p>
     * ⚑ Review R-17: this test's previous form read the LIVE catalogue and used {@code allSatisfy},
     * which passes vacuously on the empty list the catalogue returns wherever
     * {@code CDISC_PICKLE_CACHE_DIR} / {@code CDISC_API_CACHE} are unset — dropping the product
     * list from the endpoint entirely survived it. It now drives the assembly seam with a FIXED key
     * set (same discipline as {@link #metadataProductOptionsStripTheNamespaceAndSort}), so the
     * endpoint's assembly must actually map and carry the list.
     * </p>
     */
    @Test
    void runOptionsAlwaysCarriesTheDefineVersionsAndProductList()
    {
        System.setProperty("corej.rules.dir", rulesDir.toString());

        MetaController.RunOptions opts = new MetaController().runOptions(
                new java.util.LinkedHashSet<>(
                        List.of("standards/sdtmig/3-4", "standards/adam/adamig-1-3")),
                List.of("adamct-2024-03-29", "sdtmct-2024-03-29"));

        assertThat(opts.packages()).isEmpty();
        assertThat(opts.defineVersions()).contains("2.1.0");
        assertThat(opts.metadataProducts()).containsExactly("adam/adamig-1-3", "sdtmig/3-4");
        // RS1 (C4): the assembly carries the store's CT list as handed over
        assertThat(opts.ctPackages()).containsExactly("adamct-2024-03-29", "sdtmct-2024-03-29");
    }


    /**
     * {@code PLAN-feature-rest-report-surface} RS1 (C4): {@code run-options} offers the CT packages
     * the store the RUNS read holds — {@code heldCtPackageIds()}, in the store's sorted order — so
     * the web form's CT Packages picker can only name a package the run can serve. A published
     * package the store does not hold is not offered; the deployment's named store outranks an
     * ambient one, as for the products.
     */
    @Test
    void runOptionsOffersTheHeldCtPackagesOfTheStoreTheRunsReadSorted() throws IOException
    {
        writeManifest();
        System.setProperty("corej.rules.dir", rulesDir.toString());
        Path named = rulesDir.resolve("named-ct.zip");
        new MetadataStoreWriter()
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sdtmct-2024-03-29", List.of()))
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "adamct-2024-03-29", List.of()))
                .publishedCtPackages(
                        List.of("sdtmct-2024-03-29", "sdtmct-2025-03-28", "adamct-2024-03-29"))
                .productCatalogue(List.of()).write(named);
        Path ambient = rulesDir.resolve("ambient-ct.zip");
        new MetadataStoreWriter()
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sendct-2024-03-29", List.of()))
                .publishedCtPackages(List.of("sendct-2024-03-29")).productCatalogue(List.of())
                .write(ambient);
        System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, ambient.toString());
        CorejProperties props = new CorejProperties();
        props.getCacheSeed().setEnabled(false);
        props.getCacheSeed().setTargetStore(named.toString());

        assertThat(new MetaController(props).runOptions().ctPackages())
                .containsExactly("adamct-2024-03-29", "sdtmct-2024-03-29");
        // ... a deployment naming no store reads the ambient one
        assertThat(new MetaController().runOptions().ctPackages())
                .containsExactly("sendct-2024-03-29");
    }


    /**
     * RS1 (C4): no store configured, or a store that cannot be opened, offers no CT package and no
     * product; never a 500.
     */
    @Test
    void theStoreOfferIsEmptyWithoutAStoreOrWhenItDoesNotOpen(@TempDir Path dir)
    {
        MetaController.StoreOffer none = MetaController.storeOffer(null, store ->
        {
            throw new AssertionError("no store to open");
        }, false);
        assertThat(none.productKeys()).isEmpty();
        assertThat(none.ctPackages()).isEmpty();
        MetaController.StoreOffer unreadable = MetaController.storeOffer(dir.resolve("store.zip"),
                store ->
                {
                    throw new IOException("unreadable");
                }, false);
        assertThat(unreadable.productKeys()).isEmpty();
        assertThat(unreadable.ctPackages()).isEmpty();
    }


    /**
     * RV-O13-M-A L4: {@code run-options} opens the store the runs read ONCE for both of its offers
     * — the product catalogue and the held CT packages — where it used to open it twice (an open
     * inflates and hashes the whole store); a store-format problem is still the 503.
     */
    @Test
    void theStoreOfferOpensTheStoreOnce(@TempDir Path dir) throws IOException
    {
        Path store = dir.resolve("offer.zip");
        new MetadataStoreWriter()
                .addCtPackage(new net.cumba.cdisc.metadata.store.StoredCtPackage(
                        "sdtmct-2024-03-29", List.of()))
                .publishedCtPackages(List.of("sdtmct-2024-03-29", "sdtmct-2025-03-28"))
                .productCatalogue(List.of("standards/sdtmig/3-4", "standards/adam/adamig-1-3"))
                .write(store);
        java.util.concurrent.atomic.AtomicInteger opens = new java.util.concurrent.atomic.AtomicInteger();
        MetaController.StoreOffer offer = MetaController.storeOffer(store, path ->
        {
            opens.incrementAndGet();
            return net.cumba.cdisc.metadata.store.MetadataStore.open(path);
        }, false);
        assertThat(offer.productKeys()).containsExactly("standards/sdtmig/3-4",
                "standards/adam/adamig-1-3");
        assertThat(offer.ctPackages()).containsExactly("sdtmct-2024-03-29");
        assertThat(opens.get()).as("one open for both offers").isEqualTo(1);

        assertThatThrownBy(() -> MetaController.storeOffer(store, path ->
        {
            throw new net.cumba.cdisc.metadata.store.StoreFormatException(path, 4, 5);
        }, true)).isInstanceOfSatisfying(ResponseStatusException.class,
                e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }


    /**
     * REST L4 (review round 1): an OLD-FORMAT configured store must not read as "no products" —
     * that is what "no store configured" looks like, and every run on it fails. The endpoint
     * answers 503 naming the format problem and this surface's remedy, which depends on the seeding
     * switch.
     */
    @Test
    void runOptionsAnswers503ForAnOldFormatStoreInsteadOfAnEmptyProductList() throws IOException
    {
        writeManifest();
        System.setProperty("corej.rules.dir", rulesDir.toString());
        Path store = rulesDir.resolve("metadata-cache.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of())
                .productCatalogue(List.of("standards/sdtmig/3-4")).write(store);
        System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, store.toString());
        assertThat(new MetaController().runOptions().metadataProducts())
                .containsExactly("sdtmig/3-4");

        relabelFormatVersion(store, 1);

        ResponseStatusException refused = org.junit.jupiter.api.Assertions.assertThrows(
                ResponseStatusException.class, () -> new MetaController().runOptions());
        assertThat(refused.getStatusCode().value()).isEqualTo(503);
        assertThat(refused.getReason()).contains("is format 1")
                .contains("corej.cache-seed.enabled=true").doesNotContain("start-up log");

        CorejProperties seeding = new CorejProperties();
        seeding.getCacheSeed().setEnabled(true);
        ResponseStatusException seedingOn = org.junit.jupiter.api.Assertions.assertThrows(
                ResponseStatusException.class, () -> new MetaController(seeding).runOptions());
        assertThat(seedingOn.getReason()).contains("did not replace this store");

        // Review round 2 (M-NEWER): a NEWER-build store answers 503 with the upgrade remedy.
        relabelFormatVersion(store, 99);
        ResponseStatusException newer = org.junit.jupiter.api.Assertions.assertThrows(
                ResponseStatusException.class, () -> new MetaController().runOptions());
        assertThat(newer.getStatusCode().value()).isEqualTo(503);
        assertThat(newer.getReason()).contains("written by a newer build")
                .contains("Upgrade this service").doesNotContain("upgrade this tool")
                .doesNotContain("Set corej.cache-seed.enabled=true");
    }


    /**
     * Review round 3 (M-REST-TIER): the product list is the catalogue of the store the RUNS read. A
     * deployment naming {@code target-store=B} with seeding DISABLED (so the initializer never runs
     * and publishes nothing) used to answer an empty list - and an ambient property store A of
     * another format used to answer 503 - while every run read B. The named store outranks both,
     * exactly as it does for the run.
     */
    @Test
    void runOptionsListsTheProductsOfTheDeploymentsNamedStoreNotTheAmbientOne() throws IOException
    {
        writeManifest();
        System.setProperty("corej.rules.dir", rulesDir.toString());
        Path named = rulesDir.resolve("named-b.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of())
                .productCatalogue(List.of("standards/adam/adamig-1-3")).write(named);
        CorejProperties props = new CorejProperties();
        props.getCacheSeed().setEnabled(false);
        props.getCacheSeed().setTargetStore(named.toString());

        // Nothing ambient at all (seeding disabled ⇒ nothing was published).
        assertThat(new MetaController(props).runOptions().metadataProducts())
                .containsExactly("adam/adamig-1-3");

        // An ambient property store of another format does not veto the named one.
        Path ambient = rulesDir.resolve("ambient-old.zip");
        new MetadataStoreWriter().publishedCtPackages(List.of())
                .productCatalogue(List.of("standards/sdtmig/3-4")).write(ambient);
        relabelFormatVersion(ambient, 1);
        System.setProperty(StoreMetadataProviderFactory.STORE_PROPERTY, ambient.toString());
        assertThat(new MetaController(props).runOptions().metadataProducts())
                .containsExactly("adam/adamig-1-3");
        // ... whereas a deployment naming NO store reads the ambient one, and answers 503.
        org.junit.jupiter.api.Assertions.assertThrows(ResponseStatusException.class,
                () -> new MetaController().runOptions());
    }


    /** The relabel trick the store tests use: rewrite the manifest's formatVersion in place. */
    private static void relabelFormatVersion(Path aStore, int aVersion) throws IOException
    {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(aStore.toFile()))
        {
            Enumeration<? extends ZipEntry> names = zip.entries();
            while (names.hasMoreElements())
            {
                ZipEntry entry = names.nextElement();
                entries.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
            }
        }
        String manifest = new String(entries.get("manifest.json"), StandardCharsets.UTF_8);
        String relabelled = manifest.replaceFirst("\"formatVersion\" : \\d+",
                "\"formatVersion\" : " + aVersion);
        assertThat(relabelled).isNotEqualTo(manifest);
        entries.put("manifest.json", relabelled.getBytes(StandardCharsets.UTF_8));
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(aStore)))
        {
            for (Map.Entry<String, byte[]> entry : entries.entrySet())
            {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
    }


    /** A manifest that cannot be read lists no package; the endpoint does not fail. */
    @Test
    void anUnreadableManifestListsNoPackages() throws IOException
    {
        Files.writeString(rulesDir.resolve(RulePackageManifest.FILE_NAME), "{ not json");
        System.setProperty("corej.rules.dir", rulesDir.toString());

        assertThat(new MetaController().runOptions().packages()).isEmpty();
    }


    /** A package option never carries a null standards list, and keeps the one it is given. */
    @Test
    void aPackageOptionsStandardsAreNeverNull()
    {
        assertThat(new MetaController.PackageOption("p", "F", "s", "1", 0, null).standards())
                .isEmpty();
        assertThat(new MetaController.PackageOption("p", "F", "s", "1", 0, List.of("sdtmig/3-4"))
                .standards()).containsExactly("sdtmig/3-4");
    }
}
