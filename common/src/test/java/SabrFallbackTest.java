import com.sedmelluq.discord.lavaplayer.player.AudioPlayer;
import com.sedmelluq.discord.lavaplayer.player.AudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.player.DefaultAudioPlayerManager;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import com.sedmelluq.discord.lavaplayer.track.playback.AudioFrame;
import com.sun.net.httpserver.HttpServer;
import dev.lavalink.youtube.YoutubeAudioSourceManager;
import dev.lavalink.youtube.clients.Tv;
import dev.lavalink.youtube.sabr.UmpReader;
import dev.lavalink.youtube.sabr.protobuf.ProtoWriter;
import dev.lavalink.youtube.track.YoutubeAudioTrack;
import dev.lavalink.youtube.track.format.StreamFormat;
import dev.lavalink.youtube.track.format.TrackFormats;
import org.apache.http.entity.ContentType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Plays a real 20 second file whose SABR stream is cut off by the server after 8 seconds.
 */
public class SabrFallbackTest {
    private static final int CUT_OFF_SEGMENT = 8;
    private static final int DURATION_MS = 20_000;

    @Test
    public void continuesFromTheSamePositionWhenSabrIsCutOff() throws Exception {
        byte[] file = readFile();
        byte[] sabrResponse = cutOffSabrResponse(file);
        AtomicInteger sabrRequests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/sabr", exchange -> {
            while (exchange.getRequestBody().read() != -1) ;
            // attestation pending, which is how the server behaves before it stops sending media
            byte[] body = sabrRequests.getAndIncrement() == 0 ? sabrResponse
                : part(UmpReader.STREAM_PROTECTION_STATUS, new ProtoWriter().writeVarint(1, 2).toByteArray());
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/direct", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            int start = Integer.parseInt(query.replaceAll(".*range=(\\d+)-.*", "$1"));
            exchange.sendResponseHeaders(200, file.length - start);
            exchange.getResponseBody().write(file, start, file.length - start);
            exchange.close();
        });
        server.start();

        AudioPlayerManager manager = new DefaultAudioPlayerManager();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            YoutubeAudioSourceManager source = new YoutubeAudioSourceManager(new CutOffClient(base, file.length));
            AudioPlayer player = manager.createPlayer();
            player.playTrack(new YoutubeAudioTrack(new AudioTrackInfo("tone", "test", DURATION_MS, "aaaaaaaaaaa", false, ""), source));

            List<Long> timecodes = new ArrayList<>();
            AudioFrame frame;
            while ((frame = player.provide(15, TimeUnit.SECONDS)) != null) {
                timecodes.add(frame.getTimecode());
            }

            long largestStepBack = 0;
            for (int i = 1; i < timecodes.size(); i++) {
                largestStepBack = Math.max(largestStepBack, timecodes.get(i - 1) - timecodes.get(i));
            }

            Assertions.assertTrue(sabrRequests.get() > 1, "SABR stream was not cut off");
            Assertions.assertFalse(timecodes.isEmpty(), "Nothing was played");
            Assertions.assertTrue(timecodes.get(timecodes.size() - 1) > DURATION_MS - 1000, "Stopped at " + timecodes.get(timecodes.size() - 1));
            Assertions.assertTrue(largestStepBack < 2000, "Jumped back by " + largestStepBack + " ms");
        } finally {
            manager.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void networkFailureDoesNotSuspendSabr() throws Exception {
        byte[] file = readFile();
        byte[] sabrResponse = cutOffSabrResponse(file);
        AtomicInteger sabrRequests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/sabr", exchange -> {
            while (exchange.getRequestBody().read() != -1) ;
            if (sabrRequests.getAndIncrement() == 0) {
                exchange.sendResponseHeaders(200, sabrResponse.length);
                exchange.getResponseBody().write(sabrResponse);
            }
            // later requests get no response at all, like a dropped connection
            exchange.close();
        });
        server.start();

        AudioPlayerManager manager = new DefaultAudioPlayerManager();

        try {
            CutOffClient client = new CutOffClient("http://127.0.0.1:" + server.getAddress().getPort(), file.length);
            AudioPlayer player = manager.createPlayer();
            player.playTrack(new YoutubeAudioTrack(new AudioTrackInfo("tone", "test", DURATION_MS, "aaaaaaaaaaa", false, ""),
                new YoutubeAudioSourceManager(client)));

            while (player.provide(5, TimeUnit.SECONDS) != null) ;

            Assertions.assertTrue(sabrRequests.get() > 1, "SABR requests did not fail");
            Assertions.assertFalse(client.suspended, "A network failure suspended SABR");
        } finally {
            manager.shutdown();
            server.stop(0);
        }
    }

    @Test
    public void tvSkipsTokensWhileSabrIsSuspended() throws Exception {
        SignedInTv client = new SignedInTv();

        Assertions.assertTrue(client.suspendSabr());

        // would fail on the missing source if it still tried to generate a token
        client.preparePlayback(null, null, "aaaaaaaaaaa");
        Assertions.assertNull(client.getPoToken());
        Assertions.assertFalse(client.preferSabrPlayback());
        Assertions.assertFalse(new Tv().suspendSabr(), "Only signed in playback has direct formats");
    }

    private static class SignedInTv extends Tv {
        SignedInTv() {
            oauthPlayback = true;
        }

        @Override
        protected boolean preferSabrPlayback() {
            return super.preferSabrPlayback();
        }
    }

    private static class CutOffClient extends Tv {
        private final String base;
        private final long length;
        private boolean suspended;

        CutOffClient(String base, long length) {
            this.base = base;
            this.length = length;
        }

        @Override
        public boolean suspendSabr() {
            suspended = true;
            return true;
        }

        @Override
        public boolean requirePlayerScript() {
            return false;
        }

        @Override
        public TrackFormats loadFormats(YoutubeAudioSourceManager source, HttpInterface httpInterface, String videoId) {
            StreamFormat format = new StreamFormat(ContentType.parse("audio/webm; codecs=\"opus\""), 251, 16000, length, 2,
                suspended ? base + "/direct?a=1" : null, null, null, "signature", true, false);
            return new TrackFormats(Collections.singletonList(format), "", base + "/sabr", "AQ==");
        }
    }

    private static byte[] readFile() throws Exception {
        try (InputStream in = SabrFallbackTest.class.getResourceAsStream("/tone.webm")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != -1) {
                out.write(b);
            }
            return out.toByteArray();
        }
    }

    // The part before the first cluster is the init segment, every cluster is a one second media segment.
    private static byte[] cutOffSabrResponse(byte[] file) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        write(out, part(UmpReader.FORMAT_INITIALIZATION_METADATA, new ProtoWriter()
            .writeVarint(4, 21).writeVarint(9, DURATION_MS).writeVarint(10, 1000).toByteArray()));

        int start = 0;
        for (int segment = 0; segment <= CUT_OFF_SEGMENT; segment++) {
            int end = nextCluster(file, segment == 0 ? 0 : start + 4);
            byte[] media = new byte[end - start + 1];
            media[0] = (byte) segment;
            System.arraycopy(file, start, media, 1, end - start);

            write(out, part(UmpReader.MEDIA_HEADER, new ProtoWriter().writeVarint(1, segment).writeBool(8, segment == 0).writeVarint(9, segment)
                .writeVarint(11, Math.max(0, segment - 1) * 1000L).writeVarint(12, segment == 0 ? 0 : 1000).writeVarint(14, end - start).toByteArray()));
            write(out, part(UmpReader.MEDIA, media));
            write(out, part(UmpReader.MEDIA_END, new byte[]{(byte) segment}));
            start = end;
        }

        return out.toByteArray();
    }

    private static int nextCluster(byte[] file, int from) {
        for (int i = from; ; i++) {
            if (file[i] == 0x1F && file[i + 1] == 0x43 && (file[i + 2] & 0xFF) == 0xB6 && file[i + 3] == 0x75) {
                return i;
            }
        }
    }

    // sizes use the five byte form: 0xF0 followed by a little-endian integer
    private static byte[] part(int type, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int size = data.length;
        write(out, new byte[]{(byte) type, (byte) 0xF0, (byte) size, (byte) (size >> 8), (byte) (size >> 16), (byte) (size >> 24)});
        write(out, data);
        return out.toByteArray();
    }

    private static void write(ByteArrayOutputStream out, byte[] data) {
        out.write(data, 0, data.length);
    }
}
