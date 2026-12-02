package com.worknai.mobilepay.infrastructure.http;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.time.Duration;
import java.util.function.Function;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Configuration
public class ProviderHttp {
    @Bean
    CloseableHttpClient outboundHttpClient() {
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(24).setMaxConnPerRoute(12)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(3)).setSocketTimeout(Timeout.ofSeconds(15)).build())
                .build();
        return HttpClients.custom().setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofSeconds(1))
                        .setResponseTimeout(Timeout.ofSeconds(20)).build())
                .disableAutomaticRetries().disableRedirectHandling().evictExpiredConnections().build();
    }

    @Bean
    Transport providerTransport(CloseableHttpClient outboundHttpClient, ObjectMapper mapper, MeterRegistry meters) {
        return new Transport(RestClient.builder()
                .requestFactory(new HttpComponentsClientHttpRequestFactory(outboundHttpClient)).build(), mapper, meters);
    }

    public record Reply(int status, JsonNode json) {}

    public record Transport(RestClient client, ObjectMapper mapper, MeterRegistry meters) {
        public Channel channel(String name) {
            return new Channel(this, name);
        }
    }

    public static final class Channel {
        private final Transport transport;
        private final CircuitBreaker breaker;
        private final Bulkhead bulkhead;
        private final Timer timer;

        private Channel(Transport transport, String name) {
            this.transport = transport;
            this.breaker = CircuitBreaker.of(name, CircuitBreakerConfig.custom().minimumNumberOfCalls(10)
                    .slidingWindowSize(20).waitDurationInOpenState(Duration.ofSeconds(30))
                    .recordException(error -> error instanceof ProviderFailure failure && failure.transientFailure())
                    .build());
            this.bulkhead = Bulkhead.of(name, BulkheadConfig.custom().maxConcurrentCalls(4).build());
            this.timer = transport.meters().timer("mobilepay.provider.request", "channel", name);
        }

        public JsonNode call(HttpMethod method, URI uri, HttpHeaders headers, byte[] body, Function<Reply, JsonNode> parse) {
            try {
                return bulkhead.executeSupplier(() -> breaker.executeSupplier(() ->
                        timer.record(() -> parse.apply(exchange(method, uri, headers, body)))));
            } catch (CallNotPermittedException | BulkheadFullException ignored) {
                throw new ProviderFailure(503, "PROVIDER_BACKPRESSURE", true);
            }
        }

        private Reply exchange(HttpMethod method, URI uri, HttpHeaders headers, byte[] body) {
            try {
                RestClient.RequestBodySpec request = transport.client().method(method).uri(uri)
                        .headers(values -> values.addAll(headers)).accept(MediaType.APPLICATION_JSON);
                if (body.length > 0) {
                    request.contentType(MediaType.APPLICATION_JSON).body(body);
                }
                return request.exchange((sent, response) -> {
                    int status = response.getStatusCode().value();
                    byte[] bytes = response.getBody().readNBytes(2_000_001);
                    if (bytes.length == 0 || bytes.length > 2_000_000) {
                        throw invalidResponse(status);
                    }
                    try {
                        JsonNode json = transport.mapper().readTree(bytes);
                        if (json == null || json.isNull() || json.isMissingNode()) throw invalidResponse(status);
                        return new Reply(status, json);
                    } catch (tools.jackson.core.JacksonException ignored) {
                        throw invalidResponse(status);
                    }
                });
            } catch (RestClientException ignored) {
                throw new ProviderFailure(0, "PROVIDER_RESPONSE_UNKNOWN", false);
            }
        }
    }

    public static ProviderFailure invalidResponse() {
        return new ProviderFailure(502, "INVALID_PROVIDER_RESPONSE", false);
    }

    private static ProviderFailure invalidResponse(int status) {
        // Retain HTTP backpressure without treating a non-JSON 404 as an authoritative order lookup.
        return status == 408 || status == 429 || status >= 500
                ? new ProviderFailure(status, "INVALID_PROVIDER_RESPONSE", false) : invalidResponse();
    }
}
