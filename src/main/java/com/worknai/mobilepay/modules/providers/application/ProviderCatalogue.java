package com.worknai.mobilepay.modules.providers.application;

import com.worknai.mobilepay.common.Crypto;
import com.worknai.mobilepay.infrastructure.http.ProviderFailure;
import com.worknai.mobilepay.modules.providers.payonclick.PayonclickClient;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class ProviderCatalogue {
    private final PayonclickClient provider;
    private final StringRedisTemplate redis;
    private final ObjectMapper mapper;

    public ProviderCatalogue(PayonclickClient provider, StringRedisTemplate redis, ObjectMapper mapper) {
        this.provider = provider;
        this.redis = redis;
        this.mapper = mapper;
    }

    public JsonNode cached(String path, Map<String, ?> query, Duration ttl) {
        String key = "mobilepay:catalogue:v1:" + Crypto.sha256(mapper.writeValueAsBytes(
                Map.of("path", path, "query", new TreeMap<>(query))));
        try {
            String value = redis.opsForValue().get(key);
            if (value != null) {
                return mapper.readTree(value);
            }
        } catch (DataAccessException | tools.jackson.core.JacksonException ignored) {
            // The provider's own request quota still applies on a cache miss.
        }
        JsonNode result = live(path, query);
        try {
            redis.opsForValue().set(key, mapper.writeValueAsString(result), ttl);
        } catch (DataAccessException ignored) {
            // Reference data is safe to return even when caching fails.
        }
        return result;
    }

    public JsonNode live(String path, Map<String, ?> query) {
        try {
            return provider.catalog(path, query);
        } catch (ProviderFailure failure) {
            throw failure.onRead();
        }
    }
}
