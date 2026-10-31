package net.cumba.corej.rest.session;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import net.cumba.cdisc.define.DefineSupport;
import net.cumba.cdisc.define.DefineXmlParser;
import net.cumba.cdisc.define.ODM;
import net.cumba.corej.rest.config.CorejProperties;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Downloads a file from an {@code http} / {@code https} URL into a session's staging directory,
 * registering it exactly like an uploaded file (so the SHA-256 + size manifest logic is shared).
 *
 * <p>
 * The download is bounded by {@code corej.sessions.max-download-bytes} (streamed and aborted if
 * exceeded — the partial file is removed), by {@code corej.sessions.download-timeout} — connect,
 * the wait for the response headers, and the longest the body may stall with no byte arriving — and
 * by {@code corej.sessions.download-max-duration}, the longest the whole body may take however
 * steadily it arrives (RS17; owner 2026-10-24: a slow but steady download must not fail at the
 * stall bound). Either failure is an {@link HttpTimeoutException} naming its property, and the
 * partial file is removed. The body streams with no session lock held, so neither bound counts a
 * wait for another upload into the same session (RB8 1; see {@link SessionRegistry#addFile}). The
 * session is resolved before anything is requested (RS18). The JDK {@link HttpClient} honours the
 * JVM's global proxy system properties ({@code http.proxyHost}/{@code https.proxyHost}/…); there is
 * no app-level proxy or auth configuration. Private/loopback hosts are not specially blocked — this
 * is an internal tool.
 * </p>
 */
@Component
public final class UrlFileFetcher
{

    private static final Logger LOG = LoggerFactory.getLogger(UrlFileFetcher.class);

    /**
     * Closes a body still being read at its download's deadline; a close from another thread ends a
     * blocked read of the JDK client's stream with an {@link IOException}.
     */
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();

    static final String TIMEOUT_PROPERTY = "corej.sessions.download-timeout";

    static final String MAX_DURATION_PROPERTY = "corej.sessions.download-max-duration";

    private final SessionRegistry registry;

    private final long maxBytes;

    /** Connect and response-header timeout. */
    private final Duration timeout;

    /** The longest the body may go without a byte. */
    private final Duration stall;

    /** The longest the whole body may take. */
    private final Duration maxDuration;

    private final HttpClient httpClient;

    /** The watchdog's clock, in nanoseconds ({@link System#nanoTime} outside a test). */
    private final LongSupplier clock;

    /** Schedules the watchdog's next check ({@link #DEADLINES} outside a test). */
    private final Scheduler scheduler;

    /**
     * Spring constructor: reads the download size cap ({@code corej.sessions.max-download-bytes}),
     * the timeout ({@code corej.sessions.download-timeout}: connect, headers and body stall) and
     * the body's cap ({@code corej.sessions.download-max-duration}) once, and builds the shared
     * {@link HttpClient}, which uses the timeout as its connect timeout and follows redirects
     * except HTTPS to HTTP.
     *
     * @param registry
     *            stages the downloaded files into their session
     * @param properties
     *            the service configuration; only the session settings are read
     * @throws IllegalArgumentException
     *             when the timeout or the maximum duration is zero or negative (refused at
     *             start-up)
     */
    @Autowired
    public UrlFileFetcher(SessionRegistry registry, CorejProperties properties)
    {
        this(registry, properties.getSessions().getMaxDownloadBytes(),
                properties.getSessions().getDownloadTimeout(),
                properties.getSessions().getDownloadTimeout(),
                properties.getSessions().getDownloadMaxDuration());
    }


    /**
     * The test seam: the header timeout apart from the body's stall bound, so a test can bound the
     * body without bounding the wait for the headers alike.
     */
    UrlFileFetcher(SessionRegistry registry, long maxBytes, Duration headerTimeout, Duration stall,
            Duration maxDuration)
    {
        this(registry, maxBytes, headerTimeout, stall, maxDuration, System::nanoTime,
                UrlFileFetcher::onDeadlines);
    }


    /**
     * The clock seam: the body bounds measured on {@code clock} and checked when {@code scheduler}
     * runs the watchdog, so a test drives a stall or the maximum duration without waiting for it —
     * a real-time bound flakes on a loaded runner and costs its wall-clock under every Pitest
     * mutant (corej-rest CI run 44357).
     */
    UrlFileFetcher(SessionRegistry registry, long maxBytes, Duration headerTimeout, Duration stall,
            Duration maxDuration, LongSupplier clock, Scheduler scheduler)
    {
        this.clock = clock;
        this.scheduler = scheduler;
        this.registry = registry;
        this.maxBytes = maxBytes;
        this.timeout = positive(headerTimeout, TIMEOUT_PROPERTY);
        this.stall = positive(stall, TIMEOUT_PROPERTY);
        this.maxDuration = positive(maxDuration, MAX_DURATION_PROPERTY);
        this.httpClient = HttpClient.newBuilder().connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NORMAL).build();
    }


    /**
     * Fetches {@code url} into the session and stages it.
     *
     * @param sessionId
     *            the target session
     * @param url
     *            an {@code http} / {@code https} URL
     * @param filename
     *            the bare name to store under; when blank the name is derived from the URL path
     * @return the staged file entry (with size + SHA-256) together with the outcome of any
     *         Define-XML reference expansion
     * @throws SessionNotFoundException
     *             unknown session, before anything is requested
     * @throws InvalidUrlException
     *             on a malformed URL, a disallowed scheme, or a non-2xx response
     * @throws DownloadTooLargeException
     *             when the response exceeds the configured size cap
     * @throws IOException
     *             on a transport or storage failure; {@link java.net.http.HttpTimeoutException}
     *             when the connect or the response headers take longer than
     *             {@code corej.sessions.download-timeout}, the body goes that long without a byte,
     *             or the whole body takes longer than {@code corej.sessions.download-max-duration}
     */
    public FetchResult fetch(String sessionId, String url, String filename) throws IOException
    {
        URI uri = parse(url);
        registry.get(sessionId); // an unknown session costs no download (RS18)
        String name = filename != null && !filename.isBlank() ? filename : deriveFilename(uri);
        Session.FileEntry entry = download(sessionId, uri, name);
        if (isDefineXml(name))
        {
            return expandDefineReferences(sessionId, uri, entry);
        }
        return FetchResult.plain(entry);
    }


    /**
     * Download {@code uri} into the session under {@code name} (status check + size cap + stage).
     * {@link HttpRequest#timeout} bounds the wait for the response headers only: with
     * {@code BodyHandlers.ofInputStream()} the response is complete once its headers are in, and
     * the body that streams after them is the watchdog's (pinned by
     * {@code UrlFileFetcherStreamingTest}, RB8 9).
     */
    private Session.FileEntry download(String sessionId, URI uri, String name) throws IOException
    {
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
        HttpResponse<InputStream> response;
        try
        {
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
        }
        catch (InterruptedException e)
        {
            Thread.currentThread().interrupt();
            throw new IOException("Download interrupted for " + uri, e);
        }
        try (InputStream body = response.body())
        {
            if (response.statusCode() / 100 != 2)
            {
                throw new InvalidUrlException(
                        "Remote returned HTTP " + response.statusCode() + " for " + uri);
            }
            Watchdog watchdog = new Watchdog(body, stall, maxDuration, clock, scheduler);
            watchdog.arm(Math.min(stall.toNanos(), maxDuration.toNanos()));
            try (InputStream capped = new LimitedInputStream(body, maxBytes, watchdog))
            {
                return registry.addFile(sessionId, name, capped);
            }
            catch (IOException e)
            {
                String why = watchdog.expired.get();
                if (why != null)
                {
                    HttpTimeoutException late = new HttpTimeoutException(
                            "Download of " + uri + why);
                    late.initCause(e);
                    throw late;
                }
                throw e;
            }
            finally
            {
                watchdog.cancel();
            }
        }
    }


    private static Duration positive(Duration aValue, String aProperty)
    {
        if (aValue.isNegative() || aValue.isZero())
        {
            throw new IllegalArgumentException(aProperty + " must be positive, not " + aValue);
        }
        return aValue;
    }

    /**
     * The body's two bounds on one scheduled task: it fires at whichever comes first of "no byte
     * for {@link #stall}" and "{@link #maxDuration} since the headers", closes the body when one
     * passed (a close from another thread ends a blocked read), and otherwise re-arms itself for
     * the next possible expiry. Each byte read only records the time — no rescheduling per read.
     */
    static final class Watchdog implements Runnable
    {

        private final InputStream body;

        private final Duration stall;

        private final Duration maxDuration;

        private final LongSupplier clock;

        private final Scheduler scheduler;

        private final long started;

        private volatile long lastByte;

        /** The expiry's explanation, set once by the task; null while the download may run. */
        final AtomicReference<String> expired = new AtomicReference<>();

        private volatile boolean done;

        private volatile @Nullable Runnable next;

        Watchdog(InputStream aBody, Duration aStall, Duration aMaxDuration, LongSupplier aClock,
                Scheduler aScheduler)
        {
            body = aBody;
            stall = aStall;
            maxDuration = aMaxDuration;
            clock = aClock;
            scheduler = aScheduler;
            started = aClock.getAsLong();
            lastByte = started;
        }


        void progress()
        {
            lastByte = clock.getAsLong();
        }


        void arm(long aDelayNanos)
        {
            next = scheduler.schedule(this, Math.max(0L, aDelayNanos));
        }


        void cancel()
        {
            done = true;
            Runnable cancelNext = next;
            if (cancelNext != null)
            {
                cancelNext.run();
            }
        }


        @Override
        public void run()
        {
            if (done)
            {
                return;
            }
            long now = clock.getAsLong();
            long capAt = started + maxDuration.toNanos();
            long stallAt = lastByte + stall.toNanos();
            if (now - capAt >= 0)
            {
                expire(" did not complete within " + MAX_DURATION_PROPERTY + " (" + maxDuration
                        + ")");
            }
            else if (now - stallAt >= 0)
            {
                expire(" stalled: no data for " + stall + " (" + TIMEOUT_PROPERTY + ")");
            }
            else
            {
                arm(Math.min(capAt, stallAt) - now);
            }
        }


        private void expire(String aWhy)
        {
            expired.set(aWhy);
            closeQuietly(body);
        }
    }

    private static void closeQuietly(InputStream aBody)
    {
        try
        {
            aBody.close();
        }
        catch (IOException e)
        {
            LOG.debug("Closing a download at its deadline failed", e);
        }
    }

    /** Runs a task once after a delay; returns the action that cancels it. */
    @FunctionalInterface
    interface Scheduler
    {

        Runnable schedule(Runnable task, long delayNanos);
    }

    private static Runnable onDeadlines(Runnable aTask, long aDelayNanos)
    {
        ScheduledFuture<?> f = DEADLINES.schedule(aTask, aDelayNanos, TimeUnit.NANOSECONDS);
        return () -> f.cancel(false);
    }


    private static ScheduledThreadPoolExecutor deadlines()
    {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, r ->
        {
            Thread t = new Thread(r, "corej-download-deadline");
            t.setDaemon(true);
            return t;
        });
        pool.setRemoveOnCancelPolicy(true);
        return pool;
    }


    /**
     * When {@code define} is a Define-XML, additionally download every dataset its
     * {@code ItemGroupDef} leaves reference. Relative {@code href}s are resolved against the
     * original remote {@code defineUri} (not the local staging path), so sibling-relative
     * references work. Best-effort: a referenced dataset that fails to download or exceeds the size
     * cap is skipped — it never fails the define.xml staging itself.
     *
     * <p>
     * F-rest-02: the skip stays best-effort, but it is no longer invisible. Every reference that
     * could not be staged is returned to the caller (and surfaces in the upload response), because
     * a session missing datasets the define declares is otherwise indistinguishable from a complete
     * one — and the check run that follows would report conformance on a partial study.
     * </p>
     */
    private FetchResult expandDefineReferences(String sessionId, URI defineUri,
            Session.FileEntry define)
    {
        ODM odm;
        try
        {
            odm = new DefineXmlParser().parse(define.path().toFile());
        }
        catch (IOException | RuntimeException notADefine)
        {
            LOG.warn("Could not parse {} as Define-XML; staging it as a plain file ({})",
                    define.filename(), notADefine.toString());
            return FetchResult.plain(define);
        }
        DefineSupport support = new DefineSupport(defineUri, odm);
        LinkedHashSet<URI> targets = new LinkedHashSet<>();
        support.getItemGroupDefs().map(support::getUriFor).filter(Objects::nonNull)
                .filter(UrlFileFetcher::isHttp).forEach(targets::add);
        List<String> staged = new ArrayList<>();
        List<SkippedReference> skipped = new ArrayList<>();
        for (URI target : targets)
        {
            String name = deriveFilename(target);
            try
            {
                staged.add(download(sessionId, target, name).filename());
            }
            catch (DuplicateFileException already)
            {
                // RS19, ruled by precedent F-rest-02: a file of that name is in the session, but
                // nothing says it is THIS reference (another URL, another study) — the name is
                // checked before the body is read and again when it is moved in, and the entry
                // carries no source URL. Reported, so the caller does not take a different file
                // for the define's dataset.
                LOG.debug("Define-referenced dataset {}: a file named {} is already staged", target,
                        name);
                skipped.add(new SkippedReference(target.toString(), "a file named " + name
                        + " is already staged; not verified to be this reference"));
            }
            catch (IOException | RuntimeException e)
            {
                LOG.warn("Skipping define-referenced dataset {} ({})", target, e.toString());
                skipped.add(new SkippedReference(target.toString(), e.toString()));
            }
        }
        return new FetchResult(define, List.copyOf(staged), List.copyOf(skipped));
    }

    /**
     * The outcome of a {@link #fetch} call: the staged file, plus — for a Define-XML — which of the
     * datasets it references reached the session and which did not.
     *
     * @param entry
     *            the file that was staged for the requested URL
     * @param stagedReferences
     *            bare names of the define-referenced datasets this call downloaded into the
     *            session; empty when no expansion was performed
     * @param skippedReferences
     *            the define-referenced datasets that could NOT be staged, or whose name an
     *            unverified file already holds. A non-empty list means the session may not hold the
     *            define's dataset set.
     */
    public record FetchResult(Session.FileEntry entry, List<String> stagedReferences,
            List<SkippedReference> skippedReferences)
    {

        public FetchResult
        {
            stagedReferences = List.copyOf(stagedReferences);
            skippedReferences = List.copyOf(skippedReferences);
        }


        /** A fetch that expanded nothing — a plain file, or a name that is not a Define-XML. */
        static FetchResult plain(Session.FileEntry entry)
        {
            return new FetchResult(entry, List.of(), List.of());
        }
    }


    /**
     * One define-referenced dataset that was not staged, and why.
     *
     * @param url
     *            the absolute URL the define's {@code def:leaf} resolved to
     * @param reason
     *            the failure, as {@code Throwable.toString()}
     */
    public record SkippedReference(String url, String reason)
    {
    }

    private static boolean isDefineXml(String name)
    {
        return name != null && "define.xml".equalsIgnoreCase(name);
    }


    private static boolean isHttp(URI uri)
    {
        String scheme = uri.getScheme();
        return "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
    }


    private static URI parse(String url)
    {
        if (url == null || url.isBlank())
        {
            throw new InvalidUrlException("URL is required");
        }
        URI uri;
        try
        {
            uri = new URI(url.trim());
        }
        catch (URISyntaxException e)
        {
            throw new InvalidUrlException("Malformed URL: " + url, e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme))
        {
            throw new InvalidUrlException(
                    "Only http/https URLs are supported (got '" + uri.getScheme() + "')");
        }
        if (uri.getHost() == null)
        {
            throw new InvalidUrlException("URL has no host: " + url);
        }
        return uri;
    }


    /** Last non-empty path segment of the URL, or {@code download} when there is none. */
    private static String deriveFilename(URI uri)
    {
        String path = uri.getPath();
        if (path != null && !path.isEmpty())
        {
            int slash = path.lastIndexOf('/');
            String last = slash >= 0 ? path.substring(slash + 1) : path;
            if (!last.isBlank())
            {
                return last;
            }
        }
        return "download";
    }

    /** A stream that aborts (throws) once more than {@code limit} bytes have been read. */
    private static final class LimitedInputStream extends FilterInputStream
    {

        private final long limit;

        private final Watchdog watchdog;

        private final byte[] one = new byte[1];

        private long count;

        LimitedInputStream(InputStream in, long limit, Watchdog watchdog)
        {
            super(in);
            this.limit = limit;
            this.watchdog = watchdog;
        }


        /**
         * One byte through {@link #read(byte[], int, int)}, which keeps the tally and the bounds.
         */
        @Override
        public int read() throws IOException
        {
            // a blocking read of one byte answers that byte or the end of the stream
            return read(one, 0, 1) == 1 ? one[0] & 0xFF : -1;
        }


        @Override
        public int read(byte[] b, int off, int len) throws IOException
        {
            int n = super.read(b, off, len);
            if (n > 0)
            {
                tally(n);
            }
            else if (n < 0)
            {
                // the body is complete and met its bounds: a failure of the commit that follows
                // (the move into the session) is never reported as a timeout (RB8 review L6)
                watchdog.cancel();
            }
            return n;
        }


        private void tally(int n)
        {
            watchdog.progress();
            count += n;
            if (count > limit)
            {
                throw new DownloadTooLargeException(limit);
            }
        }
    }
}
