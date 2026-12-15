package dev.lavalink.youtube.sabr;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/**
 * Signals that a SABR stream can't be continued, for example because the server stopped sending media.
 */
public class SabrException extends IOException {
    public SabrException(@NotNull String message, @Nullable Throwable cause) {
        super(message, cause);
    }
}
