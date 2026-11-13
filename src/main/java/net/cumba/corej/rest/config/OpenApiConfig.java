package net.cumba.corej.rest.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.info.License;
import io.swagger.v3.oas.models.servers.Server;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Top-level OpenAPI document metadata (title, version, description) surfaced in the spec + UI. */
@Configuration
public class OpenApiConfig
{

    /**
     * Stable API contract version, independent of the build/artifact version (which is reported by
     * {@code /api/info}). Bump this only on a deliberate, contract-affecting API change.
     */
    public static final String API_VERSION = "1.0";

    /**
     * The OpenAPI document's top-level metadata: title, the contract version {@link #API_VERSION},
     * a short description of the session workflow, and the licence name.
     *
     * <p>
     * The one server is the RELATIVE {@code /}: the document's own origin. springdoc's generated
     * server is the URL of the request it answered, and behind the validator SPA's nginx that is
     * the upstream's own name ({@code Host: corej-rest:8080}, PLAN-oss-deploy-compose §2.3), which
     * a browser cannot resolve - Swagger UI's "Try it out" would target it, or mix content behind
     * TLS. This service reads no forwarded headers, so only a relative server is right in every
     * shape (review RV-O10-M M1).
     *
     * @return a new {@link OpenAPI} carrying the {@code info} block and the relative server;
     *         springdoc adds the paths
     */
    @Bean
    public OpenAPI corejOpenApi()
    {
        OpenAPI api = new OpenAPI().info(new Info().title("corej CDISC Validation API")
                .version(API_VERSION)
                .description("Session-oriented REST API over the corej CDISC validation engine: "
                        + "create a session, upload study files, start a check run, poll its "
                        + "status, and page through findings.")
                .license(new License().name("AGPL-3.0-only")
                        .url("https://www.gnu.org/licenses/agpl-3.0.txt")));
        return api.addServersItem(
                new Server().url("/").description("the origin this document is served from"));
    }
}
