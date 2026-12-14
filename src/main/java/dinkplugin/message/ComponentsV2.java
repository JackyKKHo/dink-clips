package dinkplugin.message;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dinkplugin.util.Utils;
import okhttp3.HttpUrl;
import org.apache.commons.lang3.StringUtils;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Rebuilds Dink's embed as a Discord "components v2" message, so a video clip can sit <i>inside</i> the
 * notification (a classic embed can only hold images; a video there would be a separate attachment).
 * <p>
 * Layout, in one container tinted with the embed colour:
 * <pre>
 *   -# author                                   ┐
 *   ### title                                   │ section, with the embed thumbnail as its accessory
 *   description                                 ┘
 *   **field**  value  (one text block)
 *   [video]                                       media gallery (attachment://clip.mp4)
 *   [item icons]                                  media gallery, if the notification had image-only embeds
 *   ─────────
 *   -# footer · timestamp
 * </pre>
 * Every Dink field (type, extra, playerName, ...) is kept for custom webhook consumers; only {@code content}
 * and {@code embeds} are replaced, as the {@code IS_COMPONENTS_V2} flag forbids them.
 *
 * @see <a href="https://docs.discord.com/developers/components/reference">Component reference</a>
 */
public final class ComponentsV2 {

    public static final int IS_COMPONENTS_V2 = 1 << 15;
    /** total characters across all text displays in one message */
    static final int MAX_TEXT = 4000;
    static final int MAX_GALLERY_ITEMS = 10;

    private static final int CONTAINER = 17, TEXT = 10, SECTION = 9, THUMBNAIL = 11, GALLERY = 12, SEPARATOR = 14;

    private ComponentsV2() {
    }

    /** Only Discord understands components; other webhook consumers keep the classic payload. */
    public static boolean supports(HttpUrl url) {
        String host = url.host();
        return host.equals("discord.com") || host.endsWith(".discord.com")
            || host.equals("discordapp.com") || host.endsWith(".discordapp.com");
    }

    /** Execute Webhook ignores components on user-created webhooks unless this query parameter is set. */
    public static HttpUrl withComponents(HttpUrl url) {
        return url.newBuilder().setQueryParameter("with_components", "true").build();
    }

    /**
     * @param videoName the multipart file name of the uploaded video
     * @return the JSON payload ({@code payload_json}) for a components v2 webhook message
     */
    public static String payload(Gson gson, NotificationBody<?> body, String videoName) {
        JsonObject json = gson.toJsonTree(body).getAsJsonObject();
        json.remove("content");
        json.remove("embeds");
        json.addProperty("flags", IS_COMPONENTS_V2);
        json.add("components", components(body, videoName));
        return gson.toJson(json);
    }

    static JsonArray components(NotificationBody<?> body, String videoName) {
        Budget text = new Budget();
        JsonArray top = new JsonArray();
        List<Embed> embeds = body.getEmbeds() != null ? body.getEmbeds() : List.of();
        Embed main = embeds.isEmpty() ? null : embeds.get(0);

        // plain-text mode (rich embeds off), or a mention prefix: the message content goes first
        if (StringUtils.isNotBlank(body.getComputedDiscordContent())) {
            JsonObject t = text(text.take(body.getComputedDiscordContent()));
            if (t != null) top.add(t);
        }

        JsonArray inner = new JsonArray();
        if (main != null) {
            StringBuilder head = new StringBuilder();
            Author author = main.getAuthor();
            if (author != null && StringUtils.isNotBlank(author.getName())) {
                String name = author.getName();
                head.append("-# ").append(StringUtils.isNotBlank(author.getUrl()) ? "[" + name + "](" + author.getUrl() + ")" : name).append('\n');
            }
            if (StringUtils.isNotBlank(main.getTitle())) head.append("### ").append(main.getTitle()).append('\n');
            if (StringUtils.isNotBlank(main.getDescription())) head.append(main.getDescription());
            JsonObject headText = text(text.take(head.toString().trim()));
            String thumb = main.getThumbnail() != null ? main.getThumbnail().getUrl() : null;
            if (headText != null && StringUtils.isNotBlank(thumb)) {
                JsonObject section = component(SECTION);
                JsonArray sectionText = new JsonArray();
                sectionText.add(headText);
                section.add("components", sectionText);
                JsonObject accessory = component(THUMBNAIL);
                accessory.add("media", media(thumb));
                section.add("accessory", accessory);
                inner.add(section);
            } else if (headText != null) {
                inner.add(headText);
            }

            if (main.getFields() != null && !main.getFields().isEmpty()) {
                StringBuilder fields = new StringBuilder();
                for (Field f : main.getFields()) {
                    fields.append("**").append(f.getName()).append("**\n").append(f.getValue()).append('\n');
                }
                JsonObject t = text(text.take(fields.toString().trim()));
                if (t != null) inner.add(t);
            }
        }

        // the clip itself, inside the container
        JsonArray video = new JsonArray();
        video.add(galleryItem("attachment://" + videoName));
        inner.add(gallery(video));

        // image-only embeds (e.g. item icons) and any text the extra embeds carried
        JsonArray images = new JsonArray();
        for (int i = 1; i < embeds.size(); i++) {
            Embed e = embeds.get(i);
            String extra = (StringUtils.defaultString(e.getTitle()) + "\n" + StringUtils.defaultString(e.getDescription())).trim();
            if (!extra.isEmpty()) {
                JsonObject t = text(text.take(extra));
                if (t != null) inner.add(t);
            }
            if (e.getImage() != null && StringUtils.isNotBlank(e.getImage().getUrl()) && images.size() < MAX_GALLERY_ITEMS) {
                images.add(galleryItem(e.getImage().getUrl()));
            }
        }
        if (images.size() > 0) inner.add(gallery(images));

        if (main != null) {
            List<String> foot = new ArrayList<>(2);
            if (main.getFooter() != null && StringUtils.isNotBlank(main.getFooter().getText())) foot.add(main.getFooter().getText());
            if (main.getTimestamp() != null) foot.add("<t:" + main.getTimestamp().getEpochSecond() + ":f>");
            if (!foot.isEmpty()) {
                JsonObject t = text(text.take("-# " + String.join(" · ", foot)));
                if (t != null) {
                    JsonObject sep = component(SEPARATOR);
                    sep.addProperty("divider", true);
                    sep.addProperty("spacing", 1);
                    inner.add(sep);
                    inner.add(t);
                }
            }
        }

        JsonObject container = component(CONTAINER);
        if (main != null && main.getColor() != null) container.addProperty("accent_color", main.getColor().getRGB() & 0xFFFFFF);
        container.add("components", inner);
        top.add(container);
        return top;
    }

    /** Hands out the 4000-character text allowance in order, truncating whatever no longer fits. */
    private static final class Budget {
        private int left = MAX_TEXT;

        @Nullable
        String take(String s) {
            if (s == null || s.isEmpty() || left <= 0) return null;
            String out = s.length() <= left ? s : Utils.truncate(s, left);
            left -= out.length();
            return out;
        }
    }

    @Nullable
    private static JsonObject text(@Nullable String content) {
        if (StringUtils.isBlank(content)) return null;
        JsonObject t = component(TEXT);
        t.addProperty("content", content);
        return t;
    }

    private static JsonObject gallery(JsonArray items) {
        JsonObject g = component(GALLERY);
        g.add("items", items);
        return g;
    }

    private static JsonObject galleryItem(String url) {
        JsonObject item = new JsonObject();
        item.add("media", media(url));
        return item;
    }

    private static JsonElement media(String url) {
        JsonObject m = new JsonObject();
        m.addProperty("url", url);
        return m;
    }

    private static JsonObject component(int type) {
        JsonObject c = new JsonObject();
        c.addProperty("type", type);
        return c;
    }
}
