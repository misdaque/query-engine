package com.nl2query.query_engine.config;

import com.zaxxer.hikari.HikariDataSource;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;

import javax.sql.DataSource;

/**
 * Creates separate Hikari connection pools, JDBC templates, and transaction managers for the
 * knowledge and business databases. The business transaction manager enforces read-only mode for
 * query execution.
 */
@Configuration
@EnableConfigurationProperties(QueryEngineProperties.class)
public class DataSourceConfig {
    // Creates a JDBC connection pool with the requested transaction mode.
    private HikariDataSource pool(QueryEngineProperties.Db db, boolean readOnly) {
        var pool = new HikariDataSource();
        pool.setJdbcUrl(db.url());
        pool.setUsername(db.username());
        pool.setPassword(db.password());
        pool.setMaximumPoolSize(db.maxPoolSize());
        pool.setMinimumIdle(0);
        pool.setInitializationFailTimeout(-1);
        pool.setConnectionTimeout(3000);
        pool.addDataSourceProperty("connectTimeout", "3");
        pool.setReadOnly(readOnly);
        return pool;
    }

    // Creates the writable pool for the knowledge database.
    @Bean
    HikariDataSource knowledgeDataSource(QueryEngineProperties config) {
        if (config.knowledgeDb().url().equals(config.businessDb().url()))
            throw new IllegalArgumentException("Separate databases required");
        return pool(config.knowledgeDb(), false);
    }

    // Creates the read-only pool for the business database.
    @Bean
    HikariDataSource businessDataSource(QueryEngineProperties config) {
        return pool(config.businessDb(), true);
    }

    // Exposes JDBC operations for the knowledge database.
    @Bean
    JdbcTemplate knowledgeJdbcTemplate(@Qualifier("knowledgeDataSource") DataSource db) {
        return new JdbcTemplate(db);
    }

    // Exposes JDBC operations for the business database.
    @Bean
    JdbcTemplate businessJdbcTemplate(@Qualifier("businessDataSource") DataSource db) {
        return new JdbcTemplate(db);
    }

    // Manages transactions for the knowledge database.
    @Bean
    JdbcTransactionManager knowledgeTransactionManager(
            @Qualifier("knowledgeDataSource") DataSource db) {
        return new JdbcTransactionManager(db);
    }

    // Manages read-only transactions for the business database.
    @Bean
    JdbcTransactionManager businessTransactionManager(
            @Qualifier("businessDataSource") DataSource db) {
        var manager = new JdbcTransactionManager(db);
        manager.setEnforceReadOnly(true);
        return manager;
    }
}
