package dinkplugin.clip;

import lombok.extern.slf4j.Slf4j;
import net.runelite.client.RuneLite;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the last few seconds of <b>RuneLite's own</b> audio (game sounds and music), for clips.
 * <p>
 * Windows only: a tiny bundled helper ({@code tools/loopback/Loopback.cs}) uses Windows' per-process loopback
 * capture on this JVM's process, so nothing else playing on the PC (Discord voice, music, browsers) is
 * recorded. The helper streams 48 kHz stereo 16-bit PCM in real time; it is kept in an in-memory ring buffer
 * only (never written to disk except as part of encoding a clip). Started only while clips with audio are
 * wanted, and stopped with the plugin.
 */
@Slf4j
public class AudioRecorder {

    public static final int RATE = 48_000;
    static final int BYTES_PER_FRAME = 4;
    static final long KEEP_MS = 8_000;
    /** after the helper fails to start, wait this long before trying again */
    private static final long RETRY_MS = 60_000;
    /** window over which the arrival-time anchor is estimated */
    private static final long ANCHOR_WINDOW_MS = 5_000;

    private final byte[] ring = new byte[(int) (RATE * BYTES_PER_FRAME * KEEP_MS / 1000)];
    /** bytes received since the helper started */
    private long totalBytes;
    /** {arrival ms, estimated stream start ms}: the minimum is the least-delayed estimate */
    private final Deque<double[]> anchors = new ArrayDeque<>();

    private final ExecutorService control = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dink-clip-audio");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean desired;
    private volatile Process process;
    private volatile long failedAt = Long.MIN_VALUE / 2;
    private final java.util.concurrent.atomic.AtomicBoolean pending = new java.util.concurrent.atomic.AtomicBoolean();

    /** Starts or stops the capture helper; cheap to call often (on every captured frame). */
    public void setWanted(boolean want) {
        desired = want;
        Process p = process;
        boolean act = want
            ? (p == null || !p.isAlive()) && FrameRecorder.now() - failedAt >= RETRY_MS
            : p != null;
        if (act && pending.compareAndSet(false, true)) {
            try {
                control.execute(() -> {
                    pending.set(false);
                    reconcile();
                });
            } catch (Exception e) {
                pending.set(false); // shut down
            }
        }
    }

    /** Stops capture for good (plugin shutdown). */
    public void shutdown() {
        desired = false;
        try {
            control.execute(this::reconcile);
        } catch (Exception ignored) {
            // already shut down
        }
        control.shutdown();
    }

    private void reconcile() {
        Process p = process;
        if (!desired) {
            if (p != null) {
                p.destroy();
                process = null;
                reset();
            }
            return;
        }
        if (p != null && p.isAlive()) return;
        if (FrameRecorder.now() - failedAt < RETRY_MS) return;
        if (!isWindows()) {
            failedAt = FrameRecorder.now();
            log.info("Clip audio needs Windows 10 (2004) or newer; clips will have no sound");
            return;
        }
        try {
            File exe = helper();
            Process started = new ProcessBuilder(exe.getAbsolutePath(), String.valueOf(ProcessHandle.current().pid()))
                .redirectInput(ProcessBuilder.Redirect.PIPE)
                .start();
            reset();
            process = started;
            daemon("dink-clip-audio-read", () -> read(started));
            daemon("dink-clip-audio-log", () -> logErrors(started));
        } catch (IOException e) {
            failedAt = FrameRecorder.now();
            log.warn("Could not start clip audio capture", e);
        }
    }

    private void read(Process p) {
        byte[] buf = new byte[RATE * BYTES_PER_FRAME / 20]; // 50 ms
        try (InputStream in = p.getInputStream()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (process != p) break; // replaced or stopped: don't mix its last bytes into the new stream
                append(buf, n, FrameRecorder.now());
            }
        } catch (IOException ignored) {
            // helper stopped
        }
        if (process == p) {
            // it died on its own (e.g. unsupported Windows): retry no sooner than RETRY_MS
            failedAt = FrameRecorder.now();
            process = null;
        }
    }

    private void logErrors(Process p) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("ok")) log.debug("Clip audio capture started ({})", line);
                else log.warn("Clip audio capture: {}", line);
            }
        } catch (IOException ignored) {
            // helper stopped
        }
    }

    synchronized void append(byte[] data, int n, long arrivalMs) {
        for (int off = 0; off < n; ) {
            int pos = (int) (totalBytes % ring.length);
            int chunk = Math.min(n - off, ring.length - pos);
            System.arraycopy(data, off, ring, pos, chunk);
            off += chunk;
            totalBytes += chunk;
        }
        double start = arrivalMs - totalBytes * 1000.0 / (RATE * BYTES_PER_FRAME);
        anchors.addLast(new double[] {arrivalMs, start});
        while (anchors.size() > 1 && anchors.peekFirst()[0] < arrivalMs - ANCHOR_WINDOW_MS) anchors.pollFirst();
    }

    synchronized void reset() {
        totalBytes = 0;
        anchors.clear();
    }

    /**
     * @return {@code durationMs} of 48 kHz stereo s16le PCM starting at {@code fromMs} (the
     * {@link FrameRecorder#now()} clock), silence where nothing was captured; {@code null} if no audio at all
     * overlaps the range
     */
    @Nullable
    public synchronized byte[] pcm(long fromMs, long durationMs) {
        if (anchors.isEmpty() || durationMs <= 0) return null;
        double anchor = Double.MAX_VALUE;
        for (double[] a : anchors) anchor = Math.min(anchor, a[1]);
        long startByte = Math.round((fromMs - anchor) * RATE / 1000.0) * BYTES_PER_FRAME;
        int len = (int) (durationMs * RATE / 1000) * BYTES_PER_FRAME;
        long oldest = Math.max(0, totalBytes - ring.length);
        long from = Math.max(startByte, oldest), to = Math.min(startByte + len, totalBytes);
        if (from >= to) return null;
        byte[] out = new byte[len];
        for (long b = from; b < to; ) {
            int pos = (int) (b % ring.length);
            int chunk = (int) Math.min(to - b, ring.length - pos);
            System.arraycopy(ring, pos, out, (int) (b - startByte), chunk);
            b += chunk;
        }
        return out;
    }

    /** the bundled helper, copied out of the plugin jar once per version */
    private static File helper() throws IOException {
        String name = "dink-loopback.exe";
        try (InputStream in = AudioRecorder.class.getResourceAsStream(name)) {
            if (in == null) throw new IOException("helper missing from the plugin");
            byte[] bytes = in.readAllBytes();
            File dir = new File(RuneLite.RUNELITE_DIR, "dink-clips");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
            File exe = new File(dir, "dink-loopback-" + Integer.toHexString(java.util.Arrays.hashCode(bytes)) + ".exe");
            if (!exe.isFile() || exe.length() != bytes.length) {
                File tmp = File.createTempFile("dink-loopback", ".tmp", dir);
                Files.write(tmp.toPath(), bytes);
                Files.move(tmp.toPath(), exe.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return exe;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }

    private static void daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        t.start();
    }
}
