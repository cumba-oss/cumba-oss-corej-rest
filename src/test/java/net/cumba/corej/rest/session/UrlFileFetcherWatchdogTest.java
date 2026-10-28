package net.cumba.corej.rest.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Tests {@link UrlFileFetcher.Watchdog} on a fake clock and a recording scheduler: every bound is
 * decided by the clock the test sets, never by real time, so these run in milliseconds and cannot
 * flake on a loaded runner (corej-rest CI run 44357). The bounds below are fake nanoseconds.
 */
class UrlFileFetcherWatchdogTest
{

    private static final Duration STALL = Duration.ofSeconds(5);

    private static final Duration MAX = Duration.ofSeconds(60);

    private final AtomicLong now = new AtomicLong(1_000L);

    private final RecordingScheduler scheduler = new RecordingScheduler();

    private final ClosingBody body = new ClosingBody();

    private final UrlFileFetcher.Watchdog watchdog = new UrlFileFetcher.Watchdog(body, STALL, MAX,
            now::get, scheduler);

    @Test
    void beforeTheStallBoundTheCheckReArmsForTheRemainder()
    {
        watchdog.arm(STALL.toNanos());
        now.addAndGet(STALL.toNanos() - 1);

        watchdog.run();

        assertThat(watchdog.expired.get()).isNull();
        assertThat(body.closed).isFalse();
        assertThat(scheduler.delays()).containsExactly(STALL.toNanos(), 1L);
    }


    @Test
    void aByteMovesTheStallBoundAndTheReArmFollowsIt()
    {
        watchdog.arm(STALL.toNanos());
        now.addAndGet(3_000L);
        watchdog.progress();
        now.addAndGet(STALL.toNanos() - 1_000L);

        watchdog.run();

        assertThat(watchdog.expired.get()).isNull();
        // the next stall is due 5 s after the byte, 1000 ns after now
        assertThat(scheduler.delays()).containsExactly(STALL.toNanos(), 1_000L);
    }


    @Test
    void noByteForTheStallBoundExpiresAndClosesTheBody()
    {
        now.addAndGet(STALL.toNanos());

        watchdog.run();

        assertThat(watchdog.expired.get()).contains("stalled")
                .contains(UrlFileFetcher.TIMEOUT_PROPERTY).contains(STALL.toString());
        assertThat(body.closed).isTrue();
        assertThat(scheduler.delays()).isEmpty();
    }


    @Test
    void steadyBytesStillExpireAtTheMaximumDuration()
    {
        for (long t = 0; t < MAX.toNanos(); t += STALL.toNanos() / 2)
        {
            now.addAndGet(STALL.toNanos() / 2);
            watchdog.progress();
            watchdog.run();
        }

        assertThat(watchdog.expired.get()).contains(UrlFileFetcher.MAX_DURATION_PROPERTY)
                .contains(MAX.toString()).doesNotContain("stalled");
        assertThat(body.closed).isTrue();
    }


    @Test
    void theMaximumDurationIsReportedWhenBothBoundsPassed()
    {
        now.addAndGet(MAX.toNanos());

        watchdog.run();

        assertThat(watchdog.expired.get()).contains(UrlFileFetcher.MAX_DURATION_PROPERTY);
    }


    @Test
    void theReArmIsBoundedByTheMaximumDurationWhenItComesFirst()
    {
        UrlFileFetcher.Watchdog shortCap = new UrlFileFetcher.Watchdog(body, STALL,
                Duration.ofNanos(STALL.toNanos() / 2), now::get, scheduler);
        now.addAndGet(100L);

        shortCap.run();

        assertThat(shortCap.expired.get()).isNull();
        assertThat(scheduler.delays()).containsExactly(STALL.toNanos() / 2 - 100L);
    }


    @Test
    void aCancelledWatchdogNeitherExpiresNorReArms()
    {
        watchdog.arm(STALL.toNanos());

        watchdog.cancel();
        now.addAndGet(MAX.toNanos());
        watchdog.run();

        assertThat(scheduler.cancelled()).containsExactly(true);
        assertThat(watchdog.expired.get()).isNull();
        assertThat(body.closed).isFalse();
        assertThat(scheduler.delays()).hasSize(1);
    }


    @Test
    void aCancelBeforeAnyArmIsHarmless()
    {
        watchdog.cancel();

        watchdog.run();

        assertThat(watchdog.expired.get()).isNull();
        assertThat(scheduler.delays()).isEmpty();
    }


    @Test
    void aDelayAlreadyPastIsArmedAtZero()
    {
        watchdog.arm(-5L);

        assertThat(scheduler.delays()).containsExactly(0L);
    }

    /** Records each scheduled delay and whether its cancel action ran; runs nothing itself. */
    static final class RecordingScheduler implements UrlFileFetcher.Scheduler
    {

        private final List<Long> delays = new ArrayList<>();

        private final List<Boolean> cancelled = new ArrayList<>();

        @Override
        public synchronized Runnable schedule(Runnable aTask, long aDelayNanos)
        {
            int index = delays.size();
            delays.add(aDelayNanos);
            cancelled.add(false);
            return () -> markCancelled(index);
        }


        private synchronized void markCancelled(int aIndex)
        {
            cancelled.set(aIndex, true);
        }


        synchronized List<Boolean> cancelled()
        {
            return List.copyOf(cancelled);
        }


        synchronized List<Long> delays()
        {
            return List.copyOf(delays);
        }
    }


    /** A body that records its close. */
    private static final class ClosingBody extends ByteArrayInputStream
    {

        private volatile boolean closed;

        ClosingBody()
        {
            super(new byte[0]);
        }


        @Override
        public void close()
        {
            closed = true;
        }
    }
}
