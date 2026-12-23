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
                    new QueryEngineProperties.Embedding(QueryEngineProperties.Protocol.OPENAI_COMPATIBLE,
                            "", "", "test", Duration.ofSeconds(1), "1", 2, true, "", ""),
                    new QueryEngineProperties.Generation(QueryEngineProperties.Protocol.OPENAI_COMPATIBLE,
                            "", "", "test", Duration.ofSeconds(1), QueryEngineProperties.Profile.STRUCTURED_JSON, null, 100),
                    null,
                    null,
                    null,
                    null,
                    null, new QueryEngineProperties.Confidence(QueryEngineProperties.ConfidenceMode.OFF));

    @Test
    void rejectsInvalid() {
        for (var bad :
                List.of(
                        new float[] {1},
                        new float[] {0, 0},
                        new float[] {Float.NaN, 1},
                        new float[] {1, Float.POSITIVE_INFINITY})) {
            var service = new EmbeddingService(settings, (inputs, usage) -> List.of(bad));
            assertThatThrownBy(() -> service.question("hello")).isInstanceOf(ApiException.class);
        }
    }

    @Test
    void cachesSuccessOnly() {
        var provider = mock(EmbeddingProvider.class);
        when(provider.embed(anyList(), any()))
                .thenThrow(ApiException.unavailable("test"))
                .thenReturn(List.of(new float[] {0, 1}));
        var service = new EmbeddingService(settings, provider);
        assertThatThrownBy(() -> service.question("hello")).isInstanceOf(ApiException.class);
        assertThat(service.question("hello")).isEqualTo(service.question("hello"));
        verify(provider, times(2)).embed(anyList(), any());
    }

    @Test
    void registryRejectsDuplicateFactoriesAndUnsupportedCapabilities() {
        var factory = TestProviders.openAi(new tools.jackson.databind.json.JsonMapper());
        assertThatIllegalStateException().isThrownBy(
                () -> new ModelProviderRegistry(List.of(factory, factory), List.of()))
                .withMessageContaining("OPENAI_COMPATIBLE");
        var registry = new ModelProviderRegistry(List.of(factory), List.of());
        assertThat(registry.embedding(settings.embedding())).isSameAs(factory);
        assertThatIllegalArgumentException().isThrownBy(() -> registry.generation(settings.generation()))
                .withMessageContaining("Unsupported generation provider");
    }

    @Test
    void missingCredentials() {
        var client = TestProviders.clients(new tools.jackson.databind.json.JsonMapper());
        assertThatThrownBy(() -> client.embeddingProvider(settings).embed(List.of("input"))).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> client.sqlGenerationProvider(settings).generate("system", "question")).isInstanceOf(ApiException.class);
    }

    @Test
    void preservesTheLocalIndexAndIsolatesDifferentEmbeddingSpaces() {
        var local = new QueryEngineProperties.Embedding(QueryEngineProperties.Protocol.OPENAI_COMPATIBLE,
                "http://localhost:11434/v1", "key", "qwen3-embedding:4b", Duration.ofSeconds(1),
                "v1", 1536, true, "", "");
        assertThat(local.identity()).isEqualTo("qwen3-embedding:4b:v1:1536");
        var other = new QueryEngineProperties.Embedding(local.provider(), "other", "private", local.model(),
                local.timeout(), "v1", 1536, true, "", "");
        var prefixed = new QueryEngineProperties.Embedding(local.provider(), "other", "private", local.model(),
                local.timeout(), "v1", 1536, true, "query: ", "");
        assertThat(other.identity()).isNotEqualTo(local.identity()).isNotEqualTo(prefixed.identity())
                .doesNotContain("private").hasSizeLessThanOrEqualTo(100);
    }
}
