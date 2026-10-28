package net.cumba.corej.rest.session;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The {@link UrlFileFetcher} claims that only real time can show: a body streaming longer than the
 * header timeout, and two fetches into one session streaming side by side. Each body here takes
 * longer than its stall bound on the wall clock, so these tests cost seconds; they are excluded
 * from Pitest ({@code pitest.excludedTestClasses}) and the bounds' logic is killed on a fake clock
 * instead ({@link UrlFileFetcherWatchdogTest}, {@link UrlFileFetcherTest}).
 *
 * <p>
 * The margin is a gap of {@link #GAP} against a stall bound of {@link #STALL}, twenty gaps per
 * window: CI run 44357 failed the earlier 100 ms against 500 ms on a runner slow enough to take 4.1
 * s for a 1.2 s body (RB8 10 had already widened 50 ms against 200 ms).
 * </p>
 */
@SpringBootTest
class UrlFileFetcherStreamingTest
{

    /** The stall bound, and in the first test also the header timeout. */
    private static final Duration STALL = Duration.ofSeconds(2);

    /** The pause between two bytes of a steady body. */
    private static final Duration GAP = Duration.ofMillis(100);

    /** Bytes in a steady body: 30 gaps of 100 ms, well past {@link #STALL} in all. */
    private static final int STEADY_BYTES = 30;

    /**
     * Bytes in {@code /slow.csv}: 60 gaps, so a second fetch made to wait for the session lock
     * again would wait some 4 s past its first byte, twice its stall bound (review L2).
     */
    private static final int SLOW_BYTES = 60;

    @TempDir
    private static Path stagingBase;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry)
    {
        registry.add("corej.sessions.dir", () -> stagingBase.resolve("sessions").toString());
        registry.add("corej.sessions.max-download-bytes", () -> "20");
    }

    @Autowired
    private SessionRegistry sessions;

    private HttpServer server;

    private String base;

    /** Counted down once {@code /slow.csv} has sent its first byte. */
    private final CountDownLatch slowStreaming = new CountDownLatch(1);

    private ExecutorService handlers;

    @BeforeEach
    void startServer() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        byte[] data = "a,b,c\n1,2\n".getBytes(StandardCharsets.UTF_8); // 10 bytes
        server.createContext("/data.csv", exchange ->
        {
            exchange.sendResponseHeaders(200, data.length);
            try (OutputStream os = exchange.getResponseBody())
            {
                os.write(data);
            }
        });
        server.createContext("/steady.csv", exchange -> steady(exchange, STEADY_BYTES, null));
        server.createContext("/slow.csv", exchange -> steady(exchange, SLOW_BYTES, slowStreaming));
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.start();
        base = UrlFileFetcherTest.baseUrl(server.getAddress());
    }


    /**
     * A byte every {@link #GAP}, {@code aBytes} of them: longer than {@link #STALL} in all, but
     * never a stall. Counts {@code aStreaming} down after the first byte when given.
     */
    private static void steady(HttpExchange aExchange, int aBytes,
            @Nullable CountDownLatch aStreaming)
        throws IOException
    {
        aExchange.sendResponseHeaders(200, 0);
        try (OutputStream os = aExchange.getResponseBody())
        {
            for (int i = 0; i < aBytes; i++)
            {
                os.write('s');
                os.flush();
                if (i == 0 && aStreaming != null)
                {
                    aStreaming.countDown();
                }
                Thread.sleep(GAP.toMillis());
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
        server.stop(0);
        handlers.shutdownNow();
    }


    @Test
    void aSlowButSteadyDownloadLongerThanTheTimeoutSucceeds() throws IOException
    {
        // owner 2026-10-24: download-timeout bounds a STALL of the body, not its whole duration —
        // a body longer than the stall bound passes it when no gap reaches it. The header timeout
        // is the same bound, as in production (one property sets both): the JDK's
        // HttpRequest.timeout must cover the response headers only, never the body that streams
        // after them (RB8 9). Success also shows the maximum duration was not hit.
        Session session = sessions.create();
        Session.FileEntry entry = new UrlFileFetcher(sessions, 100, STALL, STALL,
                Duration.ofMinutes(5)).fetch(session.id(), base + "/steady.csv", null).entry();
        assertThat(entry.size()).isEqualTo(STEADY_BYTES);
    }


    @Test
    void aSecondFetchIntoTheSameSessionIsNotStalledByAFirstStillStreaming() throws Exception
    {
        // RB8 1: the stall watchdog is armed when the headers arrive, and the body used to be
        // read only once the session's lock was free — which the first fetch held for its whole
        // body. The second fetch then waited out the first's body, longer than its stall bound,
        // with no byte read and failed as "stalled". Both now stream outside the lock.
        Session session = sessions.create();
        UrlFileFetcher fetcher = new UrlFileFetcher(sessions, 100, Duration.ofSeconds(10), STALL,
                Duration.ofMinutes(5));
        CompletableFuture<Session.FileEntry> first = CompletableFuture.supplyAsync(() ->
        {
            try
            {
                return fetcher.fetch(session.id(), base + "/slow.csv", null).entry();
            }
            catch (IOException e)
            {
                throw new UncheckedIOException(e);
            }
        });
        assertThat(slowStreaming.await(10, TimeUnit.SECONDS)).isTrue();

        Session.FileEntry second = fetcher.fetch(session.id(), base + "/data.csv", null).entry();

        assertThat(second.size()).isEqualTo(10L);
        assertThat(first.get(30, TimeUnit.SECONDS).size()).isEqualTo(SLOW_BYTES);
        assertThat(session.files()).extracting(Session.FileEntry::filename)
                .containsExactlyInAnyOrder("slow.csv", "data.csv");
    }
}
