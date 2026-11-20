package net.cumba.corej.rest.web;

import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * PLAN-bugfix-define-xml-xxe red 13 (row S20): every {@code @RequestBody} endpoint of the coreJ
 * REST service, sent an XML body whose DOCTYPE declares an external {@code file:} and an
 * {@code http:} entity, referenced in every field. {@code jackson-dataformat-xml} is on this
 * service's class path (through the Define-XML parser), so whether Spring binds an XML body is not
 * obvious (RV-XX-9). The endpoints are ENUMERATED from the handler mappings (RV-P00 L6), so a new
 * {@code @RequestBody} endpoint reds this test until its measured answer is added to
 * {@link #EXPECTED}. Pinned, as MEASURED: the converters that read {@code application/xml}
 * ({@link #XML_READERS}: one is registered), each endpoint's answer ({@link #EXPECTED}: never a
 * bound XML body), and that the attacker server sees no request and the marker is in no response or
 * console line, whatever the status code.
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
     * Measured 2026-11-19 (red 13), re-measured 2026-11-20 over the enumerated endpoints (RV-P00
     * L6): what each endpoint answers an XML body. The two endpoints that declare
     * {@code consumes = application/json} answer 415; create-session (an optional body) and
     * start-check answer 400, and no entity is resolved.
     */
    private static final Map<String, Integer> EXPECTED = new TreeMap<>(Map.of("POST /api/sessions",
            400, "PATCH /api/sessions/{id}", 415, "POST /api/sessions/{id}/files/from-url", 415,
            "POST /api/sessions/{id}/checks", 400));

    /**
     * Measured 2026-11-20 (RV-P00 M1): the message converters that read {@code application/xml}. An
     * XML converter IS registered ({@code jackson-dataformat-xml} is on the class path), so an
     * endpoint without a {@code consumes} restriction reads an XML body: the 400s above are that
     * body read and refused, never an entity resolved.
     */
    private static final List<String> XML_READERS = List
            .of("MappingJackson2XmlHttpMessageConverter");

    @TempDir
    Path tempDir;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private RequestMappingHandlerMapping mappings;

    @Autowired
    private RequestMappingHandlerAdapter adapter;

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


    /** "METHOD pattern" of every handler method with a {@code @RequestBody} parameter. */
    private Map<String, HttpMethod> requestBodyEndpoints()
    {
        Map<String, HttpMethod> out = new TreeMap<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : mappings.getHandlerMethods()
                .entrySet())
        {
            boolean readsBody = false;
            for (MethodParameter p : e.getValue().getMethodParameters())
            {
                readsBody |= p.hasParameterAnnotation(RequestBody.class);
            }
            if (!readsBody)
            {
                continue;
            }
            for (var method : e.getKey().getMethodsCondition().getMethods())
            {
                for (String pattern : e.getKey().getPatternValues())
                {
                    out.put(method.name() + " " + pattern, HttpMethod.valueOf(method.name()));
                }
            }
        }
        return out;
    }


    @Test
    void red13_anXmlBodyWithExternalEntitiesIsRefusedByEveryRequestBodyEndpoint(
            CapturedOutput aOutput)
        throws Exception
    {
        String session = createSession();
        Map<String, Integer> statuses = new TreeMap<>();
        StringBuilder responses = new StringBuilder();
        for (Map.Entry<String, HttpMethod> e : requestBodyEndpoints().entrySet())
        {
            // every path variable is the session's id (the only one this service's paths carry)
            String path = e.getKey().substring(e.getKey().indexOf(' ') + 1).replaceAll("\\{[^}]*}",
                    session);
            MvcResult result = mvc.perform(request(e.getValue(), path)
                    .contentType(MediaType.APPLICATION_XML).content(body)).andReturn();
            statuses.put(e.getKey(), result.getResponse().getStatus());
            responses.append(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }
        List<String> xmlReaders = adapter.getMessageConverters().stream()
                .filter(c -> c.canRead(Object.class, MediaType.APPLICATION_XML))
                .map(c -> c.getClass().getSimpleName()).toList();
        assertSoftly(soft ->
        {
            soft.assertThat(statuses).as("the measured answers of the enumerated endpoints")
                    .isEqualTo(EXPECTED);
            soft.assertThat(xmlReaders).as("the converters that read application/xml")
                    .isEqualTo(XML_READERS);
            soft.assertThat(responses.toString()).as("the responses").doesNotContain(marker);
            soft.assertThat(requests.get()).as("the attacker server was called").isZero();
            soft.assertThat(aOutput.getAll()).as("console / log output").doesNotContain(marker);
        });
    }
}
