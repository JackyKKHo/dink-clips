package dinkplugin.clip;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import org.jetbrains.annotations.Nullable;

/**
 * One downscaled frame of the rolling clip buffer.
 * <p>
 * Recorded frames keep full 24-bit colour ({@link #getRgb()}, 3 bytes per pixel) so MP4 clips don't band.
 * The GIF encoder works on 15-bit colour ({@link #getPixels()}, {@code 0RRRRRGGGGGBBBBB}), which is derived
 * on demand. Frames built directly from 15-bit data (tests, {@link ClipFitter}) keep only that.
 */
@Getter
@EqualsAndHashCode
public final class ClipFrame {
    private final int width;
    private final int height;
    /** capture time in milliseconds (monotonic clock, see {@link FrameRecorder#now()}) */
    private final long timestamp;

    @Nullable
    private final byte[] rgb;
    /** only set for frames built from 15-bit data; never cached on 24-bit frames (they sit in the budgeted buffer) */
    @Nullable
    @EqualsAndHashCode.Exclude
    @Getter(lombok.AccessLevel.NONE)
    private final short[] pixels;

    /** a frame from 15-bit RGB data, row-major, {@code width * height} entries */
    public ClipFrame(int width, int height, short[] pixels, long timestamp) {
        this.width = width;
        this.height = height;
        this.pixels = pixels;
        this.rgb = null;
        this.timestamp = timestamp;
    }

    private ClipFrame(int width, int height, byte[] rgb, long timestamp, boolean unused) {
        this.width = width;
        this.height = height;
        this.rgb = rgb;
        this.pixels = null;
        this.timestamp = timestamp;
    }

    /** a frame from packed 24-bit RGB bytes, row-major, {@code 3 * width * height} entries */
    public static ClipFrame ofRgb(int width, int height, byte[] rgb, long timestamp) {
        return new ClipFrame(width, height, rgb, timestamp, true);
    }

    /**
     * 15-bit pixels. For 24-bit frames this converts on every call (no cache, so buffered frames stay within
     * the memory budget): callers needing them repeatedly should use {@link #to15Bit()} once.
     */
    public short[] getPixels() {
        if (pixels != null) return pixels;
        byte[] c = rgb;
        short[] p = new short[width * height];
        for (int i = 0, j = 0; i < p.length; i++, j += 3) {
            p[i] = rgb555((c[j] & 0xFF) << 16 | (c[j + 1] & 0xFF) << 8 | (c[j + 2] & 0xFF));
        }
        return p;
    }

    /** this frame as a 15-bit frame (itself if it already is one) */
    public ClipFrame to15Bit() {
        return pixels != null ? this : new ClipFrame(width, height, getPixels(), timestamp);
    }

    /** packed 24-bit RGB bytes (expanded from 15-bit data if that is all this frame has) */
    public byte[] getRgb() {
        if (rgb != null) return rgb;
        short[] p = getPixels();
        byte[] out = new byte[p.length * 3];
        for (int i = 0, j = 0; i < p.length; i++, j += 3) {
            int c = rgb888(p[i]);
            out[j] = (byte) (c >> 16);
            out[j + 1] = (byte) (c >> 8);
            out[j + 2] = (byte) c;
        }
        return out;
    }

    /** bytes held by this frame in the buffer */
    long bytes() {
        return rgb != null ? rgb.length : 2L * width * height;
    }

    public static short rgb555(int rgb) {
        int r = (rgb >> 19) & 0x1F;
        int g = (rgb >> 11) & 0x1F;
        int b = (rgb >> 3) & 0x1F;
        return (short) ((r << 10) | (g << 5) | b);
    }

    public static int rgb888(int c555) {
        int r = (c555 >> 10) & 0x1F;
        int g = (c555 >> 5) & 0x1F;
        int b = c555 & 0x1F;
        // replicate high bits into the low bits so 0x1F maps to 0xFF
        return ((r << 3 | r >> 2) << 16) | ((g << 3 | g >> 2) << 8) | (b << 3 | b >> 2);
    }
}
