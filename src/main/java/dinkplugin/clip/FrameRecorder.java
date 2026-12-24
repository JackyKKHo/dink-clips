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
    /** a frame request older than this never got its callback (e.g. failed GPU readback): forget it */
    private static final long IN_FLIGHT_STALE_MS = 1_000;
    /** memory budget for buffered frames (15-bit pixels, 2 bytes each) */
    static final long MAX_BUFFER_BYTES = 64L * 1024 * 1024;
    /** clips being made at once; each holds a full-size fallback screenshot, so more use the plain screenshot path */
    static final int MAX_PENDING_CLIPS = 3;
    /** highest supported capture rate (the game itself renders at 50 fps) */
    public static final int MAX_FPS = 30;

    private final Client client;
    private final DrawManager drawManager;
    private final DinkPluginConfig config;

    private final Deque<ClipFrame> buffer = new ArrayDeque<>();
    /** counters of the current start()..stop() run; replaced on start so an old worker can't touch the new ones */
    private volatile Session session = new Session();
    /** bumped whenever recorded frames are discarded, so frames still being processed are discarded too */
    private int epoch;
    private final java.util.Set<CompletableFuture<byte[]>> pending = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private long bufferBytes;
    private volatile long lastRequestAt;
    private final Runnable everyFrame = this::onEveryFrame;

    private ScheduledExecutorService worker;
    private ExecutorService encoder;
    private volatile boolean running;
    /** next capture deadline, in microseconds of {@link System#nanoTime()} */
    private long nextCaptureAtMicros;

    @Inject
    public FrameRecorder(Client client, DrawManager drawManager, DinkPluginConfig config) {
        this.client = client;
        this.drawManager = drawManager;
        this.config = config;
    }

    /** Called from plugin start-up. Recording itself only happens while {@link #wanted()} is true. */
    public synchronized void start() {
        if (running) return;
        session = new Session();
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
        discard();
        // never leave a notification waiting forever: callers fall back to a screenshot on null
        for (CompletableFuture<byte[]> f : pending) f.complete(null);
        pending.clear();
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
        // checked on every frame, not just when a capture is due, so nothing sensitive lingers in the buffer
        if (hasFrames() && isPrivate()) discard();
        long nowMicros = System.nanoTime() / 1_000L;
        if (nowMicros < nextCaptureAtMicros) return;
        int fps = Math.max(1, Math.min(config.clipFps(), MAX_FPS));
        nextCaptureAtMicros = nextDeadline(nextCaptureAtMicros, nowMicros, 1_000_000L / fps);
        long now = nowMicros / 1_000L;

        GameState state = client.getGameState();
        if (state == GameState.LOADING) return; // region load / teleport: pause, keep history
        if (state != GameState.LOGGED_IN || !wanted() || isPrivate()) {
            discard();
            return;
        }
        Session s = session;
        if (s.inFlight.get() + s.queued.get() >= MAX_IN_FLIGHT) {
            // a slow worker is never written off (that would let full-size images pile up);
            // only requests whose DrawManager callback never came (failed readback) are, after 1 s
            if (s.queued.get() > 0 || now - lastRequestAt < IN_FLIGHT_STALE_MS) return;
            s.generation.incrementAndGet();
            s.inFlight.set(0);
        }

        List<Rectangle> masks = privacyMasks();
        Dimension game = client.getRealDimensions();
        // budget by the aspect of what is actually captured (stretched canvas may differ from the game size)
        Dimension captured = client.isStretchedEnabled() ? client.getStretchedDimensions() : game;
        int maxWidth = effectiveMaxWidth(config.clipMaxWidth(), fps, captured);
        int gen = s.generation.get();
        int requestEpoch = epoch();
        s.inFlight.incrementAndGet();
        lastRequestAt = now;
        drawManager.requestNextFrameListener(image -> {
            if (s != session || gen != s.generation.get()) return; // recorder restarted, or request written off
            s.inFlight.decrementAndGet();
            // the frame is drawn after the checks above, so the PIN keypad may have opened in between
            if (isPrivate()) {
                discard();
                return;
            }
            ScheduledExecutorService w = worker;
            if (w == null || w.isShutdown()) return;
            s.queued.incrementAndGet();
            try {
                w.execute(() -> {
                    try {
                        add(toFrame(image, masks, game, maxWidth, now), requestEpoch);
                    } catch (Exception e) {
                        log.debug("Failed to process clip frame", e);
                    } finally {
                        s.queued.decrementAndGet();
                    }
                });
            } catch (Exception e) {
                s.queued.decrementAndGet();
            }
        });
    }

    /**
     * Fixed-rate schedule: the next deadline is one interval after the previous <i>deadline</i>, not after
     * "now", so the capture rate matches {@code clipFps} on average even though game frames (every ~20 ms)
     * rarely land exactly on a deadline. After a pause (loading, fps change, a stall) it re-syncs instead of
     * bursting to catch up.
     */
    @VisibleForTesting
    static long nextDeadline(long previousDeadline, long now, long interval) {
        long next = previousDeadline + interval;
        return next <= now ? now + interval : next;
    }

    /**
     * The configured width, lowered when needed so that a full 6 s window at {@code fps} fits in
     * {@link #MAX_BUFFER_BYTES}; otherwise the byte cap would evict the "before" part of the clip.
     */
    @VisibleForTesting
    static int effectiveMaxWidth(int configured, int fps, @Nullable Dimension game) {
        int width = Math.max(160, configured);
        // +2: the window is inclusive at both ends, and height rounds up
        long frames = (long) fps * ((BEFORE_MS + AFTER_MS + 1_000) / 1000) + 2;
        long pixelBudget = MAX_BUFFER_BYTES / (2 * frames);
        double aspect = game != null && game.width > 0 && game.height > 0 ? (double) game.height / game.width : 9.0 / 16;
        int budgetWidth = (int) Math.sqrt(pixelBudget / aspect);
        return Math.max(160, Math.min(width, budgetWidth));
    }

    /** @return whether a clip can be started now; if not, use a normal screenshot */
    public boolean canCapture() {
        return running && pending.size() < MAX_PENDING_CLIPS;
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
        pending.add(result);
        result.whenComplete((v, e) -> pending.remove(result));
        try {
            // wait for the "after" frames, plus slack for frames still being downscaled
            w.schedule(() -> {
                List<ClipFrame> frames = window(trigger - BEFORE_MS, trigger + AFTER_MS);
                if (frames.size() < 2) {
                    result.complete(null);
                    return;
                }
                try {
                    encoder.execute(() -> {
                        try {
                            result.complete(ClipFitter.fit(frames, maxBytes));
                        } catch (Throwable e) {
                            log.warn("Failed to encode clip", e);
                            result.complete(null);
                        }
                    });
                } catch (Exception e) {
                    result.complete(null); // encoder shut down
                }
            }, AFTER_MS + 150, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            result.complete(null);
        }
        return result;
    }

    @VisibleForTesting
    void add(ClipFrame frame) {
        add(frame, epoch());
    }

    private synchronized void add(ClipFrame frame, int frameEpoch) {
        if (!running || frameEpoch != epoch) return;
        ClipFrame last = buffer.peekLast();
        if (last != null && (last.getWidth() != frame.getWidth() || last.getHeight() != frame.getHeight())) {
            clear(); // window resized / mode changed: older frames can't share a GIF with the new ones
        }
        buffer.addLast(frame);
        bufferBytes += bytes(frame);
        long keepFrom = frame.getTimestamp() - (BEFORE_MS + AFTER_MS + 1_000);
        while (!buffer.isEmpty() && buffer.peekFirst().getTimestamp() < keepFrom) bufferBytes -= bytes(buffer.pollFirst());
        // hard caps regardless of timestamps, so memory is bounded even with a broken clock or max settings
        int cap = MAX_FPS * (int) ((BEFORE_MS + AFTER_MS + 1_000) / 1000);
        while (buffer.size() > 1 && (buffer.size() > cap || bufferBytes > MAX_BUFFER_BYTES)) bufferBytes -= bytes(buffer.pollFirst());
    }

    private static long bytes(ClipFrame f) {
        return 2L * f.getPixels().length;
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

    private synchronized boolean hasFrames() {
        return !buffer.isEmpty() || session.inFlight.get() + session.queued.get() > 0;
    }

    private synchronized int epoch() {
        return epoch;
    }

    /** Drops the buffer and every frame that is still on its way into it. */
    private synchronized void discard() {
        epoch++;
        clear();
    }

    /** Never keep a frame of the login or PIN screen, nor what led up to it. */
    private boolean isPrivate() {
        GameState state = client.getGameState();
        return state != GameState.LOGGED_IN && state != GameState.LOADING || isVisible(InterfaceID.BankpinKeypad.UNIVERSE);
    }

    private synchronized void clear() {
        buffer.clear();
        bufferBytes = 0;
    }

    @VisibleForTesting
    synchronized long bufferBytes() {
        return bufferBytes;
    }

    @VisibleForTesting
    int pendingCaptures() {
        return pending.size();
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
        if (mode != ChatPrivacyMode.HIDE_NONE) addTextBounds(masks, client.getWidget(InterfaceID.PmChat.CONTAINER), 0);
        return masks;
    }

    /**
     * The split-PM container is an invisible layer spanning much of the game view, so masking its bounds
     * blacked out half the screen. Mask only the visible text lines inside it instead.
     */
    @VisibleForTesting
    static void addTextBounds(List<Rectangle> masks, @Nullable Widget w, int depth) {
        if (w == null || w.isHidden() || depth > 4 || masks.size() > 64) return;
        String text = w.getText();
        if (text != null && !text.isBlank()) {
            Rectangle r = w.getBounds();
            if (r != null && r.width > 0 && r.height > 0) masks.add(r);
        }
        for (Widget[] group : new Widget[][] {w.getDynamicChildren(), w.getStaticChildren(), w.getNestedChildren()}) {
            if (group == null) continue;
            for (Widget c : group) addTextBounds(masks, c, depth + 1);
        }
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

    private static final class Session {
        /** frames requested from DrawManager whose callback has not arrived yet */
        private final AtomicInteger inFlight = new AtomicInteger();
        /** frames handed to the capture worker and not yet processed (these hold full-size images) */
        private final AtomicInteger queued = new AtomicInteger();
        /** bumped when outstanding requests are written off, so their late callbacks are ignored */
        private final AtomicInteger generation = new AtomicInteger();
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
