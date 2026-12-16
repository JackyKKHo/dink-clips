package dinkplugin.clip;

import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class AudioRecorderTest {

    private static final int BYTES_PER_MS = AudioRecorder.RATE * AudioRecorder.BYTES_PER_FRAME / 1000; // 192

    /** byte i of the stream has a recognisable value */
    private static byte at(long i) {
        return (byte) (i * 31 + (i >> 8));
    }

    /** feeds `ms` of stream that started at t0, in 50 ms chunks, each arriving 0-15 ms late */
    private static AudioRecorder fed(long t0, int ms) {
        AudioRecorder a = new AudioRecorder();
        Random rnd = new Random(1);
        long sent = 0;
        for (int t = 50; t <= ms; t += 50) {
            byte[] chunk = new byte[50 * BYTES_PER_MS];
            for (int i = 0; i < chunk.length; i++) chunk[i] = at(sent + i);
            a.append(chunk, chunk.length, t0 + t + rnd.nextInt(16));
            sent += chunk.length;
        }
        return a;
    }

    @Test
    void pcmLinesUpWithTheFrameClockDespiteLateChunks() {
        long t0 = 1_000_000;
        AudioRecorder a = fed(t0, 6_000);
        byte[] pcm = a.pcm(t0 + 1_000, 500);
        assertNotNull(pcm);
        assertEquals(500 * BYTES_PER_MS, pcm.length);
        // the least-late chunk sets the anchor: at most one 1 ms of error from the jitter
        long expectedStart = 1_000L * BYTES_PER_MS;
        int matchOffset = -1;
        for (int shift = -BYTES_PER_MS * 2; shift <= BYTES_PER_MS * 2; shift += AudioRecorder.BYTES_PER_FRAME) {
            boolean ok = true;
            for (int i = 0; i < 64 && ok; i++) ok = pcm[i] == at(expectedStart + shift + i);
            if (ok) {
                matchOffset = shift;
                break;
            }
        }
        assertTrue(matchOffset != -1, "audio not within 2 ms of the frame clock");
    }

    @Test
    void pcmIsSilentWhereNothingWasCapturedAndNullWhenNothingOverlaps() {
        long t0 = 5_000;
        AudioRecorder a = fed(t0, 1_000);
        byte[] pcm = a.pcm(t0 + 900, 400); // 100 ms of audio, then 300 ms not yet captured
        assertNotNull(pcm);
        for (int i = 150 * BYTES_PER_MS; i < pcm.length; i++) assertEquals(0, pcm[i]);
        assertNull(a.pcm(t0 + 5_000, 500), "nothing captured there yet");
        assertNull(new AudioRecorder().pcm(0, 500), "no audio at all");
    }

    @Test
    void ringKeepsOnlyTheLastEightSeconds() {
        long t0 = 0;
        AudioRecorder a = fed(t0, 20_000);
        assertNull(a.pcm(t0 + 5_000, 1_000), "older than 8 s is gone");
        byte[] recent = a.pcm(t0 + 15_000, 1_000);
        assertNotNull(recent);
        boolean anyNonZero = false;
        for (byte b : recent) anyNonZero |= b != 0;
        assertTrue(anyNonZero);
    }

    @Test
    void resetForgetsTheStream() {
        AudioRecorder a = fed(0, 2_000);
        a.reset();
        assertNull(a.pcm(500, 500));
    }

    @Test
    void helperIsBundled() {
        assertNotNull(AudioRecorder.class.getResource("dink-loopback.exe"), "run tools/loopback/build.ps1");
    }
}
