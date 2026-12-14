package dinkplugin.message;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dinkplugin.DinkPluginConfig;
import dinkplugin.clip.ClipFrame;
import dinkplugin.clip.FrameRecorder;
import dinkplugin.clip.GifEncoder;
import dinkplugin.domain.PlayerLookupService;
import dinkplugin.domain.SeasonalPolicy;
import dinkplugin.message.templating.Template;
import dinkplugin.util.BlockingClientThread;
import dinkplugin.util.BlockingExecutor;
import dinkplugin.util.Utils;
import net.runelite.api.Client;
import net.runelite.api.Player;
import net.runelite.api.WorldType;
import net.runelite.api.clan.ClanChannel;
import net.runelite.api.clan.ClanID;
import net.runelite.client.discord.DiscordService;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.util.ImageCapture;
import net.runelite.http.api.RuneLiteAPI;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.awt.Image;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end message path. Requests are captured by an application interceptor that answers 200
 * itself, so nothing ever reaches the network. The url host is {@code .invalid} for good measure.
 */
class DiscordMessageHandlerClipTest {

    private static final String URL = "https://dink-clip-test.invalid/api/webhooks/1/token";
    private static final MediaType GIF = MediaType.parse("image/gif");
    private static final MediaType PNG = MediaType.parse("image/png");

    private final Gson gson = RuneLiteAPI.GSON;
    private final DinkPluginConfig config = mock(DinkPluginConfig.class);
    private final Client client = mock(Client.class);
    private final DrawManager drawManager = mock(DrawManager.class);
    private final DiscordService discordService = mock(DiscordService.class);
    private final ImageCapture imageCapture = mock(ImageCapture.class);
    private final BlockingExecutor executor = new BlockingExecutor();
    private final BlockingClientThread clientThread = new BlockingClientThread();
    private final BlockingQueue<Request> captured = new LinkedBlockingQueue<>();
    /** when true, requests with components v2 get Discord's 400 "Invalid Form Body" */
    private volatile boolean rejectComponents;
    private final OkHttpClient http = new OkHttpClient.Builder()
        .addInterceptor(chain -> {
            captured.add(chain.request());
            if (rejectComponents && chain.request().url().queryParameter("with_components") != null) {
                return new Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(400)
                    .message("Bad Request")
                    .header("Content-Type", "application/json")
                    .body(ResponseBody.create(MediaType.parse("application/json"), "{\"code\": 50035, \"message\": \"Invalid Form Body\"}"))
                    .build();
            }
            return new Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(ResponseBody.create(MediaType.parse("text/plain"), ""))
                .build();
        })
        .build();

    private final BufferedImage frame = deterministicImage(96, 64);
    private final FrameRecorder recorder = mock(FrameRecorder.class);

    @BeforeEach
    void setUp() {
        doAnswer(inv -> {
            Consumer<Image> callback = inv.getArgument(0);
            callback.accept(frame);
            return null;
        }).when(drawManager).requestNextFrameListener(any());

        Player me = mock(Player.class);
        when(me.getName()).thenReturn("Clip Tester");
        when(client.getLocalPlayer()).thenReturn(me);
        when(client.getWorldType()).thenReturn(EnumSet.noneOf(WorldType.class));
        when(client.getAccountHash()).thenReturn(-1L);

        when(config.discordRichEmbeds()).thenReturn(true);
        when(config.embedFooterText()).thenReturn(""); // no footer => no Instant.now() in the payload
        when(config.embedFooterIcon()).thenReturn("");
        when(config.embedColor()).thenReturn(Utils.PINK);
        when(config.playerLookupService()).thenReturn(PlayerLookupService.OSRS_HISCORE);
        when(config.customPlayerBadge()).thenReturn("");
        when(config.seasonalPolicy()).thenReturn(SeasonalPolicy.ACCEPT);
        when(config.threadNameTemplate()).thenReturn("[%TYPE%] %MESSAGE%");
        when(config.screenshotScale()).thenReturn(100);
        when(config.networkTimeout()).thenReturn(15);
        when(config.imageWriteTimeout()).thenReturn(30);
        when(config.maxRetries()).thenReturn(0);
        when(config.screenshotFilenameTemplate()).thenReturn("");
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    // ------------------------------------------------------------------ helpers

    private DiscordMessageHandler handler(FrameRecorder rec) {
        DiscordMessageHandler h = new DiscordMessageHandler(gson, client, drawManager, http, config, executor, clientThread, discordService, imageCapture);
        h.frameRecorder = rec;
        return h;
    }

    private UpstreamDiscordMessageHandler upstream() {
        return new UpstreamDiscordMessageHandler(gson, client, drawManager, http, config, executor, clientThread, discordService, imageCapture);
    }

    private static NotificationBody<?> body() {
        return NotificationBody.builder()
            .text(Template.builder().template("Clip Tester has looted: 1 x Ruby").build())
            .type(NotificationType.LOOT)
            .build();
    }

    private Request next() throws InterruptedException {
        Request r = captured.poll(5, TimeUnit.SECONDS);
        assertNotNull(r, "no request was sent within 5 s");
        return r;
    }

    private void assertNoMoreRequests() throws InterruptedException {
        assertNull(captured.poll(200, TimeUnit.MILLISECONDS), "unexpected extra request");
    }

    private static byte[] bytes(RequestBody body) throws Exception {
        Buffer b = new Buffer();
        body.writeTo(b);
        return b.readByteArray();
    }

    /** request body with the random multipart boundary replaced by a fixed token */
    private static String normalised(Request r) throws Exception {
        String s = new String(bytes(r.body()), StandardCharsets.ISO_8859_1);
        if (r.body() instanceof MultipartBody) s = s.replace(((MultipartBody) r.body()).boundary(), "BOUNDARY");
        return s;
    }

    private static MultipartBody.Part part(MultipartBody body, String name) {
        for (MultipartBody.Part p : body.parts()) {
            String cd = p.headers() != null ? p.headers().get("Content-Disposition") : null;
            if (cd != null && cd.contains("name=\"" + name + "\"")) return p;
        }
        return null;
    }

    private static String fileName(MultipartBody.Part p) {
        String cd = p.headers().get("Content-Disposition");
        int i = cd.indexOf("filename=\"");
        assertTrue(i >= 0, cd);
        return cd.substring(i + 10, cd.indexOf('"', i + 10));
    }

    private static JsonObject payload(MultipartBody body) throws Exception {
        MultipartBody.Part p = part(body, "payload_json");
        assertNotNull(p, "payload_json part missing");
        return new JsonParser().parse(new String(bytes(p.body()), StandardCharsets.UTF_8)).getAsJsonObject();
    }

    private static String embedImage(JsonObject payload) {
        return payload.getAsJsonArray("embeds").get(0).getAsJsonObject().getAsJsonObject("image").get("url").getAsString();
    }

    private static byte[] sampleGif() {
        short[] a = new short[16 * 8], b = new short[16 * 8];
        for (int i = 0; i < a.length; i++) {
            a[i] = (short) (i * 37 & 0x7FFF);
            b[i] = (short) (i * 91 & 0x7FFF);
        }
        return GifEncoder.encode(List.of(new ClipFrame(16, 8, a, 0), new ClipFrame(16, 8, b, 100)));
    }

    private static BufferedImage deterministicImage(int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, (int) ((x * 2654435761L + y * 40503L) & 0xFFFFFF));
        return img;
    }

    // ------------------------------------------------------------------ clip sent

    @Test
    void clipIsSentAsMultipartGifWithMatchingEmbedName() throws Exception {
        byte[] gif = sampleGif();
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.gif(gif)));

        handler(recorder).createMessage(URL, true, true, body());

        Request r = next();
        assertNoMoreRequests();
        verify(recorder).captureClip(Embed.MAX_IMAGE_SIZE);
        assertTrue(r.body() instanceof MultipartBody, "expected multipart, got " + r.body().contentType());
        MultipartBody mp = (MultipartBody) r.body();
        assertEquals(MultipartBody.FORM, mp.type());
        assertEquals(2, mp.size());

        MultipartBody.Part file = part(mp, "file");
        assertNotNull(file, "file part missing");
        assertEquals(GIF, file.body().contentType());
        String name = fileName(file);
        assertTrue(name.endsWith(".gif"), name);
        assertEquals("lootImage.gif", name);
        assertArrayEquals(gif, bytes(file.body()));

        assertEquals("attachment://" + name, embedImage(payload(mp)));
    }

    @Test
    void mp4ClipIsSentAsVideoAttachmentWithoutEmbedImage() throws Exception {
        byte[] mp4 = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.mp4(mp4)));

        handler(recorder).createMessage(URL, true, true, body());

        MultipartBody mp = (MultipartBody) next().body();
        assertNoMoreRequests();
        MultipartBody.Part file = part(mp, "file");
        assertEquals(MediaType.parse("video/mp4"), file.body().contentType());
        assertEquals("lootImage.mp4", fileName(file));
        assertArrayEquals(mp4, bytes(file.body()));
        // Discord can't show a video as an embed image; it plays the attachment instead
        assertNull(payload(mp).getAsJsonArray("embeds").get(0).getAsJsonObject().get("image"));
    }

    /** discord.com host (the interceptor answers before any network access) */
    private static final String DISCORD_URL = "https://discord.com/api/webhooks/1/token";
    private static final byte[] MP4 = {0, 0, 0, 24, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'};

    @Test
    void mp4GoesInsideTheEmbedAsComponentsV2OnDiscord() throws Exception {
        when(config.clipInsideEmbed()).thenReturn(true);
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.mp4(MP4)));

        handler(recorder).createMessage(DISCORD_URL, true, true, body());

        Request r = next();
        assertNoMoreRequests();
        assertEquals("true", r.url().queryParameter("with_components"));
        MultipartBody mp = (MultipartBody) r.body();
        assertEquals("lootImage.mp4", fileName(part(mp, "file")));
        JsonObject json = payload(mp);
        assertEquals(ComponentsV2.IS_COMPONENTS_V2, json.get("flags").getAsInt());
        assertNull(json.get("embeds"), "embeds are forbidden with IS_COMPONENTS_V2");
        assertNull(json.get("content"));
        assertEquals("LOOT", json.get("type").getAsString(), "Dink fields kept for custom consumers");
        String components = json.get("components").toString();
        assertTrue(components.contains("attachment://lootImage.mp4"), components);
        assertTrue(components.contains("Clip Tester has looted: 1 x Ruby"), components);
    }

    @Test
    void nonDiscordHostsKeepTheClassicPayload() throws Exception {
        when(config.clipInsideEmbed()).thenReturn(true);
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.mp4(MP4)));

        handler(recorder).createMessage(URL, true, true, body());

        Request r = next();
        assertNull(r.url().queryParameter("with_components"));
        JsonObject json = payload((MultipartBody) r.body());
        assertNull(json.get("components"));
        assertNotNull(json.get("embeds"));
    }

    @Test
    void rejectedComponentsFallBackToTheVideoAttachment() throws Exception {
        rejectComponents = true;
        when(config.clipInsideEmbed()).thenReturn(true);
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.mp4(MP4)));

        handler(recorder).createMessage(DISCORD_URL, true, true, body());

        Request first = next(), second = next();
        assertNoMoreRequests();
        assertEquals("true", first.url().queryParameter("with_components"));
        assertNull(second.url().queryParameter("with_components"));
        MultipartBody mp = (MultipartBody) second.body();
        assertNull(payload(mp).get("components"));
        assertNotNull(payload(mp).get("embeds"));
        assertArrayEquals(MP4, bytes(part(mp, "file").body()), "the clip still arrives");
    }

    @Test
    void gifClipsAndScreenshotsNeverUseComponents() throws Exception {
        when(config.clipInsideEmbed()).thenReturn(true);
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.gif(sampleGif())));

        handler(recorder).createMessage(DISCORD_URL, true, true, body());

        Request r = next();
        assertNull(r.url().queryParameter("with_components"));
        assertNotNull(payload((MultipartBody) r.body()).get("embeds"));
    }

    @Test
    void clipNameFollowsFilenameTemplate() throws Exception {
        when(config.screenshotFilenameTemplate()).thenReturn("%USERNAME%-%TYPE%");
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.gif(sampleGif())));

        handler(recorder).createMessage(URL, true, true, body());

        MultipartBody mp = (MultipartBody) next().body();
        String name = fileName(part(mp, "file"));
        assertTrue(name.endsWith(".gif") && !name.contains(".png"), name);
        assertEquals("attachment://" + name, embedImage(payload(mp)));
    }

    private void clanTemplate() {
        when(config.screenshotFilenameTemplate()).thenReturn("%USERNAME%_%CLAN%");
        when(config.sendClanName()).thenReturn(true);
        ClanChannel clan = mock(ClanChannel.class);
        when(clan.getName()).thenReturn("Clipz");
        when(client.getClanChannel(ClanID.CLAN)).thenReturn(clan);
    }

    @Test
    void clipNameWithClanTemplateMatchesEmbed() throws Exception {
        clanTemplate();
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.gif(sampleGif())));

        assertDoesNotThrow(() -> handler(recorder).createMessage(URL, true, true, body()));

        MultipartBody mp = (MultipartBody) next().body();
        assertEquals("attachment://" + fileName(part(mp, "file")), embedImage(payload(mp)));
    }

    @Test
    void clanTemplateNoLongerFailsLikeUpstream() throws Exception {
        // upstream NPEs on %CLAN% (embed computed before the clan name is set); the fork fixes it, also for screenshots
        clanTemplate();
        assertThrows(RuntimeException.class, () -> upstream().createMessage(URL, true, body()));
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(null));
        assertDoesNotThrow(() -> handler(recorder).createMessage(URL, true, false, body()));
    }

    @Test
    void clipFromAnotherThreadStillSends() throws Exception {
        CompletableFuture<dinkplugin.clip.Clip> later = new CompletableFuture<>();
        when(recorder.captureClip(anyInt())).thenReturn(later);
        handler(recorder).createMessage(URL, true, true, body());
        assertNull(captured.poll(100, TimeUnit.MILLISECONDS), "must wait for the clip");
        byte[] gif = sampleGif();
        Thread t = new Thread(() -> later.complete(dinkplugin.clip.Clip.gif(gif)), "fake-encoder");
        t.start();
        MultipartBody mp = (MultipartBody) next().body();
        assertEquals(GIF, part(mp, "file").body().contentType());
        t.join(5000);
    }

    // ------------------------------------------------------------------ fallback

    @Test
    void nullClipFallsBackToPngWithRenamedEmbed() throws Exception {
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(null));

        handler(recorder).createMessage(URL, true, true, body());

        Request r = next();
        assertNoMoreRequests();
        MultipartBody mp = (MultipartBody) r.body();
        MultipartBody.Part file = part(mp, "file");
        assertNotNull(file);
        assertEquals(PNG, file.body().contentType());
        assertEquals("lootImage.png", fileName(file));
        assertEquals("attachment://lootImage.png", embedImage(payload(mp)));
        // the bytes really are a png of the fallback frame
        BufferedImage decoded = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes(file.body())));
        assertNotNull(decoded);
        assertEquals(frame.getWidth(), decoded.getWidth());
        assertEquals(frame.getRGB(5, 7) & 0xFFFFFF, decoded.getRGB(5, 7) & 0xFFFFFF);
    }

    @Test
    void fallbackIsByteIdenticalToUpstreamScreenshot() throws Exception {
        when(config.screenshotFilenameTemplate()).thenReturn("%USERNAME%-%TYPE%");
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(null));

        handler(recorder).createMessage(URL, true, true, body());
        String ours = normalised(next());
        upstream().createMessage(URL, true, body());
        String theirs = normalised(next());

        assertEquals(theirs, ours);
    }

    @Test
    void fallbackScreenshotIsTakenAtNotificationTimeNotAfterTheClip() throws Exception {
        CompletableFuture<dinkplugin.clip.Clip> later = new CompletableFuture<>();
        when(recorder.captureClip(anyInt())).thenReturn(later);
        handler(recorder).createMessage(URL, true, true, body());
        // the frame must already have been requested, before the clip resolves
        verify(drawManager).requestNextFrameListener(any());
        later.complete(null);
        assertEquals(PNG, part((MultipartBody) next().body(), "file").body().contentType());
    }

    // ------------------------------------------------------------------ upstream equivalence

    @Test
    void sendClipFalseIsByteIdenticalToUpstreamWithImage() throws Exception {
        handler(recorder).createMessage(URL, true, false, body());
        String ours = normalised(next());
        upstream().createMessage(URL, true, body());
        String theirs = normalised(next());
        assertEquals(theirs, ours);
        verify(recorder, never()).captureClip(anyInt());
    }

    @Test
    void threeArgOverloadIsByteIdenticalToUpstream() throws Exception {
        handler(recorder).createMessage(URL, true, body());
        String ours = normalised(next());
        upstream().createMessage(URL, true, body());
        assertEquals(normalised(next()), ours);
        verify(recorder, never()).captureClip(anyInt());
    }

    @Test
    void sendImageFalseIsByteIdenticalToUpstreamEvenWithClipOn() throws Exception {
        handler(recorder).createMessage(URL, false, true, body());
        Request ours = next();
        upstream().createMessage(URL, false, body());
        Request theirs = next();
        assertFalse(ours.body() instanceof MultipartBody);
        assertEquals(normalised(theirs), normalised(ours));
        verify(recorder, never()).captureClip(anyInt());
    }

    @Test
    void sendClipFalseIsByteIdenticalToUpstreamWithPlainTextMode() throws Exception {
        when(config.discordRichEmbeds()).thenReturn(false);
        handler(recorder).createMessage(URL, true, false, body());
        String ours = normalised(next());
        upstream().createMessage(URL, true, body());
        assertEquals(normalised(next()), ours);
    }

    @Test
    void noRecorderBehavesLikeUpstream() throws Exception {
        handler(null).createMessage(URL, true, true, body());
        String ours = normalised(next());
        upstream().createMessage(URL, true, body());
        assertEquals(normalised(next()), ours);
    }

    @Test
    void screenshotOverrideKeepsItsImageAndSkipsTheClip() throws Exception {
        NotificationBody<?> withOverride = body().withScreenshotOverride(deterministicImage(40, 30));
        handler(recorder).createMessage(URL, true, true, withOverride);
        String ours = normalised(next());
        upstream().createMessage(URL, true, withOverride);
        assertEquals(normalised(next()), ours);
        verify(recorder, never()).captureClip(anyInt());
    }

    @Test
    void noImageEndpointGetsJsonOnlyEvenForClips() throws Exception {
        when(recorder.captureClip(anyInt())).thenReturn(CompletableFuture.completedFuture(dinkplugin.clip.Clip.gif(sampleGif())));
        handler(recorder).createMessage("https://api.fluxer.app/webhooks/1/x", true, true, body());
        Request r = next();
        assertFalse(r.body() instanceof MultipartBody);
        assertEquals("application/json; charset=utf-8", String.valueOf(r.body().contentType()));
    }
}
