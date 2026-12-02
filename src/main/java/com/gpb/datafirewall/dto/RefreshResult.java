package com.gpb.datafirewall.dto;

import java.util.Collection;
import java.util.TreeSet;

public record RefreshResult(
        boolean started,
        boolean success,
        boolean partialSuccess,
        boolean timeout,
        boolean alreadyRunning,
        long durationMs,
        String message
) {
    public static RefreshResult success(long durationMs) {
        return new RefreshResult(true, true, false, false, false, durationMs, "OK");
    }

    public static RefreshResult partialSuccess(long durationMs, Collection<Integer> skippedRuleIds) {
        return partialSuccess(durationMs, "Обновление выполнено частично. Пропущены Rule с ошибками: "
                + new TreeSet<>(skippedRuleIds));
    }

    public static RefreshResult partialSuccess(long durationMs, String message) {
        return new RefreshResult(true, true, true, false, false, durationMs, message);
    }

    public static RefreshResult timeout(long timeoutMs) {
        return new RefreshResult(true, false, false, true, false, 0L,
                "Timeout after " + timeoutMs + " ms");
    }

    public static RefreshResult failed(String message) {
        return new RefreshResult(true, false, false, false, false, 0L, message);
    }

    public static RefreshResult running() {
        return new RefreshResult(false, false, false, false, true, 0L,
                "Уже работает");
    }
}
