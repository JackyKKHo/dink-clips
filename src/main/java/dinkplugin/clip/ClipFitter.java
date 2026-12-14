package dinkplugin.clip;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Shrinks a clip until its GIF fits under Discord's attachment limit.
 * Order: as recorded → 75% size → 75% size at half the frame rate → 50% size at half the frame rate.
 */
public final class ClipFitter {

    private ClipFitter() {
    }

    /** @return GIF bytes no larger than {@code maxBytes}, or {@code null} if even the smallest attempt is too big */
    @Nullable
    public static byte[] fit(List<ClipFrame> recorded, int maxBytes) {
        // one local 15-bit copy for all attempts (never cached on the buffered 24-bit frames)
        List<ClipFrame> frames = new ArrayList<>(recorded.size());
        for (ClipFrame f : recorded) frames.add(f.to15Bit());
        double[][] attempts = {{1.0, 1}, {0.75, 1}, {0.75, 2}, {0.5, 2}};
        for (double[] a : attempts) {
            List<ClipFrame> f = decimate(scale(frames, a[0]), (int) a[1]);
            byte[] gif = GifEncoder.encode(f);
            if (gif.length <= maxBytes) return gif;
        }
        return null;
    }

    static List<ClipFrame> decimate(List<ClipFrame> frames, int step) {
        if (step <= 1) return frames;
        List<ClipFrame> out = new ArrayList<>(frames.size() / step + 1);
        for (int i = 0; i < frames.size(); i += step) out.add(frames.get(i));
        // keep the final frame so the clip still ends on the notification moment
        ClipFrame last = frames.get(frames.size() - 1);
        if (out.get(out.size() - 1) != last) out.add(last);
        return out;
    }

    /** Nearest-neighbour downscale (cheap, and keeps the crisp pixel-art look). */
    static List<ClipFrame> scale(List<ClipFrame> frames, double factor) {
        if (factor >= 1.0) return frames;
        List<ClipFrame> out = new ArrayList<>(frames.size());
        for (ClipFrame f : frames) {
            int w = Math.max(1, (int) (f.getWidth() * factor)), h = Math.max(1, (int) (f.getHeight() * factor));
            short[] src = f.getPixels();
            short[] px = new short[w * h];
            for (int y = 0; y < h; y++) {
                int sy = Math.min(f.getHeight() - 1, (int) (y / factor));
                for (int x = 0; x < w; x++) {
                    int sx = Math.min(f.getWidth() - 1, (int) (x / factor));
                    px[y * w + x] = src[sy * f.getWidth() + sx];
                }
            }
            out.add(new ClipFrame(w, h, px, f.getTimestamp()));
        }
        return out;
    }
}
