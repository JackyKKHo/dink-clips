package dinkplugin.clip;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Runs the real ffmpeg when one is installed; skipped otherwise. */
class Mp4EncoderTest {

    private static File ffmpeg;

    @BeforeAll
    static void find() {
        ffmpeg = Mp4Encoder.locate(null);
    }

    static List<ClipFrame> moving(int w, int h, int n, long stepMs) {
        List<ClipFrame> frames = new ArrayList<>();
        Random r = new Random(3);
        byte[] base = new byte[w * h * 3];
        r.nextBytes(base);
        for (int i = 0; i < n; i++) {
            byte[] rgb = base.clone();
            for (int y = 10; y < 40; y++) for (int x = 0; x < 30; x++) {
                int p = (y * w + (x + i * 3) % w) * 3;
                rgb[p] = (byte) 255; rgb[p + 1] = 0; rgb[p + 2] = 0;
            }
            frames.add(ClipFrame.ofRgb(w, h, rgb, i * stepMs));
        }
        return frames;
    }

    private static boolean isMp4(byte[] b) {
        return b.length > 12 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p';
    }

    @Test
    void encodesAPlayableMp4UnderTheLimit() {
        Assumptions.assumeTrue(ffmpeg != null, "ffmpeg not installed");
        byte[] mp4 = Mp4Encoder.encode(ffmpeg, moving(321, 181, 30, 33), 8_000_000); // odd sizes need padding
        assertNotNull(mp4);
        assertTrue(isMp4(mp4));
        assertTrue(mp4.length < 8_000_000);
        // +faststart: the moov atom comes before the media data so playback starts immediately
        String head = new String(mp4, 0, Math.min(mp4.length, 4096), java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(head.indexOf("moov") >= 0 && head.indexOf("moov") < head.indexOf("mdat"), "moov must precede mdat");
    }

    @Test
    void shrinksOrGivesUpWhenTheLimitIsTiny() {
        Assumptions.assumeTrue(ffmpeg != null, "ffmpeg not installed");
        assertNull(Mp4Encoder.encode(ffmpeg, moving(320, 180, 30, 33), 200));
    }

    @Test
    void brokenFfmpegReturnsNullInsteadOfThrowing() {
        File notFfmpeg = new File(System.getProperty("java.home"), "bin/java" + (File.separatorChar == '\\' ? ".exe" : ""));
        assertNull(Mp4Encoder.encode(notFfmpeg, moving(64, 64, 5, 100), 8_000_000));
    }

    @Test
    void locateRejectsAMissingConfiguredPath() {
        assertNull(Mp4Encoder.locate("C:/definitely/not/here/ffmpeg.exe"));
    }

    @Test
    void averageFpsComesFromTimestamps() {
        assertEquals(30.0, Mp4Encoder.averageFps(moving(64, 48, 31, 33)), 0.5);
        assertEquals(10.0, Mp4Encoder.averageFps(moving(64, 48, 11, 100)), 0.01);
    }

    @Test
    void rgbFramesConvertConsistentlyToGifPixels() {
        byte[] rgb = {(byte) 255, 0, 0, 0, (byte) 255, 0};
        ClipFrame f = ClipFrame.ofRgb(2, 1, rgb, 0);
        assertEquals(ClipFrame.rgb555(0xFF0000), f.getPixels()[0]);
        assertEquals(ClipFrame.rgb555(0x00FF00), f.getPixels()[1]);
        assertArrayEquals(rgb, f.getRgb());
        assertEquals(6, f.bytes());
    }
    @Test
    void loadingGapIsHeldNotSpedUp() {
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i < 10; i++) frames.add(ClipFrame.ofRgb(2, 2, new byte[12], i * 100L));          // 0..900
        for (int i = 0; i < 10; i++) frames.add(ClipFrame.ofRgb(2, 2, new byte[12], 2900 + i * 100L));   // 2 s gap
        long interval = Mp4Encoder.medianInterval(frames);
        assertEquals(100, interval);
        List<ClipFrame> out = Mp4Encoder.resample(frames, interval);
        assertEquals(39, out.size(), "3.8 s at 10 fps = 39 frames, real duration kept");
        for (int i = 10; i < 29; i++) assertSame(frames.get(9), out.get(i), "gap holds the last frame before it");
        assertSame(frames.get(19), out.get(38));
    }

    @Test
    void getPixelsDoesNotCacheOnBufferedFrames() {
        ClipFrame f = ClipFrame.ofRgb(2, 1, new byte[6], 0);
        assertNotSame(f.getPixels(), f.getPixels());
        assertEquals(6, f.bytes());
        ClipFrame g = f.to15Bit();
        assertSame(g, g.to15Bit());
    }

    @Test
    void sixtyFpsTimestampsGiveA60FpsGrid() {
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i <= 300; i++) frames.add(ClipFrame.ofRgb(2, 2, new byte[12], Math.round(i * 1000.0 / 60))); // 16/17 ms
        double interval = Mp4Encoder.frameInterval(frames);
        assertEquals(1000.0 / 60, interval, 0.05);
        assertEquals(301, Mp4Encoder.resample(frames, interval).size(), "no frames dropped or doubled");
    }

    @Test
    void soundTrackIsMuxedForTheVideosTimeRange() {
        java.io.File ffmpeg = Mp4Encoder.locate(null);
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null, "ffmpeg not installed");
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i <= 30; i++) frames.add(ClipFrame.ofRgb(64, 48, new byte[64 * 48 * 3], 10_000 + i * 100L));
        long[] asked = new long[2];
        byte[] mp4 = Mp4Encoder.encode(ffmpeg, frames, 8_000_000, (from, duration) -> {
            asked[0] = from;
            asked[1] = duration;
            byte[] pcm = new byte[(int) (duration * 192)];
            for (int i = 0; i + 1 < pcm.length; i += 2) {
                short v = (short) (8000 * Math.sin(i / 4 * 2 * Math.PI * 440 / 48000.0));
                pcm[i] = (byte) v;
                pcm[i + 1] = (byte) (v >> 8);
            }
            return pcm;
        });
        assertNotNull(mp4);
        assertEquals(10_000, asked[0], "audio starts at the first frame");
        assertEquals(3_100, asked[1], "and lasts as long as the video (31 frames at 10 fps)");
        String head = new String(mp4, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(head.contains("mp4a"), "AAC track present");
        assertTrue(head.contains("avc1"), "H.264 track present");
    }

    @Test
    void noSoundAvailableMeansAVideoOnlyClip() {
        java.io.File ffmpeg = Mp4Encoder.locate(null);
        org.junit.jupiter.api.Assumptions.assumeTrue(ffmpeg != null, "ffmpeg not installed");
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i <= 10; i++) frames.add(ClipFrame.ofRgb(64, 48, new byte[64 * 48 * 3], i * 100L));
        byte[] mp4 = Mp4Encoder.encode(ffmpeg, frames, 8_000_000, (from, duration) -> null);
        assertNotNull(mp4);
        assertFalse(new String(mp4, java.nio.charset.StandardCharsets.ISO_8859_1).contains("mp4a"));
    }
}
