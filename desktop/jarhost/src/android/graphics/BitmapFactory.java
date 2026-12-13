package android.graphics;

import android.content.res.AssetManager;
import android.content.res.Resources;

import java.io.FileDescriptor;
import java.io.InputStream;

/** Desktop stub: decoders return a 1x1 empty Bitmap (null for empty input). */
public class BitmapFactory {

    public static class Options {
        public Bitmap inBitmap;
        public boolean inMutable;
        public int inSampleSize = 1;
        public boolean inJustDecodeBounds;
        public int outWidth;
        public int outHeight;
        public String outMimeType;
        public Bitmap.Config inPreferredConfig = Bitmap.Config.ARGB_8888;
        public int inDensity;
        public int inTargetDensity;
        public int inScreenDensity;
        public boolean inScaled = true;
        public boolean inPurgeable;
        public boolean inInputShareable;
        public boolean inPreferQualityOverSpeed;
    }

    private BitmapFactory() {
    }

    private static Bitmap result(Options opts) {
        if (opts != null) {
            opts.outWidth = 1;
            opts.outHeight = 1;
            if (opts.inJustDecodeBounds) return null;
        }
        return new Bitmap(1, 1, Bitmap.Config.ARGB_8888);
    }

    public static Bitmap decodeByteArray(byte[] data, int offset, int length) {
        return decodeByteArray(data, offset, length, null);
    }

    public static Bitmap decodeByteArray(byte[] data, int offset, int length, Options opts) {
        if (data == null || length <= 0) return null;
        return result(opts);
    }

    public static Bitmap decodeStream(InputStream is) {
        return decodeStream(is, null, null);
    }

    public static Bitmap decodeStream(InputStream is, Object outPadding, Options opts) {
        if (is == null) return null;
        return result(opts);
    }

    public static Bitmap decodeFile(String pathName) {
        return decodeFile(pathName, null);
    }

    public static Bitmap decodeFile(String pathName, Options opts) {
        if (pathName == null) return null;
        return result(opts);
    }

    public static Bitmap decodeFileDescriptor(FileDescriptor fd) {
        return result(null);
    }

    public static Bitmap decodeFileDescriptor(FileDescriptor fd, Object outPadding, Options opts) {
        return result(opts);
    }

    public static Bitmap decodeResource(Resources res, int id) {
        return decodeResource(res, id, null);
    }

    public static Bitmap decodeResource(Resources res, int id, Options opts) {
        return result(opts);
    }

    public static Bitmap decodeResourceStream(Resources res, Object value, InputStream is, Object outPadding, Options opts) {
        if (is == null) return null;
        return result(opts);
    }

    public static Bitmap decodeAsset(AssetManager assetManager, String fileName) {
        return result(null);
    }
}
