package com.surprising.gateway.provider.auth.state;

import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.trading.api.utils.Guards;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** 登录态读写入口：Valkey 是唯一依据，前面挡一层很短的进程内缓存。 */
@Component
public class AuthState {
    public static final String INVALIDATE_CHANNEL = "auth:invalidate";
    private static final Logger log = LoggerFactory.getLogger(AuthState.class);
    private static final int MAX_LOCAL_ENTRIES = 100_000;
    private final AuthStateBackend backend;
    private final GatewayProperties properties;
    private final LongSupplier clock;
    private final LocalCache<SessionState> sessions = new LocalCache<>();
    private final LocalCache<UserState> users = new LocalCache<>();
    private final LocalCache<ApiKeyState> apiKeys = new LocalCache<>();
    private final LocalCache<Long> telegramIds = new LocalCache<>();

    @Autowired
    public AuthState(AuthStateBackend backend, GatewayProperties properties) {
        this(backend, properties, System::currentTimeMillis);
    }

    public AuthState(AuthStateBackend backend, GatewayProperties properties, LongSupplier clock) {
        this.backend = backend;
        this.properties = properties;
        this.clock = clock;
        backend.subscribe(INVALIDATE_CHANNEL, this::onInvalidate);
    }

    public SessionState session(long sessionId) {
        String key = sessionKey(sessionId);
        SessionState state =
                lookup(
                        sessions,
                        key,
                        () -> {
                            Map<String, String> f = backend.hashGet(key);
                            return f.isEmpty() ? null : SessionState.fromFields(sessionId, f);
                        });
        if (state == null) return null;
        long now = clock.getAsLong();
        if (now - state.renewedAtMillis()
                < properties.getSecurity().getSessionRenewInterval().toMillis()) return state;
        LocalCache.Entry<SessionState> cached = sessions.entry(key);
        if (cached != null && now < cached.retryAtMillis) return state;
        try {
            if (!backend.renewSession(
                    key,
                    userKey(state.userId()),
                    Duration.ofSeconds(state.ttlSeconds()),
                    now,
                    properties.getSecurity().getSessionRenewInterval())) {
                sessions.remove(key);
                return null;
            }
            SessionState renewed = state.renewedAt(now);
            sessions.put(key, renewed, now);
            return renewed;
        } catch (AuthStateUnavailableException ex) {
            if (cached != null) cached.retryAtMillis = now + 1000;
            return state;
        }
    }

    public void startSession(SessionState state, Duration ttl) {
        String key = sessionKey(state.sessionId());
        backend.hashPut(key, state.toFields(), ttl);
        sessions.remove(key);
    }

    public void replaceSession(SessionState state, Duration ttl) {
        putAndBroadcast(
                sessions,
                sessionKey(state.sessionId()),
                state.toFields(),
                ttl,
                "session:" + state.sessionId());
    }

    public boolean sessionExists(long sessionId) {
        return backend.exists(sessionKey(sessionId));
    }

    public void endSessions(Collection<Long> sessionIds) {
        if (sessionIds.isEmpty()) return;
        backend.delete(sessionIds.stream().map(AuthState::sessionKey).toArray(String[]::new));
        for (long sid : sessionIds) {
            sessions.remove(sessionKey(sid));
            broadcast("session:" + sid);
        }
    }

    public UserState user(long userId) {
        String key = userKey(userId);
        return lookup(
                users,
                key,
                () -> {
                    Map<String, String> f = backend.hashGet(key);
                    return f.isEmpty() ? null : UserState.fromFields(userId, f);
                });
    }

    public void putUser(UserState state) {
        Duration ttl =
                (state.hasApiKey() || state.telegramBound())
                        ? null
                        : properties.getSecurity().getSessionTtl();
        putAndBroadcast(
                users, userKey(state.userId()), state.toFields(), ttl, "user:" + state.userId());
    }

    public void deleteUser(long userId) {
        deleteAndBroadcast(users, userKey(userId), "user:" + userId);
    }

    public boolean userExists(long userId) {
        return backend.exists(userKey(userId));
    }

    public ApiKeyState apiKey(String apiKey) {
        String key = apiKeyKey(apiKey);
        return lookup(
                apiKeys,
                key,
                () -> {
                    Map<String, String> f = backend.hashGet(key);
                    return f.isEmpty() ? null : ApiKeyState.fromFields(apiKey, f);
                });
    }

    public void putApiKey(ApiKeyState state) {
        putAndBroadcast(
                apiKeys,
                apiKeyKey(state.apiKey()),
                state.toFields(),
                null,
                "apikey:" + state.apiKey());
    }

    public void deleteApiKey(String apiKey) {
        deleteAndBroadcast(apiKeys, apiKeyKey(apiKey), "apikey:" + apiKey);
    }

    public boolean apiKeyExists(String apiKey) {
        return backend.exists(apiKeyKey(apiKey));
    }

    public Long telegramUserId(String subject) {
        Guards.requireNonBlank(subject, "telegram subject is required");
        String key = telegramKey(subject);
        return lookup(
                telegramIds,
                key,
                () -> {
                    String uid = backend.hashGet(key).get("uid");
                    return uid == null ? null : Long.parseLong(uid);
                });
    }

    public void putTelegramIdentity(String subject, long userId) {
        putAndBroadcast(
                telegramIds,
                telegramKey(subject),
                Map.of("uid", Long.toString(userId)),
                null,
                "telegram:" + subject);
    }

    public void deleteTelegramIdentity(String subject) {
        deleteAndBroadcast(telegramIds, telegramKey(subject), "telegram:" + subject);
    }

    static String sessionKey(long sessionId) {
        return "auth:session:" + sessionId;
    }

    static String userKey(long userId) {
        return "auth:user:" + userId;
    }

    static String apiKeyKey(String apiKey) {
        return "auth:apikey:" + apiKey;
    }

    static String telegramKey(String subject) {
        return "auth:telegram:" + subject;
    }

    private void putAndBroadcast(
            LocalCache<?> cache,
            String key,
            Map<String, String> fields,
            Duration ttl,
            String channelMsg) {
        backend.hashPut(key, fields, ttl);
        cache.remove(key);
        broadcast(channelMsg);
    }

    private void deleteAndBroadcast(LocalCache<?> cache, String key, String channelMsg) {
        backend.delete(key);
        cache.remove(key);
        broadcast(channelMsg);
    }

    private <V> V lookup(LocalCache<V> cache, String key, Supplier<V> remote) {
        long now = clock.getAsLong();
        long staleTtl = properties.getSecurity().getAuthLocalStaleTtl().toMillis();
        LocalCache.Entry<V> cached = cache.entry(key);
        if (cached != null) {
            long age = now - cached.loadedAtMillis;
            if (age < properties.getSecurity().getAuthLocalCacheTtl().toMillis()
                    || (now < cached.retryAtMillis && age < staleTtl)) {
                return cached.value;
            }
        }
        try {
            V value = remote.get();
            if (value == null) cache.remove(key);
            else cache.put(key, value, now);
            return value;
        } catch (AuthStateUnavailableException ex) {
            if (cached != null && now - cached.loadedAtMillis < staleTtl) {
                cached.retryAtMillis = now + 1000;
                return cached.value;
            }
            throw ex;
        }
    }

    private void broadcast(String message) {
        try {
            backend.publish(INVALIDATE_CHANNEL, message);
        } catch (AuthStateUnavailableException ex) {
            log.warn(
                    "auth invalidation broadcast failed; other nodes expire local cache by TTL: {}",
                    message);
        }
    }

    private void onInvalidate(String message) {
        int split = message.indexOf(':');
        if (split < 0) return;
        String id = message.substring(split + 1);
        switch (message.substring(0, split)) {
            case "session" -> sessions.remove("auth:session:" + id);
            case "user" -> users.remove("auth:user:" + id);
            case "apikey" -> apiKeys.remove("auth:apikey:" + id);
            case "telegram" -> telegramIds.remove("auth:telegram:" + id);
            default -> {}
        }
    }

    private static final class LocalCache<V> {
        private static final class Entry<V> {
            final V value;
            final long loadedAtMillis;
            volatile long retryAtMillis;

            Entry(V value, long loadedAtMillis) {
                this.value = value;
                this.loadedAtMillis = loadedAtMillis;
            }
        }

        private final ConcurrentHashMap<String, Entry<V>> entries = new ConcurrentHashMap<>();

        Entry<V> entry(String key) {
            return entries.get(key);
        }

        void put(String key, V value, long now) {
            if (entries.size() >= MAX_LOCAL_ENTRIES && !entries.containsKey(key)) {
                var it = entries.keySet().iterator();
                if (it.hasNext()) entries.remove(it.next());
            }
            entries.put(key, new Entry<>(value, now));
        }

        void remove(String key) {
            entries.remove(key);
        }
    }
}
