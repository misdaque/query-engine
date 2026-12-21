package com.nl2query.query_engine.chat;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.*;

/**
 * Creates and closes Redis sessions keyed by user and session ID. A Lua script checks session
 * existence, trims message history, and refreshes the idle timeout atomically.
 */
@Service
public class RedisSessionStore {
    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final QueryEngineProperties.Session config;
    private static final DefaultRedisScript<List> ACTIVITY =
            new DefaultRedisScript<>(
                    """
                    if redis.call('exists',KEYS[1])==0 then return {'missing'} end
                    if ARGV[1]=='delete' then
                        redis.call('del',KEYS[1],KEYS[2])
                        return {}
                    end
                    if ARGV[1]=='append' then
                        redis.call('rpush',KEYS[2],ARGV[4])
                        redis.call('ltrim',KEYS[2],-tonumber(ARGV[3]),-1)
                    end
                    redis.call('expire',KEYS[1],ARGV[2])
                    redis.call('expire',KEYS[2],ARGV[2])
                    if ARGV[1]=='read' then return redis.call('lrange',KEYS[2],0,-1) end
                    return {}
                    """,
                    List.class);

    // Configures Redis session expiry, message limits, and JSON handling.
    public RedisSessionStore(StringRedisTemplate redis, QueryEngineProperties config, JsonMapper json) {
        this.redis = redis;
        this.config = config.session();
        this.json = json;
    }

    /**
     * Returns the new session identifier and its idle timeout in seconds.
     */
    public record Session(UUID sessionId, long idleTtlSeconds) {}

    // Builds the Redis key suffix scoped to the user and session.
    private String suffix(String user, UUID session) {
        if (user == null || !user.matches("[A-Za-z0-9_-]{1,64}") || session == null)
            throw ApiException.invalid();
        return "{" + user + ":" + session + "}";
    }

    // Creates a session with the configured idle timeout.
    public Session create(String user) {
        UUID id = UUID.randomUUID();
        String key = "session:" + suffix(user, id);
        try {
            redis.opsForValue().set(key, user, config.idleTtl());
            return new Session(id, config.idleTtl().toSeconds());
        } catch (RuntimeException e) {
            throw ApiException.unavailable("Redis session store");
        }
    }

    // Applies the requested Redis session action and returns its messages.
    List<JsonNode> activity(String user, UUID session, String action, Object message) {
        String key = suffix(user, session);
        List<?> result;
        try {
            result =
                    redis.execute(
                            ACTIVITY,
                            List.of("session:" + key, "chat:" + key),
                            action,
                            String.valueOf(config.idleTtl().toSeconds()),
                            String.valueOf(config.maxMessages()),
                            json.writeValueAsString(message));
        } catch (RuntimeException e) {
            throw ApiException.unavailable("Redis session store");
        }
        if (result == null || result.contains("missing")) throw ApiException.missing();
        return result.stream().map(value -> json.readTree(value.toString())).toList();
    }
}
