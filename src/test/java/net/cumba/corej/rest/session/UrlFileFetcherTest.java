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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.cumba.corej.rest.config.CorejProperties;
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
    }

    @Autowired
    private UrlFileFetcher fetcher;

    @Autowired
    private SessionRegistry sessions;

    private HttpServer server;

    private String base;

    private final AtomicInteger counted = new AtomicInteger();

    /** Counted down once {@code /slow.csv} has sent its first byte. */
    private final CountDownLatch slowStreaming = new CountDownLatch(1);

    /** Holds the stalled handler until the test ends (released in {@link #stopServer}). */
    private final CountDownLatch release = new CountDownLatch(1);

    private ExecutorService handlers;

    /**
     * A fetcher with millisecond body bounds over the test's sessions (owner 2026-10-24: these
     * tests stay fast) and a generous header timeout, so only the body bounds are under test.
     */
    private UrlFileFetcher bounded(Duration aStall, Duration aMaxDuration)
    {
        return new UrlFileFetcher(sessions, 20, Duration.ofSeconds(10), aStall, aMaxDuration);
    }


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
            // a byte every 100 ms for 3 s: never stalls, but takes longer than the cap
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody())
            {
                for (int i = 0; i < 30; i++)
                {
                    os.write('x');
                    os.flush();
                    Thread.sleep(100);
                }
            }
            catch (IOException | InterruptedException expected)
            {
                // the client gave up — the point of the test
            }
        });
        server.createContext("/stalled.csv", exchange ->
        {
            // headers and one byte, then nothing until the test ends
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody())
            {
                os.write('x');
                os.flush();
                release.await(10, TimeUnit.SECONDS);
            }
            catch (IOException | InterruptedException expected)
            {
                // the client gave up — the point of the test
            }
        });
        server.createContext("/steady.csv", exchange -> steady(exchange, null));
        server.createContext("/slow.csv", exchange -> steady(exchange, slowStreaming));
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.start();
        base = baseUrl(server.getAddress());
    }


    /**
     * A byte every 100 ms for ~1.2 s: slow, but it never stalls — five gaps per 500 ms stall
     * window, so a loaded machine does not turn it into a stall (RB8 10: 50 ms writes against a 200
     * ms bound). Counts {@code aStreaming} down after the first byte when given.
     */
    private static void steady(com.sun.net.httpserver.HttpExchange aExchange,
            @org.jspecify.annotations.Nullable CountDownLatch aStreaming)
        throws IOException
    {
        aExchange.sendResponseHeaders(200, 0);
        try (OutputStream os = aExchange.getResponseBody())
        {
            for (int i = 0; i < 12; i++)
            {
                os.write('s');
                os.flush();
                if (i == 0 && aStreaming != null)
                {
                    aStreaming.countDown();
                }
                Thread.sleep(100);
            }
        }
        catch (IOException | InterruptedException expected)
        {
            // the client gave up
        }
    }


    @AfterEach
    void stopServer()
    {
        release.countDown();
        server.stop(0);
        handlers.shutdownNow();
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


    /**
     * No upload's staging file is left in the sessions base directory: a failed download's partial
     * body lives there, not in the session directory (RB8 1), so a check of the session directory
     * alone could no longer see it (RB8 review L2).
     */
    private static void assertNoStagingFileLeft() throws IOException
    {
        try (java.util.stream.Stream<Path> files = Files.list(stagingBase.resolve("sessions")))
        {
            assertThat(files.map(p -> p.getFileName().toString()))
                    .noneMatch(n -> n.startsWith(SessionRegistry.STAGING_PREFIX));
        }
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
    void fetchAbortsOversizeDownload() throws IOException
    {
        Session session = sessions.create();
        assertThatThrownBy(() -> fetcher.fetch(session.id(), base + "/big", "big.bin"))
                .isInstanceOf(DownloadTooLargeException.class);
        // The partial file must have been removed — from the session manifest...
        assertThat(session.hasFile("big.bin")).isFalse();
        // ...and from disk (no orphan left behind).
        assertThat(Files.exists(session.directory().resolve("big.bin"))).isFalse();
        assertNoStagingFileLeft();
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


    @Test
    void aSlowButSteadyDownloadLongerThanTheTimeoutSucceeds() throws IOException
    {
        // owner 2026-10-24: download-timeout bounds a STALL of the body, not its whole duration —
        // ~1.2 s of a byte every 100 ms passes a 500 ms stall window (red before: it failed at
        // the then total deadline). The header timeout is the same 500 ms, as in production
        // (one property sets both): the JDK's HttpRequest.timeout must cover the response
        // headers only, never the body that streams after them (RB8 9).
        Session session = sessions.create();
        Duration timeout = Duration.ofMillis(500);
        long start = System.nanoTime();
        Session.FileEntry entry = new UrlFileFetcher(sessions, 20, timeout, timeout,
                Duration.ofSeconds(10)).fetch(session.id(), base + "/steady.csv", null).entry();
        assertThat(entry.size()).isEqualTo(12L);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(4));
    }


    @Test
    void aSecondFetchIntoTheSameSessionIsNotStalledByAFirstStillStreaming() throws Exception
    {
        // RB8 1: the stall watchdog is armed when the headers arrive, and the body used to be
        // read only once the session's lock was free — which the first fetch held for its whole
        // body. The second fetch then waited out A's ~1.2 s with no byte read and failed as
        // "stalled" at its 500 ms bound. Both now stream outside the lock.
        Session session = sessions.create();
        UrlFileFetcher fetcher = bounded(Duration.ofMillis(500), Duration.ofSeconds(10));
        java.util.concurrent.CompletableFuture<Session.FileEntry> first = java.util.concurrent.CompletableFuture
                .supplyAsync(() ->
                {
                    try
                    {
                        return fetcher.fetch(session.id(), base + "/slow.csv", null).entry();
                    }
                    catch (IOException e)
                    {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
        assertThat(slowStreaming.await(5, TimeUnit.SECONDS)).isTrue();

        Session.FileEntry second = fetcher.fetch(session.id(), base + "/data.csv", null).entry();

        assertThat(second.size()).isEqualTo(10L);
        assertThat(first.get(10, TimeUnit.SECONDS).size()).isEqualTo(12L);
        assertThat(session.files()).extracting(Session.FileEntry::filename)
                .containsExactlyInAnyOrder("slow.csv", "data.csv");
    }


    @Test
    void aBodyThatStallsFailsAtTheStallBoundAndIsRemoved() throws IOException
    {
        Session session = sessions.create();
        long start = System.nanoTime();
        assertThatThrownBy(() -> bounded(Duration.ofMillis(200), Duration.ofSeconds(5))
                .fetch(session.id(), base + "/stalled.csv", null))
                        .isInstanceOf(HttpTimeoutException.class).hasMessageContaining("stalled")
                        .hasMessageContaining(UrlFileFetcher.TIMEOUT_PROPERTY);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
        assertThat(session.hasFile("stalled.csv")).isFalse();
        assertThat(Files.exists(session.directory().resolve("stalled.csv"))).isFalse();
        assertNoStagingFileLeft();
    }


    @Test
    void aBodyTricklingPastTheMaximumDurationFailsAndIsRemoved() throws IOException
    {
        // RS17: a byte every 100 ms never trips the 500 ms stall bound, so only the maximum
        // duration ends it
        Session session = sessions.create();
        long start = System.nanoTime();
        assertThatThrownBy(() -> bounded(Duration.ofMillis(500), Duration.ofSeconds(1))
                .fetch(session.id(), base + "/trickle.csv", null))
                        .isInstanceOf(HttpTimeoutException.class)
                        .hasMessageContaining(UrlFileFetcher.MAX_DURATION_PROPERTY);
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        assertThat(took).isGreaterThanOrEqualTo(Duration.ofSeconds(1))
                .isLessThan(Duration.ofMillis(2500));
        assertThat(session.hasFile("trickle.csv")).isFalse();
        assertThat(Files.exists(session.directory().resolve("trickle.csv"))).isFalse();
        assertNoStagingFileLeft();
    }


    @Test
    void aZeroOrNegativeBoundIsRefusedAtStartup()
    {
        for (Duration bad : List.of(Duration.ZERO, Duration.ofSeconds(-1)))
        {
            CorejProperties timeout = new CorejProperties();
            timeout.getSessions().setDownloadTimeout(bad);
            assertThatThrownBy(() -> new UrlFileFetcher(sessions, timeout))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(UrlFileFetcher.TIMEOUT_PROPERTY);
            CorejProperties max = new CorejProperties();
            max.getSessions().setDownloadMaxDuration(bad);
            assertThatThrownBy(() -> new UrlFileFetcher(sessions, max))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(UrlFileFetcher.MAX_DURATION_PROPERTY);
        }
        assertThat(new CorejProperties().getSessions().getDownloadMaxDuration())
                .isEqualTo(Duration.ofMinutes(30));
    }
}
