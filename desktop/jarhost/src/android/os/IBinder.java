package android.os;

/** Type-only stub. */
public interface IBinder {

    int FIRST_CALL_TRANSACTION = 0x00000001;
    int LAST_CALL_TRANSACTION = 0x00ffffff;
    int FLAG_ONEWAY = 0x00000001;

    String getInterfaceDescriptor();

    boolean pingBinder();

    boolean isBinderAlive();
}
