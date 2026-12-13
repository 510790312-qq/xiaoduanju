package android.os;

import java.lang.management.ManagementFactory;

/** Desktop stub. killProcess is a no-op: a jar must not kill the host. */
public class Process {

    public static final int THREAD_PRIORITY_LOWEST = 19;
    public static final int THREAD_PRIORITY_BACKGROUND = 10;
    public static final int THREAD_PRIORITY_LESS_FAVORABLE = 1;
    public static final int THREAD_PRIORITY_DEFAULT = 0;
    public static final int THREAD_PRIORITY_MORE_FAVORABLE = -1;
    public static final int THREAD_PRIORITY_FOREGROUND = -2;
    public static final int THREAD_PRIORITY_DISPLAY = -4;
    public static final int THREAD_PRIORITY_URGENT_DISPLAY = -8;
    public static final int THREAD_PRIORITY_AUDIO = -16;
    public static final int THREAD_PRIORITY_URGENT_AUDIO = -19;
    public static final int SIGNAL_KILL = 9;
    public static final int INVALID_UID = -1;

    public static int myPid() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        if (at > 0) {
            try {
                return Integer.parseInt(name.substring(0, at));
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

    public static int myUid() {
        return 10000;
    }

    public static int myTid() {
        return (int) Thread.currentThread().getId();
    }

    public static int myPpid() {
        return 0;
    }

    public static void killProcess(int pid) {
        System.err.println("[jarhost] Process.killProcess(" + pid + ") ignored");
    }

    public static void sendSignal(int pid, int signal) {
    }

    public static void setThreadPriority(int priority) {
    }

    public static void setThreadPriority(int tid, int priority) {
    }

    public static int getThreadPriority(int tid) {
        return THREAD_PRIORITY_DEFAULT;
    }

    public static boolean is64Bit() {
        return System.getProperty("os.arch", "").contains("64");
    }
}
