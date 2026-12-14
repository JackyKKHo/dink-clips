package dinkplugin.clip;

import dinkplugin.DinkPluginConfig;
import net.runelite.api.Client;
import net.runelite.client.ui.DrawManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Hammers add / window / size / captureGif / stop from several threads. Waits are capped at 5 s.
 */
class FrameRecorderConcurrencyTest {

    private static final int CAP = FrameRecorder.MAX_FPS * 6;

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

    private static ClipFrame tiny(long t, int colour) {
        short[] px = new short[4 * 3];
        java.util.Arrays.fill(px, (short) (colour & 0x7FFF));
        return new ClipFrame(4, 3, px, t);
    }

    /** Runs {@code n} copies of {@code body} released together; rethrows the first failure. */
    private static void race(int n, ThrowingIntConsumer body) throws Exception {
        CountDownLatch go = new CountDownLatch(1), done = new CountDownLatch(n);
        AtomicReference<Throwable> fail = new AtomicReference<>();
        for (int i = 0; i < n; i++) {
            int id = i;
            Thread t = new Thread(() -> {
                try {
                    go.await();
                    body.accept(id);
                } catch (Throwable e) {
                    fail.compareAndSet(null, e);
                } finally {
                    done.countDown();
                }
            }, "race-" + i);
            t.setDaemon(true);
            t.start();
        }
        go.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS), "threads did not finish within 5 s");
        if (fail.get() != null) throw new AssertionError("thread failed: " + fail.get(), fail.get());
    }

    interface ThrowingIntConsumer {
        void accept(int id) throws Exception;
    }

    @Test
    void concurrentAddWindowSizeNeverExceedCap() throws Exception {
        AtomicInteger maxSeen = new AtomicInteger();
        long base = FrameRecorder.now();
        race(8, id -> {
            for (int i = 0; i < 2_000; i++) {
                switch (id % 4) {
                    case 0:
                    case 1:
                        // 10 ms apart, so the time window alone would keep ~600: the cap must hold
                        recorder.add(tiny(base + (i * 2L + id) * 5, i));
                        break;
                    case 2:
                        List<ClipFrame> w = recorder.window(base, base + 1_000_000);
                        assertTrue(w.size() <= CAP, "window " + w.size());
                        maxSeen.accumulateAndGet(w.size(), Math::max);
                        break;
                    default:
                        int s = recorder.size();
                        assertTrue(s <= CAP, "size " + s);
                        maxSeen.accumulateAndGet(s, Math::max);
                }
            }
        });
        assertTrue(recorder.size() <= CAP);
        assertTrue(maxSeen.get() > 0);
    }

    @Test
    void concurrentCapturesAllComplete() throws Exception {
        long now = FrameRecorder.now();
        for (int i = 0; i < 40; i++) recorder.add(tiny(now - 3_900 + i * 100L, i * 1000));
        List<CompletableFuture<byte[]>> futures = Collections.synchronizedList(new ArrayList<>());
        race(6, id -> {
            for (int i = 0; i < 3; i++) futures.add(recorder.captureGif(8_000_000));
            for (int i = 0; i < 200; i++) recorder.add(tiny(FrameRecorder.now(), id * 7 + i));
        });
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(5, TimeUnit.SECONDS);
        for (CompletableFuture<byte[]> f : futures) {
            assertTrue(f.isDone() && !f.isCompletedExceptionally());
            byte[] gif = f.get();
            assertNotNull(gif, "plenty of frames in the window, a clip was expected");
            assertEquals("GIF89a", new String(gif, 0, 6, "US-ASCII"));
        }
    }

    @Test
    void captureAfterStopCompletesWithNull() throws Exception {
        recorder.add(tiny(FrameRecorder.now(), 1));
        recorder.stop();
        CompletableFuture<byte[]> f = recorder.captureGif(8_000_000);
        assertNull(f.get(5, TimeUnit.SECONDS));
        assertEquals(0, recorder.size());
    }

    @Test
    void captureInFlightWhenStopIsCalledStillCompletes() throws Exception {
        long now = FrameRecorder.now();
        for (int i = 0; i < 40; i++) recorder.add(tiny(now - 3_900 + i * 100L, i * 1000));
        // a notification fired; its clip is waiting for the "after" second...
        CompletableFuture<byte[]> pending = recorder.captureGif(8_000_000);
        // ...and the plugin is shut down (or restarted from the config panel) meanwhile
        recorder.stop();
        try {
            pending.get(5, TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            fail("captureGif future never completed after stop(): the notification (and its screenshot fallback) is lost");
        }
        assertFalse(pending.isCompletedExceptionally(), "captureGif is documented as never exceptional");
    }

    @Test
    void stopRacingWithAddAndCaptureLeavesNothingHanging() throws Exception {
        List<CompletableFuture<byte[]>> futures = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean stopped = new AtomicBoolean();
        long base = FrameRecorder.now();
        race(5, id -> {
            for (int i = 0; i < 300; i++) {
                if (id == 0 && i == 150) {
                    recorder.stop();
                    stopped.set(true);
                }
                if (id == 1 && i % 50 == 0) futures.add(recorder.captureGif(8_000_000));
                recorder.add(tiny(base + i, id));
                assertTrue(recorder.size() <= CAP);
                recorder.window(base - 10, base + 10_000);
            }
        });
        assertTrue(stopped.get());
        assertEquals(0, recorder.size(), "after stop the buffer must stay empty");
        for (CompletableFuture<byte[]> f : futures) {
            try {
                f.get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                fail("a captureGif future was left incomplete by stop()");
            }
        }
    }

    @Test
    void restartAfterStopRecordsAgain() throws Exception {
        recorder.stop();
        recorder.start();
        long now = FrameRecorder.now();
        for (int i = 0; i < 20; i++) recorder.add(tiny(now - 1_900 + i * 100L, i * 300));
        assertNotNull(recorder.captureGif(8_000_000).get(5, TimeUnit.SECONDS));
    }

    @Test
    void framesDeliveredAfterStopAreDropped() throws Exception {
        // a frame requested before stop() but processed afterwards must not repopulate the buffer
        recorder.stop();
        recorder.add(tiny(FrameRecorder.now(), 1));
        assertEquals(0, recorder.size());
    }

    @Test
    void hugeClockJumpsKeepTheCap() {
        // a broken clock: timestamps going backwards and jumping around
        for (int i = 0; i < 1_000; i++) recorder.add(tiny((i % 2 == 0 ? -1 : 1) * (long) i * 1_000_000L, i));
        assertTrue(recorder.size() <= CAP);
    }
}
