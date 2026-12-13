package android.util;

import java.nio.charset.StandardCharsets;

/**
 * Desktop stub matching android.util.Base64 flag semantics:
 * DEFAULT wraps at 76 chars with '\n' unless NO_WRAP, URL_SAFE swaps the
 * alphabet, NO_PADDING drops '='. Decoding ignores whitespace.
 */
public class Base64 {

    public static final int DEFAULT = 0;
    public static final int NO_PADDING = 1;
    public static final int NO_WRAP = 2;
    public static final int CRLF = 4;
    public static final int URL_SAFE = 8;
    public static final int NO_CLOSE = 16;

    private Base64() {
    }

    public static byte[] encode(byte[] input, int flags) {
        return encodeToString(input, flags).getBytes(StandardCharsets.US_ASCII);
    }

    public static byte[] encode(byte[] input, int offset, int len, int flags) {
        byte[] slice = new byte[len];
        System.arraycopy(input, offset, slice, 0, len);
        return encode(slice, flags);
    }

    public static String encodeToString(byte[] input, int flags) {
        java.util.Base64.Encoder encoder = (flags & URL_SAFE) != 0
                ? java.util.Base64.getUrlEncoder()
                : java.util.Base64.getEncoder();
        if ((flags & NO_PADDING) != 0) encoder = encoder.withoutPadding();
        String encoded = encoder.encodeToString(input);
        if ((flags & NO_WRAP) != 0 || encoded.length() <= 76) return encoded;
        String separator = (flags & CRLF) != 0 ? "\r\n" : "\n";
        StringBuilder sb = new StringBuilder(encoded.length() + encoded.length() / 76 + 1);
        for (int i = 0; i < encoded.length(); i += 76) {
            sb.append(encoded, i, Math.min(i + 76, encoded.length()));
            sb.append(separator);
        }
        return sb.toString();
    }

    public static byte[] decode(String str, int flags) {
        return decode(str.getBytes(StandardCharsets.US_ASCII), flags);
    }

    public static byte[] decode(byte[] input, int flags) {
        return decode(input, 0, input.length, flags);
    }

    public static byte[] decode(byte[] input, int offset, int len, int flags) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = offset; i < offset + len; i++) {
            char c = (char) (input[i] & 0xff);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') continue;
            sb.append(c);
        }
        String text = sb.toString();
        // java.util decoders require correct padding; Android tolerates missing padding
        int rem = text.length() % 4;
        if (rem == 2) text += "==";
        else if (rem == 3) text += "=";
        else if (rem == 1) throw new IllegalArgumentException("bad base64 length");
        java.util.Base64.Decoder decoder = (flags & URL_SAFE) != 0
                ? java.util.Base64.getUrlDecoder()
                : java.util.Base64.getDecoder();
        try {
            return decoder.decode(text);
        } catch (IllegalArgumentException e) {
            // tolerate the other alphabet too: jars mix them up in practice
            java.util.Base64.Decoder other = (flags & URL_SAFE) != 0
                    ? java.util.Base64.getDecoder()
                    : java.util.Base64.getUrlDecoder();
            return other.decode(text);
        }
    }
}
