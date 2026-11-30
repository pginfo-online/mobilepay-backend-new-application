package com.worknai.mobilepay.modules.risk.application;

import com.worknai.mobilepay.common.ApiException;
import com.worknai.mobilepay.common.Crypto;
import java.util.List;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class RateLimits {
    private static final DefaultRedisScript<Long> WINDOW = new DefaultRedisScript<>("""
        local count = redis.call('INCR', KEYS[1])
        if count == 1 then redis.call('PEXPIRE', KEYS[1], ARGV[1]) end
        if count > tonumber(ARGV[2]) then return -math.max(1, redis.call('PTTL', KEYS[1])) end
        return count
        """, Long.class);
    private static final DefaultRedisScript<Long> SLIDING_WINDOW = new DefaultRedisScript<>("""
        local now = redis.call('TIME')
        local millis = tonumber(now[1]) * 1000 + math.floor(tonumber(now[2]) / 1000)
        redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', millis - 60000)
        if redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[1]) then return 0 end
        redis.call('ZADD', KEYS[1], millis, ARGV[2])
        redis.call('PEXPIRE', KEYS[1], 60000)
        return 1
        """, Long.class);

    private final StringRedisTemplate redis;

    public RateLimits(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void count(String scope, String subject, int maximum, long milliseconds) {
        String key = "mobilepay:rate:" + scope + ":" + Crypto.sha256(Crypto.utf8(subject));
        long count = execute(WINDOW, key, Long.toString(milliseconds), Integer.toString(maximum));
        if (count < 0) {
            throw new ApiException.Throttled(-count);
        }
    }

    public void providerQuota(String scope, String subject, int maximum) {
        String key = "mobilepay:provider-rate:" + scope + ":" + Crypto.sha256(Crypto.utf8(subject));
        if (execute(SLIDING_WINDOW, key, Integer.toString(maximum), Crypto.nonce()) == 0) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "PROVIDER_RATE_LIMITED");
        }
    }

    private long execute(DefaultRedisScript<Long> script, String key, String... arguments) {
        try {
            Long result = redis.execute(script, List.of(key), (Object[]) arguments);
            if (result != null) {
                return result;
            }
        } catch (DataAccessException ignored) {
            // Shared rate controls fail closed when Redis is unavailable.
        }
        throw ApiException.unavailable("RATE_LIMIT_UNAVAILABLE");
    }
}
