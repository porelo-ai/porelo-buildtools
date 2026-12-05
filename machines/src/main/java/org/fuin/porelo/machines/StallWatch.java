package org.fuin.porelo.machines;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.jspecify.annotations.Nullable;

/**
 * Closes a body whose transfer stalls or lasts too long, so a read of it ends: the client times a
 * request only until its answer's headers.
 */
final class StallWatch implements AutoCloseable {

    private final AtomicLong bytes = new AtomicLong();

    private final Thread thread;

    private volatile @Nullable String ended;

    /**
     * Starts watching.
     *
     * @param body what is closed when a limit passes
     * @param limits the limits
     * @param started when the attempt started, by {@link System#nanoTime()}
     */
    StallWatch(InputStream body, PinnedDownload.Limits limits, long started) {
        thread = Thread.ofVirtual().start(() -> watch(body, limits, started));
    }

    /**
     * Counts bytes read.
     *
     * @param count how many
     */
    void read(int count) {
        bytes.addAndGet(count);
    }

    /**
     * Says why the body was closed.
     *
     * @return the limit that passed, or {@code null} while none did
     */
    @Nullable String ended() {
        return ended;
    }

    @Override
    public void close() {
        thread.interrupt();
        boolean interrupted = false;
        while (thread.isAlive()) {
            try {
                thread.join();
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void watch(InputStream body, PinnedDownload.Limits limits, long started) {
        final Duration tick = limits.stall().dividedBy(60);
        // Averaged over some ticks, as curl averages over seconds, so one burst is no transfer.
        final long[] counts = new long[6];
        final long[] times = new long[6];
        long fast = System.nanoTime();
        java.util.Arrays.fill(times, fast);
        int at = 0;
        try {
            while (true) {
                Thread.sleep(tick);
                final long now = System.nanoTime();
                at = (at + 1) % counts.length;
                // The slot about to be written holds the oldest reading.
                final double seconds = (now - times[at]) / 1e9;
                final long total = bytes.get();
                if (total - counts[at] >= limits.bytes() * seconds) {
                    fast = now;
                }
                counts[at] = total;
                times[at] = now;
                if (now - started >= limits.attempt().toNanos()) {
                    ended = "took longer than " + limits.attempt().toSeconds() + " s";
                } else if (now - fast >= limits.stall().toNanos()) {
                    ended =
                            "stalled: less than "
                                    + limits.bytes()
                                    + " bytes a second for "
                                    + limits.stall().toSeconds()
                                    + " s";
                }
                if (ended != null) {
                    body.close();
                    return;
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException ex) {
            // The read ends with the body, whatever its closing answered.
        }
    }
}
