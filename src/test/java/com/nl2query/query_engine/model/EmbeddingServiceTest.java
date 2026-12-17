package com.nl2query.query_engine.model;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.*;

/**
 * Checks that invalid vectors and missing credentials fail clearly. It verifies that successful
 * question embeddings are cached and provider failures can be retried.
 */
class EmbeddingServiceTest {
    private final QueryEngineProperties settings =
            new QueryEngineProperties(
                    null,
                    null,
                    new QueryEngineProperties.Provider("", "", "test", "1", 2, "test", null, Duration.ofSeconds(1)),
                    null,
                    null,
                    null,
                    null);

    @Test
    void rejectsInvalid() {
        for (var bad :
                List.of(
                        new float[] {1},
                        new float[] {0, 0},
                        new float[] {Float.NaN, 1},
                        new float[] {1, Float.POSITIVE_INFINITY})) {
            var service = new EmbeddingService(settings, inputs -> List.of(bad));
            assertThatThrownBy(() -> service.question("hello")).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void cachesSuccessOnly() {
        var provider = mock(EmbeddingProvider.class);
        when(provider.embed(anyList()))
                .thenThrow(ApiException.unavailable("test"))
                .thenReturn(List.of(new float[] {0, 1}));
        var service = new EmbeddingService(settings, provider);
        assertThatThrownBy(() -> service.question("hello")).isInstanceOf(ApiException.class);
        assertThat(service.question("hello")).isEqualTo(service.question("hello"));
        verify(provider, times(2)).embed(anyList());
    }

    @Test
    void missingCredentials() {
        var client = new OpenAiCompatibleClient(settings, new tools.jackson.databind.json.JsonMapper());
        assertThatThrownBy(() -> client.embed(List.of("input"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> client.generate("system", "question")).isInstanceOf(ApiException.class);
    }
}
