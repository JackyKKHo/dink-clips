package dinkplugin.message;

import net.runelite.http.api.RuneLiteAPI;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.awt.Color;
import java.io.File;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;

/**
 * Opt-in: posts one real components v2 test message (with a small video) to the webhook in
 * DINK_V2_WEBHOOK, using the same payload code as the plugin. Prints Discord's answer.
 */
@EnabledIfEnvironmentVariable(named = "DINK_V2_WEBHOOK", matches = "https://.+")
class ComponentsV2LiveTest {

    @Test
    void postTestMessage() throws Exception {
        HttpUrl url = HttpUrl.get(System.getenv("DINK_V2_WEBHOOK"));
        byte[] video = Files.readAllBytes(new File(System.getenv("DINK_V2_VIDEO")).toPath());
        NotificationBody<?> body = NotificationBody.builder()
            .type(NotificationType.LOOT)
            .text(dinkplugin.message.templating.Template.builder().template("test").build())
            .embeds(List.of(Embed.builder()
                .author(Author.builder().name("Dink clips test").build())
                .title("TEST - video inside embed")
                .description("Test message from the dink-clips fork (components v2 layout). Not a real drop.")
                .color(new Color(0xEC, 0x4C, 0x9C))
                .thumbnail(new Embed.UrlEmbed("https://oldschool.runescape.wiki/images/Ruby_detail.png"))
                .fields(List.of(new Field("Total Value", "```\n1,000 gp\n```")))
                .footer(Footer.builder().text("Powered by Dink").build())
                .timestamp(Instant.now())
                .build()))
            .build();
        String name = "lootImage.mp4";
        RequestBody multipart = new MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("payload_json", ComponentsV2.payload(RuneLiteAPI.GSON, body, name))
            .addFormDataPart("file", name, RequestBody.create(MediaType.parse("video/mp4"), video))
            .build();
        HttpUrl target = ComponentsV2.withComponents(url).newBuilder().setQueryParameter("wait", "true").build();
        try (Response r = new OkHttpClient().newCall(new Request.Builder().url(target).post(multipart).build()).execute()) {
            String text = r.body() != null ? r.body().string() : "";
            // print only the status, flags and attachment/component summary (no ids or tokens)
            System.out.println("[v2live] status " + r.code());
            if (!r.isSuccessful()) System.out.println("[v2live] error " + text);
            else {
                com.google.gson.JsonObject msg = new com.google.gson.JsonParser().parse(text).getAsJsonObject();
                System.out.println("[v2live] flags " + msg.get("flags"));
                System.out.println("[v2live] attachments " + msg.getAsJsonArray("attachments").size());
                // the gallery's resolved media (proxy url and ids stripped): shows whether Discord kept the video
                String comps = msg.get("components").toString()
                    .replaceAll("https://[^\"]+", "<url>").replaceAll("\"(id|attachment_id)\":\"?\\d+\"?", "\"$1\":0");
                System.out.println("[v2live] components " + comps);
            }
        }
    }
}
