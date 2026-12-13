package android.os;

import java.io.File;

/**
 * Desktop stub: every "external storage" path is redirected into the sandbox
 * root the host injects, so jars cannot scatter files over the user's disk.
 */
public class Environment {

    public static final String MEDIA_UNKNOWN = "unknown";
    public static final String MEDIA_REMOVED = "removed";
    public static final String MEDIA_UNMOUNTED = "unmounted";
    public static final String MEDIA_CHECKING = "checking";
    public static final String MEDIA_MOUNTED = "mounted";
    public static final String MEDIA_MOUNTED_READ_ONLY = "mounted_ro";
    public static final String MEDIA_SHARED = "shared";
    public static final String MEDIA_BAD_REMOVAL = "bad_removal";
    public static final String MEDIA_UNMOUNTABLE = "unmountable";

    public static final String DIRECTORY_MUSIC = "Music";
    public static final String DIRECTORY_PODCASTS = "Podcasts";
    public static final String DIRECTORY_RINGTONES = "Ringtones";
    public static final String DIRECTORY_ALARMS = "Alarms";
    public static final String DIRECTORY_NOTIFICATIONS = "Notifications";
    public static final String DIRECTORY_PICTURES = "Pictures";
    public static final String DIRECTORY_MOVIES = "Movies";
    public static final String DIRECTORY_DOWNLOADS = "Download";
    public static final String DIRECTORY_DCIM = "DCIM";
    public static final String DIRECTORY_DOCUMENTS = "Documents";
    public static final String DIRECTORY_SCREENSHOTS = "Screenshots";

    private static volatile File sandboxRoot;

    /** Host hook. */
    public static void setSandboxRoot(File root) {
        sandboxRoot = root;
    }

    private static File root() {
        File root = sandboxRoot;
        if (root == null) root = new File(System.getProperty("java.io.tmpdir"), "xduanju-jarhost");
        if (!root.exists()) root.mkdirs();
        return root;
    }

    private static File mkdir(File dir) {
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File getExternalStorageDirectory() {
        return mkdir(new File(root(), "ext_storage"));
    }

    public static File getExternalStoragePublicDirectory(String type) {
        if (type == null || type.isEmpty()) return getExternalStorageDirectory();
        return mkdir(new File(getExternalStorageDirectory(), type.replaceAll("[^A-Za-z0-9._-]", "_")));
    }

    public static String getExternalStorageState() {
        return MEDIA_MOUNTED;
    }

    public static String getExternalStorageState(File path) {
        return MEDIA_MOUNTED;
    }

    public static boolean isExternalStorageEmulated() {
        return true;
    }

    public static boolean isExternalStorageRemovable() {
        return false;
    }

    public static boolean isExternalStorageManager() {
        return false;
    }

    public static File getDataDirectory() {
        return root();
    }

    public static File getRootDirectory() {
        return mkdir(new File(root(), "system"));
    }

    public static File getDownloadCacheDirectory() {
        return mkdir(new File(root(), "cache/download"));
    }

    public static File getStorageDirectory() {
        return getExternalStorageDirectory();
    }
}
