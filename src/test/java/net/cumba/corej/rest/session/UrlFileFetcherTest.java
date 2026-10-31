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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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

    /** Holds {@code /gated.csv}'s one byte until the test opens it. */
    private final CountDownLatch gate = new CountDownLatch(1);

    /** Holds the stalled handler until the test ends (released in {@link #stopServer}). */
    private final CountDownLatch release = new CountDownLatch(1);

    private ExecutorService handlers;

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
        server.createContext("/gated.csv", exchange ->
        {
            // headers, then one byte once the test opens the gate, then nothing until it ends
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody())
            {
                os.flush(); // the headers go out only with a flush
                gate.await(10, TimeUnit.SECONDS);
                os.write('x');
                os.flush();
                release.await(10, TimeUnit.SECONDS);
            }
            catch (IOException | InterruptedException expected)
            {
                // the client gave up — the point of the test
            }
        });
        handlers = Executors.newCachedThreadPool();
        server.setExecutor(handlers);
        server.start();
        base = baseUrl(server.getAddress());
    }


    @AfterEach
    void stopServer()
    {
        gate.countDown();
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
    void aBodyThatStallsFailsAtTheStallBoundAndIsRemoved() throws Exception
    {
        Session session = sessions.create();
        Throwable failure = expireOnFakeClock(session, Duration.ofSeconds(5),
                Duration.ofMinutes(30), Duration.ofSeconds(5));
        assertThat(failure).isInstanceOf(HttpTimeoutException.class).hasMessageContaining("stalled")
                .hasMessageContaining(UrlFileFetcher.TIMEOUT_PROPERTY)
                .hasMessageContaining(base + "/stalled.csv");
        assertThat(session.hasFile("stalled.csv")).isFalse();
        assertThat(Files.exists(session.directory().resolve("stalled.csv"))).isFalse();
        assertNoStagingFileLeft();
    }


    @Test
    void aBodyPastTheMaximumDurationFailsAndIsRemoved() throws Exception
    {
        // RS17: the stall bound is far off, so only the maximum duration ends it
        Session session = sessions.create();
        Throwable failure = expireOnFakeClock(session, Duration.ofMinutes(30),
                Duration.ofSeconds(1), Duration.ofSeconds(1));
        assertThat(failure).isInstanceOf(HttpTimeoutException.class)
                .hasMessageContaining(UrlFileFetcher.MAX_DURATION_PROPERTY)
                .hasMessageNotContaining(" stalled:");
        assertThat(session.hasFile("stalled.csv")).isFalse();
        assertThat(Files.exists(session.directory().resolve("stalled.csv"))).isFalse();
        assertNoStagingFileLeft();
    }


    @Test
    void aCompleteBodyArmsTheEarlierBoundAndCancelsItsCheck() throws IOException
    {
        Session session = sessions.create();
        QueueScheduler scheduler = new QueueScheduler();
        UrlFileFetcher fetcher = new UrlFileFetcher(sessions, 20, Duration.ofSeconds(10),
                Duration.ofSeconds(7), Duration.ofSeconds(3), new AtomicLong()::get, scheduler);

        Session.FileEntry entry = fetcher.fetch(session.id(), base + "/data.csv", null).entry();

        assertThat(entry.size()).isEqualTo(10L);
        assertThat(scheduler.delays).containsExactly(Duration.ofSeconds(3).toNanos());
        assertThat(scheduler.cancelled.get()).isPositive();
    }


    @Test
    void aByteReadPushesTheStallBoundBack() throws Exception
    {
        // CI run 44357 review H1: only a byte read moves the stall bound, so a fetch that dropped
        // the progress call would expire at 5 s here, not at 3 s + 5 s
        Session session = sessions.create();
        AtomicLong now = new AtomicLong();
        AtomicInteger reads = new AtomicInteger();
        QueueScheduler scheduler = new QueueScheduler();
        UrlFileFetcher fetcher = new UrlFileFetcher(sessions, 20, Duration.ofSeconds(10),
                Duration.ofSeconds(5), Duration.ofMinutes(30), () ->
                {
                    reads.incrementAndGet();
                    return now.get();
                }, scheduler);
        Fetch fetch = Fetch.start(fetcher, session, base + "/gated.csv");
        Runnable first = nextCheck(scheduler, fetch);
        assertThat(first).as("first watchdog check").isNotNull();

        now.set(Duration.ofSeconds(3).toNanos());
        gate.countDown();
        awaitTrue(() -> reads.get() >= 2, "the byte read the clock");
        fetch.awaitBlocked();
        now.set(Duration.ofSeconds(6).toNanos());
        first.run();

        assertThat(fetch.task.isDone()).as("still streaming at 6 s").isFalse();
        Runnable second = nextCheck(scheduler, fetch);
        assertThat(second).as("re-armed").isNotNull();
        assertThat(scheduler.delays).containsExactly(Duration.ofSeconds(5).toNanos(),
                Duration.ofSeconds(2).toNanos());

        now.set(Duration.ofSeconds(8).toNanos());
        second.run();
        assertThat(fetch.failure()).isInstanceOf(HttpTimeoutException.class)
                .hasMessageContaining(" stalled:");
        assertThat(session.hasFile("gated.csv")).isFalse();
        assertNoStagingFileLeft();
    }


    /**
     * Fetches {@code /stalled.csv} (one byte, then nothing) on a fake clock, advancing it by
     * {@code aStep} before each watchdog check the fetch schedules, until the fetch fails; real
     * time decides nothing (CI run 44357). Each check runs only once the fetch is blocked in its
     * read, so the close it makes is the cross-thread close of a blocked read. A check may find the
     * one byte arrived after the clock moved and re-arm, hence the loop; the server sends no more,
     * so it ends.
     */
    private Throwable expireOnFakeClock(Session aSession, Duration aStall, Duration aMaxDuration,
            Duration aStep)
        throws Exception
    {
        AtomicLong clock = new AtomicLong();
        QueueScheduler scheduler = new QueueScheduler();
        UrlFileFetcher fetcher = new UrlFileFetcher(sessions, 20, Duration.ofSeconds(10), aStall,
                aMaxDuration, clock::get, scheduler);
        Fetch fetch = Fetch.start(fetcher, aSession, base + "/stalled.csv");
        for (int check = 0; check < 10 && !fetch.task.isDone(); check++)
        {
            Runnable next = nextCheck(scheduler, fetch);
            if (next != null)
            {
                fetch.awaitBlocked();
                clock.addAndGet(aStep.toNanos());
                next.run();
                if (scheduler.tasks.isEmpty())
                {
                    // A check re-arms synchronously, inside run(); one that did not has expired
                    // the download. Waiting for a further check would wait out nextCheck's bound
                    // when the expiry failed to end the fetch - the wait that made a watchdog
                    // which never closes the body TIMED_OUT instead of killed.
                    break;
                }
            }
        }
        return fetch.failure();
    }


    /** The fetch's next scheduled check, or null once the fetch ended (10 s bound). */
    private static @org.jspecify.annotations.Nullable Runnable nextCheck(QueueScheduler aScheduler,
            Fetch aFetch)
        throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        Runnable next = null;
        while (next == null && !aFetch.task.isDone() && System.nanoTime() < deadline)
        {
            next = aScheduler.tasks.poll(20, TimeUnit.MILLISECONDS);
        }
        return next;
    }


    private static void awaitTrue(java.util.function.BooleanSupplier aCondition, String aWhat)
        throws InterruptedException
    {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!aCondition.getAsBoolean() && System.nanoTime() < deadline)
        {
            Thread.sleep(5);
        }
        assertThat(aCondition.getAsBoolean()).as(aWhat).isTrue();
    }

    /** A fetch on a thread of its own, so the test can see it block in its read. */
    private static final class Fetch
    {

        final FutureTask<Session.FileEntry> task;

        private final Thread thread;

        private Fetch(FutureTask<Session.FileEntry> aTask)
        {
            task = aTask;
            thread = new Thread(aTask, "url-fetch-under-test");
            thread.setDaemon(true);
        }


        static Fetch start(UrlFileFetcher aFetcher, Session aSession, String aUrl)
        {
            Fetch fetch = new Fetch(
                    new FutureTask<>(() -> aFetcher.fetch(aSession.id(), aUrl, null).entry()));
            fetch.thread.start();
            return fetch;
        }


        /** Waits until the fetch thread is parked — after the headers, only in its body read. */
        void awaitBlocked() throws InterruptedException
        {
            awaitTrue(
                    () -> task.isDone() || thread.getState() == Thread.State.WAITING
                            || thread.getState() == Thread.State.TIMED_WAITING,
                    "the fetch blocked");
        }


        Throwable failure() throws InterruptedException
        {
            // The check that ends a fetch runs synchronously in the test, so the fetch is done or
            // failing at once; the bound only absorbs scheduling, and stays inside Pitest's
            // timeout.
            assertThatThrownBy(() -> task.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class);
            try
            {
                task.get();
                throw new AssertionError("the fetch succeeded");
            }
            catch (ExecutionException e)
            {
                return e.getCause();
            }
        }
    }


    /** Hands each scheduled watchdog check to the test instead of running it. */
    private static final class QueueScheduler implements UrlFileFetcher.Scheduler
    {

        final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();

        final List<Long> delays = new CopyOnWriteArrayList<>();

        final AtomicInteger cancelled = new AtomicInteger();

        @Override
        public Runnable schedule(Runnable aTask, long aDelayNanos)
        {
            delays.add(aDelayNanos);
            tasks.add(aTask);
            return cancelled::incrementAndGet;
        }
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
