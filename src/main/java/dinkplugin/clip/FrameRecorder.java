package dinkplugin.clip;

import dinkplugin.DinkPluginConfig;
import dinkplugin.domain.ChatPrivacyMode;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.util.ImageUtil;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps the last few seconds of the game as small frames in memory, so a clip can include
 * what happened <i>before</i> a notification fired.
 * <p>
 * Threading: {@link #onEveryFrame()} runs on the client thread and only reads widget bounds and
 * requests a frame. Downscaling and privacy masking happen on a private worker thread; GIF encoding
 * happens on a separate encoder thread so a long encode never stalls capture.
 * <p>
 * Nothing is written to disk. The buffer is dropped when recording stops, on logout, and while the
 * bank PIN keypad is open.
 */
@Slf4j
@Singleton
public class FrameRecorder {

    public static final long BEFORE_MS = 4_000;
    public static final long AFTER_MS = 1_000;
    /** frames that are still queued for downscaling; above this, new frames are skipped */
    private static final int MAX_IN_FLIGHT = 2;

    private final Client client;
    private final DrawManager drawManager;
    private final DinkPluginConfig config;

    private final Deque<ClipFrame> buffer = new ArrayDeque<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final Runnable everyFrame = this::onEveryFrame;

    private ScheduledExecutorService worker;
    private ExecutorService encoder;
    private volatile boolean running;
    private long nextCaptureAt;

    @Inject
    public FrameRecorder(Client client, DrawManager drawManager, DinkPluginConfig config) {
        this.client = client;
        this.drawManager = drawManager;
        this.config = config;
    }

    /** Called from plugin start-up. Recording itself only happens while {@link #wanted()} is true. */
    public synchronized void start() {
        if (running) return;
        worker = Executors.newSingleThreadScheduledExecutor(daemon("dink-clip-capture"));
        encoder = Executors.newSingleThreadExecutor(daemon("dink-clip-encode"));
        running = true;
        drawManager.registerEveryFrameListener(everyFrame);
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        drawManager.unregisterEveryFrameListener(everyFrame);
        worker.shutdownNow();
        encoder.shutdownNow();
        clear();
    }

    /** @return whether any notifier currently asks for clips (so recording costs nothing otherwise) */
    public boolean wanted() {
        return config.notifyLoot() && config.lootSendImage() && config.lootSendClip()
            || config.notifyPet() && config.petSendImage() && config.petSendClip()
            || config.notifyCollectionLog() && config.collectionSendImage() && config.collectionSendClip()
            || config.notifyDeath() && config.deathSendImage() && config.deathSendClip();
    }

    @VisibleForTesting
    void onEveryFrame() {
        if (!running) return;
        long now = now();
        if (now < nextCaptureAt) return;
        nextCaptureAt = now + 1000L / Math.max(1, Math.min(config.clipFps(), 20));

        if (client.getGameState() != GameState.LOGGED_IN || !wanted()) {
            clear();
            return;
        }
        if (isVisible(InterfaceID.BankpinKeypad.UNIVERSE)) {
            // never keep any frame of the PIN screen, nor what led up to it
            clear();
            return;
        }
        if (inFlight.get() >= MAX_IN_FLIGHT) return; // worker is behind: skip rather than queue memory

        List<Rectangle> masks = privacyMasks();
        Dimension game = client.getRealDimensions();
        int maxWidth = Math.max(160, config.clipMaxWidth());
        inFlight.incrementAndGet();
        drawManager.requestNextFrameListener(image -> {
            ScheduledExecutorService w = worker;
            if (w == null || w.isShutdown()) {
                inFlight.decrementAndGet();
                return;
            }
            try {
                w.execute(() -> {
                    try {
                        add(toFrame(image, masks, game, maxWidth, now));
                    } catch (Exception e) {
                        log.debug("Failed to process clip frame", e);
                    } finally {
                        inFlight.decrementAndGet();
                    }
                });
            } catch (Exception e) {
                inFlight.decrementAndGet();
            }
        });
    }

    /**
     * Collects the clip around "now": {@link #BEFORE_MS} of history plus {@link #AFTER_MS} still to come.
     *
     * @return GIF bytes that fit in {@code maxBytes}, or {@code null} (never exceptional) when no clip could be made
     */
    public CompletableFuture<byte[]> captureGif(int maxBytes) {
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        ScheduledExecutorService w = worker;
        if (!running || w == null || w.isShutdown()) {
            result.complete(null);
            return result;
        }
        long trigger = now();
        try {
            // wait for the "after" frames, plus slack for frames still being downscaled
            w.schedule(() -> {
                List<ClipFrame> frames = window(trigger - BEFORE_MS, trigger + AFTER_MS);
                if (frames.size() < 2) {
                    result.complete(null);
                    return;
                }
                encoder.execute(() -> {
                    try {
                        result.complete(ClipFitter.fit(frames, maxBytes));
                    } catch (Throwable e) {
                        log.warn("Failed to encode clip", e);
                        result.complete(null);
                    }
                });
            }, AFTER_MS + 150, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            result.complete(null);
        }
        return result;
    }

    @VisibleForTesting
    synchronized void add(ClipFrame frame) {
        if (!running) return;
        buffer.addLast(frame);
        long keepFrom = frame.getTimestamp() - (BEFORE_MS + AFTER_MS + 1_000);
        while (!buffer.isEmpty() && buffer.peekFirst().getTimestamp() < keepFrom) buffer.pollFirst();
        // hard cap regardless of timestamps, so memory is bounded even with a broken clock
        int cap = 20 * (int) ((BEFORE_MS + AFTER_MS + 1_000) / 1000);
        while (buffer.size() > cap) buffer.pollFirst();
    }

    @VisibleForTesting
    synchronized List<ClipFrame> window(long from, long to) {
        List<ClipFrame> out = new ArrayList<>();
        for (ClipFrame f : buffer) {
            if (f.getTimestamp() >= from && f.getTimestamp() <= to) out.add(f);
        }
        return out;
    }

    @VisibleForTesting
    synchronized int size() {
        return buffer.size();
    }

    private synchronized void clear() {
        buffer.clear();
    }

    private boolean isVisible(int componentId) {
        Widget w = client.getWidget(componentId);
        return w != null && !w.isHidden();
    }

    /** Areas to black out, in game (widget) coordinates, mirroring Dink's "Hide Chat in Images" setting. */
    private List<Rectangle> privacyMasks() {
        List<Rectangle> masks = new ArrayList<>(2);
        ChatPrivacyMode mode = config.chatPrivacy();
        if (mode == ChatPrivacyMode.HIDE_ALL) addBounds(masks, InterfaceID.Chatbox.CHATAREA);
        if (mode != ChatPrivacyMode.HIDE_NONE) addBounds(masks, InterfaceID.PmChat.CONTAINER);
        return masks;
    }

    private void addBounds(List<Rectangle> masks, int componentId) {
        Widget w = client.getWidget(componentId);
        if (w != null && !w.isHidden()) {
            Rectangle r = w.getBounds();
            if (r != null && r.width > 0 && r.height > 0) masks.add(r);
        }
    }

    /** Downscale to {@code maxWidth}, black out privacy masks, convert to 15-bit RGB. */
    @VisibleForTesting
    static ClipFrame toFrame(Image image, List<Rectangle> masks, @Nullable Dimension game, int maxWidth, long timestamp) {
        BufferedImage src = ImageUtil.bufferedImageFromImage(image);
        int sw = src.getWidth(), sh = src.getHeight();
        double scale = Math.min(1.0, (double) maxWidth / sw);
        int w = Math.max(1, (int) Math.round(sw * scale)), h = Math.max(1, (int) Math.round(sh * scale));

        BufferedImage dst = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(src, 0, 0, w, h, null);
            if (!masks.isEmpty()) {
                // widget bounds are in game pixels; the frame may be stretched, then we scaled it
                double gx = game != null && game.width > 0 ? (double) sw / game.width : 1.0;
                double gy = game != null && game.height > 0 ? (double) sh / game.height : 1.0;
                g.setColor(java.awt.Color.BLACK);
                for (Rectangle r : masks) {
                    int x = (int) Math.floor(r.x * gx * scale) - 1, y = (int) Math.floor(r.y * gy * scale) - 1;
                    int rw = (int) Math.ceil(r.width * gx * scale) + 2, rh = (int) Math.ceil(r.height * gy * scale) + 2;
                    g.fillRect(x, y, rw, rh);
                }
            }
        } finally {
            g.dispose();
        }

        int[] rgb = dst.getRGB(0, 0, w, h, null, 0, w);
        short[] px = new short[rgb.length];
        for (int i = 0; i < rgb.length; i++) px[i] = ClipFrame.rgb555(rgb[i]);
        return new ClipFrame(w, h, px, timestamp);
    }

    static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        };
    }
}
