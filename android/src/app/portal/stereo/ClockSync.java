package app.portal.stereo;

import java.util.Arrays;

/**
 * Min-RTT sliding-window NTP-style clock synchronizer.
 * Uses a 90-second / 120-sample window with gentle smoothing so Wi-Fi spikes
 * never disturb offset lock; when USB TCP sync probes arrive (<1ms RTT),
 * they automatically dominate the min-RTT filter for sub-0.2ms accuracy.
 */
final class ClockSync {
    private static final int WINDOW = 120;
    private static final long MAX_AGE_NS = 90_000_000_000L; // 90s

    private final long[] rttNs = new long[WINDOW];
    private final long[] offsetNs = new long[WINDOW];
    private final long[] stampNs = new long[WINDOW];
    private int count = 0;
    private int cursor = 0;

    private volatile boolean locked = false;
    private volatile long smoothedOffsetNs = 0L;
    private volatile int minRttUs = 0;

    synchronized void reset() {
        count = 0;
        cursor = 0;
        locked = false;
        smoothedOffsetNs = 0L;
        minRttUs = 0;
    }

    synchronized void addSample(long t1LocalNs, long t2MacNs, long t3MacNs, long t4LocalNs) {
        long rtt = (t4LocalNs - t1LocalNs) - (t3MacNs - t2MacNs);
        if (rtt < 0 || rtt > 500_000_000L) {
            return;
        }
        long off = ((t2MacNs - t1LocalNs) + (t3MacNs - t4LocalNs)) / 2L;

        rttNs[cursor] = rtt;
        offsetNs[cursor] = off;
        stampNs[cursor] = t4LocalNs;
        cursor = (cursor + 1) % WINDOW;
        if (count < WINDOW) count++;

        long[] validRtts = new long[count];
        long[] validOffs = new long[count];
        int n = 0;
        for (int i = 0; i < count; i++) {
            if (t4LocalNs - stampNs[i] <= MAX_AGE_NS) {
                validRtts[n] = rttNs[i];
                validOffs[n] = offsetNs[i];
                n++;
            }
        }
        if (n == 0) {
            validRtts[0] = rtt;
            validOffs[0] = off;
            n = 1;
        }

        int take = Math.min(5, Math.max(1, n / 6 + 1));
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> Long.compare(validRtts[a], validRtts[b]));

        long[] bestOffs = new long[take];
        for (int i = 0; i < take; i++) {
            bestOffs[i] = validOffs[idx[i]];
        }
        Arrays.sort(bestOffs);
        long candidateOffset = bestOffs[take / 2];
        minRttUs = (int) Math.min(Integer.MAX_VALUE, validRtts[idx[0]] / 1000L);

        if (!locked) {
            smoothedOffsetNs = candidateOffset;
            locked = true;
        } else {
            long diff = candidateOffset - smoothedOffsetNs;
            if (Math.abs(diff) > 25_000_000L) {
                smoothedOffsetNs = candidateOffset;
            } else {
                smoothedOffsetNs += (long) (diff * 0.06);
            }
        }
    }

    boolean isLocked() {
        return locked;
    }

    long getMacOffsetNs() {
        return smoothedOffsetNs;
    }

    int getMinRttUs() {
        return minRttUs;
    }

    long nowMacNs() {
        return System.nanoTime() + smoothedOffsetNs;
    }
}
