package android.content.pm;

/** Minimal desktop stub. */
public class PackageInfo {

    public String packageName;
    public String versionName;
    public int versionCode;
    public long longVersionCode;
    public ApplicationInfo applicationInfo;
    public long firstInstallTime;
    public long lastUpdateTime;

    public PackageInfo() {
    }

    public long getLongVersionCode() {
        return longVersionCode;
    }
}
