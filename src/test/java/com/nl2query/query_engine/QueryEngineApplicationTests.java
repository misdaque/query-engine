package com.nl2query.query_engine;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * Checks that the Spring application context starts and that Spring Modulith can verify the
 * dependency boundaries between application modules.
 */
@SpringBootTest
class QueryEngineApplicationTests {

    @Test
    void moduleBoundaries() {
        org.springframework.modulith.core.ApplicationModules.of(QueryEngineApplication.class)
                .verify();
    }

    @Test
    void contextLoads() {}
}
