package dinkplugin.message;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.runelite.http.api.RuneLiteAPI;
import okhttp3.HttpUrl;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ComponentsV2Test {

    private static NotificationBody<?> body(String description, String fieldValue, int itemIcons) {
        List<Embed> embeds = new ArrayList<>();
        embeds.add(Embed.builder()
            .author(Author.builder().name("Clip Tester").url("https://example.org/p").build())
            .title("Loot Drop")
            .description(description)
            .color(new Color(0xEC, 0x4C, 0x9C))
            .thumbnail(new Embed.UrlEmbed("https://example.org/thumb.png"))
            .fields(List.of(new Field("Total Value", fieldValue)))
            .footer(Footer.builder().text("Powered by Dink").build())
            .timestamp(Instant.ofEpochSecond(1_700_000_000L))
            .build());
        for (int i = 0; i < itemIcons; i++) embeds.add(Embed.ofImage("https://example.org/item" + i + ".png"));
        return NotificationBody.builder()
            .type(NotificationType.LOOT)
            .text(dinkplugin.message.templating.Template.builder().template("x").build())
            .playerName("Clip Tester")
            .embeds(embeds)
            .build();
    }

    private static JsonObject parse(NotificationBody<?> b) {
        return new JsonParser().parse(ComponentsV2.payload(RuneLiteAPI.GSON, b, "clip.mp4")).getAsJsonObject();
    }

    private static List<JsonObject> flatten(JsonArray arr, List<JsonObject> out) {
        for (JsonElement e : arr) {
            JsonObject o = e.getAsJsonObject();
            out.add(o);
            if (o.has("components")) flatten(o.getAsJsonArray("components"), out);
            if (o.has("accessory")) out.add(o.getAsJsonObject("accessory"));
        }
        return out;
    }

    @Test
    void layoutPutsTheVideoInsideATintedContainer() {
        JsonObject json = parse(body("**Clip Tester** has looted: 1 x Ruby", "```\n1,000 gp\n```", 0));
        assertEquals(1 << 15, json.get("flags").getAsInt());
        assertNull(json.get("embeds"));
        assertEquals("Clip Tester", json.get("playerName").getAsString());

        JsonArray top = json.getAsJsonArray("components");
        assertEquals(1, top.size());
        JsonObject container = top.get(0).getAsJsonObject();
        assertEquals(17, container.get("type").getAsInt());
        assertEquals(0xEC4C9C, container.get("accent_color").getAsInt());

        JsonArray inner = container.getAsJsonArray("components");
        JsonObject section = inner.get(0).getAsJsonObject();
        assertEquals(9, section.get("type").getAsInt());
        String head = section.getAsJsonArray("components").get(0).getAsJsonObject().get("content").getAsString();
        assertEquals("-# [Clip Tester](https://example.org/p)\n### Loot Drop\n**Clip Tester** has looted: 1 x Ruby", head);
        assertEquals("https://example.org/thumb.png", section.getAsJsonObject("accessory").getAsJsonObject("media").get("url").getAsString());

        assertEquals("**Total Value**\n```\n1,000 gp\n```", inner.get(1).getAsJsonObject().get("content").getAsString());
        JsonObject gallery = inner.get(2).getAsJsonObject();
        assertEquals(12, gallery.get("type").getAsInt());
        assertEquals("attachment://clip.mp4", gallery.getAsJsonArray("items").get(0).getAsJsonObject().getAsJsonObject("media").get("url").getAsString());
        assertEquals(14, inner.get(3).getAsJsonObject().get("type").getAsInt());
        assertEquals("-# Powered by Dink · <t:1700000000:f>", inner.get(4).getAsJsonObject().get("content").getAsString());
    }

    @Test
    void itemIconEmbedsBecomeASecondGalleryCappedAtTen() {
        JsonObject json = parse(body("d", "v", 12));
        List<JsonObject> all = flatten(json.getAsJsonArray("components"), new ArrayList<>());
        long galleries = all.stream().filter(o -> o.get("type").getAsInt() == 12).count();
        assertEquals(2, galleries);
        JsonObject icons = all.stream().filter(o -> o.get("type").getAsInt() == 12).skip(1).findFirst().get();
        assertEquals(ComponentsV2.MAX_GALLERY_ITEMS, icons.getAsJsonArray("items").size());
        assertTrue(all.size() <= 40, "Discord allows 40 components: " + all.size());
    }

    @Test
    void textStaysWithinDiscordsTotalLimit() {
        String longText = "word ".repeat(1500); // 7500 chars
        JsonObject json = parse(body(longText, longText, 0));
        int total = 0;
        for (JsonObject o : flatten(json.getAsJsonArray("components"), new ArrayList<>())) {
            if (o.get("type").getAsInt() == 10) total += o.get("content").getAsString().length();
        }
        assertTrue(total <= ComponentsV2.MAX_TEXT, "text total " + total);
        // the video is never dropped to make room
        assertTrue(json.get("components").toString().contains("attachment://clip.mp4"));
    }

    @Test
    void plainTextModeStillShowsTheMessage() {
        NotificationBody<?> b = NotificationBody.builder()
            .type(NotificationType.LOOT)
            .text(dinkplugin.message.templating.Template.builder().template("x").build())
            .computedDiscordContent("Clip Tester has looted: 1 x Ruby")
            .build();
        JsonObject json = parse(b);
        JsonArray top = json.getAsJsonArray("components");
        assertEquals("Clip Tester has looted: 1 x Ruby", top.get(0).getAsJsonObject().get("content").getAsString());
        assertTrue(top.get(1).toString().contains("attachment://clip.mp4"));
        assertNull(json.get("content"));
    }

    @Test
    void onlyDiscordHostsAreSupported() {
        assertTrue(ComponentsV2.supports(HttpUrl.get("https://discord.com/api/webhooks/1/t")));
        assertTrue(ComponentsV2.supports(HttpUrl.get("https://canary.discord.com/api/webhooks/1/t")));
        assertTrue(ComponentsV2.supports(HttpUrl.get("https://discordapp.com/api/webhooks/1/t")));
        assertFalse(ComponentsV2.supports(HttpUrl.get("https://notdiscord.com/api/webhooks/1/t")));
        assertFalse(ComponentsV2.supports(HttpUrl.get("https://example.org/hook")));
        assertEquals("true", ComponentsV2.withComponents(HttpUrl.get("https://discord.com/api/webhooks/1/t?thread_id=5")).queryParameter("with_components"));
    }
}
