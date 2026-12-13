package android.content.pm;

/** Desktop stub: only the host package itself is known. */
public class PackageManager {

    public static final int PERMISSION_GRANTED = 0;
    public static final int PERMISSION_DENIED = -1;
    public static final int GET_ACTIVITIES = 0x00000001;
    public static final int GET_SERVICES = 0x00000004;
    public static final int GET_PROVIDERS = 0x00000008;
    public static final int GET_RECEIVERS = 0x00000002;
    public static final int GET_PERMISSIONS = 0x00001000;
    public static final int GET_META_DATA = 0x00000080;
    public static final int GET_SIGNATURES = 0x00000040;
    public static final int GET_SIGNING_CERTIFICATES = 0x08000000;

    public static class NameNotFoundException extends Exception {
        public NameNotFoundException() {
            super();
        }

        public NameNotFoundException(String name) {
            super(name);
        }
    }

    private final String ownPackage;
    private final ApplicationInfo applicationInfo;

    public PackageManager(String ownPackage, ApplicationInfo applicationInfo) {
        this.ownPackage = ownPackage;
        this.applicationInfo = applicationInfo;
    }

    public PackageInfo getPackageInfo(String packageName, int flags) throws NameNotFoundException {
        if (!ownPackage.equals(packageName)) throw new NameNotFoundException(packageName);
        PackageInfo info = new PackageInfo();
        info.packageName = ownPackage;
        info.versionName = "1.0.0";
        info.versionCode = 1;
        info.longVersionCode = 1;
        info.applicationInfo = applicationInfo;
        return info;
    }

    public ApplicationInfo getApplicationInfo(String packageName, int flags) throws NameNotFoundException {
        if (!ownPackage.equals(packageName)) throw new NameNotFoundException(packageName);
        return applicationInfo;
    }

    public int checkPermission(String permName, String pkgName) {
        return PERMISSION_GRANTED;
    }

    public boolean hasSystemFeature(String name) {
        return false;
    }

    public CharSequence getApplicationLabel(ApplicationInfo info) {
        return "X短剧";
    }

    public String getInstallerPackageName(String packageName) {
        return null;
    }
}
