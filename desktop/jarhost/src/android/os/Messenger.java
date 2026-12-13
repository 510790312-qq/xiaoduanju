package android.os;

/** Type-only stub; send() delivers to the handler directly. */
public final class Messenger {

    private final Handler handler;

    public Messenger(Handler handler) {
        this.handler = handler;
    }

    public void send(Message message) {
        if (handler != null && message != null) handler.sendMessage(message);
    }

    public IBinder getBinder() {
        return null;
    }
}
