package dev.lavalink.youtube.sabr;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

public class SabrBufferTest {
    private static final int SIZE = 10_000;

    private final byte[] expected = new byte[SIZE];

    private SabrBuffer fill(long maxMemory) throws IOException {
        new Random(1).nextBytes(expected);
        SabrBuffer buffer = new SabrBuffer(maxMemory);

        for (int i = 0; i < SIZE; i += 300) {
            buffer.append(Arrays.copyOfRange(expected, i, Math.min(SIZE, i + 300)));
        }

        Assertions.assertEquals(SIZE, buffer.length());
        return buffer;
    }

    private void assertReadable(SabrBuffer buffer) throws IOException {
        Random random = new Random(2);

        for (int i = 0; i < 500; i++) {
            int position = random.nextInt(SIZE);
            int count = random.nextInt(SIZE - position);
            byte[] actual = new byte[count + 2];

            buffer.copyTo(position, actual, 1, count);

            Assertions.assertArrayEquals(Arrays.copyOfRange(expected, position, position + count), Arrays.copyOfRange(actual, 1, count + 1));
            Assertions.assertEquals(expected[position], buffer.get(position));
        }
    }

    @Test
    public void shortTracksStayInMemory() throws IOException {
        try (SabrBuffer buffer = fill(SIZE)) {
            Assertions.assertTrue(buffer.isInMemory());
            assertReadable(buffer);
        }
    }

    @Test
    public void longTracksMoveToFile() throws IOException {
        try (SabrBuffer buffer = fill(1_000)) {
            Assertions.assertFalse(buffer.isInMemory());
            assertReadable(buffer);
        }
    }

    @Test
    public void fileSurvivesThreadInterruptsFromSeeking() throws IOException {
        try (SabrBuffer buffer = fill(1_000)) {
            Thread.currentThread().interrupt();

            try {
                assertReadable(buffer);
            } finally {
                Thread.interrupted();
            }

            assertReadable(buffer);
        }
    }

    @Test
    public void readingPastTheEndFails() throws IOException {
        try (SabrBuffer buffer = fill(1_000)) {
            Assertions.assertThrows(IndexOutOfBoundsException.class, () -> buffer.get(SIZE));
        }
    }
}
