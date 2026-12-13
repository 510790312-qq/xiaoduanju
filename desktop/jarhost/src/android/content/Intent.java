package android.content;

import android.net.Uri;
import android.os.Bundle;

import java.util.ArrayList;

/** Minimal desktop stub: action/data/extras only, never dispatched. */
public class Intent {

    public static final String ACTION_MAIN = "android.intent.action.MAIN";
    public static final String ACTION_VIEW = "android.intent.action.VIEW";
    public static final String ACTION_SEND = "android.intent.action.SEND";
    public static final String EXTRA_TEXT = "android.intent.extra.TEXT";
    public static final String EXTRA_SUBJECT = "android.intent.extra.SUBJECT";
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    public static final int FLAG_ACTIVITY_CLEAR_TOP = 0x04000000;
    public static final int FLAG_ACTIVITY_SINGLE_TOP = 0x20000000;
    public static final int FLAG_GRANT_READ_URI_PERMISSION = 0x00000001;

    private String action;
    private Uri data;
    private String type;
    private String packageName;
    private int flags;
    private final Bundle extras = new Bundle();

    public Intent() {
    }

    public Intent(String action) {
        this.action = action;
    }

    public Intent(String action, Uri uri) {
        this.action = action;
        this.data = uri;
    }

    public Intent(Context packageContext, Class<?> cls) {
        if (packageContext != null) this.packageName = packageContext.getPackageName();
    }

    public String getAction() { return action; }
    public Intent setAction(String action) { this.action = action; return this; }
    public Uri getData() { return data; }
    public Intent setData(Uri data) { this.data = data; return this; }
    public String getType() { return type; }
    public Intent setType(String type) { this.type = type; return this; }
    public Intent setDataAndType(Uri data, String type) { this.data = data; this.type = type; return this; }
    public String getPackage() { return packageName; }
    public Intent setPackage(String packageName) { this.packageName = packageName; return this; }
    public int getFlags() { return flags; }
    public Intent setFlags(int flags) { this.flags = flags; return this; }
    public Intent addFlags(int flags) { this.flags |= flags; return this; }
    public Intent setClassName(String pkg, String cls) { this.packageName = pkg; return this; }
    public Intent setClass(Context context, Class<?> cls) { return this; }

    public Intent putExtra(String name, String value) { extras.putString(name, value); return this; }
    public Intent putExtra(String name, int value) { extras.putInt(name, value); return this; }
    public Intent putExtra(String name, long value) { extras.putLong(name, value); return this; }
    public Intent putExtra(String name, boolean value) { extras.putBoolean(name, value); return this; }
    public Intent putExtra(String name, double value) { extras.putDouble(name, value); return this; }
    public Intent putExtra(String name, CharSequence value) { extras.putCharSequence(name, value); return this; }
    public Intent putExtra(String name, String[] value) { extras.putStringArray(name, value); return this; }
    public Intent putStringArrayListExtra(String name, ArrayList<String> value) { extras.putStringArrayList(name, value); return this; }
    public Intent putExtras(Bundle bundle) { extras.putAll(bundle); return this; }

    public String getStringExtra(String name) { return extras.getString(name); }
    public int getIntExtra(String name, int defaultValue) { return extras.getInt(name, defaultValue); }
    public long getLongExtra(String name, long defaultValue) { return extras.getLong(name, defaultValue); }
    public boolean getBooleanExtra(String name, boolean defaultValue) { return extras.getBoolean(name, defaultValue); }
    public double getDoubleExtra(String name, double defaultValue) { return extras.getDouble(name, defaultValue); }
    public CharSequence getCharSequenceExtra(String name) { return extras.getCharSequence(name); }
    public String[] getStringArrayExtra(String name) { return extras.getStringArray(name); }
    public ArrayList<String> getStringArrayListExtra(String name) { return extras.getStringArrayList(name); }
    public Bundle getExtras() { return extras; }
    public boolean hasExtra(String name) { return extras.containsKey(name); }
    public void removeExtra(String name) { extras.remove(name); }
}
