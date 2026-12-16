package com.nl2query.query_engine.cache;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

/**
 * Checks operator phrases, salary units, aliases, and equivalent employee requests. It verifies
 * that different filters change the signature and unsupported wording prevents automatic reuse.
 */
class EmployeeQueryParserTest {
    @ParameterizedTest
    @CsvSource({
        "more than,GT",
        "less than,LT",
        "at least,GTE",
        "at most,LTE",
        "greater than or equal to,GTE",
        "exactly,EQ",
        "<=,LTE"
    })
    void operators(String phrase, String expected) {
        var result =
                EmployeeQueryParser.extract(
                                "Show staff members working in Mumbai and earning "
                                        + phrase
                                        + " 1.5 lakhs")
                        .orElseThrow();
        assertThat(result.signature()).containsEntry("salaryOperator", expected);
        assertThat(result.query().values())
                .containsEntry("location", "Mumbai")
                .containsEntry("salary", new java.math.BigDecimal("150000"));
    }

    @Test
    void findAndShowProduceTheSameListQuery() {
        var show = EmployeeQueryParser.extract("Show employees earning less than 1 lakh").orElseThrow();
        var find = EmployeeQueryParser.extract("Find employees earning less than 1 lakh").orElseThrow();
        assertThat(find).isEqualTo(show);
        assertThat(find.signature()).containsEntry("operation", "LIST").containsEntry("salaryOperator", "LT");
        assertThat(find.query().values()).containsEntry("salary", new java.math.BigDecimal("100000"));
        assertThat(EmployeeQueryParser.extract("Find employees earning less than 1 lakh excluding contractors"))
                .isEmpty();
    }

    @Test
    void structuralDifferences() {
        var original =
                EmployeeQueryParser.extract("Show employees earning more than 1 lakh").orElseThrow();
        var equivalent = EmployeeQueryParser.extract("List empl earning above 2 lakh").orElseThrow();
        assertThat(equivalent.signature()).isEqualTo(original.signature());
        assertThat(equivalent.query().values()).isNotEqualTo(original.query().values());
        for (String question :
                List.of(
                        "count employees earning above 1 lakh",
                        "show emp in Delhi earning over 1 lakh",
                        "calculate total salary of staff",
                        "calculate average salary of employees",
                        "show employees earning below 1 lakh"))
            assertThat(EmployeeQueryParser.extract(question).orElseThrow().signature())
                    .isNotEqualTo(original.signature());
        for (String suffix :
                List.of(
                        " excluding contractors",
                        " and active",
                        " in London",
                        " per month",
                        " or less",
                        ";",
                        " USD"))
            assertThat(EmployeeQueryParser.extract("show employees earning above 1 lakh" + suffix))
                    .isEmpty();
    }
}
