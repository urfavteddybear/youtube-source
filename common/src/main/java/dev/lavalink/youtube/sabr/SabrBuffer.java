package dev.lavalink.youtube.sabr;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * An append-only byte buffer with random-access reads. Kept in memory up to a limit, after which
 * everything moves to a temporary file so that long tracks don't fill the heap.
 */
class SabrBuffer implements Closeable {
    private static final Logger log = LoggerFactory.getLogger(SabrBuffer.class);

    // around 15 minutes of audio
    private static final long MAX_MEMORY = 16L * 1024L * 1024L;

    private final List<byte[]> chunks = new ArrayList<>();
    private long maxMemory;
    private long length;
    private File path;
    // not a FileChannel: those get closed when the thread is interrupted, which Lavaplayer does on every seek.
    private RandomAccessFile file;

    SabrBuffer() {
        this(MAX_MEMORY);
    }

    SabrBuffer(long maxMemory) {
        this.maxMemory = maxMemory;
    }

    void append(@NotNull byte[] chunk) throws IOException {
        if (file == null && length + chunk.length > maxMemory) {
            moveToFile();
        }

        if (file != null) {
            file.seek(length);
            file.write(chunk);
        } else {
            chunks.add(chunk);
        }

        length += chunk.length;
    }

    long length() {
        return length;
    }

    boolean isInMemory() {
        return file == null;
    }

    byte get(long position) throws IOException {
        byte[] result = new byte[1];
        copyTo(position, result, 0, 1);
        return result[0];
    }

    void copyTo(long position, @NotNull byte[] dest, int destOffset, int count) throws IOException {
        if (position < 0 || position + count > length) {
            throw new IndexOutOfBoundsException("Position " + position + " out of bounds (length " + length + ")");
        }

        if (file != null) {
            file.seek(position);
            file.readFully(dest, destOffset, count);
            return;
        }

        long remaining = position;
        int written = 0;

        for (byte[] chunk : chunks) {
            if (written >= count) {
                break;
            }

            if (remaining >= chunk.length) {
                remaining -= chunk.length;
                continue;
            }

            int chunkOffset = (int) remaining;
            int toCopy = Math.min(count - written, chunk.length - chunkOffset);
            System.arraycopy(chunk, chunkOffset, dest, destOffset + written, toCopy);
            written += toCopy;
            remaining = 0;
        }
    }

    @Override
    public void close() throws IOException {
        chunks.clear();
        length = 0;

        if (file != null) {
            file.close();
            path.delete();
        }
    }

    private void moveToFile() {
        File target = null;
        RandomAccessFile opened = null;

        try {
            target = Files.createTempFile("youtube-sabr", ".tmp").toFile();
            opened = new RandomAccessFile(target, "rw");
            // on Linux the open file stays usable after this and can't be left behind by a crash.
            // Windows refuses, there it is deleted in close().
            target.delete();

            for (byte[] chunk : chunks) {
                opened.write(chunk);
            }

            path = target;
            file = opened;
            chunks.clear();
        } catch (IOException e) {
            log.warn("Unable to use a temporary file, keeping the whole track in memory", e);
            maxMemory = Long.MAX_VALUE;

            try {
                if (opened != null) {
                    opened.close();
                }
            } catch (IOException ignored) {
            }

            if (target != null) {
                target.delete();
            }
        }
    }
}
