package android.app;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/**
 * Type stub: spiders occasionally reference Activity (casts, instanceof,
 * runOnUiThread). There is no UI on desktop; lifecycle methods are no-ops.
 */
public class Activity extends ContextWrapper {

    private Intent intent = new Intent();
    private boolean finishing;

    public Activity() {
        super(null);
    }

    protected void onCreate(Bundle savedInstanceState) {
    }

    protected void onStart() {
    }

    protected void onResume() {
    }

    protected void onPause() {
    }

    protected void onStop() {
    }

    protected void onDestroy() {
    }

    public final Context getApplication() {
        return getApplicationContext();
    }

    public Intent getIntent() {
        return intent;
    }

    public void setIntent(Intent newIntent) {
        intent = newIntent;
    }

    public void finish() {
        finishing = true;
    }

    public boolean isFinishing() {
        return finishing;
    }

    public boolean isDestroyed() {
        return finishing;
    }

    public void runOnUiThread(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) action.run();
        else new Handler(Looper.getMainLooper()).post(action);
    }

    public void setTitle(CharSequence title) {
    }

    public CharSequence getTitle() {
        return "";
    }
}
