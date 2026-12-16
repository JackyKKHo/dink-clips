package dinkplugin.clip;

import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Encodes a clip as H.264 MP4 by piping raw RGB frames into a local ffmpeg.
 * <p>
 * ffmpeg writes to a temporary file (MP4 needs a seekable output for {@code +faststart}, which lets
 * Discord start playing before the download ends). The file is deleted as soon as it has been read.
 * Not Plugin Hub compatible (runs an external program); the GIF encoder is the fallback.
 */
@Slf4j
public final class Mp4Encoder {

    private static final long TIMEOUT_SECONDS = 30;
    /** quality steps: lower crf = better; each step is tried until the file fits */
    private static final int[][] ATTEMPTS = {{20, 100}, {26, 100}, {30, 75}};

    private Mp4Encoder() {
    }

    /** @return the MP4 bytes no larger than {@code maxBytes}, or {@code null} if ffmpeg failed or nothing fit */
    @Nullable
    public static byte[] encode(File ffmpeg, List<ClipFrame> frames, int maxBytes) {
        return encode(ffmpeg, frames, maxBytes, null);
    }

    /** Source of the clip's sound: 48 kHz stereo s16le PCM for a time range, or null for none. */
    public interface AudioSource {
        @Nullable
        byte[] pcm(long fromMs, long durationMs);
    }

    /**
     * @param audio when non-null, the clip gets an AAC sound track for exactly the video's time range
     * @return the MP4 bytes no larger than {@code maxBytes}, or {@code null} if ffmpeg failed or nothing fit
     */
    @Nullable
    public static byte[] encode(File ffmpeg, List<ClipFrame> frames, int maxBytes, @Nullable AudioSource audio) {
        if (frames.size() < 2) return null;
        ClipFrame ref = frames.get(frames.size() - 1);
        List<ClipFrame> usable = new ArrayList<>(frames.size());
        for (ClipFrame f : frames) {
            if (f.getWidth() == ref.getWidth() && f.getHeight() == ref.getHeight()) usable.add(f);
        }
        if (usable.size() < 2) return null;
        double interval = frameInterval(usable);
        List<ClipFrame> timed = resample(usable, interval);
        String fps = String.format(Locale.ROOT, "%.3f", 1000.0 / interval);

        Path sound = null;
        try {
            byte[] pcm = audio != null ? audio.pcm(timed.get(0).getTimestamp(), Math.round(timed.size() * interval)) : null;
            if (pcm != null) {
                sound = Files.createTempFile("dink-clip-", ".pcm");
                Files.write(sound, pcm);
            }
            for (int[] attempt : ATTEMPTS) {
                byte[] out = run(ffmpeg, timed, fps, attempt[0], attempt[1], sound);
                if (out == null) return null; // ffmpeg itself failed: don't retry, fall back to GIF
                if (out.length <= maxBytes) return out;
                log.debug("MP4 clip {} bytes > {} at crf {}, retrying smaller", out.length, maxBytes, attempt[0]);
            }
            return null;
        } catch (IOException e) {
            log.warn("Could not write the clip's sound; encoding without it", e);
            return audio == null ? null : encode(ffmpeg, frames, maxBytes, null);
        } finally {
            if (sound != null) {
                try {
                    Files.deleteIfExists(sound);
                } catch (IOException e) {
                    log.warn("Could not delete temporary clip sound {}", sound, e);
                }
            }
        }
    }

    /** the capture interval: median gap between frames (robust to a loading pause inside the window) */
    static long medianInterval(List<ClipFrame> frames) {
        long[] gaps = new long[frames.size() - 1];
        for (int i = 1; i < frames.size(); i++) gaps[i - 1] = frames.get(i).getTimestamp() - frames.get(i - 1).getTimestamp();
        Arrays.sort(gaps);
        return Math.max(16, Math.min(1000, gaps[gaps.length / 2]));
    }

    /**
     * The capture interval in fractional ms: the mean of the "normal" gaps (within 50% of the median), so
     * 60 fps (16.67 ms, timestamps alternating 16 and 17) plays at 60 and not 58.8 or 62.5.
     */
    static double frameInterval(List<ClipFrame> frames) {
        long median = medianInterval(frames);
        double sum = 0;
        int n = 0;
        for (int i = 1; i < frames.size(); i++) {
            long gap = frames.get(i).getTimestamp() - frames.get(i - 1).getTimestamp();
            if (gap >= median / 2.0 && gap <= median * 1.5) {
                sum += gap;
                n++;
            }
        }
        double mean = n > 0 ? sum / n : median;
        return Math.max(1000.0 / MAX_FPS, Math.min(1000, mean));
    }

    /** highest output frame rate */
    static final int MAX_FPS = 60;

    /**
     * MP4 is written at a constant rate, so lay frames on a fixed grid: each output frame shows the latest
     * recorded frame at that time. A gap (e.g. a region load) then holds the last image for its real length
     * instead of speeding up the whole clip.
     */
    static List<ClipFrame> resample(List<ClipFrame> frames, double interval) {
        List<ClipFrame> out = new ArrayList<>();
        long start = frames.get(0).getTimestamp(), end = frames.get(frames.size() - 1).getTimestamp();
        int k = 0;
        for (int i = 0; ; i++) {
            double t = start + i * interval; // multiply, never accumulate, so fractional steps don't drift
            if (t > end + interval / 2) break;
            while (k + 1 < frames.size() && frames.get(k + 1).getTimestamp() <= t + interval / 2) k++;
            out.add(frames.get(k));
            if (out.size() > MAX_FPS * 10) break; // safety: never more than 10 s at 60 fps
        }
        return out;
    }

    /** frames are recorded on a fixed-rate schedule, so the average rate is the playback rate */
    static double averageFps(List<ClipFrame> frames) {
        long span = frames.get(frames.size() - 1).getTimestamp() - frames.get(0).getTimestamp();
        if (span <= 0) return 10;
        return Math.max(1, Math.min(MAX_FPS, (frames.size() - 1) * 1000.0 / span));
    }

    @Nullable
    private static byte[] run(File ffmpeg, List<ClipFrame> frames, String fps, int crf, int scalePercent, @Nullable Path sound) {
        int w = frames.get(0).getWidth(), h = frames.get(0).getHeight();
        Path tmp = null;
        Process p = null;
        try {
            tmp = Files.createTempFile("dink-clip-", ".mp4");
            String filter = scalePercent < 100
                ? String.format(Locale.ROOT, "scale=trunc(iw*%d/200)*2:trunc(ih*%d/200)*2", scalePercent, scalePercent)
                : "pad=ceil(iw/2)*2:ceil(ih/2)*2"; // yuv420p needs even dimensions
            List<String> cmd = new ArrayList<>(Arrays.asList(
                ffmpeg.getAbsolutePath(), "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
                "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", w + "x" + h, "-framerate", fps, "-i", "pipe:0"));
            if (sound != null) {
                cmd.addAll(Arrays.asList("-f", "s16le", "-ar", String.valueOf(AudioRecorder.RATE), "-ac", "2",
                    "-i", sound.toString(), "-map", "0:v", "-map", "1:a", "-c:a", "aac", "-b:a", "128k"));
            } else {
                cmd.add("-an");
            }
            cmd.addAll(Arrays.asList(
                "-vf", filter, "-c:v", "libx264", "-preset", "veryfast", "-crf", String.valueOf(crf),
                "-pix_fmt", "yuv420p", "-movflags", "+faststart", tmp.toString()));
            ProcessBuilder pb = new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD);
            p = pb.start();
            // watchdog: if ffmpeg stalls (even while we're blocked writing its stdin), kill it; the broken
            // pipe then makes the write throw and we fall back to GIF
            final Process proc = p;
            CompletableFuture.delayedExecutor(TIMEOUT_SECONDS, TimeUnit.SECONDS).execute(() -> {
                if (proc.isAlive()) {
                    log.warn("ffmpeg took longer than {}s; stopping it", TIMEOUT_SECONDS);
                    proc.destroyForcibly();
                }
            });
            try (OutputStream in = p.getOutputStream()) {
                for (ClipFrame f : frames) in.write(f.getRgb());
            }
            if (!p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                log.warn("ffmpeg took longer than {}s; using a GIF instead", TIMEOUT_SECONDS);
                return null;
            }
            if (p.exitValue() != 0) {
                log.warn("ffmpeg exited with {}; using a GIF instead", p.exitValue());
                return null;
            }
            byte[] bytes = Files.readAllBytes(tmp);
            return bytes.length > 0 ? bytes : null;
        } catch (IOException e) {
            log.warn("Could not run ffmpeg; using a GIF instead", e);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (p != null && p.isAlive()) {
                p.destroyForcibly();
                try {
                    p.waitFor(2, TimeUnit.SECONDS); // let Windows release the output file before deleting it
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException e) {
                    log.warn("Could not delete temporary clip {}", tmp, e);
                }
            }
        }
    }

    /**
     * Finds ffmpeg: the configured path, then PATH, then a winget install (whose PATH change a running
     * client won't see until restart).
     */
    @Nullable
    public static File locate(@Nullable String configured) {
        if (configured != null && !configured.isBlank()) {
            File f = new File(configured.trim().replace("\"", ""));
            if (f.isDirectory()) f = new File(f, exe());
            return f.canExecute() ? f : null;
        }
        String path = System.getenv("PATH");
        if (path != null) {
            for (String dir : path.split(File.pathSeparator)) {
                if (dir.isBlank()) continue;
                File f = new File(dir.trim(), exe());
                if (f.isFile() && f.canExecute()) return f;
            }
        }
        String local = System.getenv("LOCALAPPDATA");
        if (local != null) {
            File link = Paths.get(local, "Microsoft", "WinGet", "Links", exe()).toFile();
            if (link.isFile()) return link;
            Path packages = Paths.get(local, "Microsoft", "WinGet", "Packages");
            if (Files.isDirectory(packages)) {
                try (Stream<Path> s = Files.find(packages, 5,
                    (p, a) -> a.isRegularFile() && p.getFileName().toString().equalsIgnoreCase(exe())
                        && p.toString().toLowerCase(Locale.ROOT).contains("ffmpeg"))) {
                    return s.map(Path::toFile).findFirst().orElse(null);
                } catch (IOException ignored) {
                    // not found
                }
            }
        }
        return null;
    }

    private static String exe() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows") ? "ffmpeg.exe" : "ffmpeg";
    }
}
