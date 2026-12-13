package android.os;

/** Desktop stub reporting Android 13 (SDK 33). */
public class Build {

    public static final String UNKNOWN = "unknown";
    public static final String BOARD = "desktop";
    public static final String BOOTLOADER = UNKNOWN;
    public static final String BRAND = "Xduanju";
    public static final String DEVICE = "desktop";
    public static final String DISPLAY = "Xduanju Desktop";
    public static final String FINGERPRINT = "Xduanju/desktop/desktop:13/TQ3A.230901.001/1:user/release-keys";
    public static final String HARDWARE = "desktop";
    public static final String HOST = "desktop";
    public static final String ID = "TQ3A.230901.001";
    public static final String MANUFACTURER = "Xduanju";
    public static final String MODEL = "Xduanju Desktop";
    public static final String PRODUCT = "desktop";
    public static final String TAGS = "release-keys";
    public static final long TIME = 0L;
    public static final String TYPE = "user";
    public static final String USER = "desktop";
    public static final String CPU_ABI = abi();
    public static final String CPU_ABI2 = UNKNOWN;
    public static final String[] SUPPORTED_ABIS = new String[]{CPU_ABI};
    public static final String[] SUPPORTED_32_BIT_ABIS = new String[0];
    public static final String[] SUPPORTED_64_BIT_ABIS = new String[]{CPU_ABI};
    public static final String RADIO = UNKNOWN;
    public static final String SERIAL = UNKNOWN;

    private static String abi() {
        String arch = System.getProperty("os.arch", "");
        if ("amd64".equals(arch) || "x86_64".equals(arch)) return "x86_64";
        if ("aarch64".equals(arch)) return "arm64-v8a";
        if ("x86".equals(arch)) return "x86";
        return arch.isEmpty() ? UNKNOWN : arch;
    }

    public static String getRadioVersion() {
        return UNKNOWN;
    }

    public static String getSerial() {
        return UNKNOWN;
    }

    public static class VERSION {
        public static final String INCREMENTAL = "1";
        public static final String RELEASE = "13";
        public static final String RELEASE_OR_CODENAME = "13";
        public static final String CODENAME = "REL";
        public static final int SDK_INT = 33;
        public static final String SDK = "33";
        public static final String SECURITY_PATCH = "2023-09-01";
        public static final String BASE_OS = "";
        public static final String PREVIEW_SDK_INT = "0";
    }

    public static class VERSION_CODES {
        public static final int BASE = 1;
        public static final int CUPCAKE = 3;
        public static final int DONUT = 4;
        public static final int ECLAIR = 5;
        public static final int FROYO = 8;
        public static final int GINGERBREAD = 9;
        public static final int HONEYCOMB = 11;
        public static final int ICE_CREAM_SANDWICH = 14;
        public static final int JELLY_BEAN = 16;
        public static final int JELLY_BEAN_MR1 = 17;
        public static final int JELLY_BEAN_MR2 = 18;
        public static final int KITKAT = 19;
        public static final int LOLLIPOP = 21;
        public static final int LOLLIPOP_MR1 = 22;
        public static final int M = 23;
        public static final int N = 24;
        public static final int N_MR1 = 25;
        public static final int O = 26;
        public static final int O_MR1 = 27;
        public static final int P = 28;
        public static final int Q = 29;
        public static final int R = 30;
        public static final int S = 31;
        public static final int S_V2 = 32;
        public static final int TIRAMISU = 33;
        public static final int UPSIDE_DOWN_CAKE = 34;
        public static final int VANILLA_ICE_CREAM = 35;
        public static final int CUR_DEVELOPMENT = 10000;
    }
}
