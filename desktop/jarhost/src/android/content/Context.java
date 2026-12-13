package android.content;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.os.Looper;
import android.util.DisplayMetrics;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Desktop stub of android.content.Context. Every filesystem directory lives
 * under one sandbox root handed in by the host, mirroring the Android
 * SandboxedJarContext cage: files/, cache/, ext_files/, shared_prefs/, ...
 */
public abstract class Context {

    public static final int MODE_PRIVATE = 0x0000;
    public static final int MODE_WORLD_READABLE = 0x0001;
    public static final int MODE_WORLD_WRITEABLE = 0x0002;
    public static final int MODE_APPEND = 0x8000;
    public static final int MODE_MULTI_PROCESS = 0x0004;
    public static final int BIND_AUTO_CREATE = 0x0001;
    public static final int CONTEXT_IGNORE_SECURITY = 0x0002;
    public static final int CONTEXT_INCLUDE_CODE = 0x0001;
    public static final int RECEIVER_EXPORTED = 0x2;
    public static final int RECEIVER_NOT_EXPORTED = 0x4;

    public static final String POWER_SERVICE = "power";
    public static final String WINDOW_SERVICE = "window";
    public static final String LAYOUT_INFLATER_SERVICE = "layout_inflater";
    public static final String ACTIVITY_SERVICE = "activity";
    public static final String ALARM_SERVICE = "alarm";
    public static final String NOTIFICATION_SERVICE = "notification";
    public static final String KEYGUARD_SERVICE = "keyguard";
    public static final String LOCATION_SERVICE = "location";
    public static final String SEARCH_SERVICE = "search";
    public static final String VIBRATOR_SERVICE = "vibrator";
    public static final String CONNECTIVITY_SERVICE = "connectivity";
    public static final String WIFI_SERVICE = "wifi";
    public static final String AUDIO_SERVICE = "audio";
    public static final String TELEPHONY_SERVICE = "phone";
    public static final String CLIPBOARD_SERVICE = "clipboard";
    public static final String INPUT_METHOD_SERVICE = "input_method";
    public static final String DOWNLOAD_SERVICE = "download";
    public static final String SENSOR_SERVICE = "sensor";
    public static final String STORAGE_SERVICE = "storage";
    public static final String USB_SERVICE = "usb";
    public static final String JOB_SCHEDULER_SERVICE = "jobscheduler";

    /** Same package name as the Android build, so jars keying off it behave the same. */
    public static final String PACKAGE_NAME = "x.duanj.dj";

    private static final Map<String, FileSharedPreferences> PREFS = new ConcurrentHashMap<>();

    final File sandboxRoot;
    private final AssetManager assets = new AssetManager();
    private final Resources resources;
    private final ContentResolver contentResolver = new ContentResolver();
    private ApplicationInfo applicationInfo;
    private PackageManager packageManager;

    protected Context(File sandboxRoot) {
        this.sandboxRoot = sandboxRoot == null
                ? new File(System.getProperty("java.io.tmpdir"), "xduanju-jarhost")
                : sandboxRoot;
        this.resources = new Resources(assets, new DisplayMetrics(), new Configuration());
    }

    static File mkdir(File dir) {
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    static String safeName(String raw) {
        String name = raw == null ? "" : raw.replaceAll("[^A-Za-z0-9._-]", "_");
        while (name.startsWith(".")) name = name.substring(1);
        while (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        return name.isEmpty() ? "default" : name;
    }

    public Context getApplicationContext() {
        return this;
    }

    public Context getBaseContext() {
        return this;
    }

    public String getPackageName() {
        return PACKAGE_NAME;
    }

    public String getPackageCodePath() {
        return sandboxRoot.getAbsolutePath();
    }

    public String getPackageResourcePath() {
        return sandboxRoot.getAbsolutePath();
    }

    public AssetManager getAssets() {
        return assets;
    }

    public Resources getResources() {
        return resources;
    }

    public ContentResolver getContentResolver() {
        return contentResolver;
    }

    public Looper getMainLooper() {
        return Looper.getMainLooper();
    }

    public ClassLoader getClassLoader() {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        return loader != null ? loader : Context.class.getClassLoader();
    }

    /** No system services on desktop; callers must null-check, as on Android. */
    public Object getSystemService(String name) {
        return null;
    }

    public String getSystemServiceName(Class<?> serviceClass) {
        return null;
    }

    public synchronized ApplicationInfo getApplicationInfo() {
        if (applicationInfo == null) {
            applicationInfo = new ApplicationInfo();
            applicationInfo.packageName = PACKAGE_NAME;
            applicationInfo.dataDir = sandboxRoot.getAbsolutePath();
            applicationInfo.sourceDir = sandboxRoot.getAbsolutePath();
            applicationInfo.publicSourceDir = sandboxRoot.getAbsolutePath();
            applicationInfo.nativeLibraryDir = new File(sandboxRoot, "lib").getAbsolutePath();
            applicationInfo.nonLocalizedLabel = "X短剧";
        }
        return applicationInfo;
    }

    public synchronized PackageManager getPackageManager() {
        if (packageManager == null) packageManager = new PackageManager(PACKAGE_NAME, getApplicationInfo());
        return packageManager;
    }

    // ------------------------------------------------------------------ directories (all inside the sandbox)

    public File getDataDir() {
        return mkdir(sandboxRoot);
    }

    public File getFilesDir() {
        return mkdir(new File(sandboxRoot, "files"));
    }

    public File getCacheDir() {
        return mkdir(new File(sandboxRoot, "cache"));
    }

    public File getCodeCacheDir() {
        return mkdir(new File(sandboxRoot, "code_cache"));
    }

    public File getNoBackupFilesDir() {
        return mkdir(new File(sandboxRoot, "no_backup"));
    }

    public File getExternalFilesDir(String type) {
        if (type == null || type.isEmpty()) return mkdir(new File(sandboxRoot, "ext_files"));
        return mkdir(new File(sandboxRoot, "ext_files/" + safeName(type)));
    }

    public File[] getExternalFilesDirs(String type) {
        return new File[]{getExternalFilesDir(type)};
    }

    public File getExternalCacheDir() {
        return mkdir(new File(sandboxRoot, "ext_cache"));
    }

    public File[] getExternalCacheDirs() {
        return new File[]{getExternalCacheDir()};
    }

    public File[] getExternalMediaDirs() {
        return new File[]{mkdir(new File(sandboxRoot, "ext_media"))};
    }

    public File getObbDir() {
        return mkdir(new File(sandboxRoot, "obb"));
    }

    public File[] getObbDirs() {
        return new File[]{getObbDir()};
    }

    public File getDir(String name, int mode) {
        return mkdir(new File(sandboxRoot, "dirs/" + safeName(name)));
    }

    public File getDatabasePath(String name) {
        return new File(mkdir(new File(sandboxRoot, "databases")), safeName(name));
    }

    public boolean deleteDatabase(String name) {
        return getDatabasePath(name).delete();
    }

    // ------------------------------------------------------------------ shared preferences

    public SharedPreferences getSharedPreferences(String name, int mode) {
        File file = new File(mkdir(new File(sandboxRoot, "shared_prefs")), safeName(name) + ".properties");
        String key = file.getAbsolutePath();
        FileSharedPreferences prefs = PREFS.get(key);
        if (prefs == null) {
            prefs = new FileSharedPreferences(file);
            FileSharedPreferences raced = PREFS.putIfAbsent(key, prefs);
            if (raced != null) prefs = raced;
        }
        return prefs;
    }

    public boolean deleteSharedPreferences(String name) {
        File file = new File(new File(sandboxRoot, "shared_prefs"), safeName(name) + ".properties");
        FileSharedPreferences prefs = PREFS.remove(file.getAbsolutePath());
        if (prefs != null) return prefs.deleteFile();
        return !file.exists() || file.delete();
    }

    // ------------------------------------------------------------------ private files

    public File getFileStreamPath(String name) {
        return new File(getFilesDir(), safeName(name));
    }

    public FileInputStream openFileInput(String name) throws FileNotFoundException {
        return new FileInputStream(getFileStreamPath(name));
    }

    public FileOutputStream openFileOutput(String name, int mode) throws FileNotFoundException {
        return new FileOutputStream(getFileStreamPath(name), (mode & MODE_APPEND) != 0);
    }

    public boolean deleteFile(String name) {
        return getFileStreamPath(name).delete();
    }

    public String[] fileList() {
        String[] list = getFilesDir().list();
        return list == null ? new String[0] : list;
    }

    // ------------------------------------------------------------------ misc no-ops / constants

    public String getString(int resId) {
        return "";
    }

    public String getString(int resId, Object... formatArgs) {
        return "";
    }

    public CharSequence getText(int resId) {
        return "";
    }

    public int getColor(int id) {
        return 0;
    }

    public int checkSelfPermission(String permission) {
        return PackageManager.PERMISSION_GRANTED;
    }

    public int checkPermission(String permission, int pid, int uid) {
        return PackageManager.PERMISSION_GRANTED;
    }

    public void startActivity(Intent intent) {
        System.err.println("[jarhost] startActivity ignored: " + (intent == null ? null : intent.getAction()));
    }

    public void sendBroadcast(Intent intent) {
    }

    public Context createPackageContext(String packageName, int flags) throws PackageManager.NameNotFoundException {
        if (!PACKAGE_NAME.equals(packageName)) throw new PackageManager.NameNotFoundException(packageName);
        return this;
    }

    public boolean isDeviceProtectedStorage() {
        return false;
    }

    public Context createDeviceProtectedStorageContext() {
        return this;
    }
}
