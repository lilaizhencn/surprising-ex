package com.surprising.gateway.provider.telegram.bot.service;

import com.surprising.gateway.provider.telegram.bot.model.TelegramSessionState;
import java.time.*;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;

@Service
public class TelegramSessionService {
    private static final Duration DEFAULT_TTL = Duration.ofMinutes(5);
    private final ConcurrentHashMap<Long, TelegramSessionState> sessions =
            new ConcurrentHashMap<>();

    public Optional<TelegramSessionState> getState(long telegramId) {
        TelegramSessionState state = sessions.get(telegramId);
        if (state == null) return Optional.empty();
        if (state.isExpired(Instant.now())) {
            sessions.remove(telegramId);
            return Optional.empty();
        }
        return Optional.of(state);
    }

    public void setState(long telegramId, TelegramSessionState.Step step) {
        setState(telegramId, step, null);
    }

    public void setState(
            long telegramId, TelegramSessionState.Step step, TelegramSessionState previousState) {
        sessions.put(
                telegramId,
                new TelegramSessionState(
                        step,
                        previousState != null ? previousState.getData() : null,
                        Instant.now().plus(DEFAULT_TTL)));
    }

    public void clearState(long telegramId) {
        sessions.remove(telegramId);
    }

    public void cleanupExpired() {
        Instant now = Instant.now();
        sessions.entrySet().removeIf(e -> e.getValue().isExpired(now));
    }
}
