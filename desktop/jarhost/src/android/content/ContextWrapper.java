package android.content;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Looper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;

/** Desktop stub delegating to a base context (which may be null for Activity/Application shells). */
public class ContextWrapper extends Context {

    private Context base;

    public ContextWrapper(Context base) {
        super(base == null ? null : base.sandboxRoot);
        this.base = base;
    }

    protected void attachBaseContext(Context base) {
        this.base = base;
    }

    @Override
    public Context getBaseContext() {
        return base;
    }

    @Override public Context getApplicationContext() { return base != null ? base.getApplicationContext() : this; }
    @Override public String getPackageName() { return base != null ? base.getPackageName() : super.getPackageName(); }
    @Override public AssetManager getAssets() { return base != null ? base.getAssets() : super.getAssets(); }
    @Override public Resources getResources() { return base != null ? base.getResources() : super.getResources(); }
    @Override public ContentResolver getContentResolver() { return base != null ? base.getContentResolver() : super.getContentResolver(); }
    @Override public Looper getMainLooper() { return base != null ? base.getMainLooper() : super.getMainLooper(); }
    @Override public ClassLoader getClassLoader() { return base != null ? base.getClassLoader() : super.getClassLoader(); }
    @Override public Object getSystemService(String name) { return base != null ? base.getSystemService(name) : null; }
    @Override public ApplicationInfo getApplicationInfo() { return base != null ? base.getApplicationInfo() : super.getApplicationInfo(); }
    @Override public PackageManager getPackageManager() { return base != null ? base.getPackageManager() : super.getPackageManager(); }
    @Override public File getDataDir() { return base != null ? base.getDataDir() : super.getDataDir(); }
    @Override public File getFilesDir() { return base != null ? base.getFilesDir() : super.getFilesDir(); }
    @Override public File getCacheDir() { return base != null ? base.getCacheDir() : super.getCacheDir(); }
    @Override public File getCodeCacheDir() { return base != null ? base.getCodeCacheDir() : super.getCodeCacheDir(); }
    @Override public File getNoBackupFilesDir() { return base != null ? base.getNoBackupFilesDir() : super.getNoBackupFilesDir(); }
    @Override public File getExternalFilesDir(String type) { return base != null ? base.getExternalFilesDir(type) : super.getExternalFilesDir(type); }
    @Override public File[] getExternalFilesDirs(String type) { return base != null ? base.getExternalFilesDirs(type) : super.getExternalFilesDirs(type); }
    @Override public File getExternalCacheDir() { return base != null ? base.getExternalCacheDir() : super.getExternalCacheDir(); }
    @Override public File[] getExternalCacheDirs() { return base != null ? base.getExternalCacheDirs() : super.getExternalCacheDirs(); }
    @Override public File[] getExternalMediaDirs() { return base != null ? base.getExternalMediaDirs() : super.getExternalMediaDirs(); }
    @Override public File getObbDir() { return base != null ? base.getObbDir() : super.getObbDir(); }
    @Override public File[] getObbDirs() { return base != null ? base.getObbDirs() : super.getObbDirs(); }
    @Override public File getDir(String name, int mode) { return base != null ? base.getDir(name, mode) : super.getDir(name, mode); }
    @Override public File getDatabasePath(String name) { return base != null ? base.getDatabasePath(name) : super.getDatabasePath(name); }
    @Override public SharedPreferences getSharedPreferences(String name, int mode) { return base != null ? base.getSharedPreferences(name, mode) : super.getSharedPreferences(name, mode); }
    @Override public boolean deleteSharedPreferences(String name) { return base != null ? base.deleteSharedPreferences(name) : super.deleteSharedPreferences(name); }
    @Override public File getFileStreamPath(String name) { return base != null ? base.getFileStreamPath(name) : super.getFileStreamPath(name); }
    @Override public FileInputStream openFileInput(String name) throws FileNotFoundException { return base != null ? base.openFileInput(name) : super.openFileInput(name); }
    @Override public FileOutputStream openFileOutput(String name, int mode) throws FileNotFoundException { return base != null ? base.openFileOutput(name, mode) : super.openFileOutput(name, mode); }
    @Override public boolean deleteFile(String name) { return base != null ? base.deleteFile(name) : super.deleteFile(name); }
    @Override public String[] fileList() { return base != null ? base.fileList() : super.fileList(); }
    @Override public void startActivity(Intent intent) { if (base != null) base.startActivity(intent); else super.startActivity(intent); }
}
