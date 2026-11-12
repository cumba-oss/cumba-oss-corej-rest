package net.cumba.corej.rest;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import net.cumba.corej.rest.config.CorejProperties;
import net.cumba.datatable.metadatacache.MetadataCacheLocator;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * Spring Boot entry point for the corej CDISC validation REST service. Exposes a session-oriented
 * validation API plus an auto-generated OpenAPI spec and Swagger UI (springdoc) at
 * {@code /swagger-ui.html}.
 */
@SpringBootApplication
@EnableConfigurationProperties(CorejProperties.class)
public class CorejRestApplication
{

    private static final Logger LOG = LoggerFactory.getLogger(CorejRestApplication.class);

    /** The data browser's per-user application directory, the home of the default store. */
    private static final String APP_DIR_NAME = ".cumbaDataBrowser";

    /** The default store's file name in {@link #APP_DIR_NAME}. */
    private static final String APP_STORE_FILE_NAME = "metadata-cache.zip";

    /**
     * Starts the Spring Boot application, after mapping the store's default tier
     * ({@link #publishApplicationDefaults(String)}).
     *
     * @param args
     *            the command-line arguments, passed unchanged to {@link SpringApplication}
     */
    public static void main(String[] args)
    {
        // PLAN-feature-profile-directory 2.4 (PD-Q4): before any manager is built - here, not in
        // CacheSeedInitializer, which is off unless corej.cache-seed.enabled
        publishApplicationDefaults(System.getProperty("user.home"));
        SpringApplication.run(CorejRestApplication.class, args);
    }


    /**
     * Maps the library input of the metadata store's default tier onto this service's path
     * (PLAN-feature-profile-directory 2.4, PD-Q4: the service keeps today's path and knows no
     * profile): publishes {@code cdisc.metadata.store.default} as
     * {@code <home>/.cumbaDataBrowser/metadata-cache.zip} unless it is already set (non-blank).
     *
     * <p>
     * ⚠ Only the default tier, never the engine's {@code cdisc.metadata.store}: with seeding off a
     * validation run's engine sees {@code target-store} / {@code CDISC_METADATA_STORE} /
     * {@code cdisc.metadata.store} only, while the manager paths that resolve the store through the
     * library (define enrichment, the store library) find this default — both as before. Dictionary
     * formats are off here ({@code LocalDataTableManager(false)}), so no dictionaries input is
     * mapped.
     * </p>
     *
     * @param aUserHome
     *            the {@code user.home} value; absent or not a usable path, the working directory
     *            stands in (logged), as the former library default did.
     */
    static void publishApplicationDefaults(@Nullable String aUserHome)
    {
        String current = System.getProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT);
        if (current == null || current.isBlank())
        {
            System.setProperty(MetadataCacheLocator.SP_METADATA_STORE_DEFAULT,
                    applicationDirectory(aUserHome).resolve(APP_STORE_FILE_NAME).toString());
        }
    }


    /**
     * The data browser's per-user application directory under {@code aUserHome}.
     *
     * @param aUserHome
     *            the {@code user.home} value, or {@code null}.
     * @return {@code <home>/.cumbaDataBrowser}; under the working directory when the home is absent
     *         or not a usable path (logged).
     */
    static Path applicationDirectory(@Nullable String aUserHome)
    {
        String home = aUserHome == null ? "." : aUserHome;
        Path base;
        try
        {
            base = Path.of(home);
        }
        catch (InvalidPathException ex)
        {
            LOG.warn(
                    "Ignoring unusable user.home \"{}\": {} Falling back to the working directory.",
                    home, ex.getMessage());
            base = Path.of(".");
        }
        return base.resolve(APP_DIR_NAME);
    }
}
