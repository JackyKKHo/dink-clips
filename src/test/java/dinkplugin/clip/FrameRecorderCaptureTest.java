package dinkplugin.clip;

import dinkplugin.DinkPluginConfig;
import dinkplugin.domain.ChatPrivacyMode;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.DrawManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link FrameRecorder#onEveryFrame()} gating, the size/memory caps of the buffer, and masking applied on the
 * real capture path. onEveryFrame is throttled on the real monotonic clock, so a few short (≤ 1.1 s) sleeps
 * are unavoidable; everything else is driven directly.
 */
class FrameRecorderCaptureTest {

    private final DinkPluginConfig config = mock(DinkPluginConfig.class);
    private final DrawManager drawManager = mock(DrawManager.class);
    private final Client client = mock(Client.class);
    private final List<Consumer<Image>> requests = new ArrayList<>();
    private FrameRecorder recorder;

    @BeforeEach
    void setUp() {
        when(config.notifyLoot()).thenReturn(true);
        when(config.lootSendImage()).thenReturn(true);
        when(config.lootSendClip()).thenReturn(true);
        when(config.clipFps()).thenReturn(20); // 50 ms throttle
        when(config.clipMaxWidth()).thenReturn(560);
        when(config.chatPrivacy()).thenReturn(ChatPrivacyMode.HIDE_NONE);
        when(client.getGameState()).thenReturn(GameState.LOGGED_IN);
        when(client.getRealDimensions()).thenReturn(new Dimension(765, 503));
        doAnswer(inv -> {
            synchronized (requests) {
                requests.add(inv.getArgument(0));
            }
            return null;
        }).when(drawManager).requestNextFrameListener(any());
        recorder = new FrameRecorder(client, drawManager, config);
        recorder.start();
    }

    @AfterEach
    void tearDown() {
        recorder.stop();
    }

    private int requestCount() {
        synchronized (requests) {
            return requests.size();
        }
    }

    private Consumer<Image> request(int i) {
        synchronized (requests) {
            return requests.get(i);
        }
    }

    /** waits out the fps throttle, then runs one client frame */
    private void tick() throws InterruptedException {
        Thread.sleep(60);
        recorder.onEveryFrame();
    }

    private void awaitSize(int n) throws InterruptedException {
        long end = System.nanoTime() + 5_000_000_000L;
        while (recorder.size() < n && System.nanoTime() < end) Thread.sleep(5);
        assertEquals(n, recorder.size());
    }

    private static BufferedImage white(int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.dispose();
        return img;
    }

    private static ClipFrame sized(int w, int h, long t) {
        return new ClipFrame(w, h, new short[w * h], t);
    }

    // ------------------------------------------------------------------ gating

    @Test
    void capturesWhileLoggedInAndWanted() throws Exception {
        tick();
        assertEquals(1, requestCount());
        request(0).accept(white(765, 503));
        awaitSize(1);
    }

    @Test
    void nothingRequestedWhenNoClipNotifierIsOn() throws Exception {
        when(config.lootSendClip()).thenReturn(false);
        recorder.add(sized(2, 2, FrameRecorder.now()));
        tick();
        assertEquals(0, requestCount());
        assertEquals(0, recorder.size(), "turning clips off must drop the buffer");
    }

    @Test
    void throttledToClipFps() throws Exception {
        tick();
        for (int i = 0; i < 20; i++) recorder.onEveryFrame(); // same instant: all throttled
        assertEquals(1, requestCount());
    }

    @Test
    void bankPinClearsAndSkips() throws Exception {
        recorder.add(sized(2, 2, FrameRecorder.now()));
        Widget pin = mock(Widget.class);
        when(pin.isHidden()).thenReturn(false);
        when(client.getWidget(InterfaceID.BankpinKeypad.UNIVERSE)).thenReturn(pin);
        tick();
        assertEquals(0, requestCount(), "no frame may be requested while the PIN keypad is open");
        assertEquals(0, recorder.size(), "frames leading up to the PIN must be dropped");
    }

    private void showPin(boolean visible) {
        Widget pin = mock(Widget.class);
        when(pin.isHidden()).thenReturn(!visible);
        when(client.getWidget(InterfaceID.BankpinKeypad.UNIVERSE)).thenReturn(pin);
    }

    @Test
    void frameRequestedBeforeThePinIsDroppedWhenDeliveredDuringIt() throws Exception {
        tick();
        showPin(true);
        request(0).accept(white(765, 503));
        Thread.sleep(200);
        assertEquals(0, recorder.size());
    }

    @Test
    void frameRequestedBeforeThePinIsDroppedWhenDeliveredAfterIt() throws Exception {
        tick();
        showPin(true);
        recorder.onEveryFrame(); // still throttled, but the PIN check must run anyway
        showPin(false);
        request(0).accept(white(765, 503));
        Thread.sleep(200);
        assertEquals(0, recorder.size(), "a frame from before the PIN must not come back");
    }

    @Test
    void logoutClearsWithoutWaitingForTheThrottle() throws Exception {
        tick();
        request(0).accept(white(765, 503));
        awaitSize(1);
        when(client.getGameState()).thenReturn(GameState.HOPPING);
        recorder.onEveryFrame();
        assertEquals(0, recorder.size());
    }

    @Test
    void callbackFromBeforeARestartIsIgnored() throws Exception {
        tick();
        recorder.stop();
        recorder.start();
        request(0).accept(white(765, 503));
        Thread.sleep(200);
        assertEquals(0, recorder.size());
        tick();
        tick();
        tick();
        assertEquals(3, requestCount(), "the old callback must not free a slot in the new session");
    }

    @Test
    void pendingClipsAreBounded() {
        for (int i = 0; i < FrameRecorder.MAX_PENDING_CLIPS; i++) {
            assertTrue(recorder.canCapture());
            recorder.captureGif(8_000_000);
        }
        assertFalse(recorder.canCapture());
        recorder.stop();
        assertFalse(recorder.canCapture());
    }

    @Test
    void loadingPausesButKeepsHistory() throws Exception {
        recorder.add(sized(2, 2, FrameRecorder.now()));
        when(client.getGameState()).thenReturn(GameState.LOADING);
        tick();
        assertEquals(0, requestCount());
        assertEquals(1, recorder.size());
    }

    @Test
    void logoutClears() throws Exception {
        recorder.add(sized(2, 2, FrameRecorder.now()));
        when(client.getGameState()).thenReturn(GameState.LOGIN_SCREEN);
        tick();
        assertEquals(0, requestCount());
        assertEquals(0, recorder.size());
    }

    @Test
    void atMostTwoInFlightAndStaleRequestsAreForgotten() throws Exception {
        // DrawManager never calls back (e.g. failed GPU readback)
        tick();
        tick();
        assertEquals(2, requestCount());
        tick();
        tick();
        assertEquals(2, requestCount(), "a third request must wait while two are in flight");
        Thread.sleep(1_050);
        recorder.onEveryFrame();
        assertEquals(3, requestCount(), "after 1 s the lost callbacks must be forgotten");
    }

    @Test
    void callbackAfterStopIsIgnored() throws Exception {
        tick();
        recorder.stop();
        assertDoesNotThrow(() -> request(0).accept(white(765, 503)));
        assertEquals(0, recorder.size());
    }

    @Test
    void chatMaskAppliedOnTheCapturePath() throws Exception {
        when(config.chatPrivacy()).thenReturn(ChatPrivacyMode.HIDE_ALL);
        Widget chat = mock(Widget.class);
        when(chat.isHidden()).thenReturn(false);
        when(chat.getBounds()).thenReturn(new Rectangle(7, 345, 506, 130));
        when(client.getWidget(InterfaceID.Chatbox.CHATAREA)).thenReturn(chat);
        // stretched 1.5x
        when(client.getRealDimensions()).thenReturn(new Dimension(765, 503));
        tick();
        request(0).accept(white(1148, 755));
        awaitSize(1);
        ClipFrame f = recorder.window(Long.MIN_VALUE, Long.MAX_VALUE).get(0);
        assertEquals(560, f.getWidth());
        double s = 560.0 / 765;
        int cx = (int) ((7 + 253) * s), cy = (int) ((345 + 65) * s * ((double) f.getHeight() / 503) / s);
        assertEquals(0, ClipFrame.rgb888(f.getPixels()[cy * f.getWidth() + cx]), "chat centre must be black");
        assertEquals(0xFFFFFF, ClipFrame.rgb888(f.getPixels()[20 * f.getWidth() + 20]), "game area must be untouched");
    }

    @Test
    void hiddenChatWidgetIsNotMasked() throws Exception {
        when(config.chatPrivacy()).thenReturn(ChatPrivacyMode.HIDE_ALL);
        Widget chat = mock(Widget.class);
        when(chat.isHidden()).thenReturn(true);
        when(chat.getBounds()).thenReturn(new Rectangle(0, 0, 765, 503));
        when(client.getWidget(InterfaceID.Chatbox.CHATAREA)).thenReturn(chat);
        tick();
        request(0).accept(white(765, 503));
        awaitSize(1);
        for (short p : recorder.window(Long.MIN_VALUE, Long.MAX_VALUE).get(0).getPixels()) assertEquals(0xFFFFFF, ClipFrame.rgb888(p));
    }

    // ------------------------------------------------------------------ buffer caps

    @Test
    void frameSizeChangeDropsOlderFrames() {
        long t = FrameRecorder.now();
        for (int i = 0; i < 5; i++) recorder.add(sized(10, 6, t + i * 100));
        recorder.add(sized(12, 6, t + 500));
        assertEquals(1, recorder.size());
        List<ClipFrame> all = recorder.window(Long.MIN_VALUE, Long.MAX_VALUE);
        assertEquals(12, all.get(0).getWidth());
    }

    @Test
    void memoryCapHoldsAtMaxSettings() {
        // 1280x720 at 20 fps: 1.8 MB a frame, the 120-frame cap alone would allow 221 MB
        long t = FrameRecorder.now();
        for (int i = 0; i < 150; i++) {
            recorder.add(sized(1280, 720, t + i * 50L));
            assertTrue(recorder.bufferBytes() <= FrameRecorder.MAX_BUFFER_BYTES, "bytes " + recorder.bufferBytes());
        }
        assertEquals(recorder.size() * 2L * 1280 * 720, recorder.bufferBytes(), "byte accounting drifted");
        assertTrue(recorder.size() >= 2, "a clip needs at least 2 frames even at max settings");
    }

    @Test
    void byteAccountingSurvivesEvictionAndClear() {
        long t = FrameRecorder.now();
        for (int i = 0; i < 300; i++) recorder.add(sized(16 + (i / 100), 9, t + i * 40L)); // two size changes
        assertEquals(recorder.size() * 2L * recorder.window(Long.MIN_VALUE, Long.MAX_VALUE).get(0).getPixels().length, recorder.bufferBytes());
        recorder.stop();
        assertEquals(0, recorder.bufferBytes());
    }

    @Test
    void singleFrameLargerThanBudgetIsKeptAlone() {
        // a (hypothetical) frame over the budget must not loop forever or empty the buffer
        recorder.add(sized(2, 2, FrameRecorder.now()));
        int px = (int) (FrameRecorder.MAX_BUFFER_BYTES / 2) + 1;
        recorder.add(new ClipFrame(px, 1, new short[px], FrameRecorder.now()));
        assertEquals(1, recorder.size());
    }
}
