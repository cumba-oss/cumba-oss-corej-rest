package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * PLAN-bugfix-define-xml-xxe red 13 (row S20): every {@code @RequestBody} endpoint of the coreJ
 * REST service, sent an XML body whose DOCTYPE declares an external {@code file:} and an
 * {@code http:} entity, referenced in every field. {@code jackson-dataformat-xml} is on this
 * service's class path (through the Define-XML parser), so whether Spring binds an XML body is not
 * obvious (RV-XX-9); this pins what was MEASURED ({@link #EXPECTED}: 415 or 400, never a bound XML
 * body), and that the attacker server sees no request and the marker is in no response or console
 * line, whatever the status code.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class RequestBodyXmlProbeTest
{

    @TempDir
    private static Path stagingBase;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> stagingBase.resolve("sessions").toString());
    }

    /**
     * Measured 2026-11-19 (red 13): what each endpoint answers an XML body. No XML message
     * converter is registered: the two endpoints whose controller reads the body through the
     * converters answer 415; create-session (an optional body) and start-check answer 400 before
     * any XML is parsed.
     */
    private static final Map<String, Integer> EXPECTED = Map.of("POST /api/sessions", 400,
            "PATCH /api/sessions/{id}", 415, "POST /api/sessions/{id}/files/from-url", 415,
            "POST /api/sessions/{id}/checks", 400);

    @TempDir
    Path tempDir;

    @Autowired
    private MockMvc mvc;

    private HttpServer attacker;

    private final AtomicInteger requests = new AtomicInteger();

    private String marker;

    private String body;

    @BeforeEach
    void setUp() throws IOException
    {
        marker = "SECRET-" + UUID.randomUUID();
        Path secret = Files.writeString(tempDir.resolve("secret.txt"), marker,
                StandardCharsets.UTF_8);
        attacker = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        byte[] served = (marker + "-HTTP").getBytes(StandardCharsets.UTF_8);
        attacker.createContext("/", exchange ->
        {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(200, served.length);
            try (OutputStream out = exchange.getResponseBody())
            {
                out.write(served);
            }
        });
        attacker.start();
        String entities = "<!DOCTYPE r [<!ENTITY x SYSTEM \"" + secret.toUri()
                + "\"><!ENTITY h SYSTEM \"http://" + attacker.getAddress().getHostString() + ":"
                + attacker.getAddress().getPort() + "/h.txt\">]>";
        body = "<?xml version=\"1.0\"?>" + entities + "<r><name>&x;&h;</name><url>&x;</url>"
                + "<rulesPackages>&x;</rulesPackages><useCase>&h;</useCase></r>";
    }


    @AfterEach
    void tearDown()
    {
        attacker.stop(0);
    }


    private String createSession() throws Exception
    {
        String location = mvc.perform(post("/api/sessions")).andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
        return location.substring(location.lastIndexOf('/') + 1);
    }


    @Test
    void red13_anXmlBodyWithExternalEntitiesIsRefusedByEveryRequestBodyEndpoint(
            CapturedOutput aOutput)
        throws Exception
    {
        String session = createSession();
        Map<String, MockHttpServletRequestBuilder> endpoints = new LinkedHashMap<>();
        endpoints.put("POST /api/sessions", post("/api/sessions"));
        endpoints.put("PATCH /api/sessions/{id}", patch("/api/sessions/{id}", session));
        endpoints.put("POST /api/sessions/{id}/files/from-url",
                post("/api/sessions/{id}/files/from-url", session));
        endpoints.put("POST /api/sessions/{id}/checks", post("/api/sessions/{id}/checks", session));
        Map<String, Integer> statuses = new LinkedHashMap<>();
        for (Map.Entry<String, MockHttpServletRequestBuilder> e : endpoints.entrySet())
        {
            MvcResult result = mvc
                    .perform(e.getValue().contentType(MediaType.APPLICATION_XML).content(body))
                    .andReturn();
            statuses.put(e.getKey(), result.getResponse().getStatus());
            assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .as(e.getKey()).doesNotContain(marker);
        }
        assertThat(statuses).as("the measured answers").isEqualTo(EXPECTED);
        assertThat(requests.get()).as("the attacker server was called").isZero();
        assertThat(aOutput.getAll()).as("console / log output").doesNotContain(marker);
    }
}
