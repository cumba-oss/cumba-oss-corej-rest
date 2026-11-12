package net.cumba.corej.rest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.cumba.datatable.metadatacache.MetadataCacheLocator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The REST service's row of the PLAN-feature-profile-directory path matrix (PD-Q4: today's path),
 * with seeding OFF (the default): {@link CorejRestApplication#publishApplicationDefaults(String)}
 * maps only the store's default tier, so the engine's own channel stays unset (P0 F4).
 *
 * <p>
 * ⚑ OSS twin: the internal test also drives the manager's library-side store resolution
 * ({@code StoreResolution}), part of the local manager's metadata store feature, which is not
 * ported; this copy keeps the engine-channel half of that test.
 * </p>
 *
 * <p>
 * ⚠ The home is a {@link TempDir}; no test moves {@code user.home}.
 * </p>
 */
class CorejRestApplicationDefaultsTest
{

    private static final List<String> TOUCHED = List.of(
            MetadataCacheLocator.SP_METADATA_STORE_DEFAULT, MetadataCacheLocator.SP_METADATA_STORE,
            MetadataCacheLocator.SP_METADATA_STORE_LOCKED);

    private final Map<String, String> saved = new HashMap<>();

    @BeforeEach
    void clearProperties()
    {
        for (String key : TOUCHED)
        {
            String value = System.getProperty(key);
            if (value != null)
            {
                saved.put(key, value);
            }
            System.clearProperty(key);
        }
    }


    @AfterEach
    void restoreProperties()
    {
        for (String key : TOUCHED)
        {
            String value = saved.get(key);
            if (value == null)
            {
                System.clearProperty(key);
            }
            else
            {
                System.setProperty(key, value);
            }
        }
    }


    /**
     * The default tier is the home store; a value set from outside is kept; a blank one counts as
     * unset; no home, or an unusable one, falls back to the working directory.
     */
    @Test
    void theDefaultTierIsTheHomeStoreUnlessSetFromOutside(@TempDir Path aHome)
    {
        CorejRestApplication.publishApplicationDefaults(aHome.toString());
        assertEquals(aHome.resolve(".cumbaDataBrowser").resolve("metadata-cache.zip").toString(),
                System.getProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT));

        System.setProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT, "/srv/store.zip");
        CorejRestApplication.publishApplicationDefaults(aHome.toString());
        assertEquals("/srv/store.zip",
                System.getProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT));

        System.setProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT, " ");
        CorejRestApplication.publishApplicationDefaults(null);
        assertEquals(
                Path.of(".").resolve(".cumbaDataBrowser").resolve("metadata-cache.zip").toString(),
                System.getProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT));
        assertEquals(Path.of(".").resolve(".cumbaDataBrowser"),
                CorejRestApplication.applicationDirectory("bad\0home"));
    }


    /** Seeding off: the engine's {@code cdisc.metadata.store} stays unset. */
    @Test
    void withSeedingOffTheEngineChannelStaysUnset(@TempDir Path aHome)
    {
        assumeTrue(System.getenv(MetadataCacheLocator.ENV_METADATA_STORE) == null,
                "an ambient metadata store outranks the default tier");
        CorejRestApplication.publishApplicationDefaults(aHome.toString());
        assertNull(System.getProperty(MetadataCacheLocator.SP_METADATA_STORE),
                "only the default tier is mapped, never the engine's channel");
    }
}
