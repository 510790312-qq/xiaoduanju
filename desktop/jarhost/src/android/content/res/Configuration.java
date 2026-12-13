package android.content.res;

import java.util.Locale;

/** Minimal desktop stub. */
public class Configuration {

    public static final int ORIENTATION_UNDEFINED = 0;
    public static final int ORIENTATION_PORTRAIT = 1;
    public static final int ORIENTATION_LANDSCAPE = 2;
    public static final int UI_MODE_TYPE_NORMAL = 1;
    public static final int UI_MODE_NIGHT_UNDEFINED = 0;
    public static final int UI_MODE_NIGHT_NO = 0x10;
    public static final int UI_MODE_NIGHT_YES = 0x20;
    public static final int UI_MODE_NIGHT_MASK = 0x30;

    public Locale locale = Locale.getDefault();
    public int orientation = ORIENTATION_LANDSCAPE;
    public int uiMode = UI_MODE_TYPE_NORMAL | UI_MODE_NIGHT_NO;
    public int screenWidthDp = 1920;
    public int screenHeightDp = 1080;
    public int densityDpi = 160;
    public float fontScale = 1.0f;
    public int keyboard = 1;
    public int touchscreen = 3;

    public Configuration() {
    }

    public Configuration(Configuration other) {
        setTo(other);
    }

    public void setTo(Configuration other) {
        if (other == null) return;
        locale = other.locale;
        orientation = other.orientation;
        uiMode = other.uiMode;
        screenWidthDp = other.screenWidthDp;
        screenHeightDp = other.screenHeightDp;
        densityDpi = other.densityDpi;
        fontScale = other.fontScale;
        keyboard = other.keyboard;
        touchscreen = other.touchscreen;
    }

    public Locale getLocales() {
        return locale;
    }
}
