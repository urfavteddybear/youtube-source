package dev.lavalink.youtube.clients;

import com.sedmelluq.discord.lavaplayer.tools.FriendlyException;
import com.sedmelluq.discord.lavaplayer.tools.FriendlyException.Severity;
import com.sedmelluq.discord.lavaplayer.tools.JsonBrowser;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.track.AudioItem;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import dev.lavalink.youtube.CannotBeLoaded;
import dev.lavalink.youtube.OptionDisabledException;
import dev.lavalink.youtube.RemotePoToken;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.skeleton.StreamingNonMusicClient;
import dev.lavalink.youtube.track.YoutubeAudioTrack;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.util.EntityUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Tv extends StreamingNonMusicClient {
    private static final Logger log = LoggerFactory.getLogger(Tv.class);
    private static final String USER_AGENT = "Mozilla/5.0 (PlayStation; PlayStation 4/12.00) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Safari/605.1.15";
    private static final Pattern LR_POT_ID_PATTERN = Pattern.compile("\"LIVING_ROOM_PO_TOKEN_ID\":\\s*\"([^\"]+)\"");
    private static final String TV_URL = "https://www.youtube.com/tv";
    private static final long SESSION_REFRESH_INTERVAL = TimeUnit.HOURS.toMillis(1);

    // Short, so that SABR is tried again soon: until then every track transcodes itag 18.
    private static final long SABR_SUSPENSION = TimeUnit.MINUTES.toMillis(10);

    private static volatile String livingRoomPoTokenId;
    private static volatile long lastSessionUpdate = -1;

    public static ClientConfig BASE_CONFIG = new ClientConfig()
        .withClientName("TVHTML5")
        .withUserAgent(USER_AGENT)
        .withClientField("clientVersion", "7.20260707.07.00");

    protected ClientOptions options;
    protected final ThreadLocal<String> poToken = new ThreadLocal<>();
    protected final ThreadLocal<String> visitorData = new ThreadLocal<>();
    protected final ThreadLocal<String> requestLivingRoomPoTokenId = new ThreadLocal<>();
    protected volatile boolean oauthPlayback;
    private volatile long sabrSuspendedUntil;

    public Tv() {
        this(ClientOptions.DEFAULT);
    }

    public Tv(@NotNull ClientOptions options) {
        this.options = options;
    }

    @Override
    public boolean supportsSabrPlayback() {
        return true;
    }

    @Override
    @NotNull
    protected ClientConfig getBaseClientConfig(@NotNull HttpInterface httpInterface) {
        ClientConfig config = BASE_CONFIG.copy().withUserAgent(USER_AGENT);
        if (visitorData.get() != null) {
            config.withVisitorData(visitorData.get());
        }
        if (requestLivingRoomPoTokenId.get() != null) {
            Map<String, Object> context = config.putOnceAndJoin(config.getRoot(), "context");
            Map<String, Object> client = config.putOnceAndJoin(context, "client");
            client.put("tvAppInfo", Collections.singletonMap("livingRoomPoTokenId", requestLivingRoomPoTokenId.get()));
        }
        if (poToken.get() != null) {
            config.putOnceAndJoin(config.getRoot(), "serviceIntegrityDimensions").put("poToken", poToken.get());
        }
        return config;
    }

    @Override
    public boolean suspendSabr() {
        // Without an account there is no direct format to fall back to.
        if (!oauthPlayback) {
            return false;
        }

        sabrSuspendedUntil = System.currentTimeMillis() + SABR_SUSPENSION;
        return true;
    }

    @Override
    protected boolean preferSabrPlayback() {
        if (oauthPlayback && requestLivingRoomPoTokenId.get() == null) {
            return false;
        }
        return poToken.get() != null;
    }

    private static void fetchLivingRoomPoTokenId(@NotNull HttpInterface httpInterface) {
        long now = System.currentTimeMillis();
        if (livingRoomPoTokenId != null && now - lastSessionUpdate < SESSION_REFRESH_INTERVAL) return;

        synchronized (Tv.class) {
            if (livingRoomPoTokenId != null && now - lastSessionUpdate < SESSION_REFRESH_INTERVAL) return;

            HttpGet request = new HttpGet(TV_URL);
            request.setHeader("User-Agent", USER_AGENT);

            try (CloseableHttpResponse response = httpInterface.execute(request)) {
                HttpClientTools.assertSuccessWithContent(response, "living room session fetch");
                String html = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                Matcher matcher = LR_POT_ID_PATTERN.matcher(html);

                if (matcher.find()) {
                    livingRoomPoTokenId = matcher.group(1).replace("\\u003d", "=");
                    lastSessionUpdate = now;
                    log.debug("Found living room potoken ID: {}", livingRoomPoTokenId);
                } else {
                    log.warn("Unable to find living room potoken ID in TV page");
                    log.debug("HTML response for LR pot ID: {}", html);
                }
            } catch (IOException e) {
                log.error("Failed to fetch living room session", e);
            }
        }
    }

    @Override
    public void preparePlayback(@NotNull YoutubeAudioSourceManager source,
                                @NotNull HttpInterface httpInterface,
                                @NotNull String videoId) throws IOException {

        if (System.currentTimeMillis() < sabrSuspendedUntil) {
            poToken.set(null);
            visitorData.set(null);
            requestLivingRoomPoTokenId.set(null);
            return;
        }

        oauthPlayback = source.getOauth2Handler().isEnabled();

        log.debug("Preparing TVHTML5 playback with {}", oauthPlayback ? "OAuth" : "visitor data and PoToken");

        visitorData.set(source.getVisitorData());

        if (oauthPlayback) {
            fetchLivingRoomPoTokenId(httpInterface);
            String bindingId = livingRoomPoTokenId; // another track may refresh the field meanwhile
            RemotePoToken.Result result = source.generatePoToken(httpInterface, bindingId);

            if (result != null) {
                poToken.set(result.getPoToken());
                requestLivingRoomPoTokenId.set(bindingId);
                log.debug("TVHTML5 Living Room PoToken generated for playback with binding: {}", bindingId);
            } else {
                poToken.set(null);
                requestLivingRoomPoTokenId.set(null);
            }
        } else {
            requestLivingRoomPoTokenId.set(null);
            RemotePoToken.Result result = source.generatePoToken(httpInterface, visitorData.get());

            if (result != null) {
                poToken.set(result.getPoToken());
                visitorData.set(result.getContentBinding());
                log.debug("TVHTML5 visitor bound PoToken generated for playback");
            } else {
                poToken.set(null);
            }
        }
    }

    @Override
    @NotNull
    public String getPlayerParams() {
        return WEB_PLAYER_PARAMS;
    }

    @Override
    @NotNull
    public ClientOptions getOptions() {
        return this.options;
    }

    @Override
    public boolean canHandleRequest(@NotNull String identifier) {
        return getOptions().getVideoLoading()
            && !identifier.startsWith(YoutubeAudioSourceManager.SEARCH_PREFIX)
            && !identifier.contains("list=")
            && super.canHandleRequest(identifier);
    }

    @Override
    public boolean supportsOAuth() {
        return true;
    }

    @Override
    @Nullable
    public String getPoToken() {
        return poToken.get();
    }

    @Override
    @NotNull
    public String getIdentifier() {
        return BASE_CONFIG.getName();
    }

    @Override
    public AudioItem loadPlaylist(@NotNull YoutubeAudioSourceManager source,
                                  @NotNull HttpInterface httpInterface,
                                  @NotNull String playlistId,
                                  @Nullable String selectedVideoId) {
        throw new FriendlyException("This client cannot load playlists", Severity.COMMON,
            new RuntimeException("TVHTML5 cannot be used to load playlists"));
    }

    @Override
    public AudioItem loadVideo(@NotNull YoutubeAudioSourceManager source, @NotNull HttpInterface httpInterface, @NotNull String videoId) throws CannotBeLoaded, IOException {
        if (!getOptions().getVideoLoading()) {
            throw new OptionDisabledException("Video loading is disabled for this client");
        }

        AudioItem item = super.loadVideo(source, httpInterface, videoId);
        if (item instanceof YoutubeAudioTrack) {
            YoutubeAudioTrack track = (YoutubeAudioTrack) item;
            //uses https://www.youtube.com/oembed endpoint to load the video title and author explicitly as TVHTML5 does not return them, proposed by https://github.com/szymonwilczek
            if (track.getInfo().title == null || "Unknown artist".equals(track.getInfo().author)) {
                try (CloseableHttpResponse response = httpInterface.execute(new HttpGet("https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v=" + videoId + "&format=json"))) {
                    if (HttpClientTools.isSuccessWithContent(response.getStatusLine().getStatusCode())) {
                        JsonBrowser oembed = JsonBrowser.parse(response.getEntity().getContent());
                        String oembedTitle = oembed.get("title").text();
                        String oembedAuthor = oembed.get("author_name").text();
                        if (oembedTitle != null && !oembedTitle.isEmpty()) {
                            AudioTrackInfo old = track.getInfo();
                            AudioTrackInfo updated = new AudioTrackInfo(
                                oembedTitle,
                                oembedAuthor != null ? oembedAuthor : old.author,
                                old.length,
                                old.identifier,
                                old.isStream,
                                old.uri
                            );
                            return source.buildAudioTrack(updated);
                        }
                    }
                } catch (Exception e) {
                    log.debug("Failed to fetch oEmbed metadata for {}: {}", videoId, e.getMessage());
                }
            }
        }
        return item;
    }

    @Override
    public AudioItem loadMix(@NotNull YoutubeAudioSourceManager source, @NotNull HttpInterface httpInterface, @NotNull String mixId, @Nullable String selectedVideoId) {
        throw new FriendlyException("This client cannot load mixes", Severity.COMMON,
            new RuntimeException("TVHTML5 cannot be used to load mixes"));
    }

    @Override
    public AudioItem loadSearch(@NotNull YoutubeAudioSourceManager source, @NotNull HttpInterface httpInterface, @NotNull String searchQuery) {
        throw new FriendlyException("This client cannot search", Severity.COMMON,
            new RuntimeException("TVHTML5 cannot be used to search"));
    }
}
