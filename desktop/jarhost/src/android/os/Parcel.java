package android.os;

/** Type-only stub so Parcelable signatures resolve; all operations are no-ops/defaults. */
public final class Parcel {

    private Parcel() {
    }

    public static Parcel obtain() {
        return new Parcel();
    }

    public void recycle() {
    }

    public void writeString(String val) {
    }

    public String readString() {
        return null;
    }

    public void writeInt(int val) {
    }

    public int readInt() {
        return 0;
    }

    public void writeLong(long val) {
    }

    public long readLong() {
        return 0L;
    }

    public void writeByte(byte val) {
    }

    public byte readByte() {
        return 0;
    }

    public void writeFloat(float val) {
    }

    public float readFloat() {
        return 0f;
    }

    public void writeDouble(double val) {
    }

    public double readDouble() {
        return 0d;
    }
}
