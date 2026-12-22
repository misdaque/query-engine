package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.*;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Executes validated SQL with named parameters in a read-only business database transaction. It
 * checks the transaction mode, sets a statement timeout, and returns bounded rows with column
 * labels and a truncation flag.
 */
@Service
public class QueryExecutor {
    private final JdbcTemplate business;
    private final NamedParameterJdbcTemplate named;
    private final QueryEngineProperties.Execution limits;

    // Wires the business database and the query execution limits.
    public QueryExecutor(
            @Qualifier("businessJdbcTemplate") JdbcTemplate business, QueryEngineProperties config) {
        this.business = business;
        named = new NamedParameterJdbcTemplate(business);
        limits = config.execution();
    }

    /**
     * Preserves JDBC column order and row values and indicates whether additional rows exceeded
     * the response limit.
     */
    public record Result(List<String> columns, List<List<Object>> rows, boolean truncated) {}

    // Executes a validated query within a read-only transaction.
    @Transactional(transactionManager = "businessTransactionManager", readOnly = true)
    public Result execute(SqlValidator.ValidatedQuery validated) {
        var query = validated.query();
        configureReadOnlyTransaction();
        try {
            return named.execute(query.sql(), query.bindings(validated.enumParameters),
                    (PreparedStatementCallback<Result>) this::executeStatement);
        } catch (DataAccessException e) {
            throw translateFailure(e);
        }
    }

    // Applies the statement settings and checks that the active transaction is read-only.
    private void configureReadOnlyTransaction() {
        business.execute("SET LOCAL statement_timeout = " + limits.statementTimeoutMs());
        business.execute("SET LOCAL search_path = pg_catalog");
        if (!"on".equals(business.queryForObject("SHOW transaction_read_only", String.class)))
            throw ApiException.unavailable("Read-only transaction");
    }

    // Executes the statement with one additional row available for truncation detection.
    private Result executeStatement(PreparedStatement statement) throws SQLException {
        statement.setMaxRows(limits.maxRows() + 1);
        try (var rows = statement.executeQuery()) {
            return readResults(rows);
        }
    }

    // Reads column labels and at most the configured number of rows.
    private Result readResults(ResultSet results) throws SQLException {
        var columns = new ArrayList<String>();
        var rows = new ArrayList<List<Object>>();
        var meta = results.getMetaData();
        for (int i = 1; i <= meta.getColumnCount(); i++) columns.add(meta.getColumnLabel(i));
        while (rows.size() < limits.maxRows() && results.next()) {
            rows.add(readRow(results, columns.size()));
        }
        return new Result(columns, rows, rows.size() == limits.maxRows() && results.next());
    }

    // Reads one row in projection order and converts JDBC dates to local dates.
    private List<Object> readRow(ResultSet results, int columnCount) throws SQLException {
        var row = new ArrayList<Object>();
        for (int i = 1; i <= columnCount; i++) {
            var value = results.getObject(i);
            row.add(value instanceof java.sql.Date date ? date.toLocalDate() : value);
        }
        return row;
    }

    // Maps JDBC errors to the query errors expected by callers and the retry policy.
    private ApiException translateFailure(DataAccessException e) {
        if (e instanceof QueryTimeoutException
                || e.getMostSpecificCause() instanceof java.sql.SQLException sql
                        && "57014".equals(sql.getSQLState()))
            return new ApiException(504, "TIMEOUT", "Query exceeded its time limit.");
        if (e.getMostSpecificCause() instanceof java.sql.SQLException sql
                && "21000".equals(sql.getSQLState()))
            return invalidQuery(SqlCandidateException.Reason.MULTIPLE_ROWS);
        if (e instanceof org.springframework.jdbc.BadSqlGrammarException)
            return invalidQuery(SqlCandidateException.Reason.DATABASE);
        return ApiException.unavailable("Business execution");
    }

    // Creates a candidate error for an unsupported database expression.
    private SqlCandidateException invalidQuery(SqlCandidateException.Reason reason) {
        return new SqlCandidateException(
                reason, new ApiException(422, "INVALID_QUERY", "Unsupported query expression."));
    }
}
