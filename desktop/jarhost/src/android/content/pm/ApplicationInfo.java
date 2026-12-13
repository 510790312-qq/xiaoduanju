package android.content.pm;

/** Minimal desktop stub. */
public class ApplicationInfo {

    public String packageName;
    public String dataDir;
    public String sourceDir;
    public String publicSourceDir;
    public String nativeLibraryDir;
    public int uid = 10000;
    public int targetSdkVersion = 33;
    public int minSdkVersion = 24;
    public int flags;
    public int icon;
    public int labelRes;
    public CharSequence nonLocalizedLabel;

    public ApplicationInfo() {
    }
}
