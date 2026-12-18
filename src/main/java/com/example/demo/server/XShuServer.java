package com.example.demo.server;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 共享 Redis DB2，使用 UTF-8 字符串。入口应由 Auth 服务校验令牌并限流。
 * info 保存节点 JSON，正式路由仍由 Web-Server 写入和释放。
 * 多键 Lua 脚本适用于当前单实例 DB2，不适用于跨槽 Redis Cluster。
 */
@Service
public class XShuServer {
    private static final String INFO = "info";
    private static final String PENDING = "xingshu:pending:";
    // 配合 RegisterServeTask 每 300 秒上报一次。
    private static final long NODE_TIMEOUT_MS = 600_000L;
    private static final int RESERVATION_SECONDS = 60;

    private final StringRedisTemplate redis;
    private final String privateKey;

    public XShuServer(@Qualifier("redisTemplateDb2") RedisTemplate<String, String> db2,
                      @Value("${xingshu.auth.server.private-key:}") String privateKey) {
        this.redis = new StringRedisTemplate(Objects.requireNonNull(db2.getConnectionFactory()));
        this.privateKey = privateKey;
    }

    // 注册和查询共用 Redis 时间，查询也剔除失效节点，无须等下一台服务器注册。
    private static final String LIVE_NODES = """
            local clock = redis.call('TIME')
            local now = tonumber(clock[1]) * 1000 + math.floor(tonumber(clock[2]) / 1000)
            local nodes = cjson.decode(redis.call('GET', KEYS[1]) or '{}')
            local total = 0
            for url, item in pairs(nodes) do
                local ts = type(item) == 'table' and tonumber(item.lastUpdated)
                local weight = type(item) == 'table' and tonumber(item.weight)
                if type(url) ~= 'string' or url == '' or not ts or now - ts >= tonumber(ARGV[1])
                   or not weight or weight < 1 or weight > 2147483647 or weight ~= math.floor(weight) then
                    nodes[url] = nil
                else
                    total = total + weight
                end
            end
            """;

    // 整个读、改、写在 Redis 内原子执行，多个 Auth 实例同时注册也不会覆盖彼此。
    private static final DefaultRedisScript<Long> REGISTER = new DefaultRedisScript<>(LIVE_NODES + """
            nodes[ARGV[2]] = {weight = tonumber(ARGV[3]), lastUpdated = now}
            redis.call('SET', KEYS[1], cjson.encode(nodes), 'EX', 3600)
            return 1
            """, Long.class);

    // KEYS[2] 是正式绑定，KEYS[3] 是短期预分配。读取不会延长正式绑定的 TTL。
    // 选择与写入同属一段原子脚本，同一令牌的下一次请求必然能看到上次分配。
    private static final DefaultRedisScript<String> SELECT = new DefaultRedisScript<>(LIVE_NODES + """
            if total <= 0 then return nil end
            if KEYS[2] then
                local bound = redis.call('GET', KEYS[2])
                if bound and nodes[bound] then
                    redis.call('DEL', KEYS[3])
                    return bound
                end
                local pending = redis.call('GET', KEYS[3])
                if pending and nodes[pending] then return pending end
            end
            local draw = tonumber(ARGV[2]) * total
            for url, item in pairs(nodes) do
                draw = draw - tonumber(item.weight)
                if draw < 0 then
                    if KEYS[3] then
                        redis.call('SET', KEYS[3], url, 'EX', ARGV[3])
                    end
                    return url
                end
            end
            return nil
            """, String.class);

    public ResponseEntity<Map<String, Object>> getSessionUrl(HttpServletRequest request) {
        if (privateKey.isBlank()) return error(503, "Auth server private key is not set");
        String token = request.getHeader("x-auth-token");
        if (token == null || token.isBlank()) return error(401, "AuthToken is required");
        token = token.trim();
        if (token.length() > 1024 || INFO.equals(token) || token.startsWith(PENDING)) {
            return error(400, "Invalid AuthToken");
        }
        try {
            String url = select(List.of(INFO, token, PENDING + digest(token)));
            if (url == null || !validUrl(url)) return error(503, "No available server");
            return ResponseEntity.ok(Map.of("url", url));
        } catch (DataAccessException e) {
            return error(503, "Server registry unavailable");
        }
    }

    public ResponseEntity<Map<String, Object>> registerServer(Map<String, String> params) {
        if (privateKey.isBlank()) return error(503, "Auth server private key is not set");
        if (params == null || !privateKey.equals(params.get("privateKey"))) {
            return error(403, "Invalid private key");
        }
        String url = params.get("serverUrl");
        if (url == null || !validUrl(url.trim())) return error(400, "Invalid server URL");
        int weight;
        try {
            weight = Math.max(1, Integer.parseInt(params.get("weight")));
        } catch (NumberFormatException e) {
            return error(400, "Invalid weight");
        }
        try {
            Long result = redis.execute(REGISTER, List.of(INFO), Long.toString(NODE_TIMEOUT_MS),
                    url.trim(), Integer.toString(weight));
            if (!Long.valueOf(1).equals(result)) return error(503, "Registration failed");
            return ResponseEntity.ok(Map.of("message", "Server registered successfully"));
        } catch (DataAccessException e) {
            return error(503, "Server registry unavailable");
        }
    }

    public String getDefaultServer() {
        String url = select(List.of(INFO));
        return url != null && validUrl(url) ? url : null;
    }

    private String select(List<String> keys) {
        return redis.execute(SELECT, keys, Long.toString(NODE_TIMEOUT_MS),
                Double.toString(ThreadLocalRandom.current().nextDouble()), Integer.toString(RESERVATION_SECONDS));
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean validUrl(String value) {
        try {
            URI uri = URI.create(value.contains("://") ? value : "https://" + value);
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawQuery() == null
                    && uri.getRawFragment() == null && uri.getPort() != 0 && uri.getPort() <= 65535;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static ResponseEntity<Map<String, Object>> error(int status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
