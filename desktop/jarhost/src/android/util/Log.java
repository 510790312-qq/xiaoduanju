package android.util;

import java.io.PrintWriter;
import java.io.StringWriter;

/** Desktop stub: everything goes to stderr (stdout is the host protocol). */
public final class Log {

    public static final int VERBOSE = 2;
    public static final int DEBUG = 3;
    public static final int INFO = 4;
    public static final int WARN = 5;
    public static final int ERROR = 6;
    public static final int ASSERT = 7;

    private Log() {
    }

    private static String letter(int priority) {
        switch (priority) {
            case VERBOSE: return "V";
            case DEBUG: return "D";
            case INFO: return "I";
            case WARN: return "W";
            case ERROR: return "E";
            case ASSERT: return "A";
            default: return "?";
        }
    }

    public static int println(int priority, String tag, String msg) {
        System.err.println(letter(priority) + "/" + tag + ": " + msg);
        return 0;
    }

    private static int log(int priority, String tag, String msg, Throwable tr) {
        System.err.println(letter(priority) + "/" + tag + ": " + msg);
        if (tr != null) tr.printStackTrace(System.err);
        return 0;
    }

    public static int v(String tag, String msg) { return log(VERBOSE, tag, msg, null); }
    public static int v(String tag, String msg, Throwable tr) { return log(VERBOSE, tag, msg, tr); }
    public static int d(String tag, String msg) { return log(DEBUG, tag, msg, null); }
    public static int d(String tag, String msg, Throwable tr) { return log(DEBUG, tag, msg, tr); }
    public static int i(String tag, String msg) { return log(INFO, tag, msg, null); }
    public static int i(String tag, String msg, Throwable tr) { return log(INFO, tag, msg, tr); }
    public static int w(String tag, String msg) { return log(WARN, tag, msg, null); }
    public static int w(String tag, String msg, Throwable tr) { return log(WARN, tag, msg, tr); }
    public static int w(String tag, Throwable tr) { return log(WARN, tag, "", tr); }
    public static int e(String tag, String msg) { return log(ERROR, tag, msg, null); }
    public static int e(String tag, String msg, Throwable tr) { return log(ERROR, tag, msg, tr); }
    public static int wtf(String tag, String msg) { return log(ASSERT, tag, msg, null); }
    public static int wtf(String tag, String msg, Throwable tr) { return log(ASSERT, tag, msg, tr); }
    public static int wtf(String tag, Throwable tr) { return log(ASSERT, tag, "", tr); }

    public static boolean isLoggable(String tag, int level) {
        return true;
    }

    public static String getStackTraceString(Throwable tr) {
        if (tr == null) return "";
        StringWriter sw = new StringWriter();
        tr.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }
}
