package android.os;

/** Type-only stub; there is no Parcel on desktop. */
public interface Parcelable {

    int CONTENTS_FILE_DESCRIPTOR = 0x0001;
    int PARCELABLE_WRITE_RETURN_VALUE = 0x0001;

    interface Creator<T> {
        T createFromParcel(Parcel source);

        T[] newArray(int size);
    }

    int describeContents();

    void writeToParcel(Parcel dest, int flags);
}
