package android.os;

/** Desktop stub on top of the stub Looper queue. */
public class Handler {

    public interface Callback {
        boolean handleMessage(Message msg);
    }

    private final Looper looper;
    private final Callback callback;

    public Handler() {
        this(requireLooper(), null);
    }

    public Handler(Callback callback) {
        this(requireLooper(), callback);
    }

    public Handler(Looper looper) {
        this(looper, null);
    }

    public Handler(Looper looper, Callback callback) {
        if (looper == null) throw new RuntimeException("Looper must not be null");
        this.looper = looper;
        this.callback = callback;
    }

    private static Looper requireLooper() {
        Looper looper = Looper.myLooper();
        if (looper == null) {
            // Android throws here; jars often create Handler() on worker threads
            // expecting the main looper, so fall back to it instead of crashing.
            looper = Looper.getMainLooper();
        }
        return looper;
    }

    public Looper getLooper() {
        return looper;
    }

    public void handleMessage(Message msg) {
    }

    public void dispatchMessage(Message msg) {
        if (msg.callback != null) {
            msg.callback.run();
        } else if (callback != null) {
            if (!callback.handleMessage(msg)) handleMessage(msg);
        } else {
            handleMessage(msg);
        }
    }

    public final Message obtainMessage() {
        return Message.obtain(this);
    }

    public final Message obtainMessage(int what) {
        return Message.obtain(this, what);
    }

    public final Message obtainMessage(int what, Object obj) {
        return Message.obtain(this, what, obj);
    }

    public final Message obtainMessage(int what, int arg1, int arg2) {
        return Message.obtain(this, what, arg1, arg2);
    }

    public final Message obtainMessage(int what, int arg1, int arg2, Object obj) {
        return Message.obtain(this, what, arg1, arg2, obj);
    }

    public final boolean post(Runnable r) {
        return sendMessageDelayed(getPostMessage(r), 0);
    }

    public final boolean postDelayed(Runnable r, long delayMillis) {
        return sendMessageDelayed(getPostMessage(r), delayMillis);
    }

    public final boolean postAtTime(Runnable r, long uptimeMillis) {
        return sendMessageAtTime(getPostMessage(r), uptimeMillis);
    }

    public final boolean postAtFrontOfQueue(Runnable r) {
        return sendMessageAtTime(getPostMessage(r), 0);
    }

    private Message getPostMessage(Runnable r) {
        Message m = Message.obtain();
        m.callback = r;
        return m;
    }

    public boolean sendMessage(Message msg) {
        return sendMessageDelayed(msg, 0);
    }

    public final boolean sendEmptyMessage(int what) {
        return sendEmptyMessageDelayed(what, 0);
    }

    public final boolean sendEmptyMessageDelayed(int what, long delayMillis) {
        Message msg = Message.obtain();
        msg.what = what;
        return sendMessageDelayed(msg, delayMillis);
    }

    public final boolean sendEmptyMessageAtTime(int what, long uptimeMillis) {
        Message msg = Message.obtain();
        msg.what = what;
        return sendMessageAtTime(msg, uptimeMillis);
    }

    public boolean sendMessageDelayed(Message msg, long delayMillis) {
        if (delayMillis < 0) delayMillis = 0;
        return sendMessageAtTime(msg, SystemClock.uptimeMillis() + delayMillis);
    }

    public boolean sendMessageAtTime(Message msg, long uptimeMillis) {
        msg.target = this;
        return looper.queue.enqueue(msg, uptimeMillis);
    }

    public final void removeCallbacks(Runnable r) {
        looper.queue.remove(this, 0, null, r, false);
    }

    public final void removeCallbacks(Runnable r, Object token) {
        looper.queue.remove(this, 0, token, r, false);
    }

    public final void removeMessages(int what) {
        looper.queue.remove(this, what, null, null, false);
    }

    public final void removeMessages(int what, Object object) {
        looper.queue.remove(this, what, object, null, false);
    }

    public final void removeCallbacksAndMessages(Object token) {
        looper.queue.remove(this, 0, token, null, true);
    }

    public final boolean hasMessages(int what) {
        return looper.queue.has(this, what, null);
    }

    public final boolean hasMessages(int what, Object object) {
        return looper.queue.has(this, what, object);
    }
}
