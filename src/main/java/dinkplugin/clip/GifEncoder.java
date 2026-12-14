package dinkplugin.clip;

import org.jetbrains.annotations.NotNull;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java animated GIF encoder tuned for short game clips.
 * <ul>
 *     <li>One global 255-colour palette built by median cut over every frame, so an unchanged pixel
 *     keeps the same index from frame to frame.</li>
 *     <li>After the first frame, only the bounding box of changed pixels is written, and unchanged
 *     pixels inside it become transparent (index 255). Static scenes therefore cost almost nothing.</li>
 *     <li>Frame delays come from the real capture timestamps, so playback speed matches the game.</li>
 * </ul>
 * No native code and no dependencies beyond the JDK, so it is safe for the RuneLite Plugin Hub.
 */
public final class GifEncoder {

    static final int PALETTE_COLORS = 255;
    static final int TRANSPARENT = 255;
    /** browsers clamp delays below 2 centiseconds to 10, so never write less than 2 */
    static final int MIN_DELAY_CS = 2;

    private GifEncoder() {
    }

    /**
     * @param frames frames in capture order; all should share the <i>last</i> frame's dimensions (the trigger
     *               moment). Frames of another size are skipped
     * @return the encoded GIF bytes
     * @throws IllegalArgumentException if {@code frames} is empty
     */
    public static byte[] encode(@NotNull List<ClipFrame> frames) {
        if (frames.isEmpty()) throw new IllegalArgumentException("no frames");
        ClipFrame ref = frames.get(frames.size() - 1);
        int w = ref.getWidth(), h = ref.getHeight();
        List<ClipFrame> usable = new ArrayList<>(frames.size());
        for (ClipFrame f : frames) {
            if (f.getWidth() == w && f.getHeight() == h) usable.add(f.to15Bit()); // convert once, locally
        }
        usable = thin(usable, MIN_DELAY_CS * 10L);

        int[] palette = buildPalette(usable);
        byte[] lut = buildLookup(usable, palette);

        ByteArrayOutputStream out = new ByteArrayOutputStream(w * h * usable.size() / 4 + 1024);
        writeHeader(out, w, h, palette);

        int[] delays = delays(usable);
        byte[] prev = null;
        long pendingDelay = 0;
        for (int i = 0; i < usable.size(); i++) {
            short[] px = usable.get(i).getPixels();
            byte[] idx = new byte[w * h];
            for (int p = 0; p < idx.length; p++) idx[p] = lut[px[p] & 0x7FFF];

            if (prev == null) {
                writeFrame(out, idx, w, 0, 0, w, h, delays[i], false);
                prev = idx;
                continue;
            }

            // bounding box of changed pixels
            int minX = w, minY = h, maxX = -1, maxY = -1;
            for (int y = 0; y < h; y++) {
                int row = y * w;
                for (int x = 0; x < w; x++) {
                    if (idx[row + x] != prev[row + x]) {
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }
            if (maxX < 0) {
                // identical frame: fold its duration into the next written frame's predecessor
                pendingDelay += delays[i];
                continue;
            }
            writeDelay(out, pendingDelay);
            pendingDelay = 0;

            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            byte[] box = new byte[bw * bh];
            for (int y = 0; y < bh; y++) {
                int src = (minY + y) * w + minX;
                for (int x = 0; x < bw; x++) {
                    byte now = idx[src + x];
                    box[y * bw + x] = now == prev[src + x] ? (byte) TRANSPARENT : now;
                }
            }
            writeFrame(out, box, bw, minX, minY, bw, bh, delays[i], true);
            prev = idx;
        }
        writeDelay(out, pendingDelay);
        out.write(0x3B); // trailer
        return out.toByteArray();
    }

    /**
     * Extends the previous frame by {@code cs} centiseconds using 1x1 fully transparent frames,
     * split so that no single delay exceeds the 16-bit field.
     */
    private static void writeDelay(ByteArrayOutputStream out, long cs) {
        while (cs > 0) {
            int chunk = (int) Math.min(cs, 0xFFFF);
            writeFrame(out, new byte[] {(byte) TRANSPARENT}, 1, 0, 0, 1, 1, chunk, true);
            cs -= chunk;
        }
    }

    /**
     * GIF delays can't go below {@link #MIN_DELAY_CS} (50 fps): drop frames that come sooner than that after
     * the previous kept frame, so a 60 fps recording plays at real speed (as ~30 fps) instead of slowed down.
     * The last frame (the notification moment) is always kept.
     */
    static List<ClipFrame> thin(List<ClipFrame> frames, long minGapMs) {
        if (frames.size() < 3) return frames;
        List<ClipFrame> out = new ArrayList<>(frames.size());
        out.add(frames.get(0));
        for (int i = 1; i < frames.size() - 1; i++) {
            if (!tooSoon(out.get(out.size() - 1), frames.get(i), minGapMs)) out.add(frames.get(i));
        }
        ClipFrame last = frames.get(frames.size() - 1);
        if (out.size() > 1 && tooSoon(out.get(out.size() - 1), last, minGapMs)) out.remove(out.size() - 1);
        out.add(last);
        return out;
    }

    /** out-of-order or equal timestamps (a clock jump) are never "too soon": those frames are kept */
    private static boolean tooSoon(ClipFrame prev, ClipFrame next, long minGapMs) {
        long gap = next.getTimestamp() - prev.getTimestamp();
        return gap > 0 && gap < minGapMs;
    }

    /** Per-frame delays in centiseconds, from timestamps, carrying rounding error forward. */
    static int[] delays(List<ClipFrame> frames) {
        int n = frames.size();
        int[] d = new int[n];
        long typical = n > 1 ? Math.max(20, (frames.get(n - 1).getTimestamp() - frames.get(0).getTimestamp()) / (n - 1)) : 100;
        double carry = 0;
        for (int i = 0; i < n; i++) {
            long ms = i + 1 < n ? frames.get(i + 1).getTimestamp() - frames.get(i).getTimestamp() : typical;
            double cs = Math.max(0, ms) / 10.0 + carry;
            int rounded = (int) Math.round(cs);
            if (rounded < MIN_DELAY_CS) rounded = MIN_DELAY_CS;
            carry = cs - rounded;
            d[i] = Math.min(rounded, 0xFFFF);
        }
        return d;
    }

    // ---------------------------------------------------------------- palette (median cut)

    static int[] buildPalette(List<ClipFrame> frames) {
        int[] hist = new int[1 << 15];
        for (ClipFrame f : frames) {
            for (short s : f.getPixels()) hist[s & 0x7FFF]++;
        }
        int distinct = 0;
        for (int c : hist) if (c > 0) distinct++;
        int[] colors = new int[distinct];
        int k = 0;
        for (int c = 0; c < hist.length; c++) if (hist[c] > 0) colors[k++] = c;

        if (distinct <= PALETTE_COLORS) {
            int[] pal = new int[distinct];
            for (int i = 0; i < distinct; i++) pal[i] = ClipFrame.rgb888(colors[i]);
            return pal;
        }

        List<int[]> boxes = new ArrayList<>(); // each box: {start, end) into colors
        boxes.add(new int[] {0, distinct});
        while (boxes.size() < PALETTE_COLORS) {
            // split the box with the largest (range * population) score
            int best = -1;
            long bestScore = 0;
            for (int b = 0; b < boxes.size(); b++) {
                int[] box = boxes.get(b);
                if (box[1] - box[0] < 2) continue;
                long score = (long) longestAxisRange(colors, box)[1] * population(hist, colors, box);
                if (score > bestScore) {
                    bestScore = score;
                    best = b;
                }
            }
            if (best < 0) break;
            int[] box = boxes.get(best);
            int axis = longestAxisRange(colors, box)[0];
            sortByAxis(colors, box[0], box[1], axis);
            // split at the population median
            long half = population(hist, colors, box) / 2, acc = 0;
            int split = box[0] + 1;
            for (int i = box[0]; i < box[1] - 1; i++) {
                acc += hist[colors[i]];
                if (acc >= half) {
                    split = i + 1;
                    break;
                }
            }
            boxes.set(best, new int[] {box[0], split});
            boxes.add(new int[] {split, box[1]});
        }

        int[] pal = new int[boxes.size()];
        for (int b = 0; b < boxes.size(); b++) {
            int[] box = boxes.get(b);
            long r = 0, g = 0, bl = 0, n = 0;
            for (int i = box[0]; i < box[1]; i++) {
                int c = colors[i], cnt = hist[c];
                r += (long) ((c >> 10) & 0x1F) * cnt;
                g += (long) ((c >> 5) & 0x1F) * cnt;
                bl += (long) (c & 0x1F) * cnt;
                n += cnt;
            }
            int c555 = (int) (r / n) << 10 | (int) (g / n) << 5 | (int) (bl / n);
            pal[b] = ClipFrame.rgb888(c555);
        }
        return pal;
    }

    private static long population(int[] hist, int[] colors, int[] box) {
        long n = 0;
        for (int i = box[0]; i < box[1]; i++) n += hist[colors[i]];
        return n;
    }

    /** @return {axis (0=r,1=g,2=b), range} */
    private static int[] longestAxisRange(int[] colors, int[] box) {
        int[] min = {31, 31, 31}, max = {0, 0, 0};
        for (int i = box[0]; i < box[1]; i++) {
            int c = colors[i];
            int[] ch = {(c >> 10) & 0x1F, (c >> 5) & 0x1F, c & 0x1F};
            for (int a = 0; a < 3; a++) {
                if (ch[a] < min[a]) min[a] = ch[a];
                if (ch[a] > max[a]) max[a] = ch[a];
            }
        }
        int axis = 0;
        for (int a = 1; a < 3; a++) if (max[a] - min[a] > max[axis] - min[axis]) axis = a;
        return new int[] {axis, max[axis] - min[axis]};
    }

    private static void sortByAxis(int[] colors, int from, int to, int axis) {
        int shift = axis == 0 ? 10 : axis == 1 ? 5 : 0;
        // key = channel value in the high bits, colour in the low bits; sort primitive longs
        long[] keys = new long[to - from];
        for (int i = from; i < to; i++) keys[i - from] = ((long) ((colors[i] >> shift) & 0x1F) << 16) | colors[i];
        Arrays.sort(keys);
        for (int i = from; i < to; i++) colors[i] = (int) (keys[i - from] & 0xFFFF);
    }

    /** Maps every 15-bit colour that occurs to its nearest palette index. */
    static byte[] buildLookup(List<ClipFrame> frames, int[] palette) {
        byte[] lut = new byte[1 << 15];
        boolean[] seen = new boolean[1 << 15];
        for (ClipFrame f : frames) {
            for (short s : f.getPixels()) {
                int c = s & 0x7FFF;
                if (seen[c]) continue;
                seen[c] = true;
                int rgb = ClipFrame.rgb888(c);
                int r = rgb >> 16 & 0xFF, g = rgb >> 8 & 0xFF, b = rgb & 0xFF;
                int best = 0, bestDist = Integer.MAX_VALUE;
                for (int p = 0; p < palette.length; p++) {
                    int pr = palette[p] >> 16 & 0xFF, pg = palette[p] >> 8 & 0xFF, pb = palette[p] & 0xFF;
                    // weighted distance approximating perceived brightness
                    int dist = 2 * (r - pr) * (r - pr) + 4 * (g - pg) * (g - pg) + 3 * (b - pb) * (b - pb);
                    if (dist < bestDist) {
                        bestDist = dist;
                        best = p;
                    }
                }
                lut[c] = (byte) best;
            }
        }
        return lut;
    }

    // ---------------------------------------------------------------- container

    private static void writeHeader(ByteArrayOutputStream out, int w, int h, int[] palette) {
        out.writeBytes(new byte[] {'G', 'I', 'F', '8', '9', 'a'});
        short16(out, w);
        short16(out, h);
        out.write(0xF7); // global colour table, 8-bit colour resolution, 256 entries
        out.write(0); // background index
        out.write(0); // pixel aspect ratio
        for (int i = 0; i < 256; i++) {
            int c = i < palette.length ? palette[i] : 0;
            out.write(c >> 16 & 0xFF);
            out.write(c >> 8 & 0xFF);
            out.write(c & 0xFF);
        }
        // NETSCAPE2.0 application extension: loop forever
        out.writeBytes(new byte[] {0x21, (byte) 0xFF, 0x0B, 'N', 'E', 'T', 'S', 'C', 'A', 'P', 'E', '2', '.', '0', 0x03, 0x01, 0x00, 0x00, 0x00});
    }

    private static void writeFrame(ByteArrayOutputStream out, byte[] idx, int stride, int left, int top, int w, int h, int delayCs, boolean transparent) {
        // graphic control extension: disposal 1 (leave in place), optional transparency
        out.write(0x21);
        out.write(0xF9);
        out.write(4);
        out.write((1 << 2) | (transparent ? 1 : 0));
        short16(out, delayCs);
        out.write(TRANSPARENT);
        out.write(0);
        // image descriptor, no local colour table
        out.write(0x2C);
        short16(out, left);
        short16(out, top);
        short16(out, w);
        short16(out, h);
        out.write(0);
        Lzw.write(out, idx, 8);
    }

    private static void short16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write(v >> 8 & 0xFF);
    }

    /** Variable-length-code LZW as required by GIF, written in 255-byte sub-blocks. */
    static final class Lzw {
        private static final int MAX_CODES = 4096;

        static void write(ByteArrayOutputStream out, byte[] data, int minCodeSize) {
            out.write(minCodeSize);
            BlockWriter bw = new BlockWriter(out);

            int clear = 1 << minCodeSize, eoi = clear + 1;
            int codeSize = minCodeSize + 1;
            int next = eoi + 1;
            // open-addressing hash: key = prefix << 8 | byte  ->  code
            int[] keys = new int[8191];
            int[] vals = new int[8191];
            Arrays.fill(keys, -1);

            bw.bits(clear, codeSize);
            if (data.length == 0) {
                bw.bits(eoi, codeSize);
                bw.finish();
                return;
            }
            int prefix = data[0] & 0xFF;
            for (int i = 1; i < data.length; i++) {
                int b = data[i] & 0xFF;
                int key = prefix << 8 | b;
                int slot = (key * 0x9E3779B1 >>> 19) % keys.length;
                while (keys[slot] != -1 && keys[slot] != key) slot = (slot + 1) % keys.length;
                if (keys[slot] == key) {
                    prefix = vals[slot];
                    continue;
                }
                bw.bits(prefix, codeSize);
                if (next < MAX_CODES) {
                    keys[slot] = key;
                    vals[slot] = next;
                    // grow after the code that no longer fits has been assigned
                    if (next == (1 << codeSize) && codeSize < 12) codeSize++;
                    next++;
                } else {
                    bw.bits(clear, codeSize);
                    Arrays.fill(keys, -1);
                    codeSize = minCodeSize + 1;
                    next = eoi + 1;
                }
                prefix = b;
            }
            bw.bits(prefix, codeSize);
            bw.bits(eoi, codeSize);
            bw.finish();
        }

        private static final class BlockWriter {
            private final ByteArrayOutputStream out;
            private final byte[] block = new byte[255];
            private int len, acc, accBits;

            BlockWriter(ByteArrayOutputStream out) {
                this.out = out;
            }

            void bits(int code, int size) {
                acc |= code << accBits;
                accBits += size;
                while (accBits >= 8) {
                    put(acc & 0xFF);
                    acc >>>= 8;
                    accBits -= 8;
                }
            }

            private void put(int b) {
                block[len++] = (byte) b;
                if (len == 255) flush();
            }

            private void flush() {
                if (len == 0) return;
                out.write(len);
                out.write(block, 0, len);
                len = 0;
            }

            void finish() {
                if (accBits > 0) put(acc & 0xFF);
                acc = accBits = 0;
                flush();
                out.write(0); // block terminator
            }
        }
    }
}
