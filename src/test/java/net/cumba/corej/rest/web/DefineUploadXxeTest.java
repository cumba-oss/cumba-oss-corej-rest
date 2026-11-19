package net.cumba.corej.rest.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.cdisc.define.NamespaceAgnosticAttrFactory;
import net.cumba.corej.rest.run.CheckRun;
import net.cumba.corej.rest.run.CheckRunRequest;
import net.cumba.corej.rest.run.StudyValidationCheckRunner;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * PLAN-bugfix-define-xml-xxe red 10: the coreJ REST service, the network-facing surface of the
 * Define-XML XXE. A client uploads a {@code define.xml} whose DOCTYPE names an external DTD on an
 * "attacker" server and declares an external {@code file:} entity used as the study name, then runs
 * a check over it; and a client stages the same document through {@code files/from-url}, served by
 * a second, legitimate server. Before the cumba-cdisc-define fix the service expanded the local
 * file into the parsed model and called the attacker server (SSRF). Now: the attacker server sees
 * no request, the define server exactly one, the file's content is in no response body, failure or
 * console line, and the run stops on the unusable define (naming the parser's refusal) as it does
 * for any unparseable define.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class DefineUploadXxeTest
{

    @TempDir
    private static Path stagingBase;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> stagingBase.resolve("sessions").toString());
    }

    @TempDir
    Path tempDir;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private StudyValidationCheckRunner runner;

    private HttpServer attacker;

    private HttpServer defineServer;

    private final Map<String, AtomicInteger> attackerRequests = new ConcurrentHashMap<>();

    private final AtomicInteger defineRequests = new AtomicInteger();

    private String marker;

    private String poisoned;

    private static HttpServer server(java.util.function.Consumer<String> aCount, byte[] aBody)
        throws IOException
    {
        HttpServer server = HttpServer
                .create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange ->
        {
            aCount.accept(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, aBody.length);
            try (OutputStream out = exchange.getResponseBody())
            {
                out.write(aBody);
            }
        });
        server.start();
        return server;
    }


    private static String base(HttpServer aServer)
    {
        return "http://" + aServer.getAddress().getHostString() + ":"
                + aServer.getAddress().getPort();
    }


    @BeforeEach
    void setUp() throws IOException
    {
        marker = "SECRET-" + UUID.randomUUID();
        Path secret = Files.writeString(tempDir.resolve("secret.txt"), marker,
                StandardCharsets.UTF_8);
        attacker = server(
                path -> attackerRequests.computeIfAbsent(path, k -> new AtomicInteger())
                        .incrementAndGet(),
                ("<!ENTITY y \"" + marker + "-HTTP\">").getBytes(StandardCharsets.UTF_8));
        // Red 1 + red 4 in one document: an external http DTD and a file: entity, referenced.
        poisoned = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE ODM SYSTEM "%s/x.dtd" [<!ENTITY x SYSTEM "%s">]>
                <ODM xmlns="http://www.cdisc.org/ns/odm/v1.3"
                     xmlns:def="http://www.cdisc.org/ns/def/v2.1" FileOID="x" FileType="Snapshot"
                     ODMVersion="1.3.2" CreationDateTime="2026-01-01T00:00:00">
                  <Study OID="ST">
                    <GlobalVariables><StudyName>&x;</StudyName>
                      <StudyDescription>d</StudyDescription>
                      <ProtocolName>p</ProtocolName></GlobalVariables>
                    <MetaDataVersion OID="MDV" Name="m" def:DefineVersion="2.1.0">
                      <ItemGroupDef OID="IG.DM" Name="DM" Domain="DM">
                        <def:leaf ID="LF.DM" xlink:href="dm.xpt"
                            xmlns:xlink="http://www.w3.org/1999/xlink"/>
                      </ItemGroupDef>
                    </MetaDataVersion>
                  </Study>
                </ODM>
                """.formatted(base(attacker), secret.toUri());
        defineServer = server(path -> defineRequests.incrementAndGet(),
                poisoned.getBytes(StandardCharsets.UTF_8));
    }


    @AfterEach
    void tearDown()
    {
        attacker.stop(0);
        defineServer.stop(0);
    }


    private int attackerCount()
    {
        return attackerRequests.values().stream().mapToInt(AtomicInteger::get).sum();
    }


    private String createSession() throws Exception
    {
        String location = mvc.perform(post("/api/sessions")).andExpect(status().isCreated())
                .andReturn().getResponse().getHeader("Location");
        return location.substring(location.lastIndexOf('/') + 1);
    }


    private String upload(String aSession, String aName, String aContent) throws Exception
    {
        return mvc
                .perform(multipart("/api/sessions/{id}/files", aSession)
                        .file(new MockMultipartFile("file", aName, "application/octet-stream",
                                aContent.getBytes(StandardCharsets.UTF_8)))
                        .param("filename", aName))
                .andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }


    @Test
    void red10_anUploadedDoctypeDefineIsUnusableInACheckRunAndLeaksNothing(CapturedOutput aOutput)
        throws Exception
    {
        String session = createSession();
        String uploaded = upload(session, "define.xml", poisoned);
        upload(session, "dm.csv", "STUDYID,USUBJID\nS1,S1-001\nS1,S1-002\n");
        upload(session, "rules.json", """
                {"rules": {"u1": {"id": "u1", "Core": {"Id": "CORE-REST-XXE"},
                  "Check": {"expression": "not empty(USUBJID)"}}}}
                """);

        // Measured: the run opens the session's define as its metadata overlay library first
        // (StudyValidationService.validate -> getLibraryRef -> DefineXmlLibraryProvider), so a
        // define the parser refuses stops the run there, as any unparseable define does.
        Throwable failure = catchThrowable(() -> runner.run(new CheckRun("run-xxe", session,
                new CheckRunRequest(null, "define.xml", null, null, null, null,
                        List.of("rules.json"), null, 1, null, List.of("standards/custom/1-0"), null,
                        List.of()))));

        assertThat(attackerCount()).as("the attacker server was called: %s", attackerRequests)
                .isZero();
        assertThat(uploaded).doesNotContain(marker);
        assertThat(failure).as("the run stops on the unusable define")
                .isInstanceOf(IOException.class)
                .hasMessageContaining(NamespaceAgnosticAttrFactory.DOCTYPE_REFUSED);
        for (Throwable t = failure; t != null; t = t.getCause())
        {
            assertThat(String.valueOf(t)).as("the failure chain").doesNotContain(marker);
        }
        assertThat(aOutput.getAll()).as("console / log output").doesNotContain(marker);
    }


    @Test
    void red10_aDoctypeDefineStagedFromAUrlIsAPlainFileAndCallsNothing(CapturedOutput aOutput)
        throws Exception
    {
        String session = createSession();
        String response = mvc
                .perform(post("/api/sessions/{id}/files/from-url", session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"" + base(defineServer) + "/define.xml\"}"))
                .andExpect(status().isCreated()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(defineRequests.get()).as("the define server serves the define once")
                .isEqualTo(1);
        assertThat(attackerCount()).as("the attacker server was called: %s", attackerRequests)
                .isZero();
        assertThat(response).doesNotContain(marker).contains("\"stagedReferences\":[]");
        assertThat(aOutput.getAll()).as("console / log output").doesNotContain(marker)
                .contains(NamespaceAgnosticAttrFactory.DOCTYPE_REFUSED);
    }
}
