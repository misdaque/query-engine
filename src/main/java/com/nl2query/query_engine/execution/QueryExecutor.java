package com.nl2query.query_engine.execution;

import com.nl2query.query_engine.common.ApiException;
import com.nl2query.query_engine.config.QueryEngineProperties;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.*;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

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

    @Transactional(transactionManager = "businessTransactionManager", readOnly = true)
    public Result execute(SqlValidator.ValidatedQuery validated) {
        var query = validated.query();
        business.execute("SET LOCAL statement_timeout = " + limits.statementTimeoutMs());
        business.execute("SET LOCAL search_path = pg_catalog");
        if (!"on".equals(business.queryForObject("SHOW transaction_read_only", String.class)))
            throw ApiException.unavailable("Read-only transaction");
        try {
            return named.execute(
                    query.sql(),
                    query.bindings(),
                    (PreparedStatementCallback<Result>)
                            ps -> {
                                ps.setMaxRows(limits.maxRows() + 1);
                                try (var rs = ps.executeQuery()) {
                                    var columns = new ArrayList<String>();
                                    var rows = new ArrayList<List<Object>>();
                                    var meta = rs.getMetaData();
                                    for (int i = 1; i <= meta.getColumnCount(); i++)
                                        columns.add(meta.getColumnLabel(i));
                                    while (rows.size() < limits.maxRows() && rs.next()) {
                                        var row = new ArrayList<Object>();
                                        for (int i = 1; i <= columns.size(); i++) {
                                            var value = rs.getObject(i);
                                            row.add(
                                                    value instanceof java.sql.Date date
                                                            ? date.toLocalDate()
                                                            : value);
                                        }
                                        rows.add(row);
                                    }
                                    return new Result(
                                            columns,
                                            rows,
                                            rows.size() == limits.maxRows() && rs.next());
                                }
                            });
        } catch (DataAccessException e) {
            if (e instanceof QueryTimeoutException
                    || e.getMostSpecificCause() instanceof java.sql.SQLException sql
                            && "57014".equals(sql.getSQLState()))
                throw new ApiException(504, "TIMEOUT", "Query exceeded its time limit.");
            if (e.getMostSpecificCause() instanceof java.sql.SQLException sql
                    && "21000".equals(sql.getSQLState()))
                throw invalidQuery(SqlCandidateException.Reason.MULTIPLE_ROWS);
            if (e instanceof org.springframework.jdbc.BadSqlGrammarException)
                throw invalidQuery(SqlCandidateException.Reason.DATABASE);
            throw ApiException.unavailable("Business execution");
        }
    }

    private SqlCandidateException invalidQuery(SqlCandidateException.Reason reason) {
        return new SqlCandidateException(
                reason, new ApiException(422, "INVALID_QUERY", "Unsupported query expression."));
    }
}
