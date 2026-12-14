package dinkplugin.clip;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Encoder under stress. Every output is decoded with javax.imageio and composited (offsets + transparency,
 * disposal "leave in place"); each composited frame must equal the input mapped through the encoder's own
 * palette, and stay within quantisation error of the input.
 */
class GifEncoderStressTest {

    // ------------------------------------------------------------------ helpers

    private static ClipFrame frame(int w, int h, long t, java.util.function.IntUnaryOperator pixelAt) {
        short[] px = new short[w * h];
        for (int i = 0; i < px.length; i++) px[i] = (short) (pixelAt.applyAsInt(i) & 0x7FFF);
        return new ClipFrame(w, h, px, t);
    }

    /** random frame drawing from {@code colours} distinct 15-bit colours */
    private static ClipFrame randomFrame(int w, int h, int colours, long seed, long t) {
        Random r = new Random(seed);
        int[] pal = distinctColours(colours, seed * 31 + 7);
        return frame(w, h, t, i -> pal[r.nextInt(pal.length)]);
    }

    private static int[] distinctColours(int n, long seed) {
        Random r = new Random(seed);
        boolean[] used = new boolean[1 << 15];
        int[] out = new int[n];
        for (int i = 0; i < n; ) {
            int c = r.nextInt(1 << 15);
            if (!used[c]) {
                used[c] = true;
                out[i++] = c;
            }
        }
        return out;
    }

    /**
     * Encodes, decodes, composites, and checks every frame pixel-for-pixel against the encoder's own
     * palette mapping. Returns the mean absolute channel error versus the 15-bit input.
     */
    private static double roundTrip(List<ClipFrame> frames) throws Exception {
        byte[] gif = GifEncoder.encode(frames);
        int w = frames.get(0).getWidth(), h = frames.get(0).getHeight();
        // decoded logical screen
        List<BufferedImage> imgs = GifEncoderTest.decode(gif, null);
        assertFalse(imgs.isEmpty());

        int[] palette = GifEncoder.buildPalette(frames);
        byte[] lut = GifEncoder.buildLookup(frames, palette);
        assertTrue(palette.length <= GifEncoder.PALETTE_COLORS, "palette must leave index 255 for transparency");

        // map composited images back to input frames: identical frames are folded, so walk by content
        int img = 0;
        long err = 0, n = 0;
        BufferedImage current = null;
        boolean pending = false;
        for (int fi = 0; fi < frames.size(); fi++) {
            ClipFrame f = frames.get(fi);
            // a frame identical (after quantisation) to its predecessor does not produce a new image
            boolean sameAsPrev = fi > 0 && quantisedEqual(frames.get(fi - 1), f, lut);
            if (sameAsPrev) {
                pending = true;
            } else {
                if (pending) {
                    // the folded identical frames come out as one 1x1 delay frame that leaves the canvas as is
                    assertTrue(img < imgs.size(), "missing delay frame before frame " + fi);
                    BufferedImage delay = imgs.get(img++);
                    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) assertEquals(current.getRGB(x, y), delay.getRGB(x, y));
                    pending = false;
                }
                assertTrue(img < imgs.size(), "ran out of decoded images at frame " + fi);
                current = imgs.get(img++);
            }
            assertEquals(w, current.getWidth());
            assertEquals(h, current.getHeight());
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int c = f.getPixels()[y * w + x] & 0x7FFF;
                    int want = palette[lut[c] & 0xFF];
                    int got = current.getRGB(x, y);
                    assertEquals(0xFF, got >>> 24, "pixel (" + x + "," + y + ") of frame " + fi + " is transparent on the canvas");
                    if ((got & 0xFFFFFF) != want) {
                        fail(String.format("frame %d pixel (%d,%d): want %06X got %06X", fi, x, y, want, got & 0xFFFFFF));
                    }
                    int in = ClipFrame.rgb888(c);
                    for (int s = 0; s <= 16; s += 8) err += Math.abs((in >> s & 0xFF) - (got >> s & 0xFF));
                    n += 3;
                }
            }
        }
        // remaining decoded images may only be 1x1 delay frames, which do not change the canvas
        for (; img < imgs.size(); img++) {
            BufferedImage extra = imgs.get(img);
            for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) assertEquals(current.getRGB(x, y), extra.getRGB(x, y));
        }
        return (double) err / n;
    }

    private static boolean quantisedEqual(ClipFrame a, ClipFrame b, byte[] lut) {
        for (int i = 0; i < a.getPixels().length; i++) {
            if (lut[a.getPixels()[i] & 0x7FFF] != lut[b.getPixels()[i] & 0x7FFF]) return false;
        }
        return true;
    }

    private static int frameCount(byte[] gif) throws Exception {
        ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(gif))) {
            reader.setInput(in);
            return reader.getNumImages(true);
        }
    }

    // ------------------------------------------------------------------ tiny / degenerate

    @Test
    void oneByOneSingleFrame() throws Exception {
        assertEquals(0, roundTrip(List.of(frame(1, 1, 0, i -> 0x7C00))));
    }

    @Test
    void oneByOneManyFrames() throws Exception {
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            int c = (i * 977) & 0x7FFF;
            frames.add(frame(1, 1, i * 100L, p -> c));
        }
        assertEquals(0, roundTrip(frames));
    }

    @Test
    void singleLargeFrame() throws Exception {
        assertEquals(0, roundTrip(List.of(randomFrame(97, 61, 200, 1, 0))));
    }

    @Test
    void allIdenticalFrames() throws Exception {
        List<ClipFrame> frames = new ArrayList<>();
        ClipFrame base = randomFrame(23, 17, 50, 3, 0);
        for (int i = 0; i < 12; i++) frames.add(new ClipFrame(23, 17, base.getPixels().clone(), i * 100L));
        assertEquals(0, roundTrip(frames));
        byte[] gif = GifEncoder.encode(frames);
        assertEquals(2, frameCount(gif), "first frame + one folded delay frame");
        List<Integer> delays = new ArrayList<>();
        GifEncoderTest.decode(gif, delays);
        assertEquals(120, delays.stream().mapToInt(Integer::intValue).sum(), "12 frames x 100 ms = 120 cs, got " + delays);
    }

    @Test
    void twoColourFrames() throws Exception {
        List<ClipFrame> frames = new ArrayList<>();
        for (int k = 0; k < 6; k++) {
            int phase = k;
            frames.add(frame(33, 21, k * 100L, i -> ((i / 33 + i % 33 + phase) & 1) == 0 ? 0 : 0x7FFF));
        }
        assertEquals(0, roundTrip(frames));
    }

    @Test
    void exactly255ColoursAreLossless() throws Exception {
        int[] pal = distinctColours(255, 11);
        assertEquals(0, roundTrip(List.of(frame(255, 3, 0, i -> pal[i % 255]), frame(255, 3, 100, i -> pal[(i * 7) % 255]))));
    }

    @Test
    void manyMoreThan255Colours() throws Exception {
        List<ClipFrame> frames = new ArrayList<>();
        for (int k = 0; k < 4; k++) frames.add(GifEncoderTest.noise(80, 60, 100 + k, k * 100L));
        double mean = roundTrip(frames);
        assertTrue(mean < 20, "mean channel error " + mean);
    }

    @Test
    void smoothGradientOver255Colours() throws Exception {
        // 32x32 levels of r and g plus b varying per frame: 3000+ colours with structure (like game art)
        List<ClipFrame> frames = new ArrayList<>();
        for (int k = 0; k < 3; k++) {
            int b = k * 10;
            frames.add(frame(32, 32, k * 100L, i -> (i % 32) << 10 | (i / 32) << 5 | b));
        }
        double mean = roundTrip(frames);
        assertTrue(mean < 8, "mean channel error " + mean);
    }

    // ------------------------------------------------------------------ sizes

    @Test
    void maxConfiguredWidthFrames() throws Exception {
        // clipMaxWidth's upper bound is 1280 px; a 16:9 frame of noise with a moving block
        List<ClipFrame> frames = new ArrayList<>();
        ClipFrame base = GifEncoderTest.noise(1280, 720, 5, 0);
        frames.add(base);
        for (int k = 1; k < 3; k++) {
            short[] px = base.getPixels().clone();
            for (int y = 100; y < 160; y++) for (int x = 200 + k * 40; x < 260 + k * 40; x++) px[y * 1280 + x] = 0x001F;
            frames.add(new ClipFrame(1280, 720, px, k * 100L));
        }
        assertTrue(roundTrip(frames) < 20);
    }

    @Test
    void gifMaximumWidth() throws Exception {
        // the logical screen width field is 16-bit: 65535 is the widest legal GIF
        assertEquals(0, roundTrip(List.of(randomFrame(65535, 1, 100, 9, 0), randomFrame(65535, 1, 100, 10, 100))));
    }

    @Test
    void oddSizesWithDeltasAtEveryEdge() throws Exception {
        int[][] sizes = {{1, 2}, {2, 1}, {3, 7}, {7, 3}, {1, 100}, {100, 1}, {17, 13}, {255, 1}, {256, 1}, {257, 3}};
        for (int[] s : sizes) {
            int w = s[0], h = s[1];
            List<ClipFrame> frames = new ArrayList<>();
            ClipFrame base = randomFrame(w, h, 40, w * 1000L + h, 0);
            frames.add(base);
            // change only the first pixel, then only the last, then the corners, then nothing
            int[][] changes = {{0}, {w * h - 1}, {0, w - 1, (h - 1) * w, w * h - 1}, {}};
            short[] prev = base.getPixels();
            for (int k = 0; k < changes.length; k++) {
                short[] px = prev.clone();
                for (int p : changes[k]) px[p] = (short) ((px[p] + 0x1234 + k) & 0x7FFF);
                frames.add(new ClipFrame(w, h, px, (k + 1) * 100L));
                prev = px;
            }
            double mean;
            try {
                mean = roundTrip(frames);
            } catch (AssertionError e) {
                throw new AssertionError("size " + w + "x" + h + ": " + e.getMessage(), e);
            }
            assertTrue(mean < 20, w + "x" + h + " mean " + mean);
        }
    }

    // ------------------------------------------------------------------ LZW table

    @Test
    void lzwTableFillsAndResetsAtEveryLength() throws Exception {
        // with ~200 equiprobable colours nearly every pixel pair is a new code, so the 4096-entry table
        // fills after ~3840 pixels. Sweep lengths across that boundary (and the code-size steps
        // 512/1024/2048) one pixel at a time so the clear code lands at every possible position.
        int[][] ranges = {{240, 270}, {495, 520}, {1010, 1030}, {2025, 2045}, {3820, 3880}, {7650, 7720}};
        for (int[] r : ranges) {
            for (int len = r[0]; len <= r[1]; len++) {
                ClipFrame f = randomFrame(len, 1, 200, len, 0);
                try {
                    assertEquals(0, roundTrip(List.of(f)));
                } catch (AssertionError | RuntimeException e) {
                    throw new AssertionError("length " + len + ": " + e, e);
                }
            }
        }
    }

    @Test
    void lzwLowEntropyLongRuns() throws Exception {
        // 2 colours: codes are long strings, the table fills much later; long run of one value too
        assertEquals(0, roundTrip(List.of(randomFrame(300, 300, 2, 21, 0))));
        assertEquals(0, roundTrip(List.of(frame(500, 400, 0, i -> 0x03E0))));
        assertEquals(0, roundTrip(List.of(frame(509, 401, 0, i -> (i / 777) % 2 == 0 ? 0x03E0 : 0x7C1F))));
    }

    @Test
    void lzwManyTableResetsInDeltaFrames() throws Exception {
        List<ClipFrame> frames = new ArrayList<>();
        int[] pal = distinctColours(254, 40);
        for (int k = 0; k < 5; k++) {
            Random r = new Random(40 + k);
            frames.add(frame(250, 200, k * 100L, i -> pal[r.nextInt(pal.length)]));
        }
        assertEquals(0, roundTrip(frames));
    }

    // ------------------------------------------------------------------ timing edge cases

    @Test
    void longFoldedDelayDoesNotWrapAround() throws Exception {
        // identical frames spanning > 655.35 s: the folded delay must saturate, not overflow the 16-bit field
        List<ClipFrame> frames = new ArrayList<>();
        frames.add(GifEncoderTest.solid(4, 4, 0, 0));
        for (int i = 1; i <= 3; i++) frames.add(GifEncoderTest.solid(4, 4, 0, i * 400_000L));
        frames.add(GifEncoderTest.solid(4, 4, 0xFFFFFF, 1_600_000L));
        List<Integer> delays = new ArrayList<>();
        GifEncoderTest.decode(GifEncoder.encode(frames), delays);
        for (int d : delays) assertTrue(d >= GifEncoder.MIN_DELAY_CS, "delay " + d + " in " + delays);
        // the folded 1x1 frame should be at the max, not the wrapped remainder
        assertTrue(delays.stream().anyMatch(d -> d == 0xFFFF), "expected a saturated delay, got " + delays);
    }

    @Test
    void outOfOrderTimestampsStillEncode() throws Exception {
        List<ClipFrame> frames = List.of(randomFrame(8, 8, 30, 1, 500), randomFrame(8, 8, 30, 2, 100), randomFrame(8, 8, 30, 3, 100));
        assertEquals(0, roundTrip(frames));
        List<Integer> delays = new ArrayList<>();
        GifEncoderTest.decode(GifEncoder.encode(frames), delays);
        for (int d : delays) assertTrue(d >= GifEncoder.MIN_DELAY_CS);
    }

    @Test
    void highBitPixelValuesAreMasked() throws Exception {
        // a short with the sign bit set must be treated as its low 15 bits, not crash the lookup
        short[] px = {(short) 0x8000, (short) 0xFFFF, 0x7FFF, 0};
        assertDoesNotThrow(() -> GifEncoderTest.decode(GifEncoder.encode(List.of(new ClipFrame(2, 2, px, 0))), null));
    }
}
