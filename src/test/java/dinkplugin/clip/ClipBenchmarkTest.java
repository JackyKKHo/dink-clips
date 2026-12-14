package dinkplugin.clip;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Size/speed benchmark on a real game screenshot. Opt-in:
 * {@code DINK_CLIP_BENCH=path/to/screenshot.png ./gradlew test --tests '*ClipBenchmarkTest'}
 * Writes the resulting GIFs next to the build dir for eyeballing.
 */
@EnabledIfEnvironmentVariable(named = "DINK_CLIP_BENCH", matches = ".+")
class ClipBenchmarkTest {

    private static final int MAX = 8_000_000;

    @Test
    void realScreenshot() throws Exception {
        BufferedImage src = ImageIO.read(new File(System.getenv("DINK_CLIP_BENCH")));
        assertNotNull(src);
        File outDir = new File("build/clip-bench");
        outDir.mkdirs();

        // worst case: camera panning 4 source px per frame for the whole clip, 10 fps, 5 s
        List<ClipFrame> pan = new ArrayList<>();
        int panW = src.getWidth() - 50 * 4;
        for (int i = 0; i < 50; i++) {
            BufferedImage crop = src.getSubimage(i * 4, 0, panW, src.getHeight());
            pan.add(FrameRecorder.toFrame(crop, List.of(), null, 560, i * 100L));
        }
        run("pan", pan, outDir);

        // typical: static camera, a small animated area (e.g. a hitsplat / loot appearing)
        List<ClipFrame> still = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            BufferedImage copy = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
            copy.getGraphics().drawImage(src, 0, 0, null);
            copy.getGraphics().fillRect(200 + (i % 10) * 6, 200, 40, 40);
            still.add(FrameRecorder.toFrame(copy, List.of(), null, 560, i * 100L));
        }
        run("still", still, outDir);

        // 60 fps, 900 px wide (needs ~512 MB Clip Memory): the same camera pan speed, 5 s
        List<ClipFrame> pan60 = new ArrayList<>();
        int pan60W = src.getWidth() - 301;
        for (int i = 0; i <= 300; i++) {
            BufferedImage crop = src.getSubimage((int) (i * 0.67), 0, pan60W, src.getHeight());
            pan60.add(FrameRecorder.toFrame(crop, List.of(), null, 900, Math.round(i * 1000.0 / 60)));
        }
        run("pan60", pan60, outDir);
    }

    private static void run(String name, List<ClipFrame> frames, File outDir) throws Exception {
        long t0 = System.nanoTime();
        byte[] raw = GifEncoder.encode(frames);
        long t1 = System.nanoTime();
        byte[] fit = ClipFitter.fit(frames, MAX);
        long t2 = System.nanoTime();
        System.out.printf("[bench] %s: %dx%d x%d frames, raw %.2f MB in %d ms, fitted %s in %d ms%n",
            name, frames.get(0).getWidth(), frames.get(0).getHeight(), frames.size(),
            raw.length / 1e6, (t1 - t0) / 1_000_000,
            fit == null ? "null" : String.format("%.2f MB", fit.length / 1e6), (t2 - t1) / 1_000_000);
        Files.write(new File(outDir, name + ".gif").toPath(), raw);
        File ffmpeg = Mp4Encoder.locate(null);
        if (ffmpeg != null) {
            long t3 = System.nanoTime();
            byte[] mp4 = Mp4Encoder.encode(ffmpeg, frames, MAX);
            System.out.printf("[bench] %s: mp4 %s in %d ms%n", name,
                mp4 == null ? "null" : String.format("%.2f MB", mp4.length / 1e6), (System.nanoTime() - t3) / 1_000_000);
            if (mp4 != null) Files.write(new File(outDir, name + ".mp4").toPath(), mp4);
        }
        assertNotNull(fit);
        assertTrue(fit.length <= MAX);
    }
}
