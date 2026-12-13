package android.os;

import java.util.Comparator;
import java.util.PriorityQueue;

/**
 * Desktop stub with a real message queue. The main looper runs on a dedicated
 * daemon thread started on first use, so Handler.post/postDelayed to the main
 * looper actually execute (the host's own main thread serves the protocol).
 */
public final class Looper {

    private static final ThreadLocal<Looper> THREAD_LOCAL = new ThreadLocal<>();
    private static Looper mainLooper;

    final MessageQueue queue = new MessageQueue();
    private final Thread thread;
    private volatile boolean quit;

    private Looper() {
        thread = Thread.currentThread();
    }

    public static void prepare() {
        if (THREAD_LOCAL.get() != null) throw new RuntimeException("Only one Looper may be created per thread");
        THREAD_LOCAL.set(new Looper());
    }

    public static void prepareMainLooper() {
        prepare();
        synchronized (Looper.class) {
            if (mainLooper == null) mainLooper = THREAD_LOCAL.get();
        }
    }

    public static Looper myLooper() {
        return THREAD_LOCAL.get();
    }

    public static Looper getMainLooper() {
        synchronized (Looper.class) {
            if (mainLooper != null) return mainLooper;
        }
        // Start the main-looper thread; it prepares and registers itself.
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                prepareMainLooper();
                loop();
            }
        }, "jarhost-main-looper");
        t.setDaemon(true);
        t.start();
        synchronized (Looper.class) {
            while (mainLooper == null) {
                try {
                    Looper.class.wait(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return mainLooper;
        }
    }

    public static void loop() {
        Looper me = myLooper();
        if (me == null) throw new RuntimeException("No Looper; Looper.prepare() wasn't called on this thread.");
        synchronized (Looper.class) {
            Looper.class.notifyAll();
        }
        for (;;) {
            Message msg = me.queue.next();
            if (msg == null) return;
            try {
                msg.target.dispatchMessage(msg);
            } catch (Throwable e) {
                System.err.println("[jarhost] looper dispatch failed: " + e);
            }
        }
    }

    public Thread getThread() {
        return thread;
    }

    public MessageQueue getQueue() {
        return queue;
    }

    public boolean isCurrentThread() {
        return Thread.currentThread() == thread;
    }

    public void quit() {
        quit = true;
        queue.quit(false);
    }

    public void quitSafely() {
        quit = true;
        queue.quit(true);
    }

    boolean isQuit() {
        return quit;
    }

    /** Time-ordered blocking queue; when is SystemClock.uptimeMillis based. */
    static final class MessageQueue {
        private final PriorityQueue<Message> messages = new PriorityQueue<>(16, new Comparator<Message>() {
            @Override
            public int compare(Message a, Message b) {
                return Long.compare(a.when, b.when);
            }
        });
        private boolean quitting;

        synchronized boolean enqueue(Message msg, long when) {
            if (quitting) return false;
            msg.when = when;
            messages.offer(msg);
            notifyAll();
            return true;
        }

        Message next() {
            for (;;) {
                synchronized (this) {
                    long now = SystemClock.uptimeMillis();
                    Message head = messages.peek();
                    if (head != null && head.when <= now) return messages.poll();
                    if (quitting && (head == null || head.when > now)) return null;
                    long waitMs = head == null ? 0 : Math.max(1, head.when - now);
                    try {
                        wait(waitMs);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
        }

        synchronized void remove(Handler handler, int what, Object object, Runnable callback, boolean all) {
            java.util.Iterator<Message> it = messages.iterator();
            while (it.hasNext()) {
                Message m = it.next();
                if (m.target != handler) continue;
                if (all) {
                    if (object == null || m.obj == object) it.remove();
                } else if (callback != null) {
                    if (m.callback == callback) it.remove();
                } else if (m.what == what && (object == null || m.obj == object)) {
                    it.remove();
                }
            }
        }

        synchronized boolean has(Handler handler, int what, Object object) {
            for (Message m : messages) {
                if (m.target == handler && m.what == what && (object == null || m.obj == object)) return true;
            }
            return false;
        }

        synchronized void quit(boolean safe) {
            quitting = true;
            if (!safe) messages.clear();
            notifyAll();
        }
    }
}
