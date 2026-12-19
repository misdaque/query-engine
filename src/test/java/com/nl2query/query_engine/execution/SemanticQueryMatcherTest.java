package com.nl2query.query_engine.execution;

import static org.assertj.core.api.Assertions.*;

import com.nl2query.query_engine.config.QueryEngineProperties.Semantic;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Access;
import com.nl2query.query_engine.schema.SchemaCatalogRepository.Version;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.*;

class SemanticQueryMatcherTest {
    private static final String QUESTION = "Select Employees with salary more than 100000";
    private final Access access = new Access(new Version(1, 1, "fixture"),
            Map.of("hr.employee", Map.of("salary", "numeric", "id", "int4")), List.of(), Map.of());
    private final SqlValidator validator = new SqlValidator();
    private final SqlValidator.ValidatedQuery approved = validator.validate(
            new ParameterizedQuery("SELECT id FROM hr.employee WHERE salary > :cutoff",
                    Map.of("cutoff", 100000), Map.of("cutoff", "NUMERIC")), access);

    @Test
    void extractsOnlyTheCurrentValueWithTheApprovedNameAndType() {
        String incoming = "List employees with salary above 2.5 lakh";
        assertThat(SemanticQueryMatcher.rebind(QUESTION, incoming, approved)).isEmpty();
        var current = SemanticQueryMatcher.rebind(QUESTION, incoming, approved, (column, unit) -> {
            assertThat(column).isEqualTo("hr.employee.salary");
            assertThat(unit).isEqualTo("lakh");
            return Optional.of(new BigDecimal("100000"));
        })
                .orElseThrow();
        assertThat(current.sql()).isEqualTo(approved.query().sql());
        assertThat(current.types()).isEqualTo(approved.query().types());
        assertThat(current.values()).containsOnly(entry("cutoff", new BigDecimal("250000")));
        assertThat(approved.query().values()).containsOnly(entry("cutoff", new BigDecimal("100000")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "Select Employees with salary less than 100000",
        "Select Employees with salary at least 100000",
        "Select Employees with salary not more than 100000",
        "Count Employees with salary more than 100000",
        "Select Employees with bonus more than 100000",
        "Select Employees with salary more than 100000 in Sales",
        "Select Employees with salary more than 100000 and id above 3"
    })
    void changedIntentCannotReuseEvenWithIdenticalEmbeddings(String question) {
        assertThat(SemanticQueryMatcher.rebind(QUESTION, question, approved)).isEmpty();
    }

    @Test
    void sourceMustAgreeWithItsOwnSqlAndBinding() {
        String opposite = QUESTION.replace("more", "less");
        assertThat(SemanticQueryMatcher.rebind(opposite, opposite.replace("100000", "300000"), approved)).isEmpty();
        assertThat(SemanticQueryMatcher.rebind(QUESTION.replace("100000", "200000"), QUESTION, approved)).isEmpty();
    }

    @Test
    void parameterFreeParaphrasesMustPreserveTheRequestedOperation() {
        var count = validator.validate(new ParameterizedQuery(
                "SELECT COUNT(*) FROM hr.employee", Map.of(), Map.of()), access);
        assertThat(SemanticQueryMatcher.rebind("Count employees", "How many employees?", count)).isPresent();
        assertThat(SemanticQueryMatcher.rebind("Count employees", "List employees", count)).isEmpty();
    }

    @Test
    void replacesMultipleTypedLiteralsOnlyWhenTheirPositionsAreUnambiguous() {
        var regional = new Access(access.version(), Map.of("hr.employee",
                Map.of("salary", "numeric", "city", "varchar", "id", "int4")), List.of(), Map.of());
        var saved = validator.validate(new ParameterizedQuery(
                "SELECT id FROM hr.employee WHERE city = :city AND salary > :salary",
                Map.of("city", "Pune", "salary", 100), Map.of("city", "VARCHAR", "salary", "NUMERIC")), regional);
        String original = "List staff in 'Pune' earning over 100";
        var changed = SemanticQueryMatcher.rebind(original, "List staff in 'New Delhi' earning over 200", saved)
                .orElseThrow();
        assertThat(changed.values()).containsExactlyInAnyOrderEntriesOf(Map.of("city", "New Delhi",
                "salary", new BigDecimal("200")));
        assertThat(SemanticQueryMatcher.rebind(original, "List staff in 'New Delhi' earning under 200", saved)).isEmpty();
        assertThat(SemanticQueryMatcher.rebind(original + " in group 100",
                "List staff in 'Pune' earning over 200 in group 100", saved)).isEmpty();
    }

    @Test
    void rejectsInvalidCacheSettings() {
        assertThatIllegalArgumentException().isThrownBy(() -> new Semantic(true, true, 0, 0.9, 0.8));
        assertThatIllegalArgumentException().isThrownBy(() -> new Semantic(true, true, 3, 0.7, 0.8));
        assertThatIllegalArgumentException().isThrownBy(() -> new Semantic(true, true, 3, 1.1, 0.8));
        assertThatIllegalArgumentException().isThrownBy(() -> new Semantic(true, true, 3, 0.9, -0.1));
        assertThatIllegalArgumentException().isThrownBy(() -> new Semantic(true, true, 3, Double.NaN, 0.8));
    }
}
