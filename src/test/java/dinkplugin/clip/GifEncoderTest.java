package dinkplugin.clip;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class GifEncoderTest {

    static ClipFrame solid(int w, int h, int rgb, long t) {
        short[] px = new short[w * h];
        java.util.Arrays.fill(px, ClipFrame.rgb555(rgb));
        return new ClipFrame(w, h, px, t);
    }

    static ClipFrame noise(int w, int h, long seed, long t) {
        Random r = new Random(seed);
        short[] px = new short[w * h];
        for (int i = 0; i < px.length; i++) px[i] = (short) r.nextInt(1 << 15);
        return new ClipFrame(w, h, px, t);
    }

    /** Decodes with the JDK reader and composites frames, honouring offsets and transparency. */
    static List<BufferedImage> decode(byte[] gif, List<Integer> delaysOut) throws Exception {
        ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
        List<BufferedImage> out = new ArrayList<>();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(gif))) {
            reader.setInput(in);
            int n = reader.getNumImages(true);
            BufferedImage canvas = null;
            for (int i = 0; i < n; i++) {
                BufferedImage frame = reader.read(i);
                IIOMetadataNode root = (IIOMetadataNode) reader.getImageMetadata(i).getAsTree("javax_imageio_gif_image_1.0");
                IIOMetadataNode desc = (IIOMetadataNode) root.getElementsByTagName("ImageDescriptor").item(0);
                IIOMetadataNode gce = (IIOMetadataNode) root.getElementsByTagName("GraphicControlExtension").item(0);
                int left = Integer.parseInt(desc.getAttribute("imageLeftPosition"));
                int top = Integer.parseInt(desc.getAttribute("imageTopPosition"));
                if (delaysOut != null) delaysOut.add(Integer.parseInt(gce.getAttribute("delayTime")));
                if (canvas == null) canvas = new BufferedImage(frame.getWidth(), frame.getHeight(), BufferedImage.TYPE_INT_ARGB);
                canvas.getGraphics().drawImage(frame, left, top, null);
                BufferedImage copy = new BufferedImage(canvas.getWidth(), canvas.getHeight(), BufferedImage.TYPE_INT_ARGB);
                copy.getGraphics().drawImage(canvas, 0, 0, null);
                out.add(copy);
            }
        }
        return out;
    }

    @Test
    void roundTripsColoursAndHeader() throws Exception {
        List<ClipFrame> frames = List.of(solid(8, 4, 0xFF0000, 0), solid(8, 4, 0x00FF00, 100), solid(8, 4, 0x0000FF, 200));
        byte[] gif = GifEncoder.encode(frames);
        assertEquals("GIF89a", new String(gif, 0, 6, "US-ASCII"));
        assertEquals(0x3B, gif[gif.length - 1] & 0xFF);

        List<BufferedImage> imgs = decode(gif, null);
        assertEquals(3, imgs.size());
        assertEquals(0xFF0000, imgs.get(0).getRGB(3, 2) & 0xFFFFFF);
        assertEquals(0x00FF00, imgs.get(1).getRGB(3, 2) & 0xFFFFFF);
        assertEquals(0x0000FF, imgs.get(2).getRGB(3, 2) & 0xFFFFFF);
    }

    @Test
    void writesOnlyChangedRegionAndKeepsTheRest() throws Exception {
        ClipFrame a = solid(20, 10, 0x336699, 0);
        short[] px = a.getPixels().clone();
        px[5 * 20 + 7] = ClipFrame.rgb555(0xFFFFFF);
        ClipFrame b = new ClipFrame(20, 10, px, 100);

        List<BufferedImage> imgs = decode(GifEncoder.encode(List.of(a, b)), null);
        assertEquals(2, imgs.size());
        assertEquals(0xFFFFFF, imgs.get(1).getRGB(7, 5) & 0xFFFFFF);
        assertEquals(ClipFrame.rgb888(ClipFrame.rgb555(0x336699)), imgs.get(1).getRGB(0, 0) & 0xFFFFFF, "unchanged pixels must show through");
    }

    @Test
    void delaysFollowTimestampsAndIdenticalFramesKeepTiming() throws Exception {
        // 3 identical frames, then a change: total display time of the first image must be 300ms
        List<ClipFrame> frames = List.of(solid(4, 4, 0, 0), solid(4, 4, 0, 100), solid(4, 4, 0, 200), solid(4, 4, 0xFFFFFF, 300));
        List<Integer> delays = new ArrayList<>();
        decode(GifEncoder.encode(frames), delays);
        int total = delays.stream().mapToInt(Integer::intValue).sum();
        assertEquals(40, total, "300ms + last frame (100ms typical) = 40cs, got " + delays);
    }

    @Test
    void delaysCarryRoundingError() {
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i < 31; i++) frames.add(solid(1, 1, 0, i * 33L)); // ~30 fps
        int[] d = GifEncoder.delays(frames);
        int sum = 0;
        for (int i = 0; i < 30; i++) sum += d[i];
        assertEquals(99, sum, 1, "990ms over 30 intervals should total ~99cs");
        for (int v : d) assertTrue(v >= GifEncoder.MIN_DELAY_CS);
    }

    @Test
    void noisyFramesDecodeAndExerciseLzwTableReset() throws Exception {
        // random noise fills the 4096-entry LZW table many times over
        List<ClipFrame> frames = List.of(noise(200, 120, 1, 0), noise(200, 120, 2, 100));
        List<BufferedImage> imgs = decode(GifEncoder.encode(frames), null);
        assertEquals(2, imgs.size());
        assertEquals(200, imgs.get(0).getWidth());
        assertEquals(120, imgs.get(0).getHeight());
    }

    @Test
    void quantisedColoursStayClose() throws Exception {
        ClipFrame f = noise(64, 64, 7, 0);
        BufferedImage img = decode(GifEncoder.encode(List.of(f)), null).get(0);
        long err = 0;
        for (int i = 0; i < f.getPixels().length; i++) {
            int want = ClipFrame.rgb888(f.getPixels()[i]);
            int got = img.getRGB(i % 64, i / 64);
            for (int s = 0; s <= 16; s += 8) err += Math.abs((want >> s & 0xFF) - (got >> s & 0xFF));
        }
        double mean = err / (3.0 * f.getPixels().length);
        // 32768 random colours into 255 boxes: ~ cube root spacing; mean error must stay modest
        assertTrue(mean < 20, "mean channel error " + mean);
    }

    @Test
    void framesWithOtherDimensionsAreSkipped() throws Exception {
        List<ClipFrame> frames = List.of(solid(10, 10, 0xFF0000, 0), solid(12, 10, 0x00FF00, 100), solid(10, 10, 0x0000FF, 200));
        List<BufferedImage> imgs = decode(GifEncoder.encode(frames), null);
        assertEquals(2, imgs.size());
        assertEquals(0x0000FF, imgs.get(1).getRGB(0, 0) & 0xFFFFFF);
    }

    @Test
    void emptyInputIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> GifEncoder.encode(List.of()));
    }

    @Test
    void rgb555RoundTripsExtremes() {
        assertEquals(0xFFFFFF, ClipFrame.rgb888(ClipFrame.rgb555(0xFFFFFF)));
        assertEquals(0x000000, ClipFrame.rgb888(ClipFrame.rgb555(0x000000)));
        assertEquals(0xFF0000, ClipFrame.rgb888(ClipFrame.rgb555(0xFF0000)));
    }

    @Test
    void sixtyFpsGifIsThinnedToKeepRealSpeed() {
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i <= 300; i++) frames.add(solid(1, 1, i % 2 == 0 ? 0xFF0000 : 0x0000FF, Math.round(i * 1000.0 / 60)));
        List<ClipFrame> thin = GifEncoder.thin(frames, 20);
        assertSame(frames.get(300), thin.get(thin.size() - 1), "trigger frame kept");
        int total = 0;
        for (int d : GifEncoder.delays(thin)) total += d;
        // 5 s of footage plays for ~5 s (the last frame's delay adds one more interval)
        assertEquals(500, total, 6);
    }
}
