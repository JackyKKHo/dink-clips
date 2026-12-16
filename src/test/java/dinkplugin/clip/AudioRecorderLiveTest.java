package dinkplugin.clip;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Opt-in (plays a quiet 3 s tone): this JVM plays sound through Java Sound, exactly like the game client,
 * while {@link AudioRecorder} captures it with the bundled helper; then an MP4 with that sound is made.
 */
@EnabledIfEnvironmentVariable(named = "DINK_AUDIO_LIVE", matches = "1")
class AudioRecorderLiveTest {

    @Test
    void capturesThisProcessesOwnSound() throws Exception {
        AudioRecorder rec = new AudioRecorder();
        rec.setWanted(true);
        Thread.sleep(1_000); // helper start-up

        AudioFormat fmt = new AudioFormat(44_100, 16, 2, true, false);
        long toneStart;
        try (SourceDataLine line = AudioSystem.getSourceDataLine(fmt)) {
            line.open(fmt);
            line.start();
            byte[] tone = new byte[44_100 * 4 * 3];
            for (int i = 0; i < tone.length / 4; i++) {
                short v = (short) (3000 * Math.sin(2 * Math.PI * 440 * i / 44_100.0));
                for (int c = 0; c < 2; c++) {
                    tone[i * 4 + c * 2] = (byte) v;
                    tone[i * 4 + c * 2 + 1] = (byte) (v >> 8);
                }
            }
            toneStart = FrameRecorder.now();
            line.write(tone, 0, tone.length);
            line.drain();
        }
        Thread.sleep(500);

        byte[] before = rec.pcm(toneStart - 900, 600);
        byte[] during = rec.pcm(toneStart + 500, 2_000);
        rec.shutdown();
        assertNotNull(during, "no audio captured at all");
        double rmsDuring = rms(during), rmsBefore = before == null ? 0 : rms(before);
        System.out.printf("[audiolive] rms before %.0f, during %.0f%n", rmsBefore, rmsDuring);
        assertTrue(rmsDuring > 200, "tone not captured: rms " + rmsDuring);
        assertTrue(rmsBefore < rmsDuring / 10, "silence before the tone isn't silent");

        File ffmpeg = Mp4Encoder.locate(null);
        if (ffmpeg != null) {
            List<ClipFrame> frames = new ArrayList<>();
            for (int i = 0; i <= 30; i++) frames.add(ClipFrame.ofRgb(64, 48, new byte[64 * 48 * 3], toneStart + i * 100L));
            byte[] mp4 = Mp4Encoder.encode(ffmpeg, frames, 8_000_000, (from, d) -> {
                byte[] pcm = new byte[(int) (d * 192)];
                System.arraycopy(during, 0, pcm, 0, Math.min(pcm.length, during.length));
                return pcm;
            });
            assertNotNull(mp4);
            File out = new File("build/clip-bench/audio-live.mp4");
            out.getParentFile().mkdirs();
            Files.write(out.toPath(), mp4);
        }
    }

    private static double rms(byte[] pcm) {
        double sum = 0;
        int n = pcm.length / 2;
        for (int i = 0; i < n; i++) {
            short s = (short) ((pcm[i * 2] & 0xFF) | (pcm[i * 2 + 1] << 8));
            sum += (double) s * s;
        }
        return Math.sqrt(sum / Math.max(1, n));
    }
}
