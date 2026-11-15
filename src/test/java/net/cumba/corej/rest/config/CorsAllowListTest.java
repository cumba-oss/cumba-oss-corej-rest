package net.cumba.corej.rest.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.NestedTestConfiguration;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * {@code PLAN-feature-rest-report-surface} RS4 (CL-O13-P5b M2, M5, L1, L2): the split deployment's
 * CORS allow-list, driven over a real embedded server so the servlet filter chain is the one a
 * browser meets.
 *
 * <p>
 * With {@code corej.cors.allowed-origins} set: an allowed origin is answered with its own
 * {@code Access-Control-Allow-Origin} (never {@code *}) and no credentials header, a refused one
 * 403; the PATCH and DELETE preflights pass; an error answer — a 404 {@code ProblemDetail}, an
 * upload over the size cap — carries the header too; no header is exposed; and the allowed methods
 * cover every {@code /api/**} mapping (the methods guard). With the list empty: no CORS handling is
 * registered at all — a request whose {@code Origin} is not this service's own is served, POST
 * included, with no {@code Access-Control-*} header.
 * </p>
 */
@org.junit.jupiter.api.extension.ExtendWith(net.cumba.corej.rest.HomeStaysCleanExtension.class)
class CorsAllowListTest
{

    private static final String SPA = "https://spa.example.com";

    /** This API's own public origin behind its TLS proxy (Swagger UI is served there). */
    private static final String API_PUBLIC = "https://corej-api.example.com";

    private static HttpResponse<String> send(HttpRequest.Builder aRequest) throws Exception
    {
        try (HttpClient client = HttpClient.newHttpClient())
        {
            return client.send(aRequest.build(), BodyHandlers.ofString());
        }
    }


    private static List<String> corsHeaders(HttpResponse<?> aResponse)
    {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, List<String>> h : aResponse.headers().map().entrySet())
        {
            if (h.getKey().toLowerCase(java.util.Locale.ROOT).startsWith("access-control-"))
            {
                out.add(h.getKey());
            }
        }
        return out;
    }


    /**
     * The start-up checks of the list: exact origins, never a pattern, {@code *} or a blank — and
     * (RV-O13-M-A L1) never an entry that cannot equal a browser's {@code Origin}: no URI, no
     * http(s) scheme, no host, user information, a path, a query or a fragment. Such an entry used
     * to start and then never match, refusing the SPA it was meant to admit.
     */
    @Test
    void aPatternOrABlankOriginIsRefusedAndAnEmptyListRegistersNoFilter()
    {
        CorejProperties props = new CorejProperties();
        for (String bad : List.of("*", "https://*.example.com", " "))
        {
            props.getCors().setAllowedOrigins(List.of(SPA, bad));
            assertThatThrownBy(() -> new CorsConfig().corsFilter(props))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("corej.cors.allowed-origins");
        }
        Map<String, String> malformed = new java.util.LinkedHashMap<>();
        malformed.put("spa.example.com", "no http:// or https:// scheme");
        malformed.put("ftp://spa.example.com", "no http:// or https:// scheme");
        malformed.put("https://spa example.com", "not a URI");
        malformed.put("https://", "not a URI");
        malformed.put("https:///app", "no host");
        malformed.put("https://user@spa.example.com", "user information");
        malformed.put("https://spa.example.com/app", "a path");
        malformed.put("https://spa.example.com//", "a path");
        malformed.put("https://spa.example.com?x=1", "a query");
        malformed.put("https://spa.example.com#top", "a fragment");
        malformed.put("http://my_host:port", "no host");
        malformed.put("http://us_er@my_host:8080", "user information");
        for (Map.Entry<String, String> bad : malformed.entrySet())
        {
            props.getCors().setAllowedOrigins(List.of(SPA, bad.getKey()));
            assertThatThrownBy(() -> new CorsConfig().corsFilter(props)).as(bad.getKey())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("corej.cors.allowed-origins lists '" + bad.getKey() + "'")
                    .hasMessageContaining(bad.getValue());
        }
        // CONTROL: the exact shapes start - a port, plain http (a local split test), the single
        // trailing slash Spring trims, an IPv6 literal, a host name with an underscore (final
        // review R1 L3: java.net.URI answers no host for it, a browser sends it as the Origin)
        props.getCors()
                .setAllowedOrigins(List.of(SPA, "https://spa.example.com:8443",
                        "http://localhost:5173", "https://spa.example.com/",
                        "https://[2001:db8::1]:8443", "http://my_host:8080", "https://my_host"));
        assertThat(new CorsConfig().corsFilter(props).isEnabled()).isTrue();
        props.getCors().setAllowedOrigins(List.of());
        assertThat(new CorsConfig().corsFilter(props).isEnabled())
                .as("an empty list registers no CORS filter").isFalse();
        props.getCors().setAllowedOrigins(List.of(SPA));
        assertThat(new CorsConfig().corsFilter(props).isEnabled()).isTrue();
    }

    /** {@code corej.cors.allowed-origins} names the SPA's origin. */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties =
    {
            "corej.cors.allowed-origins=" + SPA + "," + API_PUBLIC,
            "spring.servlet.multipart.max-file-size=1KB",
            "spring.servlet.multipart.max-request-size=1KB"
    })
    class Configured
    {

        @LocalServerPort
        private int port;

        @Autowired
        private RequestMappingHandlerMapping handlerMapping;

        private HttpRequest.Builder request(String aPath)
        {
            return HttpRequest.newBuilder(URI.create("http://localhost:" + port + aPath));
        }


        @Test
        void anAllowedOriginIsAnsweredWithItselfWithoutCredentials() throws Exception
        {
            HttpResponse<String> r = send(request("/api/info").header("Origin", SPA).GET());
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.headers().allValues("Access-Control-Allow-Origin"))
                    .as("the exact origin, never *").containsExactly(SPA);
            assertThat(r.headers().firstValue("Access-Control-Allow-Credentials")).isEmpty();
            assertThat(r.headers().firstValue("Access-Control-Expose-Headers"))
                    .as("the SPA reads no response header (L1)").isEmpty();
        }


        @Test
        void aRefusedOriginIs403() throws Exception
        {
            HttpResponse<String> r = send(
                    request("/api/info").header("Origin", "https://evil.example.com").GET());
            assertThat(r.statusCode()).isEqualTo(403);
            assertThat(r.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        }


        @Test
        void thePatchAndDeletePreflightsPass() throws Exception
        {
            for (String method : List.of("PATCH", "DELETE"))
            {
                HttpResponse<String> r = send(request("/api/sessions/s-1").header("Origin", SPA)
                        .header("Access-Control-Request-Method", method)
                        .header("Access-Control-Request-Headers", "content-type")
                        .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
                assertThat(r.statusCode()).as(method).isEqualTo(200);
                assertThat(r.headers().allValues("Access-Control-Allow-Origin")).as(method)
                        .containsExactly(SPA);
                assertThat(String.join(",", r.headers().allValues("Access-Control-Allow-Methods")))
                        .as(method).contains(method);
                assertThat(r.headers().firstValue("Access-Control-Allow-Credentials")).as(method)
                        .isEmpty();
            }
        }


        /**
         * RV-O13-M-A M1, the documented behaviour: behind a TLS proxy every browser origin is
         * foreign to this service, the API's own public origin included — the proxy hands on its
         * own scheme://host, and no forwarded header is trusted (no
         * {@code server.forward-headers-strategy}). So a same-site caller — Swagger UI on the API's
         * public origin — is a cross-origin caller here: its POST passes only because that origin
         * is listed, and the same shape from an unlisted origin is refused 403, though its
         * {@code X-Forwarded-*} headers name exactly the origin it sends. Red if forwarded-header
         * trust were switched on (planted control: {@code server.forward-headers-strategy=native}
         * makes the unlisted POST same-origin, 201).
         */
        @Test
        void behindAProxyTheApisOwnPublicOriginPassesOnlyWhenListed() throws Exception
        {
            HttpResponse<String> listed = send(request("/api/sessions").header("Origin", API_PUBLIC)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-Host", "corej-api.example.com")
                    .POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(listed.statusCode()).as("the API's own public origin, listed")
                    .isEqualTo(201);
            assertThat(listed.headers().allValues("Access-Control-Allow-Origin"))
                    .containsExactly(API_PUBLIC);
            String unlisted = "https://corej-api-b.example.com";
            HttpResponse<String> refused = send(request("/api/sessions").header("Origin", unlisted)
                    .header("X-Forwarded-Proto", "https")
                    .header("X-Forwarded-Host", "corej-api-b.example.com")
                    .POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(refused.statusCode())
                    .as("the same shape, unlisted: the forwarded headers are not trusted")
                    .isEqualTo(403);
            assertThat(refused.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
        }


        /** M5: an exception handler's 404 problem is still readable cross-origin. */
        @Test
        void aCrossOrigin404ProblemCarriesTheAllowOrigin() throws Exception
        {
            HttpResponse<String> r = send(
                    request("/api/checks/no-such-run/status").header("Origin", SPA).GET());
            assertThat(r.statusCode()).isEqualTo(404);
            assertThat(r.headers().allValues("Access-Control-Allow-Origin")).containsExactly(SPA);
        }


        /**
         * M5: an upload over the multipart cap fails before the handler mapping
         * ({@code checkMultipart}); the filter has written its header already, so the SPA reads the
         * 413 instead of a network error.
         */
        @Test
        void anUploadOverTheCapCarriesTheAllowOrigin() throws Exception
        {
            HttpResponse<String> created = send(request("/api/sessions").header("Origin", SPA)
                    .POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(created.statusCode()).isEqualTo(201);
            String id = created.body().replaceAll(".*\"sessionId\"\\s*:\\s*\"([^\"]+)\".*", "$1");
            String boundary = "cors-boundary";
            String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; "
                    + "filename=\"dm.csv\"\r\nContent-Type: text/csv\r\n\r\n" + "x".repeat(8192)
                    + "\r\n--" + boundary + "--\r\n";
            HttpResponse<String> r = send(request("/api/sessions/" + id + "/files?filename=dm.csv")
                    .header("Origin", SPA)
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)));
            assertThat(r.statusCode()).isEqualTo(413);
            assertThat(r.headers().allValues("Access-Control-Allow-Origin")).containsExactly(SPA);
        }


        /**
         * L2, the methods guard: the allowed methods cover the methods of every {@code /api/**}
         * request mapping, read from the running handler mapping — a later endpoint with another
         * method cannot silently break the split shape. A mapping that names no method (it would
         * answer every method) fails as well.
         */
        @Test
        void theAllowedMethodsCoverEveryApiMapping()
        {
            Set<String> used = new TreeSet<>();
            int apiMappings = 0;
            for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet())
            {
                boolean api = info.getPatternValues().stream().anyMatch(p -> p.startsWith("/api/"));
                if (!api)
                {
                    continue;
                }
                apiMappings++;
                Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
                assertThat(methods).as("%s names its methods", info).isNotEmpty();
                methods.forEach(m -> used.add(m.name()));
            }
            assertThat(apiMappings).as("CONTROL: the /api mappings were found").isGreaterThan(20);
            assertThat(used).as("CONTROL: the session rename is a PATCH").contains("PATCH");
            assertThat(CorsConfig.ALLOWED_METHODS).containsAll(used);
        }
    }


    /** The default: {@code corej.cors.allowed-origins} empty. */
    @Nested
    @NestedTestConfiguration(NestedTestConfiguration.EnclosingConfiguration.OVERRIDE)
    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
    class Absent
    {

        @LocalServerPort
        private int port;

        /**
         * M2: no CORS handling at all — a request whose {@code Origin} is not this service's
         * scheme://host (what a proxy rewriting {@code Host} hands on) is served, a POST included,
         * and carries no {@code Access-Control-*} header. Red against a filter registered with an
         * empty origin list, which refuses the POST with 403.
         */
        @Test
        void aForeignOriginIsServedWithoutAnyCorsHeader() throws Exception
        {
            HttpResponse<String> get = send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/info"))
                            .header("Origin", SPA).GET());
            assertThat(get.statusCode()).isEqualTo(200);
            assertThat(corsHeaders(get)).isEmpty();
            HttpResponse<String> post = send(
                    HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/sessions"))
                            .header("Origin", SPA).POST(HttpRequest.BodyPublishers.noBody()));
            assertThat(post.statusCode()).isEqualTo(201);
            assertThat(corsHeaders(post)).isEmpty();
        }
    }
}
