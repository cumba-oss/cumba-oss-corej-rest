package net.cumba.corej.rest.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Tests {@link UrlFileFetcher} against a local {@link HttpServer}. The download cap is set very low
 * ({@code max-download-bytes=20}) so the oversize path is exercised deterministically.
 */
@SpringBootTest
class UrlFileFetcherTest
{

    @TempDir
    private static Path stagingBase;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> stagingBase.resolve("sessions").toString());
        registry.add("corej.sessions.max-download-bytes", () -> "20");
        registry.add("corej.sessions.download-timeout", () -> "PT1S");
    }

    @Autowired
    private UrlFileFetcher fetcher;

    @Autowired
    private SessionRegistry sessions;

    private HttpServer server;

    private String base;

    private final AtomicInteger counted = new AtomicInteger();

    /**
     * {@code http://<bound address>:<port>}, an IPv6 literal bracketed — never a hard-coded
     * {@code 127.0.0.1}: the server binds {@link InetAddress#getLoopbackAddress()}, which is
     * {@code ::1} under {@code java.net.preferIPv6Addresses=true} (RS10).
     */
    static String baseUrl(InetSocketAddress aBound)
    {
        InetAddress host = aBound.getAddress();
        String literal = host instanceof Inet6Address ? "[" + host.getHostAddress() + "]"
                : host.getHostAddress();
        return "http://" + literal + ":" + aBound.getPort();
    }


    @BeforeEach
    void startServer() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        serve("/data.csv", 200, "a,b,c\n1,2\n"); // 10 bytes
        serve("/big", 200, "x".repeat(100)); // over the 20-byte cap
        serve("/missing", 404, "nope");
        server.createContext("/counted.csv", exchange ->
        {
            counted.incrementAndGet();
            exchange.sendResponseHeaders(200, 2);
            try (OutputStream os = exchange.getResponseBody())
            {
                os.write("a\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/trickle.csv", exchange ->
        {
            // headers at once, then one byte every 400 ms: each read returns, none is slow
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody())
            {
                for (int i = 0; i < 15; i++)
                {
                    os.write('x');
                    os.flush();
                    Thread.sleep(400);
                }
            }
            catch (IOException | InterruptedException expected)
            {
                // the client gave up — the point of the test
            }
        });
        server.start();
        base = baseUrl(server.getAddress());
    }


    @AfterEach
    void stopServer()
    {
        server.stop(0);
    }


    private void serve(String path, int status, String body)
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange ->
        {
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = exchange.getResponseBody())
            {
                os.write(bytes);
            }
        });
    }


    @Test
    void fetchDownloadsAndStagesFile() throws IOException
    {
        Session session = sessions.create();

        Session.FileEntry entry = fetcher.fetch(session.id(), base + "/data.csv", null).entry();

        assertThat(entry.filename()).isEqualTo("data.csv");
        assertThat(entry.size()).isEqualTo(10L);
        assertThat(session.hasFile("data.csv")).isTrue();
    }


    @Test
    void fetchHonoursExplicitFilename() throws IOException
    {
        Session session = sessions.create();

        Session.FileEntry entry = fetcher.fetch(session.id(), base + "/data.csv", "renamed.csv")
                .entry();

        assertThat(entry.filename()).isEqualTo("renamed.csv");
        assertThat(session.hasFile("renamed.csv")).isTrue();
    }


    @Test
    void fetchRejectsNonHttpScheme()
    {
        Session session = sessions.create();
        assertThatThrownBy(() -> fetcher.fetch(session.id(), "ftp://example.com/x.csv", null))
                .isInstanceOf(InvalidUrlException.class).hasMessageContaining("http");
    }


    @Test
    void fetchRejectsNon2xxResponse()
    {
        Session session = sessions.create();
        assertThatThrownBy(() -> fetcher.fetch(session.id(), base + "/missing", null))
                .isInstanceOf(InvalidUrlException.class).hasMessageContaining("404");
    }


    @Test
    void fetchAbortsOversizeDownload()
    {
        Session session = sessions.create();
        assertThatThrownBy(() -> fetcher.fetch(session.id(), base + "/big", "big.bin"))
                .isInstanceOf(DownloadTooLargeException.class);
        // The partial file must have been removed — from the session manifest...
        assertThat(session.hasFile("big.bin")).isFalse();
        // ...and from disk (no orphan left behind).
        assertThat(Files.exists(session.directory().resolve("big.bin"))).isFalse();
    }


    @Test
    void aBodyTricklingInSlowerThanTheTimeoutIsAbortedAndRemoved()
    {
        // RS17: the timeout bounded only connect + the wait for HEADERS; a body that trickles in
        // below the size cap held the request thread with no limit
        Session session = sessions.create();
        long start = System.nanoTime();
        assertThatThrownBy(() -> fetcher.fetch(session.id(), base + "/trickle.csv", null))
                .isInstanceOf(HttpTimeoutException.class)
                .hasMessageContaining("corej.sessions.download-timeout");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
        assertThat(session.hasFile("trickle.csv")).isFalse();
        assertThat(Files.exists(session.directory().resolve("trickle.csv"))).isFalse();
    }


    @Test
    void anUnknownSessionIsRefusedBeforeAnythingIsDownloaded()
    {
        // RS18: the request went out first and the session was resolved only once the body
        // arrived, so an unknown session cost a full download before its 404
        assertThatThrownBy(
                () -> fetcher.fetch(UUID.randomUUID().toString(), base + "/counted.csv", null))
                        .isInstanceOf(SessionNotFoundException.class);
        assertThat(counted.get()).isZero();
    }


    @Test
    void theBaseUrlNamesTheBoundAddress() throws IOException
    {
        byte[] v6 = new byte[16];
        v6[15] = 1;
        assertThat(baseUrl(new InetSocketAddress(InetAddress.getByAddress(v6), 8080)))
                .isEqualTo("http://[0:0:0:0:0:0:0:1]:8080");
        assertThat(baseUrl(new InetSocketAddress(InetAddress.getByAddress(new byte[]
        {
                127, 0, 0, 1
        }), 8080))).isEqualTo("http://127.0.0.1:8080");
    }
}
