import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import dev.lavalink.youtube.RemotePoToken;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.ClientConfig;
import dev.lavalink.youtube.clients.MWeb;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Clients are shared between tracks, so the state of one track must not be visible to another.
 */
public class ClientIsolationTest {
    @Test
    public void tracksLoadedInParallelKeepTheirOwnPoToken() throws Exception {
        MWeb client = new MWeb();
        YoutubeAudioSourceManager source = new YoutubeAudioSourceManager(client) {
            @Override
            public RemotePoToken.Result generatePoToken(HttpInterface httpInterface, String contentBinding) {
                return new RemotePoToken.Result("pot-" + contentBinding, contentBinding);
            }
        };

        client.preparePlayback(source, null, "first");

        Thread other = new Thread(() -> {
            try {
                client.preparePlayback(source, null, "second");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        other.start();
        other.join();

        Assertions.assertEquals("pot-first", client.getPoToken());
        Assertions.assertTrue(client.getBaseClientConfig(null).toJsonString().contains("pot-first"));
    }

    @Test
    public void copiedConfigDoesNotModifyTheOriginal() {
        ClientConfig base = new ClientConfig().withClientName("WEB");

        base.copy().withVisitorData("visitor").withThirdPartyEmbedUrl("https://google.com");

        Assertions.assertEquals(new ClientConfig().withClientName("WEB").getRoot(), base.getRoot());
    }
}
