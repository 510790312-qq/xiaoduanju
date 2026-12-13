package android.webkit;

import android.content.Context;

/** Deprecated on Android; no-op stub so old jars referencing it still load. */
public class CookieSyncManager {

    private static final CookieSyncManager INSTANCE = new CookieSyncManager();

    private CookieSyncManager() {
    }

    public static CookieSyncManager createInstance(Context context) {
        return INSTANCE;
    }

    public static CookieSyncManager getInstance() {
        return INSTANCE;
    }

    public void sync() {
    }

    public void startSync() {
    }

    public void stopSync() {
    }

    public void resetSync() {
    }
}
