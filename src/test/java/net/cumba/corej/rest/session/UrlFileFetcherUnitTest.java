package net.cumba.corej.rest.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import net.cumba.corej.rest.config.CorejProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * {@link UrlFileFetcher} without a Spring context, through its package-private seam, against a
 * local server that records what it was asked: which names count as a Define-XML, which references
 * of one are fetched, the name a URL without a path stages under, and an interrupted download.
 */
class UrlFileFetcherUnitTest
{

    /** A Define-XML whose two references are an http one (relative) and a file: one. */
    private static final String DEFINE_XML = """
            <?xml version="1.0" encoding="UTF-8"?>
            <ODM ODMVersion="1.3.2">
              <Study OID="S1">
                <MetaDataVersion OID="MDV1" Name="study" DefineVersion="2.0.0">
                  <ItemGroupDef OID="IG.DM" Name="DM" Domain="DM"><leaf ID="LF.DM" href="dm.xpt"/></ItemGroupDef>
                  <ItemGroupDef OID="IG.AE" Name="AE" Domain="AE"><leaf ID="LF.AE" href="file:///nowhere/ae.xpt"/></ItemGroupDef>
                </MetaDataVersion>
              </Study>
            </ODM>
            """;

    @TempDir
    Path staging;

    private final List<String> requested = new CopyOnWriteArrayList<>();

    private HttpServer server;

    private String base;

    private SessionRegistry sessions;

    private UrlFileFetcher fetcher;

    @BeforeEach
    void setUp() throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        serve("/define.xml", DEFINE_XML);
        serve("/study-define.xml", DEFINE_XML);
        serve("/dm.xpt", "dm-data");
        serve("/", "root-body");
        server.start();
        base = UrlFileFetcherTest.baseUrl(server.getAddress());

        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(staging.toString());
        sessions = new SessionRegistry(props,
                new StaticListableBeanFactory().getBeanProvider(SessionRunGuard.class));
        sessions.init();
        // Short bounds: a download of a few bytes from this host takes milliseconds, and a body
        // that never ends (a read that keeps answering 0) then fails here instead of running into
        // Pitest's timeout.
        Duration bound = Duration.ofSeconds(2);
        fetcher = new UrlFileFetcher(sessions, 1_000_000, bound, bound, bound);
    }


    @AfterEach
    void tearDown()
    {
        server.stop(0);
        sessions.shutdown();
    }


    private void serve(String aPath, String aBody)
    {
        byte[] bytes = aBody.getBytes(StandardCharsets.UTF_8);
        server.createContext(aPath, exchange ->
        {
            requested.add(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody())
            {
                os.write(bytes);
            }
        });
    }


    /**
     * Only the http references of a define are fetched; a file: one is neither fetched nor skipped.
     */
    @Test
    void aDefineFetchesOnlyItsHttpReferences() throws IOException
    {
        Session session = sessions.create();

        UrlFileFetcher.FetchResult result = fetcher.fetch(session.id(), base + "/define.xml", null);

        assertThat(result.stagedReferences()).containsExactly("dm.xpt");
        assertThat(result.skippedReferences()).as("a non-http reference is not attempted")
                .isEmpty();
        assertThat(requested).containsExactly("/define.xml", "/dm.xpt");
    }


    /** Only a file named define.xml is read as a Define-XML: another name is staged alone. */
    @Test
    void aDefineUnderAnotherNameIsStagedAlone() throws IOException
    {
        Session session = sessions.create();

        UrlFileFetcher.FetchResult result = fetcher.fetch(session.id(), base + "/study-define.xml",
                null);

        assertThat(result.entry().filename()).isEqualTo("study-define.xml");
        assertThat(result.stagedReferences()).isEmpty();
        assertThat(requested).containsExactly("/study-define.xml");
        assertThat(session.hasFile("dm.xpt")).isFalse();
    }


    /** A URL without a path segment stages under the name {@code download}. */
    @Test
    void aUrlWithoutAPathStagesAsDownload() throws IOException
    {
        Session session = sessions.create();

        UrlFileFetcher.FetchResult result = fetcher.fetch(session.id(), base + "/", null);

        assertThat(result.entry().filename()).isEqualTo("download");
        assertThat(session.hasFile("download")).isTrue();
    }


    /** An interrupted download fails as such and leaves the thread's interrupt status set. */
    @Test
    void anInterruptedDownloadFailsAndKeepsTheInterruptStatus()
    {
        Session session = sessions.create();

        Thread.currentThread().interrupt();
        try
        {
            assertThatThrownBy(() -> fetcher.fetch(session.id(), base + "/dm.xpt", null))
                    .isInstanceOf(IOException.class)
                    .hasMessageStartingWith("Download interrupted for ");
            assertThat(Thread.currentThread().isInterrupted())
                    .as("the interrupt status is restored").isTrue();
        }
        finally
        {
            Thread.interrupted();
        }
        assertThat(session.hasFile("dm.xpt")).isFalse();
    }


    /**
     * A failure after the body is complete is reported as itself, never as a timeout: the watchdog
     * is cancelled the moment the body ends, so a deadline that passes after that finds nothing to
     * expire. The deadline is passed on a fake clock, in the window between the end of the body and
     * the failure.
     */
    @Test
    void aFailureAfterTheBodyEndedIsNotReportedAsATimeout() throws IOException
    {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
        List<Runnable> checks = new CopyOnWriteArrayList<>();
        UrlFileFetcher.Scheduler recording = (task, delay) ->
        {
            checks.add(task);
            return () ->
            {
            };
        };
        IOException planted = new IOException("planted: the commit after the body failed");
        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(staging.toString());
        SessionRegistry failingCommit = new SessionRegistry(props,
                new StaticListableBeanFactory().getBeanProvider(SessionRunGuard.class))
        {

            @Override
            public Session.FileEntry addFile(String aSessionId, String aName,
                    java.io.InputStream aContent)
                throws IOException
            {
                return super.addFile(aSessionId, aName, new java.io.FilterInputStream(aContent)
                {

                    @Override
                    public int read(byte[] aBuffer, int aOffset, int aLength) throws IOException
                    {
                        int n = super.read(aBuffer, aOffset, aLength);
                        if (n < 0)
                        {
                            // the body has ended: every deadline passes, then the commit fails
                            now.addAndGet(Duration.ofHours(1).toNanos());
                            checks.forEach(Runnable::run);
                            throw planted;
                        }
                        return n;
                    }
                });
            }
        };
        failingCommit.init();
        Duration bound = Duration.ofSeconds(5);
        UrlFileFetcher clocked = new UrlFileFetcher(failingCommit, 1_000_000, bound, bound, bound,
                now::get, recording);
        Session session = failingCommit.create();
        try
        {
            assertThatThrownBy(() -> clocked.fetch(session.id(), base + "/dm.xpt", null))
                    .isSameAs(planted);
            assertThat(checks).as("the body's deadline was armed").isNotEmpty();
        }
        finally
        {
            failingCommit.shutdown();
        }
    }


    /** The size cap counts every byte read: a body over it fails and nothing is staged. */
    @Test
    void aBodyOverTheCapIsRefused()
    {
        Duration bound = Duration.ofSeconds(2);
        UrlFileFetcher capped = new UrlFileFetcher(sessions, 5, bound, bound, bound);
        Session session = sessions.create();

        assertThatThrownBy(() -> capped.fetch(session.id(), base + "/dm.xpt", null))
                .isInstanceOf(DownloadTooLargeException.class);
        assertThat(session.hasFile("dm.xpt")).isFalse();
    }


    /**
     * A reader that takes the body one byte at a time ({@code read()}) meets the same cap as a
     * block read: the 7-byte body fits a cap of 7 and is refused by a cap of 6.
     */
    @Test
    void aSingleByteReaderMeetsTheSameCapAsABlockRead() throws IOException
    {
        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(staging.toString());
        SessionRegistry byteByByte = new SessionRegistry(props,
                new StaticListableBeanFactory().getBeanProvider(SessionRunGuard.class))
        {

            @Override
            public Session.FileEntry addFile(String aSessionId, String aName,
                    java.io.InputStream aContent)
                throws IOException
            {
                return super.addFile(aSessionId, aName, new java.io.FilterInputStream(aContent)
                {

                    @Override
                    public int read(byte[] aBuffer, int aOffset, int aLength) throws IOException
                    {
                        if (aLength == 0)
                        {
                            return 0;
                        }
                        int b = in.read();
                        if (b < 0)
                        {
                            return -1;
                        }
                        aBuffer[aOffset] = (byte) b;
                        return 1;
                    }
                });
            }
        };
        byteByByte.init();
        Duration bound = Duration.ofSeconds(2);
        try
        {
            Session fits = byteByByte.create();
            Session.FileEntry entry = new UrlFileFetcher(byteByByte, 7, bound, bound, bound)
                    .fetch(fits.id(), base + "/dm.xpt", null).entry();
            assertThat(entry.size()).isEqualTo(7L);
            assertThat(java.nio.file.Files.readString(byteByByte.filePath(fits.id(), "dm.xpt")))
                    .as("every byte read one at a time is the body's").isEqualTo("dm-data");

            Session over = byteByByte.create();
            UrlFileFetcher capped = new UrlFileFetcher(byteByByte, 6, bound, bound, bound);
            assertThatThrownBy(() -> capped.fetch(over.id(), base + "/dm.xpt", null))
                    .isInstanceOf(DownloadTooLargeException.class);
            assertThat(over.hasFile("dm.xpt")).isFalse();
        }
        finally
        {
            byteByByte.shutdown();
        }
    }


    /**
     * A byte read moves the stall bound: a byte at 3 s on a 5 s stall bound means a check at 6 s
     * finds the body alive. The clock is fake and the check runs right after the first read.
     */
    @Test
    void aByteReadMovesTheStallBoundOfTheBody() throws IOException
    {
        java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong();
        List<Runnable> checks = new CopyOnWriteArrayList<>();
        UrlFileFetcher.Scheduler recording = (task, delay) ->
        {
            checks.add(task);
            return () ->
            {
            };
        };
        CorejProperties props = new CorejProperties();
        props.getSessions().setDir(staging.toString());
        SessionRegistry checkedAfterTheFirstByte = new SessionRegistry(props,
                new StaticListableBeanFactory().getBeanProvider(SessionRunGuard.class))
        {

            @Override
            public Session.FileEntry addFile(String aSessionId, String aName,
                    java.io.InputStream aContent)
                throws IOException
            {
                return super.addFile(aSessionId, aName, new java.io.FilterInputStream(aContent)
                {

                    private boolean first = true;

                    @Override
                    public int read(byte[] aBuffer, int aOffset, int aLength) throws IOException
                    {
                        if (first)
                        {
                            now.set(Duration.ofSeconds(3).toNanos());
                        }
                        int n = super.read(aBuffer, aOffset, aLength);
                        if (first && n > 0)
                        {
                            first = false;
                            now.set(Duration.ofSeconds(6).toNanos());
                            List.copyOf(checks).forEach(Runnable::run);
                        }
                        return n;
                    }
                });
            }
        };
        checkedAfterTheFirstByte.init();
        UrlFileFetcher clocked = new UrlFileFetcher(checkedAfterTheFirstByte, 1_000_000,
                Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofMinutes(30), now::get,
                recording);
        Session session = checkedAfterTheFirstByte.create();
        try
        {
            Session.FileEntry entry = clocked.fetch(session.id(), base + "/dm.xpt", null).entry();

            assertThat(entry.size()).as("the body was not expired at 6 s").isEqualTo(7L);
            assertThat(checks).as("the check at 6 s re-armed for the bound at 8 s").hasSize(2);
        }
        finally
        {
            checkedAfterTheFirstByte.shutdown();
        }
    }
}
