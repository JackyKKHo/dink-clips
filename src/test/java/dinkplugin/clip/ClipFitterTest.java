package dinkplugin.clip;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ClipFitterTest {

    private static List<ClipFrame> noiseClip(int w, int h, int n) {
        List<ClipFrame> frames = new ArrayList<>();
        for (int i = 0; i < n; i++) frames.add(GifEncoderTest.noise(w, h, i, i * 100L));
        return frames;
    }

    @Test
    void returnsOriginalWhenItFits() {
        List<ClipFrame> frames = noiseClip(40, 30, 5);
        byte[] direct = GifEncoder.encode(frames);
        assertArrayEquals(direct, ClipFitter.fit(frames, direct.length));
    }

    @Test
    void shrinksUntilUnderLimit() {
        List<ClipFrame> frames = noiseClip(120, 80, 20);
        int full = GifEncoder.encode(frames).length;
        int limit = full / 3;
        byte[] gif = ClipFitter.fit(frames, limit);
        assertNotNull(gif);
        assertTrue(gif.length <= limit);
    }

    @Test
    void givesUpWhenImpossible() {
        assertNull(ClipFitter.fit(noiseClip(60, 40, 10), 100));
    }

    @Test
    void decimateKeepsLastFrame() {
        List<ClipFrame> frames = noiseClip(2, 2, 6);
        List<ClipFrame> half = ClipFitter.decimate(frames, 2);
        assertEquals(List.of(frames.get(0), frames.get(2), frames.get(4), frames.get(5)), half);
    }

    @Test
    void scaleUsesNearestNeighbour() {
        short[] px = {1, 2, 3, 4};
        ClipFrame f = new ClipFrame(2, 2, px, 0);
        ClipFrame s = ClipFitter.scale(List.of(f), 0.5).get(0);
        assertEquals(1, s.getWidth());
        assertEquals(1, s.getPixels()[0]);
    }
}
