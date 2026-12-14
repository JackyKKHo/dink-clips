package dinkplugin.clip;

import lombok.Value;

/** An encoded clip ready to upload. */
@Value
public class Clip {
    byte[] bytes;
    /** file extension without the dot, e.g. {@code mp4} */
    String extension;
    /** MIME type for the multipart upload, e.g. {@code video/mp4} */
    String mimeType;

    public static Clip gif(byte[] bytes) {
        return new Clip(bytes, "gif", "image/gif");
    }

    public static Clip mp4(byte[] bytes) {
        return new Clip(bytes, "mp4", "video/mp4");
    }

    public boolean isVideo() {
        return mimeType.startsWith("video/");
    }
}
