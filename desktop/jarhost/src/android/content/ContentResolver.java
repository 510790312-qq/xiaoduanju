package android.content;

import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;

/** Desktop stub: only file:// URIs can be opened. */
public class ContentResolver {

    public static final String SCHEME_FILE = "file";
    public static final String SCHEME_CONTENT = "content";
    public static final String SCHEME_ANDROID_RESOURCE = "android.resource";

    public final InputStream openInputStream(Uri uri) throws FileNotFoundException {
        if (uri != null && SCHEME_FILE.equals(uri.getScheme()) && uri.getPath() != null) {
            return new FileInputStream(new File(uri.getPath()));
        }
        throw new FileNotFoundException(String.valueOf(uri));
    }

    public String getType(Uri uri) {
        return null;
    }
}
