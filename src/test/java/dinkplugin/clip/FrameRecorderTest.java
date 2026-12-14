package dinkplugin.clip;

import dinkplugin.DinkPluginConfig;
import net.runelite.api.Client;
import net.runelite.client.ui.DrawManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

class FrameRecorderTest {

    private final DinkPluginConfig config = Mockito.mock(DinkPluginConfig.class);
    private final DrawManager drawManager = Mockito.mock(DrawManager.class);
    private FrameRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new FrameRecorder(Mockito.mock(Client.class), drawManager, config);
        recorder.start();
    }

    @AfterEach
    void tearDown() {
        recorder.stop();
    }

    @Test
    void bufferIsBoundedByTimeAndCount() {
        for (int i = 0; i < 1000; i++) recorder.add(new ClipFrame(1, 1, new short[1], i * 10L));
        // 6 seconds kept at 10ms spacing would be 600 frames; the hard cap is MAX_FPS * 6s
        assertEquals(FrameRecorder.MAX_FPS * 6, recorder.size());
        for (int i = 0; i < 10; i++) recorder.add(new ClipFrame(1, 1, new short[1], 100_000L + i * 1000L));
        // the old frames are now far outside the 6s window
        assertEquals(7, recorder.size());
    }

    @Test
    void windowSelectsFourSecondsBeforeAndOneAfter() {
        for (int t = 0; t <= 6000; t += 100) recorder.add(new ClipFrame(1, 1, new short[1], t));
        long trigger = 5000;
        List<ClipFrame> clip = recorder.window(trigger - FrameRecorder.BEFORE_MS, trigger + FrameRecorder.AFTER_MS);
        assertEquals(1000, clip.get(0).getTimestamp());
        assertEquals(6000, clip.get(clip.size() - 1).getTimestamp());
        assertEquals(51, clip.size());
    }

    @Test
    void stopDropsTheBufferAndIgnoresLateFrames() {
        recorder.add(new ClipFrame(1, 1, new short[1], 0));
        recorder.stop();
        assertEquals(0, recorder.size());
        recorder.add(new ClipFrame(1, 1, new short[1], 1));
        assertEquals(0, recorder.size());
        Mockito.verify(drawManager).unregisterEveryFrameListener(Mockito.any());
    }

    @Test
    void captureReturnsNullWithoutFrames() throws Exception {
        assertNull(recorder.captureGif(8_000_000).get());
    }

    @Test
    void wantedNeedsNotifierImageAndClip() {
        assertFalse(recorder.wanted());
        when(config.notifyLoot()).thenReturn(true);
        when(config.lootSendImage()).thenReturn(true);
        assertFalse(recorder.wanted());
        when(config.lootSendClip()).thenReturn(true);
        assertTrue(recorder.wanted());
    }

    @Test
    void toFrameDownscalesAndMasksStretchedChat() {
        // 1000x600 stretched frame of a 500x300 game; chat widget at game (0,200) 250x100
        BufferedImage img = new BufferedImage(1000, 600, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 1000, 600);
        g.dispose();

        ClipFrame f = FrameRecorder.toFrame(img, List.of(new Rectangle(0, 200, 250, 100)), new Dimension(500, 300), 500, 0);
        assertEquals(500, f.getWidth());
        assertEquals(300, f.getHeight());
        // chat area in frame coords: (0,200)-(250,300) -> black
        assertEquals(0, ClipFrame.rgb888(f.getPixels()[250 * 500 + 100]));
        // outside the chat -> white
        assertEquals(0xFFFFFF, ClipFrame.rgb888(f.getPixels()[100 * 500 + 400]));
    }
    @Test
    void effectiveWidthKeepsTheFullWindowInsideTheBudget() {
        Dimension hd = new Dimension(1920, 1080);
        assertEquals(560, FrameRecorder.effectiveMaxWidth(560, 10, hd));
        for (int fps = 5; fps <= FrameRecorder.MAX_FPS; fps++) {
            int w = FrameRecorder.effectiveMaxWidth(1280, fps, hd);
            int h = (int) Math.ceil(w * 1080.0 / 1920);
            long windowBytes = (long) FrameRecorder.BYTES_PER_PIXEL * w * h * (fps * 6 + 1);
            assertTrue(windowBytes <= FrameRecorder.DEFAULT_BUFFER_BYTES, fps + " fps: " + w + "px");
        }
        assertEquals(699, FrameRecorder.effectiveMaxWidth(1280, 20, hd), 6);
        assertEquals(572, FrameRecorder.effectiveMaxWidth(1280, 30, hd), 6);
        assertEquals(160, FrameRecorder.effectiveMaxWidth(10, 20, hd));
    }

    @Test
    void maxSettingsStillKeepFourSecondsBeforeTheTrigger() {
        Dimension hd = new Dimension(1920, 1080);
        int w = FrameRecorder.effectiveMaxWidth(1280, 30, hd), h = w * 1080 / 1920;
        for (int t = 0; t <= 6000; t += 33) recorder.add(new ClipFrame(w, h, new short[w * h], t));
        List<ClipFrame> clip = recorder.window(5000 - FrameRecorder.BEFORE_MS, 5000 + FrameRecorder.AFTER_MS);
        assertTrue(clip.get(0).getTimestamp() <= 1033, "history before the trigger was evicted: " + clip.get(0).getTimestamp());
    }
    @Test
    void splitPmMaskCoversOnlyTheTextLinesNotTheWholeLayer() {
        net.runelite.api.widgets.Widget layer = Mockito.mock(net.runelite.api.widgets.Widget.class);
        when(layer.getBounds()).thenReturn(new Rectangle(0, 0, 500, 300)); // invisible layer over the game view
        net.runelite.api.widgets.Widget line = Mockito.mock(net.runelite.api.widgets.Widget.class);
        when(line.getText()).thenReturn("From Friend: hi");
        when(line.getBounds()).thenReturn(new Rectangle(5, 280, 120, 14));
        net.runelite.api.widgets.Widget empty = Mockito.mock(net.runelite.api.widgets.Widget.class);
        when(empty.getText()).thenReturn("");
        when(empty.getBounds()).thenReturn(new Rectangle(5, 266, 120, 14));
        net.runelite.api.widgets.Widget hidden = Mockito.mock(net.runelite.api.widgets.Widget.class);
        when(hidden.isHidden()).thenReturn(true);
        when(hidden.getText()).thenReturn("To Friend: secret");
        when(layer.getDynamicChildren()).thenReturn(new net.runelite.api.widgets.Widget[] {line, empty, hidden});

        List<Rectangle> masks = new java.util.ArrayList<>();
        FrameRecorder.addTextBounds(masks, layer, 0);
        assertEquals(List.of(new Rectangle(5, 280, 120, 14)), masks);
    }
    /** Simulates a 50 fps client for 10 s and counts captures: the rate must match the setting. */
    private static int capturesIn10s(int clipFps, long gameFrameMicros) {
        long interval = 1_000_000L / clipFps, deadline = 0;
        int captures = 0;
        for (long now = 0; now < 10_000_000L; now += gameFrameMicros) {
            if (now < deadline) continue;
            deadline = FrameRecorder.nextDeadline(deadline, now, interval);
            captures++;
        }
        return captures;
    }

    @Test
    void captureRateMatchesTheSettingOnA50FpsClient() {
        for (int fps : new int[] {5, 10, 15, 20, 25, 30}) {
            assertEquals(fps * 10, capturesIn10s(fps, 20_000), 2, fps + " fps");
        }
        // uneven game frame times (e.g. 48 fps) still average out
        assertEquals(300, capturesIn10s(30, 20_833), 3);
    }

    @Test
    void scheduleResyncsAfterAPauseInsteadOfBursting() {
        long interval = 33_333;
        // a 2 s pause (region load): the next deadline is one interval from now, not a backlog
        assertEquals(2_000_000 + interval, FrameRecorder.nextDeadline(0, 2_000_000, interval));
        // normal case: one interval after the previous deadline, even if this frame was late
        assertEquals(66_666, FrameRecorder.nextDeadline(33_333, 40_000, interval));
    }

    @Test
    void sixtyFpsCapturesEveryFrameOfAnUnlocked60FpsClient() {
        assertEquals(600, capturesIn10s(60, 16_667), 2);
        // a 50 fps client can't give more than 50 a second
        assertEquals(500, capturesIn10s(60, 20_000), 2);
    }

    @Test
    void clipMemorySettingScalesTheWidthBudget() {
        assertEquals(FrameRecorder.DEFAULT_BUFFER_BYTES, FrameRecorder.budgetBytes(0), "unset = default");
        assertEquals(512L << 20, FrameRecorder.budgetBytes(512));
        assertEquals(1024L << 20, FrameRecorder.budgetBytes(5000));
        Dimension hd = new Dimension(1920, 1080);
        assertEquals(406, FrameRecorder.effectiveMaxWidth(1280, 60, hd), 6);
        int w = FrameRecorder.effectiveMaxWidth(1280, 60, hd, FrameRecorder.budgetBytes(512));
        assertEquals(937, w, 6);
        long windowBytes = (long) FrameRecorder.BYTES_PER_PIXEL * w * (int) Math.ceil(w * 1080.0 / 1920) * (60 * 6 + 1);
        assertTrue(windowBytes <= FrameRecorder.budgetBytes(512));
    }
}
