package com.nl2query.query_engine.schema;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.List;
import org.junit.jupiter.api.Test;

class CategoryCatalogTest {
    @Test
    void aliasesCannotOverrideDeclaredValuesOrCreateNewOnes() {
        var domain = new CategoryCatalog.Domain(Set.of("A","B"), false, List.of(
                new CategoryCatalog.Alias("a.b.c","a","B"),
                new CategoryCatalog.Alias("a.b.c","first","A"),
                new CategoryCatalog.Alias("a.b.c","third","C")));
        assertThat(domain.resolve("a")).contains("A");
        assertThat(domain.resolve("FIRST")).contains("A");
        assertThat(domain.resolve("third")).isEmpty();
    }

    @Test
    void onlyCompleteConstantMembershipIsAuthoritative() {
        String check = "((kind)::text = ANY ((ARRAY['A'::character varying, 'B'::character varying])::text[]))";
        assertThat(CategoryCatalog.membership("kind", check)).isEqualTo(Set.of("A", "B"));
        assertThat(CategoryCatalog.membership("kind", "(kind = ANY (ARRAY['a, b'::text, 'it''s'::text]))"))
                .isEqualTo(Set.of("a, b", "it's"));
        assertThat(CategoryCatalog.membership("other", check)).isEmpty();
        assertThat(CategoryCatalog.membership("kind", "(" + check + " OR kind IS NULL)")).isEmpty();
        assertThat(CategoryCatalog.membership("kind", "(kind = ANY (ARRAY['a'::text, lower('b')]))")).isEmpty();
        assertThat(CategoryCatalog.membership("kind", "(kind = ANY (ARRAY[NULL::text]))")).isEmpty();
    }
}
