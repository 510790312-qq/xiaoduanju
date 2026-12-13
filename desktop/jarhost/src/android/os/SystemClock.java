package android.os;

/** Desktop stub based on System.nanoTime. */
public final class SystemClock {

    private static final long START_NANOS = System.nanoTime();

    private SystemClock() {
    }

    public static long uptimeMillis() {
        return (System.nanoTime() - START_NANOS) / 1000000L;
    }

    public static long elapsedRealtime() {
        return uptimeMillis();
    }

    public static long elapsedRealtimeNanos() {
        return System.nanoTime() - START_NANOS;
    }

    public static long currentThreadTimeMillis() {
        return uptimeMillis();
    }

    public static void sleep(long ms) {
        if (ms <= 0) return;
        long start = System.currentTimeMillis();
        long remaining = ms;
        while (remaining > 0) {
            try {
                Thread.sleep(remaining);
                remaining = 0;
            } catch (InterruptedException e) {
                remaining = ms - (System.currentTimeMillis() - start);
            }
        }
    }

    public static boolean setCurrentTimeMillis(long millis) {
        return false;
    }
}
