package net.cumba.corej.rest.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import net.cumba.corej.core.VersionInfo;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Minimal service-info endpoint. Primarily a foundation smoke test that the Spring MVC + springdoc
 * (OpenAPI / Swagger UI) stack is wired up; the real validation endpoints arrive in the session /
 * check controllers.
 *
 * <p>
 * It also states the server's {@code capabilities} ({@code PLAN-feature-remote-collected-date-
 * convention} CDC-D1): the check-run request keys a client may need to know this server reads
 * before it sends them. The CLI asks before it forwards a declaration and refuses a server that
 * lacks the key, or that sends no list at all (one released before the list existed) — a server
 * whose lenient reader ignored an unknown key would otherwise run the check without it. Always
 * served, unlike {@code /v3/api-docs}, which an administrator may switch off.
 * </p>
 */
@RestController
@RequestMapping("/api/info")
@Tag(name = "info", description = "Service metadata")
public class InfoController
{

    private static final String SERVICE = "corej-cdisc-rest";

    /**
     * This module's Maven artifact id — the key {@link VersionInfo#forArtifact(String)} matches
     * against the {@code artifactId} recorded in each jar's filtered {@code version.properties}.
     *
     * <p>
     * ⛔ Deliberately <b>not</b> {@link #SERVICE}: the service name is the published
     * {@code spring.application.name} and is unrelated to the Maven coordinates. The two strings
     * differ, so passing the service name here would match no {@code version.properties} on the
     * classpath, and the endpoint would silently report {@code version: "unknown"}. This constant
     * must track {@code <artifactId>} in this module's pom; it is independent of
     * {@code ${revision}}, so a version bump cannot break it.
     * </p>
     */
    private static final String ARTIFACT_ID = "cumba-oss-corej-rest";

    private static final String VERSION = VersionInfo.forArtifact(ARTIFACT_ID).version();

    /**
     * The check-run request keys this server reads that a client asks for (CDC-D1), dotted for a
     * key inside another. ⛔ Each names a real key: the part before a {@code .} is a
     * {@code CheckRunRequest} component, the part after it a component of that component's record
     * type ({@code InfoControllerTest}) and a key its strict reader knows
     * ({@code CollectedDateCapabilitiesTest}); a name is permanent, as a client matches it
     * literally.
     */
    static final List<String> CAPABILITIES = List.of("collectedDates.monthNames",
            "collectedDates.layouts", "collectedDates.unknownTokens", "datasetDomains",
            "cdashScenarios", "ctPackages");

    /**
     * Service identity + version + capabilities. Used as a liveness probe and an OpenAPI smoke
     * endpoint. The version is the build's {@code ${revision}}, read from the module's
     * {@code version.properties}.
     */
    @GetMapping
    @Operation(summary = "Return service name, version and capabilities")
    public Info info()
    {
        return new Info(SERVICE, VERSION, CAPABILITIES);
    }

    /**
     * Service identity payload.
     *
     * <p>
     * Error Prone's {@code AvoidCommonTypeNames} objects that Info clashes with
     * {@code java.lang.ProcessHandle.Info}. Renaming it would rename the generated OpenAPI schema
     * component, which the SPA's checked-in {@code schema.d.ts} and {@code openapi.snapshot.json}
     * are compared against — a wide blast radius for a naming preference on a nested record that is
     * never imported unqualified.
     * </p>
     */
    @SuppressWarnings("AvoidCommonTypeNames")
    public record Info(String service, String version,
            @Schema(description = "The check-run request keys this server reads (dotted for a "
                    + "key inside another), so a client can refuse a server that would ignore "
                    + "one.") List<String> capabilities)
    {

        /** The list copied, unmodifiable. */
        public Info
        {
            capabilities = List.copyOf(capabilities);
        }
    }
}
