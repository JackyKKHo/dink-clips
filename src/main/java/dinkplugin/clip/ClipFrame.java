package dinkplugin.clip;

import lombok.Value;

/**
 * One downscaled frame of the rolling clip buffer.
 * <p>
 * Pixels are stored as 15-bit RGB (5 bits per channel, {@code 0RRRRRGGGGGBBBBB}) to halve memory
 * versus ARGB ints. GIF output is limited to 256 colours anyway, so the lost precision is invisible.
 */
@Value
public class ClipFrame {
    int width;
    int height;
    /** row-major, {@code width * height} entries of 15-bit RGB */
    short[] pixels;
    /** capture time in milliseconds (monotonic clock, see {@link FrameRecorder#now()}) */
    long timestamp;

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
