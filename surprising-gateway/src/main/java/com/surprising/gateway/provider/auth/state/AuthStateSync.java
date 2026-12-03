package com.surprising.gateway.provider.auth.state;

import com.surprising.trading.api.utils.Guards;
import com.surprising.gateway.provider.config.GatewayProperties;
import com.surprising.jpa.JpaSqlOperations;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Postgres → Valkey 的低频同步：登录、管理员改状态/角色/权限、封禁 IP/设备、API Key 增删改时，
 * 从 Postgres 读出最新持久配置写入 Valkey。普通身份校验不会调用这里；不存储或恢复登录会话。
 */
@Component
public class AuthStateSync {

    private static final Logger log = LoggerFactory.getLogger(AuthStateSync.class);

    private final JpaSqlOperations jdbc;
    private final AuthState state;
    private final GatewayProperties properties;
    private final TransactionTemplate write;
    private final ConcurrentHashMap<String, Runnable> pending = new ConcurrentHashMap<>();
    private volatile long retryAt;

    @Autowired
    public AuthStateSync(JpaSqlOperations jdbc, AuthState state, GatewayProperties properties,
                         PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.state = state;
        this.properties = properties;
        this.write = new TransactionTemplate(transactions);
        this.write.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.write.setReadOnly(false);
    }

    private void synchronize(String key, Runnable action) {
        pending.put(key, action);
        try {
            action.run();
            pending.remove(key, action);
        } catch (RuntimeException failure) {
            retryAt = System.nanoTime() + 5_000_000_000L;
            throw failure;
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void retryPendingConfiguration() {
        if (System.nanoTime() < retryAt) return;
        int count = 0;
        for (var entry : pending.entrySet()) {
            if (count++ >= 100) break;
            try {
                entry.getValue().run();
                pending.remove(entry.getKey(), entry.getValue());
            } catch (RuntimeException unavailable) {
                retryAt = System.nanoTime() + 5_000_000_000L;
                log.warn("persistent auth configuration synchronization pending; retrying after store recovery");
                return;
            }
        }
    }

    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { action.run(); }
        });
    }

    public Optional<UserState> reloadUser(long userId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            afterCommit(() -> synchronize("user:" + userId, () -> loadUser(userId)));
            return Optional.empty();
        }
        return loadUser(userId);
    }

    private Optional<UserState> loadUser(long userId) {
        return write.execute(status -> Optional.ofNullable(reloadUsersLocked(List.of(userId)).get(userId)));
    }

    public void reloadCommittedUser(long userId) {
        synchronize("user:" + userId, () -> loadUser(userId));
    }

    public void roleChanged(long roleId) {
        List<Long> userIds = jdbc.queryForList("SELECT user_id FROM gateway_user_roles WHERE role_id = ?", Long.class, roleId);
        if (!userIds.isEmpty()) afterCommit(() -> synchronize("role:" + roleId, () -> reloadUsers(userIds)));
    }

    private void reloadUsers(List<Long> userIds) {
        if (Guards.isEmpty(userIds)) return;
        List<Long> ordered = userIds.stream().distinct().sorted().toList();
        write.executeWithoutResult(status -> reloadUsersLocked(ordered));
    }

    private Map<Long, UserState> reloadUsersLocked(List<Long> userIds) {
        String in = String.join(",", Collections.nCopies(userIds.size(), "?"));
        Object[] args = userIds.toArray();
        jdbc.query("SELECT user_id FROM gateway_users WHERE user_id IN (%s) ORDER BY user_id FOR UPDATE".formatted(in), rs -> {}, args);

        var users = new LinkedHashMap<Long, Object[]>();
        jdbc.query("SELECT user_id, username, email, display_name, created_at, status FROM gateway_users WHERE user_id IN (%s)".formatted(in),
                rs -> users.put(rs.getLong(1), new Object[]{rs.getString(2), rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getString(6)}), args);

        var rolesByUser = new HashMap<Long, List<String>>();
        jdbc.query("SELECT ur.user_id, r.role_code FROM gateway_user_roles ur JOIN gateway_roles r ON r.role_id = ur.role_id WHERE ur.user_id IN (%s) ORDER BY ur.user_id, r.role_code".formatted(in),
                rs -> rolesByUser.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2)), args);

        var permsByUser = new HashMap<Long, List<String>>();
        jdbc.query("SELECT DISTINCT ur.user_id, p.permission_code FROM gateway_user_roles ur JOIN gateway_role_permissions rp ON rp.role_id = ur.role_id JOIN gateway_permissions p ON p.permission_id = rp.permission_id WHERE ur.user_id IN (%s) ORDER BY ur.user_id, p.permission_code".formatted(in),
                rs -> permsByUser.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(rs.getString(2)), args);

        var blockedIps = new HashMap<Long, Set<String>>();
        var blockedDevices = new HashMap<Long, Set<String>>();
        jdbc.query("SELECT user_id, block_type, block_value FROM gateway_user_access_blocks WHERE user_id IN (%s) AND revoked_at IS NULL".formatted(in), rs -> {
            String type = rs.getString(2);
            var target = "IP".equals(type) ? blockedIps : ("DEVICE".equals(type) ? blockedDevices : null);
            if (target != null) target.computeIfAbsent(rs.getLong(1), k -> new LinkedHashSet<>()).add(rs.getString(3));
        }, args);

        var activeApiKeyUsers = new HashSet<Long>();
        jdbc.query("SELECT DISTINCT user_id FROM gateway_api_keys WHERE user_id IN (%s) AND status = 'ACTIVE'".formatted(in),
                rs -> activeApiKeyUsers.add(rs.getLong(1)), args);

        var telegramUsers = new HashSet<Long>();
        jdbc.query("SELECT DISTINCT user_id FROM gateway_telegram_identities WHERE user_id IN (%s) AND revoked_at IS NULL".formatted(in),
                rs -> telegramUsers.add(rs.getLong(1)), args);

        var subRel = new HashMap<Long, Object[]>();
        jdbc.query("SELECT sub_user_id, status, permissions, parent_user_id FROM gateway_sub_account_relations WHERE sub_user_id IN (%s)".formatted(in), rs -> {
            long parent = rs.getLong(4);
            subRel.put(rs.getLong(1), new Object[]{rs.getString(2), rs.getString(3), rs.wasNull() || parent <= 0 ? null : parent});
        }, args);

        var loaded = new LinkedHashMap<Long, UserState>();
        for (Long userId : userIds) {
            Object[] u = users.get(userId);
            if (u == null) {
                state.deleteUser(userId);
                continue;
            }
            Object[] rel = subRel.getOrDefault(userId, new Object[]{null, null, null});
            var us = new UserState(userId, (String) u[0], (String) u[1], (String) u[2], (Instant) u[3], (String) u[4],
                    rolesByUser.getOrDefault(userId, List.of("USER")), permsByUser.getOrDefault(userId, List.of()),
                    blockedIps.getOrDefault(userId, Set.of()), blockedDevices.getOrDefault(userId, Set.of()),
                    activeApiKeyUsers.contains(userId), telegramUsers.contains(userId),
                    (String) rel[0], (String) rel[1], (Long) rel[2]);
            state.putUser(us);
            loaded.put(userId, us);
        }
        return loaded;
    }

    public void apiKeyChanged(String apiKey) {
        afterCommit(() -> synchronize("apikey:" + apiKey, () -> write.executeWithoutResult(s -> loadApiKeyLocked(apiKey))));
    }

    private void loadApiKeyLocked(String apiKey) {
        var rows = jdbc.query("SELECT api_key_id, user_id, permissions, ip_allowlist, secret_ciphertext, status FROM gateway_api_keys WHERE api_key = ? FOR UPDATE",
                (rs, row) -> new Object[]{rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)}, apiKey);
        if (rows.isEmpty()) {
            state.deleteApiKey(apiKey);
            return;
        }
        Object[] row = rows.get(0);
        if ("ACTIVE".equals(row[5])) {
            state.putApiKey(new ApiKeyState(apiKey, (UUID) row[0], (Long) row[1], (String) row[2], (String) row[3], (String) row[4]));
        } else {
            state.deleteApiKey(apiKey);
        }
        reloadUsersLocked(List.of((Long) row[1]));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void syncPersistentOnStart() {
        if (properties.getSecurity().isAuthPersistentSyncOnStart()) syncPersistentState();
    }

    public void syncPersistentState() {
        for (String after = ""; ; ) {
            var keys = jdbc.queryForList("SELECT api_key FROM gateway_api_keys WHERE api_key > ? ORDER BY api_key LIMIT 500", String.class, after);
            if (keys.isEmpty()) break;
            for (String key : keys) write.executeWithoutResult(s -> loadApiKeyLocked(key));
            after = keys.get(keys.size() - 1);
        }
        record Binding(String subject, long userId, boolean revoked) {}
        for (String after = ""; ; ) {
            var bindings = jdbc.query("SELECT subject, user_id, revoked_at IS NOT NULL FROM gateway_telegram_identities WHERE subject > ? ORDER BY subject LIMIT 500",
                    (rs, row) -> new Binding(rs.getString(1), rs.getLong(2), rs.getBoolean(3)), after);
            if (bindings.isEmpty()) break;
            reloadUsers(bindings.stream().map(Binding::userId).distinct().toList());
            for (Binding b : bindings) {
                if (b.revoked()) state.deleteTelegramIdentity(b.subject());
                else state.putTelegramIdentity(b.subject(), b.userId());
            }
            after = bindings.get(bindings.size() - 1).subject();
        }
        log.info("persistent auth configuration synchronized; login sessions are never restored");
    }
}
