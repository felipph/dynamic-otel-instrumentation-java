package com.otel.external;

/**
 * Instrumentation target outside {@code com.otel.dynamic.*}.
 * Byte Buddy inlines {@code DynamicAdvice} into this class, so helpers
 * invoked from {@code onEnter}/{@code onExit} must be {@code public}.
 */
public class ExternalPackageTarget {

    public String ping() {
        return "pong";
    }
}
