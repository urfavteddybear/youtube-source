package dev.lavalink.youtube.sabr;

import com.sedmelluq.discord.lavaplayer.tools.io.HttpClientTools;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterface;
import com.sedmelluq.discord.lavaplayer.tools.io.HttpInterfaceManager;
import com.sun.net.httpserver.HttpServer;
import dev.lavalink.youtube.sabr.protobuf.ProtoWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Plays from a local server that answers like YouTube's SABR endpoint.
 */
public class SabrStreamTest {
    private static final int SEGMENT_MS = 10_000;

    private final List<byte[]> responses = new ArrayList<>();
    private final List<Long> requestTimes = Collections.synchronizedList(new ArrayList<>());
    private final HttpInterfaceManager httpManager = HttpClientTools.createCookielessThreadLocalManager();
    private HttpServer server;

    @BeforeEach
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            // the last response repeats
            byte[] body = responses.get(Math.min(requestTimes.size(), responses.size() - 1));
            requestTimes.add(System.currentTimeMillis());
            while (exchange.getRequestBody().read() != -1) ;
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    public void stop() throws IOException {
        server.stop(0);
        httpManager.close();
    }

    @Test
    public void waitsAndContinuesWhenServerAsksToBackOff() throws IOException {
        responses.add(join(format(2, 2 * SEGMENT_MS), segment(1)));
        responses.add(backoff(700));
        responses.add(segment(2));

        Assertions.assertArrayEquals(new byte[]{1, 1, 1, 2, 2, 2}, readAll());
        Assertions.assertEquals(3, requestTimes.size());
        Assertions.assertTrue(requestTimes.get(2) - requestTimes.get(1) >= 700, "Backoff was not respected");
    }

    @Test
    public void failsInsteadOfEndingWhenMediaStopsMidTrack() {
        responses.add(join(format(10, 10 * SEGMENT_MS), segment(1)));
        responses.add(part(UmpReader.STREAM_PROTECTION_STATUS, new ProtoWriter().writeVarint(1, 2).toByteArray()));

        IOException e = Assertions.assertThrows(IOException.class, this::readAll);
        Assertions.assertTrue(e.getMessage().contains("10000 of 100000 ms") && e.getMessage().contains("protection status 2"), e.getMessage());
    }

    @Test
    public void endsAtTheLastSegmentEvenIfTheDurationIsLonger() throws IOException {
        responses.add(join(format(2, 4 * SEGMENT_MS), segment(1), segment(2)));

        Assertions.assertArrayEquals(new byte[]{1, 1, 1, 2, 2, 2}, readAll());
        Assertions.assertEquals(1, requestTimes.size());
    }

    private byte[] readAll() throws IOException {
        URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/videoplayback");

        try (HttpInterface http = httpManager.getInterface();
             SabrStream stream = new SabrStream(http, url, new byte[]{1}, null, new SabrClientInfo(7, "1", null, null),
                 new FormatId(251, 1, null), false, Long.MAX_VALUE, 0)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int b;
            while ((b = stream.read()) != -1) {
                out.write(b);
            }
            return out.toByteArray();
        }
    }

    private static byte[] format(int endSegment, long durationMs) {
        return part(UmpReader.FORMAT_INITIALIZATION_METADATA, new ProtoWriter()
            .writeVarint(4, endSegment).writeVarint(9, durationMs).writeVarint(10, 1000).toByteArray());
    }

    private static byte[] segment(int number) {
        byte n = (byte) number;
        byte[] header = new ProtoWriter().writeVarint(1, number).writeVarint(3, 251).writeVarint(9, number)
            .writeVarint(11, (long) (number - 1) * SEGMENT_MS).writeVarint(12, SEGMENT_MS).writeVarint(14, 3).toByteArray();
        return join(part(UmpReader.MEDIA_HEADER, header), part(UmpReader.MEDIA, new byte[]{n, n, n, n}), part(UmpReader.MEDIA_END, new byte[]{n}));
    }

    private static byte[] backoff(int ms) {
        return part(UmpReader.NEXT_REQUEST_POLICY, new ProtoWriter().writeVarint(4, ms).toByteArray());
    }

    // types and sizes below 128 are a single byte in UMP
    private static byte[] part(int type, byte[] data) {
        return join(new byte[]{(byte) type, (byte) data.length}, data);
    }

    private static byte[] join(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] array : arrays) {
            out.write(array, 0, array.length);
        }
        return out.toByteArray();
    }
}
