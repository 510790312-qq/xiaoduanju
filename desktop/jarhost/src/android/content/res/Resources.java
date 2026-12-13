package android.content.res;

import android.util.DisplayMetrics;

/** Desktop stub: no real resources, only assets/metrics/configuration. */
public class Resources {

    public static class NotFoundException extends RuntimeException {
        public NotFoundException() {
            super();
        }

        public NotFoundException(String name) {
            super(name);
        }
    }

    private static final Resources SYSTEM = new Resources(new AssetManager(), new DisplayMetrics(), new Configuration());

    private final AssetManager assets;
    private final DisplayMetrics metrics;
    private final Configuration configuration;

    public Resources(AssetManager assets, DisplayMetrics metrics, Configuration configuration) {
        this.assets = assets == null ? new AssetManager() : assets;
        this.metrics = metrics == null ? new DisplayMetrics() : metrics;
        this.configuration = configuration == null ? new Configuration() : configuration;
    }

    public static Resources getSystem() {
        return SYSTEM;
    }

    public AssetManager getAssets() {
        return assets;
    }

    public DisplayMetrics getDisplayMetrics() {
        return metrics;
    }

    public Configuration getConfiguration() {
        return configuration;
    }

    public void updateConfiguration(Configuration config, DisplayMetrics metrics) {
        if (config != null) configuration.setTo(config);
        if (metrics != null) this.metrics.setTo(metrics);
    }

    public String getString(int id) {
        return "";
    }

    public String getString(int id, Object... formatArgs) {
        return "";
    }

    public CharSequence getText(int id) {
        return "";
    }

    public CharSequence getText(int id, CharSequence def) {
        return def;
    }

    public String[] getStringArray(int id) {
        return new String[0];
    }

    public int getColor(int id) {
        return 0;
    }

    public int getColor(int id, Object theme) {
        return 0;
    }

    public float getDimension(int id) {
        return 0f;
    }

    public int getDimensionPixelSize(int id) {
        return 0;
    }

    public int getInteger(int id) {
        return 0;
    }

    public boolean getBoolean(int id) {
        return false;
    }

    public int getIdentifier(String name, String defType, String defPackage) {
        return 0;
    }

    public String getResourceName(int id) {
        return "";
    }

    public String getResourceEntryName(int id) {
        return "";
    }
}
