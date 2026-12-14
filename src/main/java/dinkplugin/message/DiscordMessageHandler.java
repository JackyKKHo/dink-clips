package dinkplugin.message;

import com.google.gson.Gson;
import dinkplugin.DinkPlugin;
import dinkplugin.DinkPluginConfig;
import dinkplugin.clip.FrameRecorder;
import dinkplugin.domain.PlayerLookupService;
import dinkplugin.domain.SeasonalPolicy;
import dinkplugin.message.templating.Replacements;
import dinkplugin.message.templating.Template;
import dinkplugin.notifiers.data.NotificationData;
import dinkplugin.util.ConfigProxyAuth;
import dinkplugin.util.ConfigProxyServer;
import dinkplugin.util.ConfigUtil;
import dinkplugin.util.DiscordProfile;
import dinkplugin.util.Utils;
import dinkplugin.util.WorldUtils;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.clan.ClanChannel;
import net.runelite.api.clan.ClanID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.discord.DiscordService;
import net.runelite.client.ui.DrawManager;
import net.runelite.client.util.ImageCapture;
import net.runelite.client.util.ImageUtil;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.VisibleForTesting;

import javax.imageio.ImageIO;
import javax.inject.Inject;
import javax.inject.Singleton;
import java.awt.Image;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

@Slf4j
@Singleton
public class DiscordMessageHandler {

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final Collection<String> NO_IMAGE_ENDPOINTS = Set.of(
        "revolt.chat", "api.revolt.chat", "local.revolt.chat",
        "stoat.chat", "api.stoat.chat", "local.stoat.chat",
        "api.fluxer.app"
    );

    private final Gson gson;
    private final Client client;
    private final DrawManager drawManager;
    private final OkHttpClient httpClient;
    private final DinkPluginConfig config;
    private final ScheduledExecutorService executor;
    private final ClientThread clientThread;
    private final DiscordService discordService;
    private final ImageCapture imageCapture;

    /** field-injected so existing callers of the constructor (tests) keep working; null means no clips */
    @Inject
    @Nullable
    @VisibleForTesting
    FrameRecorder frameRecorder;

    @Inject
    @VisibleForTesting
    public DiscordMessageHandler(Gson gson, Client client, DrawManager drawManager, OkHttpClient httpClient, DinkPluginConfig config, ScheduledExecutorService executor, ClientThread clientThread, DiscordService discordService, ImageCapture imageCapture) {
        this.gson = gson;
        this.client = client;
        this.drawManager = drawManager;
        this.config = config;
        this.executor = executor;
        this.clientThread = clientThread;
        this.discordService = discordService;
        this.imageCapture = imageCapture;
        this.httpClient = httpClient.newBuilder()
            .addInterceptor(chain -> {
                Request request = chain.request().newBuilder()
                    .header("User-Agent", DinkPlugin.USER_AGENT)
                    .build();
                Interceptor.Chain updatedChain = chain
                    .withConnectTimeout(config.networkTimeout(), TimeUnit.SECONDS)
                    .withReadTimeout(config.networkTimeout(), TimeUnit.SECONDS);
                // Allow longer timeout when writing a screenshot file to overcome slow internet speeds
                if (request.body() instanceof MultipartBody && Utils.hasImage((MultipartBody) request.body())) {
                    updatedChain = chain.withWriteTimeout(Math.max(config.imageWriteTimeout(), 0), TimeUnit.SECONDS);
                }
                return updatedChain.proceed(request);
            })
            .addInterceptor(chain -> {
                Request request = chain.request();
                Response response = chain.proceed(request);
                String method = request.method();
                // http status code 307 can be useful for custom webhook handlers to redirect requests as seen in https://github.com/pajlads/DinkPlugin/issues/482
                // however, runelite uses okhttp 3.14.9, which does not follow RFC 7231 for code 307 (or RFC 7238 for code 308).
                // while this was fixed in okhttp 4.6.0 (released on 2020-04-28), we need this interceptor to patch this issue for now
                if (!method.equals("GET") && !method.equals("HEAD")) {
                    int code = response.code();
                    if (code == 307 || code == 308) {
                        String redirectUrl = response.header("Location");
                        if (redirectUrl != null) {
                            Request updatedRequest = request.newBuilder().url(redirectUrl).build();
                            return chain.proceed(updatedRequest);
                        }
                    }
                }
                return response;
            })
            .proxySelector(new ConfigProxyServer(config))
            .proxyAuthenticator(new ConfigProxyAuth(config))
            .build();
    }

    public void createMessage(String webhookUrl, boolean sendImage, @NonNull NotificationBody<?> inputBody) {
        // private delegate (not the public overload) so mockito spies in tests see exactly one call
        this.doCreateMessage(webhookUrl, sendImage, false, inputBody);
    }

    /**
     * @param sendClip when {@code sendImage} is also true, attach a 5 second animated GIF instead of a screenshot.
     *                 A screenshot is still grabbed at the moment of the notification and used if the clip fails.
     */
    public void createMessage(String webhookUrl, boolean sendImage, boolean sendClip, @NonNull NotificationBody<?> inputBody) {
        this.doCreateMessage(webhookUrl, sendImage, sendClip, inputBody);
    }

    private void doCreateMessage(String webhookUrl, boolean sendImage, boolean sendClip, @NonNull NotificationBody<?> inputBody) {
        if (StringUtils.isBlank(webhookUrl)) return;

        Collection<HttpUrl> urlList = Arrays.stream(StringUtils.split(webhookUrl, '\n'))
            .filter(StringUtils::isNotBlank)
            .map(HttpUrl::parse)
            .filter(Objects::nonNull)
            .filter(url -> !"example.com".equalsIgnoreCase(url.host()))
            .collect(Collectors.toList());
        if (urlList.isEmpty()) return;

        FrameRecorder recorder = frameRecorder;
        boolean clip = sendImage && sendClip && recorder != null && mBodyAllowsClip(inputBody);
        NotificationBody<?> mBody = enrichBody(inputBody, sendImage, clip ? "gif" : "png");
        if (clip) {
            // grab the fallback screenshot now, at the moment of the notification
            CompletableFuture<Image> fallbackFrame = new CompletableFuture<>();
            Utils.captureScreenshot(client, clientThread, drawManager, imageCapture, executor, config, fallbackFrame::complete);
            recorder.captureClip(Embed.MAX_IMAGE_SIZE).thenAccept(encoded -> {
                if (encoded != null) {
                    // a video can't be a classic embed image: on Discord it goes inside a components v2 container
                    // (falling back to a separate playable attachment), elsewhere it's a plain attachment
                    NotificationBody<?> clipBody = encoded.isVideo() ? withImageName(mBody, null) : mBody;
                    boolean videoInEmbed = encoded.isVideo() && config.clipInsideEmbed();
                    sendToMultiple(urlList, clipBody, RequestBody.create(MediaType.parse(encoded.getMimeType()), encoded.getBytes()), videoInEmbed);
                    return;
                }
                log.debug("Clip unavailable for {}; sending a screenshot instead", mBody.getType());
                NotificationBody<?> pngBody = withImageName(mBody, computeScreenshotName(config.screenshotFilenameTemplate(), mBody, "png"));
                processScreenshot(fallbackFrame, config.screenshotScale() / 100.0)
                    .thenApply(image -> RequestBody.create(MediaType.parse("image/" + image.getKey()), image.getValue()))
                    .exceptionally(e -> {
                        log.warn("There was an error creating bytes from captured image", e);
                        return null;
                    })
                    .thenAccept(image -> sendToMultiple(urlList, pngBody, image));
            });
        } else if (sendImage) {
            // optionally hide chat for privacy in screenshot
            captureScreenshot(config.screenshotScale() / 100.0, mBody.getScreenshotOverride())
                .thenApply(image ->
                    RequestBody.create(MediaType.parse("image/" + image.getKey()), image.getValue())
                )
                .exceptionally(e -> {
                    log.warn("There was an error creating bytes from captured image", e);
                    return null;
                })
                .thenAccept(image -> sendToMultiple(urlList, mBody, image));
        } else {
            sendToMultiple(urlList, mBody, null);
        }
    }

    private void sendToMultiple(Collection<HttpUrl> urls, NotificationBody<?> body, @Nullable RequestBody image) {
        sendToMultiple(urls, body, image, false);
    }

    /** @param videoInEmbed send {@code image} (a video) inside a components v2 container, to Discord URLs */
    private void sendToMultiple(Collection<HttpUrl> urls, NotificationBody<?> body, @Nullable RequestBody image, boolean videoInEmbed) {
        urls.forEach(url -> {
            RequestBody img = image == null || NO_IMAGE_ENDPOINTS.contains(url.host()) ? null : image;
            boolean v2 = videoInEmbed && img != null && ComponentsV2.supports(url);
            executor.execute(() -> sendMessage(url, injectThreadName(url, body, false), img, 0, v2));
        });
    }

    private void sendMessage(HttpUrl url, NotificationBody<?> mBody, @Nullable RequestBody image, int attempt, boolean v2) {
        BiConsumer<NotificationBody<?>, Throwable> retry = (body, e) -> {
            String urlString = url.toString();
            String censoredUrl = Utils.truncate(urlString, urlString.length() / 2) +
                (urlString.length() > 20 ? urlString.substring(urlString.length() - urlString.length() / 20) : "");

            log.trace("Failed to send webhook message to {} on attempt {}", urlString, attempt, e);

            if (attempt == 0) {
                log.warn("There was an error sending the {} webhook message to {}", mBody.getType(), censoredUrl, e);
            }

            int maxRetries = config.maxRetries();
            if (attempt < maxRetries) {
                long baseDelay = config.baseRetryDelay();
                if (baseDelay > 0) {
                    long delay = baseDelay * (1L << Math.min(attempt, 16)); // exponential backoff
                    executor.schedule(() -> sendMessage(url, body, image, attempt + 1, v2), delay, TimeUnit.MILLISECONDS);
                    log.debug("Scheduled webhook message for retry in {} milliseconds", delay);
                } else {
                    log.debug("Skipping retry attempts for failed webhook since base delay is not positive");
                }
            } else if (maxRetries > 0) {
                log.warn("Exhausted retry attempts when sending the {} webhook message to {}", mBody.getType(), censoredUrl, e);
            } else {
                log.debug("Skipping retry attempts for failed webhook since max retries is not positive");
            }
        };

        Request request = new Request.Builder()
            .url(v2 ? ComponentsV2.withComponents(url) : url)
            .post(createBody(mBody, image, v2))
            .build();

        httpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(@NotNull Call call, @NotNull IOException e) {
                retry.accept(mBody, e);
            }

            @Override
            public void onResponse(@NotNull Call call, @NotNull Response response) throws IOException {
                if (response.isSuccessful()) {
                    log.trace("Successfully sent webhook message to {} after {} attempts", url, attempt + 1);

                    if (response.body() != null) {
                        response.close();
                    }
                } else {
                    String body = response.body() != null ? response.body().string() : null;

                    // Update thread_name to comply with discord forum channel specification
                    if (response.code() == 400 && "application/json".equals(response.header("Content-Type"))) {
                        DiscordErrorMessage error = gson.fromJson(body, DiscordErrorMessage.class);

                        // "Webhooks posted to forum channels must have a thread_name or thread_id"
                        if (error.getCode() == 220001) {
                            retry.accept(
                                injectThreadName(url, mBody, true),
                                new RuntimeException(error.getMessage())
                            );
                            return;
                        }

                        // "Webhooks can only create threads in forum channels"
                        if (error.getCode() == 220003) {
                            retry.accept(mBody.withThreadName(null), new RuntimeException(error.getMessage()));
                            return;
                        }
                    }

                    // Discord refused the components v2 layout: send the classic embed with the video attached
                    if (v2 && response.code() == 400) {
                        log.warn("Discord rejected the clip-inside-embed message ({}); sending the video as an attachment instead", body);
                        executor.execute(() -> sendMessage(url, mBody, image, attempt, false));
                        return;
                    }

                    // retry with no change to NotificationBody
                    retry.accept(mBody, new RuntimeException(String.format("Received unsuccessful http response: %d - %s - %s", response.code(), response.message(), body)));
                }
            }
        });
    }

    private NotificationBody<?> enrichBody(NotificationBody<?> mBody, boolean sendImage, String imageExtension) {
        if (mBody.getPlayerName() == null) {
            mBody = mBody.withPlayerName(Utils.getPlayerName(client));
        }

        if (mBody.getAccountType() == null) {
            mBody = mBody.withAccountType(Utils.getAccountType(client));
        }

        if (mBody.getDinkAccountHash() == null) {
            long id = client.getAccountHash();
            if (id != -1) {
                mBody = mBody.withDinkAccountHash(Utils.dinkHash(id));
            }
        }

        if (config.seasonalPolicy() != SeasonalPolicy.REJECT && !mBody.isSeasonalWorld() && WorldUtils.isSeasonal(client)) {
            mBody = mBody.withSeasonalWorld(true);
        }

        NotificationBody.NotificationBodyBuilder<?> builder = mBody.toBuilder();

        if (config.includeLocation()) {
            if (mBody.getWorld() == null) {
                builder.world(client.getWorld());
            }

            if (mBody.getWorldTypes() == null) {
                builder.worldTypes(client.getWorldType());
            }

            if (mBody.getRegionId() == null) {
                var loc = WorldUtils.getLocation(client);
                if (loc != null) {
                    builder.regionId(loc.getRegionID());
                }
            }
        }

        if (config.sendDiscordUser()) {
            builder.discordUser(DiscordProfile.of(discordService.getCurrentUser()));
        }

        if (config.sendClanName()) {
            ClanChannel clan = client.getClanChannel(ClanID.CLAN);
            if (clan != null) {
                builder.clanName(clan.getName());
            }
        }

        if (config.sendGroupIronClanName()) {
            ClanChannel gim = client.getClanChannel(ClanID.GROUP_IRONMAN);
            if (gim != null) {
                builder.groupIronClanName(gim.getName());
            }
        }

        if (config.discordRichEmbeds()) {
            // use the enriched state (e.g. clan name) so the embed's attachment name matches the uploaded file name
            builder.embeds(computeEmbeds(builder.build(), sendImage, imageExtension, config));
        } else {
            var prefix = mBody.isSeasonalWorld() ? "[Seasonal] " : "";
            builder.computedDiscordContent(prefix + mBody.getText().evaluate(false));
        }

        return builder.build();
    }

    private NotificationBody<?> injectThreadName(HttpUrl url, NotificationBody<?> mBody, boolean force) {
        Collection<String> queryParams = url.queryParameterNames();
        if (force || (queryParams.contains("forum") && !queryParams.contains("thread_id"))) {
            String type = mBody.isSeasonalWorld() ? "Seasonal - " + mBody.getType().getTitle() : mBody.getType().getTitle();
            String threadName = Template.builder()
                .template(config.threadNameTemplate())
                .replacementBoundary("%")
                .replacement("%TYPE%", Replacements.ofText(type))
                .replacement("%MESSAGE%", mBody.getText())
                .replacement("%USERNAME%", Replacements.ofText(mBody.getPlayerName()))
                .build()
                .evaluate(false);
            Long[] appliedTags = ConfigUtil.readDelimited(url.queryParameter("applied_tags"))
                .map(tag -> {
                    try {
                        return Long.parseLong(tag);
                    } catch (NumberFormatException ignored) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .toArray(Long[]::new);
            return mBody.toBuilder()
                .threadName(Utils.truncate(StringUtils.normalizeSpace(threadName), NotificationBody.MAX_THREAD_NAME_LENGTH))
                .appliedTags(appliedTags)
                .build();
        }
        return mBody;
    }

    private RequestBody createBody(NotificationBody<?> mBody, @Nullable RequestBody image, boolean v2) {
        if (image != null) {
            MediaType type = image.contentType();
            String extension = MediaType.parse("image/gif").equals(type) ? "gif"
                : MediaType.parse("video/mp4").equals(type) ? "mp4" : "png";
            String screenshotFileName = computeScreenshotName(config.screenshotFilenameTemplate(), mBody, extension);
            String payload = v2 ? ComponentsV2.payload(gson, mBody, screenshotFileName) : gson.toJson(mBody);
            return new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", payload)
                .addFormDataPart("file", screenshotFileName, image)
                .build();
        }

        return RequestBody.create(JSON, gson.toJson(mBody));
    }

    /**
     * Dink's screenshot file name, with the extension swapped to {@code extension}.
     * Note: a png name is kept even when the bytes end up as jpeg (Discord sniffs the content), as upstream does.
     */
    @VisibleForTesting
    static String computeScreenshotName(String template, NotificationBody<?> mBody, String extension) {
        String name = computeScreenshotName(template, mBody);
        return "png".equals(extension) ? name : StringUtils.removeEnd(name, ".png") + "." + extension;
    }

    private static String computeScreenshotName(String template, NotificationBody<?> mBody) {
        String screenshotFileName = mBody.getType().getScreenshot();
        if (StringUtils.isBlank(template)) {
            return screenshotFileName;
        }

        String evaluated = Template.builder()
            .template(template.trim())
            .replacementBoundary("%")
            .replacement("%USERNAME%", Replacements.ofText(mBody.getPlayerName()))
            .replacement("%TYPE%", Replacements.ofText(mBody.getType().getTitle()))
            // clan name may be null here (embeds are computed before enrichment applies it); upstream NPE'd
            .replacement("%CLAN%", Replacements.ofText(StringUtils.defaultString(mBody.getClanName())))
            .build()
            .evaluate(false);

        screenshotFileName = Utils.sanitize(evaluated).replaceAll("[^a-zA-Z0-9._-]+", "_");

        if (!screenshotFileName.endsWith(".png")) {
            screenshotFileName += ".png";
        }

        return screenshotFileName;
    }

    /**
     * Captures the next frame and applies the specified rescaling
     * while abiding by {@link Embed#MAX_IMAGE_SIZE}.
     *
     * @param scalePercent {@link DinkPluginConfig#screenshotScale()} divided by 100.0
     * @param screenshotOverride an optional image to use instead of grabbing a frame from {@link DrawManager}
     * @return future of the image byte array by the image format name
     * @apiNote scalePercent should be in (0, 1]
     * @implNote the image format is either "png" (lossless) or "jpeg" (lossy), both of which can be used in MIME type
     */
    private CompletableFuture<Map.Entry<String, byte[]>> captureScreenshot(double scalePercent, @Nullable Image screenshotOverride) {
        CompletableFuture<Image> future = new CompletableFuture<>();
        if (screenshotOverride != null) {
            future.complete(screenshotOverride);
        } else {
            Utils.captureScreenshot(client, clientThread, drawManager, imageCapture, executor, config, future::complete);
        }
        return processScreenshot(future, scalePercent);
    }

    private CompletableFuture<Map.Entry<String, byte[]>> processScreenshot(CompletableFuture<Image> future, double scalePercent) {
        return future.thenApplyAsync(ImageUtil::bufferedImageFromImage, executor)
            .thenApply(input -> Utils.rescale(input, scalePercent))
            .thenApply(image -> {
                try {
                    String format = "png"; // lossless
                    return Pair.of(format, Utils.convertImageToByteArray(image, format));
                } catch (IOException e) {
                    throw new CompletionException("Could not convert image to byte array", e);
                }
            })
            .thenApply(pair -> {
                byte[] bytes = pair.getValue();
                int n = bytes.length;
                if (n <= Embed.MAX_IMAGE_SIZE)
                    return pair; // already compliant; no further rescale necessary

                // calculate scale factor to comply with MAX_IMAGE_SIZE
                double factor = Math.sqrt(1.0 * Embed.MAX_IMAGE_SIZE / n);

                // bytes => original image => rescaled image => updated bytes
                try (InputStream is = new ByteArrayInputStream(bytes)) {
                    String format = "jpeg"; // lossy
                    BufferedImage rescaled = Utils.rescale(ImageIO.read(is), factor);
                    return Pair.of(format, Utils.convertImageToByteArray(rescaled, format));
                } catch (Exception e) {
                    throw new CompletionException("Failed to resize image below Discord size limit", e);
                }
            });
    }

    /** notifications that bring their own image (e.g. trade screenshots) keep it */
    private static boolean mBodyAllowsClip(NotificationBody<?> body) {
        return body.getScreenshotOverride() == null;
    }

    /**
     * Points the main embed's image at {@code fileName} (used when a clip falls back to a png),
     * or removes it when {@code fileName} is null (video attachments can't be embed images).
     */
    private static NotificationBody<?> withImageName(NotificationBody<?> body, @Nullable String fileName) {
        List<Embed> embeds = body.getEmbeds();
        if (embeds == null || embeds.isEmpty() || embeds.get(0).getImage() == null) return body;
        List<Embed> copy = new ArrayList<>(embeds);
        copy.set(0, copy.get(0).toBuilder().image(fileName == null ? null : new Embed.UrlEmbed("attachment://" + fileName)).build());
        return body.withEmbeds(copy);
    }

    private static List<Embed> computeEmbeds(@NotNull NotificationBody<?> body, boolean screenshot, String imageExtension, DinkPluginConfig config) {
        NotificationType type = body.getType();
        NotificationData extra = body.getExtra();
        String footerText = body.getCustomFooter() != null ? body.getCustomFooter() : config.embedFooterText();
        String footerIcon = config.embedFooterIcon();
        PlayerLookupService playerLookupService = config.playerLookupService();

        Author author = Author.builder()
            .name(body.getPlayerName())
            .url(playerLookupService.getPlayerUrl(body.getPlayerName()))
            .iconUrl(Utils.getChatBadge(body.getAccountType(), body.isSeasonalWorld(), config))
            .build();
        Footer footer = StringUtils.isBlank(footerText) ? null : Footer.builder()
            .text(Utils.truncate(footerText, Embed.MAX_FOOTER_LENGTH))
            .iconUrl(StringUtils.isBlank(footerIcon) ? null : footerIcon)
            .build();
        String title = body.getCustomTitle() != null ? body.getCustomTitle() : type.getTitle();
        String thumbnail = body.getThumbnailUrl() != null
            ? body.getThumbnailUrl()
            : type.getThumbnail();

        List<Embed> embeds = new ArrayList<>(body.getEmbeds() != null ? body.getEmbeds().subList(0, Math.min(body.getEmbeds().size(), Embed.MAX_EMBEDS - 1)) : Collections.emptyList());
        embeds.add(0,
            Embed.builder()
                .author(author)
                .color(config.embedColor())
                .title(Utils.truncate(body.isSeasonalWorld() ? "[Seasonal] " + title : title, Embed.MAX_TITLE_LENGTH))
                .description(Utils.truncate(body.getText().evaluate(config.discordRichEmbeds()), Embed.MAX_DESCRIPTION_LENGTH))
                .image(screenshot ? new Embed.UrlEmbed("attachment://" + computeScreenshotName(config.screenshotFilenameTemplate(), body, imageExtension)) : null)
                .thumbnail(new Embed.UrlEmbed(thumbnail))
                .fields(extra != null ? extra.getFields() : Collections.emptyList())
                .footer(footer)
                .timestamp(footer != null ? Instant.now() : null)
                .build()
        );
        return embeds;
    }

}
